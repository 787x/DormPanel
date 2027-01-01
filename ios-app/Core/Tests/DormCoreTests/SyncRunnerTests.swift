import Foundation
import XCTest

@testable import DormCore

final class SyncRunnerTests: XCTestCase {
  private func tempDB() throws -> (URL, URL) {
    let dir = URL(fileURLWithPath: NSTemporaryDirectory())
      .appendingPathComponent("dorm-runner-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
    return (dir, dir.appendingPathComponent("sync.sqlite"))
  }

  /// Minimal fake WebDAV server storing immutable objects and counting per-path GET/PUT calls.
  private final class FakeDAVServer: DAVTransport {
    var files = [String: Data]()
    var getCounts = [String: Int]()
    var putCounts = [String: Int]()
    var failPutWithTimeout = false

    func request(path: String, method: String, data: Data?, allow: [Int]) async throws
      -> DAVTransportResponse
    {
      switch method {
      case "MKCOL":
        return DAVTransportResponse(data: Data(), statusCode: 201)
      case "GET":
        getCounts[path, default: 0] += 1
        if let bytes = files[path] {
          return DAVTransportResponse(data: bytes, statusCode: 200)
        }
        guard allow.contains(404) else { throw SyncRunnerError("HTTP 404 \(path)") }
        return DAVTransportResponse(data: Data(), statusCode: 404)
      case "PUT":
        putCounts[path, default: 0] += 1
        if failPutWithTimeout {
          throw URLError(.timedOut)
        }
        if files[path] != nil {
          return DAVTransportResponse(data: Data(), statusCode: 412)
        }
        files[path] = data ?? Data()
        return DAVTransportResponse(data: Data(), statusCode: 201)
      default:
        throw SyncRunnerError("unsupported \(method)")
      }
    }

    func propfind(dir: String) async throws -> [(name: String, isDir: Bool)] {
      var dirs = Set<String>()
      var leaves = Set<String>()
      for path in files.keys where path.hasPrefix(dir) {
        let rest = String(path.dropFirst(dir.count))
        guard !rest.isEmpty else { continue }
        if let slash = rest.firstIndex(of: "/") {
          dirs.insert(String(rest[..<slash]))
        } else {
          leaves.insert(rest)
        }
      }
      return dirs.sorted().map { ($0, true) } + leaves.sorted().map { ($0, false) }
    }
  }

  /// Deterministic synthetic domain runner that encodes/decodes JSON objects as .dpv payloads
  /// so DAVSyncRunner exercises the exact production persistent walk, staging, budget, and receipt paths.
  private func makeSyntheticDomainRunner() -> DomainRunner {
    return { op, state, arg in
      func encode(_ obj: Any) throws -> String {
        String(
          decoding: try JSONSerialization.data(
            withJSONObject: obj, options: [.fragmentsAllowed, .sortedKeys]), as: UTF8.self)
      }
      func decodeObj(_ data: Data) throws -> [String: Any] {
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
          throw SyncRunnerError("bad synthetic object")
        }
        return obj
      }
      switch op {
      case "validate":
        return state
      case "davInspect":
        guard let b64 = arg["bytes"] as? String, let raw = Data(base64Encoded: b64) else {
          throw SyncRunnerError("missing bytes")
        }
        let obj = try decodeObj(raw)
        return try encode(obj)
      case "davVerify":
        guard let b64 = arg["bytes"] as? String, let raw = Data(base64Encoded: b64) else {
          throw SyncRunnerError("missing bytes")
        }
        var obj = try decodeObj(raw)
        let refNodes = arg["refNodes"] as? [String: [String: Any]] ?? [:]
        let refs = obj["refs"] as? [[String: Any]] ?? []
        let causal = refs.filter { ($0["role"] as? Int ?? 0) <= 3 }
        var depth = 0
        var root = obj["path"] as? String
        if !causal.isEmpty {
          let rp = (obj["refPaths"] as? [[String: Any]])?.first?["path"] as? String ?? ""
          if let pn = refNodes[rp] {
            depth = (pn["depth"] as? Int ?? 0) + 1
            if (obj["type"] as? Int) != 2 {
              root = pn["root"] as? String
            }
          }
        }
        obj["depth"] = depth
        if let root { obj["root"] = root }
        obj["jumps"] = arg["primaryJumps"] as? [String] ?? []
        return try encode(obj)
      case "davPlan":
        let tips = arg["tips"] as? [String] ?? []
        let tipNodes = arg["tipNodes"] as? [String: [String: Any]] ?? [:]
        let tipStates = arg["tipStates"] as? [String: [String: Any]] ?? [:]
        guard let tip = tips.first, let node = tipNodes[tip], let tipState = tipStates[tip] else {
          throw SyncRunnerError("missing tip")
        }
        return try encode([
          "status": "OBSERVED",
          "objects": [],
          "baseline": node["hash"] as? String ?? "",
          "baselinePath": tip,
          "activeEpoch": node["epochId"] as? String ?? "",
          "state": tipState,
        ] as [String: Any])
      default:
        throw SyncRunnerError("unexpected op \(op)")
      }
    }
  }

  /// P0 regression: Cold-joining a deep commit chain (60 commits) with a small per-round request
  /// budget (maxCalls = 15) MUST persist its walk stack and staged bytes across restarts,
  /// converge cleanly without livelocking, and NEVER re-download any object (getCount == 1).
  @MainActor func testDAVColdJoinDeepChainResumesAcrossBudgetWithoutRedownload() async throws {
    let (_, dbURL) = try tempDB()
    let server = FakeDAVServer()

    let dsId = "11111111-1111-1111-1111-111111111111"
    let epochId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    let epochPrefix = "dataset-\(dsId)/epochs/"
      + (0..<16).map { _ in "aa" }.joined(separator: "/") + "/"
    let descId = "00000000-0000-0000-0000-000000000001"
    let descPath = "dataset-\(dsId)/descriptor-\(descId).dpv"
    let descHash = "h-desc"

    func putSynthetic(_ obj: [String: Any]) throws {
      let path = obj["path"] as! String
      server.files[path] = try JSONSerialization.data(withJSONObject: obj, options: .sortedKeys)
    }

    try putSynthetic([
      "path": descPath, "objectId": descId, "hash": descHash, "type": 1, "format": 4,
      "datasetId": dsId, "epochId": "00000000-0000-0000-0000-000000000000", "epochNumber": 0,
      "descriptorHash": String(repeating: "0", count: 64), "refs": [], "refPaths": [], "size": 64,
    ])

    let chainLength = 60
    var prevId = ""
    var prevPath = ""
    var prevHash = ""
    var prevType = 2

    for i in 0...chainLength {
      let objId = String(format: "00000000-0000-0000-0000-%012d", i + 10)
      let type = i == 0 ? 2 : 3
      let kind = type == 2 ? "genesis" : "commit"
      let path = "\(epochPrefix)\(kind)-\(objId).dpv"
      let hash = "h-\(i)"
      let refs: [[String: Any]] =
        i == 0
        ? []
        : [[
          "role": 1, "type": prevType, "epochId": epochId, "epochNumber": 1,
          "objectId": prevId, "hash": prevHash,
        ]]
      let refPaths: [[String: Any]] =
        i == 0 ? [] : [["role": 1, "path": prevPath, "hash": prevHash]]
      try putSynthetic([
        "path": path, "objectId": objId, "hash": hash, "type": type, "format": 4,
        "datasetId": dsId, "epochId": epochId, "epochNumber": 1, "descriptorHash": descHash,
        "refs": refs, "refPaths": refPaths, "businessHash": "bh-\(i)", "size": 128,
        "state": ["entries": [["id": "c-\(i)", "title": "课程\(i)"]]],
      ])
      prevId = objId
      prevPath = path
      prevHash = hash
      prevType = type
    }

    let wsId: UUID
    let connId: String
    do {
      let initDB = try SQLiteStore(url: dbURL)
      let book = try initDB.loadLibrary().books[0]
      wsId = book.id
      let dav = DAV(url: "https://dav.example.com", secret: "sec", format: 4, create: false)
      connId = dav.id.uuidString
      try initDB.commitWorkspaceEdit(workspaceId: wsId) {
        $0.mode = "WebDAV"
        $0.dav = dav
      }
    }

    let domain = makeSyntheticDomainRunner()
    var settledResult: SyncRunResult?
    var rounds = 0
    for _ in 0..<25 {
      rounds += 1
      // Reopen SQLiteStore every round to prove full durability across process restarts
      let db = try SQLiteStore(url: dbURL)
      let binding = try XCTUnwrap(db.loadWorkspace(id: wsId)?.dav)
      let runner = DAVSyncRunner(
        store: db, workspaceId: wsId, transport: server, runDomain: domain,
        budget: V3RoundBudget(maxCalls: 15))
      do {
        let res = try await runner.run(binding: binding)
        if res.phase == .idle {
          settledResult = res
          break
        }
      } catch is V3BudgetReached {
        // Expected on intermediate rounds: progress must be saved in SQLite
        continue
      }
    }

    XCTAssertNotNil(settledResult, "Cold join should converge within bounded rounds")
    XCTAssertGreaterThan(rounds, 3, "Small budget should force multi-round resumption")

    let finalDB = try SQLiteStore(url: dbURL)
    let diag = try finalDB.v3Diagnostics(connId: connId)
    XCTAssertEqual(diag.verifiedNodes, chainLength + 2)  // descriptor + genesis + 60 commits
    XCTAssertEqual(diag.cachedObjects, chainLength + 2)
    XCTAssertEqual(try finalDB.stagedV3ObjectCount(connId: connId), 0)
    XCTAssertNil(try V3IndexEngine(store: finalDB, connId: connId).currentWalk())

    // Crucial invariant: every single object in the chain was fetched from remote AT MOST ONCE!
    for (path, count) in server.getCounts {
      XCTAssertEqual(count, 1, "Object \(path) was re-downloaded \(count) times!")
    }
    let finalBook = try XCTUnwrap(finalDB.loadWorkspace(id: wsId))
    XCTAssertEqual(finalBook.dav?.baselinePath, prevPath)
    XCTAssertTrue(finalBook.state.contains("课程\(chainLength)"))
  }

  /// P0/P1 regression: PUT timeout followed by 404 on retry MUST throw uncertainUpload without
  /// repeating PUT; switching active binding mid-sync MUST NOT overwrite the new binding.
  @MainActor func testDAVPutTimeoutAnd404BlocksRepeatPutAndStaleBindingRejected() async throws {
    let (_, dbURL) = try tempDB()
    let db = try SQLiteStore(url: dbURL)
    let wsId = try db.loadLibrary().books[0].id
    let server = FakeDAVServer()
    server.failPutWithTimeout = true

    var dav = DAV(url: "https://dav.example.com", secret: "sec", format: 4, create: false)
    let payload = Data("{\"path\":\"p/commit-1.dpv\"}".utf8).base64EncodedString()
    dav.pending = """
      {"status":"PUBLISH","baseline":"h1","baselinePath":"p/commit-1.dpv","activeEpoch":"e1",
       "state":{"entries":[]},"objects":[{"path":"p/commit-1.dpv","bytes":"\(payload)"}]}
      """
    dav.pendingCapture = DAVCapture(capturedLocal: "{}", capturedRevision: 0)
    try db.commitWorkspaceEdit(workspaceId: wsId) {
      $0.mode = "WebDAV"
      $0.dav = dav
    }

    let runner = DAVSyncRunner(
      store: db, workspaceId: wsId, transport: server, runDomain: makeSyntheticDomainRunner())

    // 1. First attempt: PUT times out -> attempted path persisted, candidate retained
    do {
      _ = try await runner.run(binding: dav)
      XCTFail("Expected timeout")
    } catch let err as URLError {
      XCTAssertEqual(err.code, .timedOut)
    }
    XCTAssertEqual(server.putCounts["p/commit-1.dpv"], 1)
    let afterTimeout = try XCTUnwrap(db.loadWorkspace(id: wsId)?.dav)
    XCTAssertFalse(afterTimeout.canCreate("p/commit-1.dpv"))
    XCTAssertNotNil(afterTimeout.pending)

    // 2. Second attempt: GET returns 404 -> MUST stop with uncertainUpload, NEVER repeat PUT
    server.failPutWithTimeout = false
    do {
      _ = try await runner.run(binding: afterTimeout)
      XCTFail("Expected uncertainUpload")
    } catch SyncRecoveryError.uncertainUpload {}
    XCTAssertEqual(server.putCounts["p/commit-1.dpv"], 1)

    // 3. Stale binding protection: switching workspace to a different DAV binding blocks stale writes
    let newDav = DAV(url: "https://other.example.com", secret: "sec2", format: 4, create: false)
    try db.commitWorkspaceEdit(workspaceId: wsId) { $0.dav = newDav }
    do {
      _ = try await runner.run(binding: dav)
      XCTFail("Expected staleDecision")
    } catch SyncRecoveryError.staleDecision {}
    XCTAssertEqual(try db.loadWorkspace(id: wsId)?.dav?.id, newDav.id)
  }

  /// ServerSyncRunner regression: network failure retains pending mutation ID for idempotent retry,
  /// concurrent local edit during upload is replayed via optimistic lock, and binding switch is rejected.
  @MainActor func testServerSyncIdempotentRetryConcurrentReplayAndStaleBinding() async throws {
    final class FakeServerTransport: ServerTransport {
      var shouldFail = false
      var seenMutationIds = [String]()
      var onSyncRequest: (() -> Void)?

      func api(path: String, body: [String: Any]?, queryItems: [URLQueryItem]?) async throws
        -> [String: Any]
      {
        if shouldFail { throw URLError(.networkConnectionLost) }
        if path.hasSuffix("/sync") {
          if let mid = body?["clientMutationId"] as? String {
            seenMutationIds.append(mid)
          }
          onSyncRequest?()
          return [
            "spaceId": "space-1",
            "spaceName": "测试空间",
            "revision": 2,
            "mergeNote": "自动合并",
            "state": ["entries": [["id": "1", "title": "远端标题"]]],
          ]
        }
        return [
          "spaceId": "space-1",
          "revision": 2,
          "upToDate": true,
        ]
      }
    }

    let (_, dbURL) = try tempDB()
    let db = try SQLiteStore(url: dbURL)
    let wsId = try db.loadLibrary().books[0].id
    let binding = Server(url: "https://sync.example.com", space: "space-1", secret: "tok")
    try db.commitWorkspaceEdit(workspaceId: wsId) {
      $0.mode = "协同服务器"
      $0.state = #"{"entries":[{"id":"1","title":"本地初始"}]}"#
      $0.server = binding
    }

    let transport = FakeServerTransport()
    let domain: DomainRunner = { op, state, arg in
      if op == "validate" { return state }
      if op == "replay" {
        return #"{"entries":[{"id":"1","title":"远端标题","location":"并发新教室"}]}"#
      }
      throw SyncRunnerError("unexpected \(op)")
    }

    let runner = ServerSyncRunner(
      store: db, workspaceId: wsId, transport: transport, runDomain: domain)

    // 1. Network failure persists pending capture
    transport.shouldFail = true
    do {
      _ = try await runner.run(binding: binding)
      XCTFail("Expected networkConnectionLost")
    } catch is URLError {}
    let afterFail = try XCTUnwrap(db.loadWorkspace(id: wsId)?.server)
    let firstMutationId = try XCTUnwrap(afterFail.pending?.id.uuidString)

    // 2. Retry succeeds with identical clientMutationId while a concurrent local edit happens mid-flight
    transport.shouldFail = false
    transport.onSyncRequest = {
      try? db.commitWorkspaceEdit(workspaceId: wsId, bumpRevision: true) {
        $0.state = #"{"entries":[{"id":"1","title":"本地初始","location":"并发新教室"}]}"#
      }
    }
    let result = try await runner.run(binding: afterFail)
    XCTAssertEqual(transport.seenMutationIds, [firstMutationId])
    XCTAssertEqual(result.evidence, .serverConfirmed)
    XCTAssertTrue(result.needsFollowUpSync)
    XCTAssertEqual(result.phase, .pendingUpload)

    let saved = try XCTUnwrap(db.loadWorkspace(id: wsId))
    XCTAssertNil(saved.server?.pending)
    XCTAssertEqual(saved.server?.revision, 2)
    XCTAssertTrue(saved.state.contains("并发新教室"))
    XCTAssertTrue(saved.state.contains("远端标题"))

    // 3. Stale server binding rejected if user switched servers before commit
    let otherServer = Server(url: "https://other.example.com", space: "space-2", secret: "tok2")
    try db.commitWorkspaceEdit(workspaceId: wsId) { $0.server = otherServer }
    do {
      _ = try await runner.run(binding: afterFail)
      XCTFail("Expected staleDecision")
    } catch SyncRecoveryError.staleDecision {}
    XCTAssertEqual(try db.loadWorkspace(id: wsId)?.server?.id, otherServer.id)
  }
}
