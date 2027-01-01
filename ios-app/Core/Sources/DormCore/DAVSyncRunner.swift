import Foundation

/// Production WebDAV Sync v3 runner decoupled from UIKit/URLSession/JavaScriptCore.
/// Uses persistent SQLite staging + walk stack so cold-join over arbitrarily long histories
/// resumes across bounded rounds and restarts without re-downloading or memory blowup.
@MainActor public struct DAVSyncRunner {
  public typealias JSONObject = [String: Any]

  public let store: SQLiteStore
  public let workspaceId: UUID
  public let transport: DAVTransport
  public let runDomain: DomainRunner
  public let budget: V3RoundBudget
  public let onWorkspaceUpdated: (() -> Void)?
  public let onLog: ((String, String?, String?, String) -> Void)?

  public init(
    store: SQLiteStore,
    workspaceId: UUID,
    transport: DAVTransport,
    runDomain: @escaping DomainRunner,
    budget: V3RoundBudget = V3RoundBudget(),
    onWorkspaceUpdated: (() -> Void)? = nil,
    onLog: ((String, String?, String?, String) -> Void)? = nil
  ) {
    self.store = store
    self.workspaceId = workspaceId
    self.transport = transport
    self.runDomain = runDomain
    self.budget = budget
    self.onWorkspaceUpdated = onWorkspaceUpdated
    self.onLog = onLog
  }

  public func run(binding: DAV, auditObjects: Int = 0, allowRotationFollowUp: Bool = true)
    async throws -> SyncRunResult
  {
    var d = binding
    let engine = V3IndexEngine(store: store, connId: d.id.uuidString)

    func parseJSON(_ raw: String) throws -> JSONObject {
      guard let obj = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? JSONObject else {
        throw SyncRunnerError("无效数据")
      }
      return obj
    }

    func encodeJSON(_ obj: Any) throws -> String {
      String(
        decoding: try JSONSerialization.data(
          withJSONObject: obj, options: [.fragmentsAllowed, .sortedKeys]), as: UTF8.self)
    }

    func str(_ obj: JSONObject, _ key: String) -> String { obj[key] as? String ?? "" }
    func num(_ obj: JSONObject, _ key: String) -> Int { obj[key] as? Int ?? 0 }
    func list(_ obj: JSONObject, _ key: String) -> [JSONObject] { obj[key] as? [JSONObject] ?? [] }

    @discardableResult
    func commitDAV(
      expectedRevision: Int? = nil,
      bumpRevision: Bool = false,
      conflictChange: ConflictChange = .unchanged,
      _ edit: (inout WorkspaceBook) throws -> Void
    ) throws -> WorkspaceBook {
      let updated = try store.commitWorkspaceEdit(
        workspaceId: workspaceId,
        expectedRevision: expectedRevision,
        bumpRevision: bumpRevision,
        conflictChange: conflictChange
      ) { target in
        guard target.mode == "WebDAV", target.dav?.id == d.id else {
          throw SyncRecoveryError.staleDecision
        }
        try edit(&target)
      }
      onWorkspaceUpdated?()
      return updated
    }

    func saveDAV() throws {
      _ = try commitDAV { $0.dav = d }
    }

    func isAuditCurrent() -> Bool {
      guard let diag = try? store.v3Diagnostics(connId: d.id.uuidString),
        diag.initialComplete, diag.pendingScans == 0, diag.pendingTodos == 0,
        diag.observedErrors == 0
      else { return false }
      return (try? store.auditCurrent(d.id.uuidString)) == true
    }

    func send(
      _ path: String, _ method: String, _ bytes: Data? = nil, _ allow: [Int]
    ) async throws -> DAVTransportResponse {
      try budget.chargeCall()
      try Task.checkCancellation()
      if method == "PUT" {
        try budget.chargeBytes(bytes?.count ?? 0)
        d.mark(path)
        try saveDAV()
      }
      let response: DAVTransportResponse
      do {
        response = try await transport.request(path: path, method: method, data: bytes, allow: allow)
      } catch let error as URLError where method == "PUT" && DAV.notSent(error.code) {
        d.reject(path)
        try saveDAV()
        throw error
      }
      if method == "PUT", DAV.rejected(response.statusCode) {
        d.reject(path)
        try saveDAV()
        throw SyncRunnerError("HTTP \(response.statusCode) 拒绝写入，修复连接后可重试")
      }
      try budget.chargeBytes(response.data.count)
      return response
    }

    func propfind(_ dir: String) async throws -> [(name: String, isDir: Bool)] {
      try budget.chargeCall()
      try Task.checkCancellation()
      return try await transport.propfind(dir: dir)
    }

    /// Cache-first object loader: checks verified `v3_objects`, then `v3_staging`, then remote GET.
    /// Downloaded objects are persisted to `v3_staging` immediately after `davInspect` so budget
    /// interruption during deep ancestry walks never re-downloads them.
    func loadObjectBytes(_ path: String, expectedHash: String? = nil) async throws -> Data {
      let receiptHash = try store.v3ReceiptHash(connId: d.id.uuidString, path: path)
      if let expectedHash, let receiptHash, expectedHash != receiptHash {
        throw SQLiteStoreError.immutableObjectIdentityChanged(path: path)
      }
      let requiredHash = expectedHash ?? receiptHash

      if let cached = try store.getV3Object(connId: d.id.uuidString, path: path) {
        let inspected = try parseJSON(
          await runDomain(
            "davInspect", "{}",
            [
              "path": path, "bytes": cached.rawBytes.base64EncodedString(),
              "expectedFormat": d.format,
            ]))
        let actualHash = str(inspected, "hash")
        if actualHash == cached.hash && (requiredHash == nil || actualHash == requiredHash) {
          return cached.rawBytes
        }
        try store.quarantineDamagedV3Object(connId: d.id.uuidString, path: path)
        onLog?("cache-quarantine", path, cached.hash, "本地缓存哈希损坏，已保留收据并从远端重新拉取验证")
      }

      if let staged = try store.getStagedV3Object(connId: d.id.uuidString, path: path) {
        if requiredHash == nil || staged.hash == requiredHash {
          return staged.rawBytes
        }
        try store.removeStagedV3Object(connId: d.id.uuidString, path: path)
      }

      let fetched = try await send(path, "GET", nil, [200]).data
      let inspected = try parseJSON(
        await runDomain(
          "davInspect", "{}",
          ["path": path, "bytes": fetched.base64EncodedString(), "expectedFormat": d.format]))
      let actualHash = str(inspected, "hash")
      if let requiredHash, actualHash != requiredHash {
        throw SyncRunnerError("远端对象哈希与不可变收据/引用不匹配：\(path)")
      }
      if let existingNode = try engine.node(path) {
        let repaired = CachedV3Object(
          path: existingNode.path,
          objectId: existingNode.objectId,
          hash: actualHash,
          type: existingNode.type,
          epochId: existingNode.epochId,
          epochNumber: existingNode.epochNumber,
          descriptorHash: existingNode.descriptorHash,
          businessHash: existingNode.businessHash,
          rawBytes: fetched
        )
        try store.putV3Object(connId: d.id.uuidString, object: repaired)
      } else {
        try store.putStagedV3Object(
          connId: d.id.uuidString, path: path, hash: actualHash, rawBytes: fetched)
      }
      return fetched
    }

    func loadObjectState(_ path: String, expectedHash: String? = nil) async throws -> JSONObject {
      let resolvedHash = try expectedHash ?? engine.node(path)?.hash
      let bytes = try await loadObjectBytes(path, expectedHash: resolvedHash)
      let inspected = try parseJSON(
        await runDomain(
          "davInspect", "{}",
          ["path": path, "bytes": bytes.base64EncodedString(), "expectedFormat": d.format]))
      guard let state = inspected["state"] as? JSONObject else {
        throw SyncRunnerError("对象缺少状态载荷：\(path)")
      }
      return state
    }

    func decodeNodeMeta(_ obj: JSONObject) -> V3NodeMeta {
      let refs = list(obj, "refs").map { r in
        V3NodeRef(
          role: num(r, "role"), type: num(r, "type"), epochId: str(r, "epochId"),
          epochNumber: num(r, "epochNumber"), objectId: str(r, "objectId"), hash: str(r, "hash"))
      }
      return V3NodeMeta(
        path: str(obj, "path"),
        objectId: str(obj, "objectId"),
        hash: str(obj, "hash"),
        type: num(obj, "type"),
        format: num(obj, "format"),
        datasetId: str(obj, "datasetId"),
        epochId: str(obj, "epochId"),
        epochNumber: num(obj, "epochNumber"),
        descriptorHash: str(obj, "descriptorHash"),
        refs: refs,
        businessHash: obj["businessHash"] as? String,
        size: num(obj, "size"),
        root: obj["root"] as? String,
        depth: num(obj, "depth"),
        jumps: obj["jumps"] as? [String] ?? []
      )
    }

    func nodeToJSON(_ n: V3NodeMeta) -> JSONObject {
      var dict: JSONObject = [
        "path": n.path, "objectId": n.objectId, "hash": n.hash, "type": n.type,
        "format": n.format, "datasetId": n.datasetId, "epochId": n.epochId,
        "epochNumber": n.epochNumber, "descriptorHash": n.descriptorHash,
        "size": n.size, "depth": n.depth, "jumps": n.jumps,
        "refs": n.refs.map { r -> JSONObject in
          [
            "role": r.role, "type": r.type, "epochId": r.epochId,
            "epochNumber": r.epochNumber, "objectId": r.objectId, "hash": r.hash,
          ]
        },
      ]
      if let bh = n.businessHash { dict["businessHash"] = bh }
      if let rt = n.root { dict["root"] = rt }
      return dict
    }

    func isTransientWalkError(_ error: Error) -> Bool {
      if error is V3BudgetReached || error is CancellationError { return true }
      if error is URLError { return true }
      let msg = error.localizedDescription.lowercased()
      return msg.contains("budget") || msg.contains("timeout") || msg.contains("超时")
        || msg.contains("离线") || msg.contains("网络") || msg.contains("预算")
    }

    /// Persistent stack-based ancestry verifier (mirrors Android SyncV3History.verify).
    /// Resumes from `control:walk` across budget boundaries and process restarts with O(1) memory.
    func verifyPath(
      _ targetPath: String, expectedHash: String? = nil, preloadedBytes: Data? = nil
    ) async throws {
      guard let dsId = d.datasetId, let descHash = d.descriptorHash else {
        throw SyncRunnerError("缺少数据集描述身份")
      }
      if let existing = try engine.node(targetPath) {
        if let expectedHash, existing.hash != expectedHash {
          throw SyncRunnerError("对象哈希与引用不匹配：\(targetPath)")
        }
        try store.indexRemove(connId: d.id.uuidString, ns: "todo", key: targetPath)
        return
      }
      if let preloadedBytes {
        let inspected = try parseJSON(
          await runDomain(
            "davInspect", "{}",
            [
              "path": targetPath, "bytes": preloadedBytes.base64EncodedString(),
              "expectedFormat": d.format,
            ]))
        let actualHash = str(inspected, "hash")
        if let expectedHash, actualHash != expectedHash {
          throw SyncRunnerError("对象哈希与引用不匹配：\(targetPath)")
        }
        try store.putStagedV3Object(
          connId: d.id.uuidString, path: targetPath, hash: actualHash, rawBytes: preloadedBytes)
      }

      var walk = try engine.beginOrResumeWalk(rootPath: targetPath, expectedHash: expectedHash)
      do {
        var walkSteps = 0
        while walk.depth > 0 {
          try Task.checkCancellation()
          walkSteps += 1
          if walkSteps > 256 {
            throw V3BudgetReached(reason: "本轮历史验证步数达到上限，已保存进度")
          }
          var frame = try engine.topWalkFrame(walk)
          if let existing = try engine.node(frame.path) {
            if let exp = frame.expectedHash, existing.hash != exp {
              throw SyncRunnerError("对象哈希与引用不匹配：\(frame.path)")
            }
            try engine.popWalkFrame(&walk, path: frame.path)
            continue
          }

          var freshBytes: Data?
          var freshInspected: JSONObject?
          if frame.refPaths == nil {
            let bytes = try await loadObjectBytes(frame.path, expectedHash: frame.expectedHash)
            let inspected = try parseJSON(
              await runDomain(
                "davInspect", "{}",
                [
                  "path": frame.path, "bytes": bytes.base64EncodedString(),
                  "expectedFormat": d.format,
                ]))
            if let exp = frame.expectedHash, str(inspected, "hash") != exp {
              throw SyncRunnerError("对象哈希与引用不匹配：\(frame.path)")
            }
            if num(inspected, "type") == 1 {
              try engine.recordVerifiedNode(decodeNodeMeta(inspected), rawBytes: bytes)
              try engine.popWalkFrame(&walk, path: frame.path)
              continue
            }
            let refs = list(inspected, "refPaths").map {
              V3WalkRef(role: num($0, "role"), path: str($0, "path"), hash: str($0, "hash"))
            }
            frame.refPaths = refs
            try engine.updateWalkFrame(walk, frame: frame)
            freshBytes = bytes
            freshInspected = inspected
          }

          let refPaths = frame.refPaths ?? []
          if let missing = refPaths.first(where: { (try? engine.node($0.path)) == nil }) {
            if try engine.isVisiting(walk, path: missing.path) {
              throw SyncRunnerError("检测到历史循环引用")
            }
            try engine.pushWalkFrame(&walk, path: missing.path, expectedHash: missing.hash)
            continue
          }

          let bytes: Data
          let inspected: JSONObject
          if let b = freshBytes, let ins = freshInspected {
            bytes = b
            inspected = ins
          } else {
            bytes = try await loadObjectBytes(frame.path, expectedHash: frame.expectedHash)
            inspected = try parseJSON(
              await runDomain(
                "davInspect", "{}",
                [
                  "path": frame.path, "bytes": bytes.base64EncodedString(),
                  "expectedFormat": d.format,
                ]))
          }

          var refNodes = JSONObject()
          var refStates = JSONObject()
          var checkpointCommonState: JSONObject? = nil
          var redundantCheckpoint = false
          var lateCommonCandidates = [String]()

          for r in refPaths {
            guard let rn = try engine.node(r.path) else {
              throw SyncRunnerError("缺少父节点元数据：\(r.path)")
            }
            refNodes[r.path] = nodeToJSON(rn)
          }

          let type = num(inspected, "type")
          if type == 2 && num(inspected, "epochNumber") > 1 {
            let sourcePaths = refPaths.filter { $0.role == 2 }.map(\.path)
            for a in sourcePaths {
              for b in sourcePaths where a != b {
                if try engine.isAncestor(a, b) { redundantCheckpoint = true }
              }
            }
            for sp in sourcePaths {
              refStates[sp] = try await loadObjectState(sp)
            }
            if sourcePaths.count > 1 {
              let commonP = try engine.common(sourcePaths)
              checkpointCommonState = try await loadObjectState(commonP)
            }
          }
          if type == 3 {
            let latePaths = refPaths.filter { $0.role == 3 }.map(\.path)
            if !latePaths.isEmpty {
              let parentPaths = refPaths.filter { $0.role == 1 }.map(\.path)
              lateCommonCandidates = try engine.commonCandidates(parentPaths + latePaths)
            }
          }

          let causalRefPaths = refPaths.filter { $0.role >= 1 && $0.role <= 3 }
          let primaryPath = causalRefPaths.first?.path
          let jumps = try engine.computePrimaryJumps(primaryPath: primaryPath)
          let memberCount = try engine.epochMemberCount(str(inspected, "epochId"))

          var verifyArg: JSONObject = [
            "path": frame.path,
            "bytes": bytes.base64EncodedString(),
            "descriptor": ["datasetId": dsId, "hash": descHash],
            "refNodes": refNodes,
            "refStates": refStates,
            "redundantCheckpointSource": redundantCheckpoint,
            "lateCommonCandidates": lateCommonCandidates,
            "memberCount": memberCount,
            "primaryJumps": jumps,
            "expectedFormat": d.format,
          ]
          if let cc = checkpointCommonState { verifyArg["checkpointCommonState"] = cc }

          let verifiedJSON = try parseJSON(await runDomain("davVerify", "{}", verifyArg))
          let meta = decodeNodeMeta(verifiedJSON)
          try engine.recordVerifiedNode(meta, rawBytes: bytes)
          try engine.popWalkFrame(&walk, path: frame.path)
        }
        try engine.finishWalk(walk)
      } catch {
        let transient = isTransientWalkError(error)
        if !transient {
          try? engine.failWalk(walk, reason: error.localizedDescription, permanent: true)
        }
        throw error
      }

      // If we resumed a previous walk whose root differed from `targetPath`, now verify `targetPath`.
      if try engine.node(targetPath) == nil {
        try await verifyPath(targetPath, expectedHash: expectedHash)
      } else if let expectedHash, let node = try engine.node(targetPath), node.hash != expectedHash {
        throw SyncRunnerError("对象哈希与引用不匹配：\(targetPath)")
      }
    }

    func commitConflict(_ payload: String, kind: String, snapshot: WorkspaceBook) throws {
      let row = StoredConflict(
        id: UUID().uuidString, workspaceId: workspaceId.uuidString,
        kind: kind, payloadJson: payload, localRevision: snapshot.localRevision, createdAt: Date())
      _ = try commitDAV(expectedRevision: snapshot.localRevision, conflictChange: .create(row)) {
        target in
        target.dav = d
      }
    }

    func receive(_ published: JSONObject, captured: String, tips: [String]) async throws
      -> DAVReceipt.Outcome
    {
      for _ in 0..<4 {
        guard let snapshot = try store.loadWorkspace(id: workspaceId) else {
          throw SQLiteStoreError.workspaceNotFound(workspaceId)
        }
        let receipt = try await DAVReceipt.plan(
          snapshot: snapshot, binding: d, captured: captured,
          published: published, tips: tips, run: runDomain)
        do {
          _ = try commitDAV(
            expectedRevision: receipt.revision,
            bumpRevision: receipt.state != snapshot.state,
            conflictChange: receipt.change,
            receipt.apply)
          d = receipt.binding
          return receipt.outcome
        } catch SQLiteStoreError.staleRevision {
          continue
        }
      }
      throw SyncRunnerError("编辑并发频繁，请稍后重试同步（本机数据已保留）")
    }

    func executePendingPublication() async throws -> SyncRunResult? {
      guard let pending = d.pending else { return nil }
      let plan = try parseJSON(pending)
      let objects = list(plan, "objects")
      let planStatus = str(plan, "status")

      guard ["CREATE", "PUBLISH", "ROTATE"].contains(planStatus), !objects.isEmpty,
        objects.allSatisfy({ !str($0, "path").isEmpty && !str($0, "bytes").isEmpty })
      else {
        throw SyncRunnerError("候选计划不完整，已停止发布")
      }
      guard planStatus == "ROTATE" || d.pendingCapture != nil else {
        throw SyncRecoveryError.missingCapture
      }

      if let last = d.attempted, let index = objects.firstIndex(where: { str($0, "path") == last }) {
        for object in objects.prefix(index) { d.mark(str(object, "path")) }
      }

      for object in objects {
        let path = str(object, "path")
        guard let data = Data(base64Encoded: str(object, "bytes")) else {
          throw SyncRunnerError("本机候选损坏")
        }
        if d.create || objects.count > 1 {
          var dir = ""
          for name in path.split(separator: "/").dropLast() {
            dir += name + "/"
            _ = try await send(dir, "MKCOL", nil, [201, 405])
          }
        }
        try await ImmutablePublication.confirm(bytes: data, canCreate: d.canCreate(path)) {
          let response = try await send(path, "GET", nil, [200, 404])
          return response.statusCode == 200 ? response.data : nil
        } put: {
          _ = try await send(path, "PUT", data, [200, 201, 204, 412] + DAV.refusals)
        }
        if d.canCreate(path) {
          d.mark(path)
          try saveDAV()
        }

        let inspected = try parseJSON(
          await runDomain(
            "davInspect", "{}",
            ["path": path, "bytes": data.base64EncodedString(), "expectedFormat": d.format]))
        if num(inspected, "type") == 1 {
          d.datasetId = str(inspected, "datasetId")
          d.descriptorPath = path
          d.descriptorHash = str(inspected, "hash")
          try engine.recordVerifiedNode(decodeNodeMeta(inspected), rawBytes: data)
        } else {
          try await verifyPath(path, expectedHash: str(inspected, "hash"), preloadedBytes: data)
        }
        onLog?("readback-confirmed", path, str(inspected, "hash"), "远端回读校验通过")
      }
      try engine.drainActivation()

      if planStatus == "ROTATE" {
        let targetEpoch = str(plan, "targetEpoch")
        if !targetEpoch.isEmpty { d.activeEpoch = targetEpoch }
        if plan["isConvergence"] as? Bool == true { d.convergenceRotations += 1 }
        d.finishRotation()
        d.lastSyncAt = Date()
        d.lastError = nil
        try saveDAV()
        return SyncRunResult(
          phase: .syncing,
          evidence: .remoteReadbackConfirmed,
          status: "已完成分代换代，正在继续合并…",
          needsFollowUpSync: false,
          rotated: true
        )
      }

      guard let rawPublishedState = plan["state"] as? JSONObject, !str(plan, "baseline").isEmpty
      else {
        throw SyncRunnerError("同步结果无效")
      }
      guard let captureSnapshot = d.pendingCapture?.capturedLocal else {
        throw SyncRecoveryError.missingCapture
      }
      let currentTips = try engine.tips()
      guard !currentTips.isEmpty else { throw SyncRunnerError("共享候选尚未激活，已保留回执") }

      d.baseline = str(plan, "baseline")
      if !str(plan, "baselinePath").isEmpty { d.baselinePath = str(plan, "baselinePath") }
      if !str(plan, "activeEpoch").isEmpty { d.activeEpoch = str(plan, "activeEpoch") }
      d.create = false
      d.lastSyncAt = Date()
      d.lastError = nil

      let outcome = try await receive(
        rawPublishedState, captured: captureSnapshot, tips: currentTips)
      if outcome == .conflict {
        return SyncRunResult(
          phase: .conflict,
          evidence: .remoteReadbackConfirmed,
          status: "远端发布已确认，但上传期间的新编辑存在冲突，请处理"
        )
      }
      let needsFollowUp = outcome == .pendingUpload
      return SyncRunResult(
        phase: needsFollowUp ? .pendingUpload : .idle,
        evidence: .remoteReadbackConfirmed,
        status: needsFollowUp
          ? "远端回读已确认，上传期间的新修改待继续同步"
          : "远端回读已确认（已检查本轮可见历史）",
        needsFollowUpSync: needsFollowUp
      )
    }

    // Step 1: Resume any persisted pending candidate first.
    if d.pending != nil {
      if let res = try await executePendingPublication(), !res.rotated {
        return res
      }
    }

    // Step 2: Create new shared dataset if requested.
    if d.create {
      _ = try await send("", "MKCOL", nil, [201, 405])
      let children = try await propfind("")
      guard children.isEmpty else { throw SyncRunnerError("新建共享需要空目录") }
      guard let currentBook = try store.loadWorkspace(id: workspaceId) else {
        throw SQLiteStoreError.workspaceNotFound(workspaceId)
      }
      let planText = try await runDomain(
        "davPlan", currentBook.state,
        ["writerId": d.writer, "format": d.format, "create": true])
      d.pending = planText
      d.pendingCapture = DAVCapture(
        capturedLocal: currentBook.state, capturedRevision: currentBook.localRevision)
      try saveDAV()
      if let res = try await executePendingPublication() {
        return res
      }
    }

    // Step 3: Ensure dataset descriptor is discovered & cached in SQLite.
    if d.datasetId == nil || d.descriptorPath == nil || d.descriptorHash == nil {
      let rootChildren = try await propfind("")
      let datasetDirs = rootChildren.filter {
        $0.isDir && $0.name.range(of: "^dataset-[a-f0-9-]{36}$", options: .regularExpression) != nil
      }
      guard datasetDirs.count == 1 else {
        throw SyncRunnerError(
          datasetDirs.isEmpty ? "共享目录中未找到 v3 数据集" : "检测到多个数据集目录，请选择单一数据集")
      }
      let dsDir = datasetDirs[0].name + "/"
      let dsChildren = try await propfind(dsDir)
      let descFiles = dsChildren.filter {
        !$0.isDir && $0.name.hasPrefix("descriptor-") && $0.name.hasSuffix(".dpv")
      }
      guard descFiles.count == 1 else { throw SyncRunnerError("数据集缺少唯一 descriptor 对象") }
      let descPath = dsDir + descFiles[0].name
      let descBytes = try await loadObjectBytes(descPath)
      let descObj = try parseJSON(
        await runDomain(
          "davInspect", "{}",
          [
            "path": descPath, "bytes": descBytes.base64EncodedString(),
            "expectedFormat": d.format,
          ]))
      guard num(descObj, "type") == 1 else { throw SyncRunnerError("descriptor 对象类型错误") }
      d.datasetId = str(descObj, "datasetId")
      d.descriptorPath = descPath
      d.descriptorHash = str(descObj, "hash")
      try engine.recordVerifiedNode(decodeNodeMeta(descObj), rawBytes: descBytes)
      try engine.ensureRootScope(dsDir)
      var validDsChildren = [String]()
      for (name, isDir) in dsChildren {
        if let validPath = try V3IndexEngine.validateDirectoryEntry(
          scope: dsDir, name: name, isDir: isDir)
        {
          validDsChildren.append(validPath)
        }
      }
      try engine.observe(scope: dsDir, children: validDsChildren)
      try saveDAV()
    }

    guard let dsId = d.datasetId, let descHash = d.descriptorHash else {
      throw SyncRunnerError("数据集描述未就绪")
    }
    try engine.ensureRootScope("dataset-\(dsId)/")

    // Step 4: Dual-lane incremental directory discovery.
    let initialDone = try engine.isInitialScanComplete()
    let scanBudgetSteps = initialDone ? 1 : 16
    for _ in 0..<scanBudgetSteps {
      guard let task = try engine.nextScanTask(includeAudit: initialDone) else { break }
      let depth = task.scope.split(separator: "/").count
      guard depth <= V3IndexEngine.maxScopeDepth else { continue }
      do {
        let items = try await propfind(task.scope)
        var observedPaths = [String]()
        for (name, isDir) in items {
          if let validPath = try V3IndexEngine.validateDirectoryEntry(
            scope: task.scope, name: name, isDir: isDir)
          {
            observedPaths.append(validPath)
          }
        }
        try engine.observe(scope: task.scope, children: observedPaths, task: task)
      } catch let b as V3BudgetReached {
        throw b
      } catch {
        try engine.recordObservedError(key: task.scope, reason: error.localizedDescription)
        throw error
      }
    }

    // Step 5: Always refresh active epochs (up to 8 newest generations).
    let activeEpochs = try engine.activeEpochs()
    for ep in activeEpochs.suffix(8) {
      let scope = engine.epochScope(datasetId: dsId, epochId: ep)
      let items = try await propfind(scope)
      var observedPaths = [String]()
      for (name, isDir) in items {
        if let validPath = try V3IndexEngine.validateDirectoryEntry(
          scope: scope, name: name, isDir: isDir)
        {
          observedPaths.append(validPath)
        }
      }
      try engine.observe(scope: scope, children: observedPaths)
    }

    // Step 6: Resume any in-progress persistent verification walk first, then verify todo paths.
    if let pendingWalk = try engine.currentWalk() {
      try await verifyPath(pendingWalk.root)
    }
    let todos = try engine.nextTodoPaths(limit: 64)
    for todoPath in todos {
      try await verifyPath(todoPath)
    }
    try engine.drainActivation()

    // Step 7: Optional old-history object readback audit.
    if auditObjects > 0 {
      try await store.auditObjects(connId: d.id.uuidString, limit: auditObjects) { path in
        guard let meta = try engine.node(path) else { throw SyncRecoveryError.invalidAudit }
        let bytes = try await send(path, "GET", nil, [200]).data
        let inspected = try parseJSON(
          await runDomain(
            "davInspect", "{}",
            [
              "path": path, "bytes": bytes.base64EncodedString(), "expectedFormat": d.format,
            ]))
        guard str(inspected, "hash") == meta.hash else {
          throw SyncRunnerError("旧历史审计发现远端对象损坏：\(path)")
        }
      }
    }
    d.oldHistoryAuditComplete = isAuditCurrent()

    let diag = try store.v3Diagnostics(connId: d.id.uuidString)
    let hasPendingWalk = try engine.currentWalk() != nil
    if !diag.initialComplete || diag.pendingTodos > 0 || hasPendingWalk {
      return SyncRunResult(
        phase: .partialBudget,
        evidence: .localOnly,
        status:
          "分轮检查推进中（待扫描目录 \(diag.pendingScans)，待验证对象 \(diag.pendingTodos)，已缓存 \(diag.cachedObjects)）"
      )
    }
    guard diag.observedErrors == 0 else {
      throw SyncRunnerError("存在 \(diag.observedErrors) 项历史检查异常，已暂停发布以保护数据")
    }

    // Step 8: Frontier-only incremental planning.
    let tips = try engine.tips()
    guard !tips.isEmpty else { throw SyncRunnerError("未发现已激活的共享历史前沿") }

    if d.baselinePath == nil, let baseHash = d.baseline {
      var after: Int64 = 0
      while true {
        let rows = try store.indexPage(
          connId: d.id.uuidString, ns: "node", afterSeq: after, limit: 64)
        if rows.isEmpty { break }
        for r in rows {
          if let n = try engine.node(r.key), n.hash == baseHash {
            d.baselinePath = r.key
            break
          }
        }
        if d.baselinePath != nil { break }
        after = rows.last!.seq
      }
      guard d.baselinePath != nil else {
        throw SyncRunnerError(
          "无法在远端历史中验证本机基线（\(baseHash.prefix(12))），已安全停止以保护本机数据")
      }
    }
    if let bp = d.baselinePath {
      guard let baseNode = try engine.node(bp) else {
        throw SyncRunnerError("本机基线节点缺失（\(bp)），已安全停止以保护本机数据")
      }
      if let baseHash = d.baseline, baseNode.hash != baseHash {
        throw SyncRunnerError("本机基线哈希与远端历史不一致，已安全停止以保护本机数据")
      }
    }

    guard let currentBook = try store.loadWorkspace(id: workspaceId) else {
      throw SQLiteStoreError.workspaceNotFound(workspaceId)
    }

    if d.settledRevision == currentBook.localRevision, d.settledTips == tips {
      d.lastSyncAt = Date()
      d.lastError = nil
      try saveDAV()
      return SyncRunResult(
        phase: .idle,
        evidence: d.oldHistoryAuditComplete ? .oldHistoryAuditComplete : .visibleHistoryChecked,
        status: d.oldHistoryAuditComplete
          ? "已核对可见历史 · 旧历史审计已完成"
          : "已核对本轮可见的 WebDAV 历史（其他设备接收状态未知）"
      )
    }

    var tipNodes = JSONObject()
    var tipStates = JSONObject()
    var epochCounts = [String: Int]()
    var tipMetas = [String: V3NodeMeta]()
    for p in tips {
      guard let n = try engine.node(p) else { throw SyncRunnerError("前沿节点元数据缺失：\(p)") }
      tipMetas[p] = n
      tipNodes[p] = nodeToJSON(n)
      tipStates[p] = try await loadObjectState(p, expectedHash: n.hash)
      if epochCounts[n.epochId] == nil {
        epochCounts[n.epochId] = try engine.epochMemberCount(n.epochId)
      }
    }

    var tipCommonState: JSONObject? = nil
    var lateCommonPath: String? = nil
    if tips.count > 1 {
      let cPath = try engine.common(tips)
      lateCommonPath = cPath
      let cn = try engine.node(cPath)
      tipCommonState = try await loadObjectState(cPath, expectedHash: cn?.hash)
      if let cn { tipNodes[cPath] = nodeToJSON(cn) }
    }

    // Compute carrier-epoch-specific common baseline for ROTATE checkpoint validation parity.
    var carrierCommonState: JSONObject? = nil
    let sortedByObjId = tips.sorted {
      (tipMetas[$0]?.objectId ?? "") < (tipMetas[$1]?.objectId ?? "")
    }
    let highestEpochNum = sortedByObjId.compactMap { tipMetas[$0]?.epochNumber }.max() ?? 0
    var carrier = d.activeEpoch
    if carrier == nil
      || !sortedByObjId.contains(where: {
        tipMetas[$0]?.epochId == carrier && tipMetas[$0]?.epochNumber == highestEpochNum
      })
    {
      carrier = sortedByObjId.first(where: { tipMetas[$0]?.epochNumber == highestEpochNum })
        .flatMap { tipMetas[$0]?.epochId }
    }
    if let carrier {
      let carrierParents = sortedByObjId.filter { tipMetas[$0]?.epochId == carrier }
      if carrierParents.count > 1 && carrierParents.count < tips.count {
        let ccPath = try engine.common(carrierParents)
        let ccn = try engine.node(ccPath)
        carrierCommonState = try await loadObjectState(ccPath, expectedHash: ccn?.hash)
      }
    }

    var localBaseState: JSONObject? = nil
    if let bp = d.baselinePath {
      let lbPath = try engine.common(tips + [bp])
      let lbn = try engine.node(lbPath)
      localBaseState = try await loadObjectState(lbPath, expectedHash: lbn?.hash)
    }

    var planArgs: JSONObject = [
      "writerId": d.writer,
      "format": d.format,
      "create": false,
      "descriptor": ["datasetId": dsId, "hash": descHash],
      "tips": tips,
      "tipNodes": tipNodes,
      "tipStates": tipStates,
      "epochCounts": epochCounts,
      "convergenceRotations": d.convergenceRotations,
    ]
    if let ae = d.activeEpoch { planArgs["activeEpoch"] = ae }
    if let bp = d.baselinePath { planArgs["baselinePath"] = bp }
    if let tcs = tipCommonState { planArgs["tipCommonState"] = tcs }
    if let ccs = carrierCommonState { planArgs["carrierCommonState"] = ccs }
    if let lbs = localBaseState { planArgs["localBaseState"] = lbs }
    if let lcp = lateCommonPath { planArgs["lateCommonPath"] = lcp }

    let planText = try await runDomain("davPlan", currentBook.state, planArgs)
    let planObj = try parseJSON(planText)
    let planStatus = str(planObj, "status")

    if planStatus == "CONFLICT" {
      let conflictPayload = try encodeJSON(
        [
          "kind": "dav-merge",
          "args": planArgs,
          "scope": str(planObj, "conflictScope"),
          "book": workspaceId.uuidString,
          "revision": currentBook.localRevision,
          "state": currentBook.state,
          "groups": list(planObj, "conflicts"),
        ] as JSONObject)
      try commitConflict(conflictPayload, kind: "dav-merge", snapshot: currentBook)
      return SyncRunResult(
        phase: .conflict,
        evidence: .localOnly,
        status: "存在关联记录冲突，请在同步中心逐组选择"
      )
    }

    if planStatus == "OBSERVED" || planStatus == "EQUIVALENT_FRONTIERS" {
      guard let rawRemoteState = planObj["state"] as? JSONObject else {
        throw SyncRunnerError("远端状态无效")
      }
      d.baseline = str(planObj, "baseline")
      d.baselinePath = str(planObj, "baselinePath")
      d.activeEpoch = str(planObj, "activeEpoch")
      d.lastSyncAt = Date()
      d.lastError = nil

      let outcome = try await receive(rawRemoteState, captured: currentBook.state, tips: tips)
      if outcome == .conflict {
        return SyncRunResult(
          phase: .conflict,
          evidence: .visibleHistoryChecked,
          status: "同步检查期间的新编辑与远端存在冲突，请处理"
        )
      }
      let needsFollowUp = outcome == .pendingUpload
      return SyncRunResult(
        phase: needsFollowUp ? .pendingUpload : .idle,
        evidence: d.oldHistoryAuditComplete ? .oldHistoryAuditComplete : .visibleHistoryChecked,
        status: needsFollowUp
          ? "已核对可见历史，检查期间的新修改待上传"
          : (d.oldHistoryAuditComplete
            ? "已核对可见历史 · 旧历史审计已完成"
            : "已核对本轮可见的 WebDAV 历史（其他设备接收状态未知）"),
        needsFollowUpSync: needsFollowUp
      )
    }

    guard ["ROTATE", "PUBLISH"].contains(planStatus) else {
      throw SyncRunnerError("无法识别同步计划")
    }
    d.pending = planText
    d.pendingCapture = DAVCapture(
      capturedLocal: currentBook.state, capturedRevision: currentBook.localRevision)
    try saveDAV()

    guard let result = try await executePendingPublication() else {
      throw SyncRunnerError("候选执行未返回结果")
    }
    if result.rotated && allowRotationFollowUp,
      let refreshed = try store.loadWorkspace(id: workspaceId)?.dav
    {
      return try await run(binding: refreshed, auditObjects: 0, allowRotationFollowUp: false)
    }
    return result
  }
}
