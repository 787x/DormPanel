import DormCore
import Foundation
import Security
import UIKit

enum Vault {
  static func query(_ id: String) -> JSON {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "DormPanel.iOS",
      kSecAttrAccount as String: id,
    ]
  }
  static func save(_ text: String) throws -> String {
    let id = UUID().uuidString
    var q = query(id)
    q[kSecValueData as String] = Data(text.utf8)
    q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
    guard SecItemAdd(q as CFDictionary, nil) == errSecSuccess else { throw Failure("钥匙串写入失败") }
    return id
  }
  static func read(_ id: String) throws -> String {
    var q = query(id)
    var result: CFTypeRef?
    q[kSecReturnData as String] = true
    guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
      let data = result as? Data
    else { throw Failure("请解锁设备或重新配置连接") }
    return String(decoding: data, as: UTF8.self)
  }
  static func delete(_ id: String) {
    SecItemDelete(query(id) as CFDictionary)
  }
}

final class NoRedirect: NSObject, URLSessionTaskDelegate {
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
    completionHandler: @escaping @Sendable (URLRequest?) -> Void
  ) { completionHandler(nil) }
}

struct ConnectionTestResult: Equatable {
  let ok: Bool
  let latencyMs: Int
  let isHTTPS: Bool
  let isPrivateOrLocal: Bool
  let serverVersion: String
  let needsSetup: Bool
  let allowRegistration: Bool
  let diagnostic: NetworkDiagnostic?
}

struct ServerAdminSession {
  let baseURL: String
  let allowInsecureHTTP: Bool
  let cookie: String
  let csrfToken: String
  let username: String
}

struct HTTP {
  static let session = URLSession(
    configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
  let base: URL
  let auth: String
  let endpoint: ValidatedEndpoint

  init(_ raw: String, _ auth: String = "", allowInsecureHTTP: Bool = false) throws {
    let validated = try EndpointPolicy.validate(raw, allowInsecureLocalHTTP: allowInsecureHTTP)
    self.endpoint = validated
    self.base = validated.url
    self.auth = auth
  }

  func requestRaw(
    _ path: String,
    _ method: String = "GET",
    data: Data? = nil,
    allow: [Int] = [200],
    extraHeaders: [String: String] = [:],
    queryItems: [URLQueryItem]? = nil
  ) async throws -> (Data, HTTPURLResponse) {
    let url: URL
    if let queryItems, !queryItems.isEmpty,
      var comps = URLComponents(
        url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)
    {
      comps.queryItems = queryItems
      url = comps.url ?? base.appendingPathComponent(path)
    } else {
      url = base.appendingPathComponent(path)
    }
    var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 25)
    req.httpMethod = method
    req.httpBody = data
    if !auth.isEmpty { req.setValue(auth, forHTTPHeaderField: "Authorization") }
    if ["POST", "PATCH"].contains(method) && data != nil {
      req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    if method == "PROPFIND" {
      req.setValue("1", forHTTPHeaderField: "Depth")
      req.setValue("application/xml", forHTTPHeaderField: "Content-Type")
    }
    if method == "PUT" { req.setValue("*", forHTTPHeaderField: "If-None-Match") }
    for (k, v) in extraHeaders { req.setValue(v, forHTTPHeaderField: k) }

    let (bytes, response) = try await Self.session.data(for: req)
    guard let http = response as? HTTPURLResponse, bytes.count <= 48 * 1024 * 1024 else {
      throw Failure("响应过大或无效")
    }
    guard allow.contains(http.statusCode) else {
      let errMsg = (try? json(String(decoding: bytes, as: UTF8.self)).str("error")) ?? ""
      let diag = NetworkDiagnostic.diagnoseHTTPStatus(http.statusCode, serverMessage: errMsg)
      throw Failure("\(diag.category)：\(diag.summary)")
    }
    return (bytes, http)
  }

  func request(
    _ path: String,
    _ method: String = "GET",
    data: Data? = nil,
    allow: [Int] = [200],
    extraHeaders: [String: String] = [:]
  ) async throws -> (Data, Int) {
    let (bytes, http) = try await requestRaw(
      path, method, data: data, allow: allow, extraHeaders: extraHeaders)
    return (bytes, http.statusCode)
  }

  func api(
    _ path: String,
    _ body: JSON? = nil,
    method: String? = nil,
    extraHeaders: [String: String] = [:],
    queryItems: [URLQueryItem]? = nil
  ) async throws -> JSON {
    let httpMethod = method ?? (body == nil ? "GET" : "POST")
    let data = try body.map { Data(try encode($0).utf8) }
    let (bytes, _) = try await requestRaw(
      "api/" + path, httpMethod, data: data, allow: [200, 201], extraHeaders: extraHeaders,
      queryItems: queryItems)
    return try json(String(decoding: bytes, as: UTF8.self))
  }

  static func testServerConnection(_ raw: String, allowInsecureHTTP: Bool) async
    -> ConnectionTestResult
  {
    let start = Date()
    do {
      let client = try HTTP(raw, "", allowInsecureHTTP: allowInsecureHTTP)
      let health = try await client.api("health")
      let boot = try await client.api("bootstrap")
      let ms = max(1, Int(Date().timeIntervalSince(start) * 1000))
      return ConnectionTestResult(
        ok: health["ok"] as? Bool == true,
        latencyMs: ms,
        isHTTPS: client.endpoint.isHTTPS,
        isPrivateOrLocal: client.endpoint.isPrivateOrLocal,
        serverVersion: health.str("version"),
        needsSetup: boot["needsSetup"] as? Bool == true,
        allowRegistration: boot["allowRegistration"] as? Bool == true,
        diagnostic: nil
      )
    } catch {
      let ms = max(1, Int(Date().timeIntervalSince(start) * 1000))
      return ConnectionTestResult(
        ok: false,
        latencyMs: ms,
        isHTTPS: raw.lowercased().hasPrefix("https://"),
        isPrivateOrLocal: false,
        serverVersion: "",
        needsSetup: false,
        allowRegistration: false,
        diagnostic: NetworkDiagnostic.diagnose(error: error)
      )
    }
  }

  func createSpace(name: String, initialState: JSON? = nil) async throws -> JSON {
    var body: JSON = ["name": name]
    if let initialState { body["initialState"] = initialState }
    return try await api("spaces", body)
  }

  func listRevisions(spaceId: String, limit: Int = 50, before: Int? = nil) async throws -> [JSON] {
    var items = [URLQueryItem(name: "limit", value: String(limit))]
    if let before { items.append(URLQueryItem(name: "before", value: String(before))) }
    let res = try await api("spaces/\(spaceId)/revisions", queryItems: items)
    return res.list("revisions")
  }

  func getRevisionDetail(spaceId: String, revision: Int) async throws -> JSON {
    try await api("spaces/\(spaceId)/revisions/\(revision)")
  }

  func revertSpace(spaceId: String, revision: Int) async throws -> JSON {
    try await api("spaces/\(spaceId)/revert", ["revision": revision])
  }

  /// Obtains a short-lived in-memory Web session cookie + CSRF token for sessionOnly management
  /// endpoints (device list/revoke, pairing code generation, space rename). Password is never stored.
  func sessionLogin(username: String, password: String) async throws -> ServerAdminSession {
    let data = try Data(encode(["username": username, "password": password] as JSON).utf8)
    let (bytes, http) = try await requestRaw("api/auth/login", "POST", data: data, allow: [200])
    let parsed = try json(String(decoding: bytes, as: UTF8.self))
    let userObj = parsed["user"] as? JSON ?? [:]
    let csrf = userObj.str("csrfToken")
    let setCookie =
      http.value(forHTTPHeaderField: "Set-Cookie")
      ?? (http.allHeaderFields["Set-Cookie"] as? String) ?? ""
    let cookiePair = setCookie.split(separator: ";").first.map(String.init) ?? ""
    guard !cookiePair.isEmpty, !csrf.isEmpty else {
      throw Failure("服务端未返回有效管理会话")
    }
    return ServerAdminSession(
      baseURL: base.absoluteString,
      allowInsecureHTTP: !endpoint.isHTTPS,
      cookie: cookiePair,
      csrfToken: csrf,
      username: userObj.str("username").isEmpty ? username : userObj.str("username")
    )
  }

  func listDevices(session: ServerAdminSession) async throws -> [JSON] {
    let res = try await api("devices", extraHeaders: ["Cookie": session.cookie])
    return res.list("devices")
  }

  func revokeDevice(id: String, session: ServerAdminSession) async throws {
    _ = try await api(
      "devices/\(id)", method: "DELETE",
      extraHeaders: ["Cookie": session.cookie, "X-CSRF-Token": session.csrfToken])
  }

  func generatePairingCode(spaceId: String, session: ServerAdminSession) async throws -> JSON {
    try await api(
      "spaces/\(spaceId)/pairing", [:], method: "POST",
      extraHeaders: ["Cookie": session.cookie, "X-CSRF-Token": session.csrfToken])
  }

  func renameSpace(spaceId: String, name: String, session: ServerAdminSession) async throws -> JSON
  {
    try await api(
      "spaces/\(spaceId)", ["name": name], method: "PATCH",
      extraHeaders: ["Cookie": session.cookie, "X-CSRF-Token": session.csrfToken])
  }
}

final class Listing: NSObject, XMLParserDelegate {
  var children = [(String, Bool)]()
  var href = "", tag = "", directory = false, failed = false
  func parser(
    _ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
    qualifiedName: String?, attributes: [String: String]
  ) {
    tag = name
    if name == "response" {
      href = ""
      directory = false
    }
    if name == "collection" { directory = true }
  }
  func parser(_ parser: XMLParser, foundCharacters string: String) {
    if tag == "href" { href += string }
  }
  func parser(
    _ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?
  ) {
    tag = ""
    if name == "response" { children.append((href, directory)) }
    if children.count > 257 {
      failed = true
      parser.abortParsing()
    }
  }
  func read(_ bytes: Data, at url: URL) throws -> [(String, Bool)] {
    let parser = XMLParser(data: bytes)
    parser.shouldProcessNamespaces = true
    parser.delegate = self
    guard parser.parse(), !failed else { throw Failure("WebDAV 列表异常") }
    var seen = Set<String>()
    var found = false
    var result = [(String, Bool)]()
    let root = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    for (href, dir) in children {
      guard let u = URL(string: href, relativeTo: url)?.absoluteURL, u.host == url.host,
        u.scheme == url.scheme, u.port == url.port, u.query == nil, u.fragment == nil
      else { throw Failure("目录越界") }
      let path = u.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
      if path == root && dir {
        found = true
        continue
      }
      let name = u.lastPathComponent
      guard path == (root.isEmpty ? name : root + "/" + name), seen.insert(name).inserted,
        href.hasSuffix(name + (href.hasSuffix("/") ? "/" : "")),
        name.range(of: "^[a-z0-9.-]+$", options: .regularExpression) != nil, name != ".",
        name != ".."
      else { throw Failure("非规范目录项") }
      result.append((name, dir))
    }
    guard found else { throw Failure("无法确认目录") }
    return result
  }
}

private struct V3BudgetReached: Error {
  let reason: String
}

private final class V3RoundBudget {
  let maxCalls = 512
  let maxBytes = 64 * 1024 * 1024
  let maxSeconds: TimeInterval = 90
  let start = Date()
  var calls = 0
  var bytes = 0

  func chargeCall() throws {
    calls += 1
    if calls > maxCalls {
      throw V3BudgetReached(reason: "本轮请求次数达到 512 次上限，已保存进度")
    }
    if Date().timeIntervalSince(start) >= maxSeconds {
      throw V3BudgetReached(reason: "本轮耗时达到 90 秒上限，已保存进度")
    }
  }

  func chargeBytes(_ delta: Int) throws {
    bytes += delta
    if bytes > maxBytes {
      throw V3BudgetReached(reason: "本轮传输字节达到 64 MiB 上限，已保存进度")
    }
  }
}

extension Store {
  func sync() async {
    loadIfAvailable()
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      !busy, book.mode != "本机", conflict == nil
    else { return }
    if !isOnline {
      phase = .offline
      status = "当前离线 · 本机数据已保留"
      return
    }
    let targetWorkspaceId = book.id
    let targetMode = book.mode
    let targetServer = book.server
    let targetDav = book.dav

    busy = true
    phase = .syncing
    lastDiagnostic = nil
    status = "正在检查共享数据…"
    defer { busy = false }

    do {
      if targetMode == "协同服务器", let s = targetServer {
        try await serverSync(s, workspaceId: targetWorkspaceId)
      } else if let d = targetDav {
        try await davSync(d, workspaceId: targetWorkspaceId, auditObjects: 0)
      } else {
        throw Failure("未配置连接")
      }
    } catch let budget as V3BudgetReached {
      phase = .partialBudget
      status = budget.reason
      logSync(workspaceId: targetWorkspaceId, mode: targetMode, phase: "budget", detail: budget.reason)
    } catch {
      let diag = NetworkDiagnostic.diagnose(error: error)
      lastDiagnostic = diag
      phase = .error
      status = "本机数据保留 · " + error.localizedDescription
      logSync(
        workspaceId: targetWorkspaceId, mode: targetMode, phase: "error",
        detail: error.localizedDescription)
      if targetMode == "协同服务器" {
        _ = try? updateWorkspace(id: targetWorkspaceId) { $0.server?.lastError = error.localizedDescription }
      } else if targetMode == "WebDAV" {
        _ = try? updateWorkspace(id: targetWorkspaceId) { $0.dav?.lastError = error.localizedDescription }
      }
    }
  }

  /// Manually runs an incremental WebDAV v3 object readback audit round.
  func auditV3History() async {
    loadIfAvailable()
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      !busy, book.mode == "WebDAV", let d = book.dav, conflict == nil
    else { return }
    let targetWorkspaceId = book.id
    busy = true
    phase = .syncing
    status = "正在审计历史对象完整性…"
    defer { busy = false }
    do {
      try await davSync(d, workspaceId: targetWorkspaceId, auditObjects: 16)
    } catch let budget as V3BudgetReached {
      phase = .partialBudget
      status = budget.reason
    } catch {
      lastDiagnostic = NetworkDiagnostic.diagnose(error: error)
      phase = .error
      status = "历史审计中止 · " + error.localizedDescription
    }
  }

  private func serverSync(_ binding: Server, workspaceId: UUID) async throws {
    var s = binding
    let http = try HTTP(
      s.url, "Bearer " + Vault.read(s.secret), allowInsecureHTTP: s.allowInsecureHTTP)
    let path = "spaces/" + s.space + "/"
    guard let currentBook = (try? sqlite?.loadWorkspace(id: workspaceId)) ?? (book.id == workspaceId ? book : nil)
    else { throw Failure("目标工作区不存在") }

    let capture = s.pending ?? Capture(state: currentBook.state, revision: s.revision)
    let answer: JSON
    if s.pending == nil && s.acknowledged == currentBook.state {
      let query =
        s.revision > 0 ? [URLQueryItem(name: "sinceRevision", value: String(s.revision))] : nil
      answer = try await http.api(path + "state", queryItems: query)
    } else {
      let validated = try await domain.run("validate", capture.state)
      let stateObj = try json(validated)
      s.pending = capture
      _ = try updateWorkspace(id: workspaceId) { $0.server = s }
      logSync(
        workspaceId: workspaceId, mode: "协同服务器", phase: "stage",
        detail: "提交本地修改（基线 r\(capture.revision)）")
      answer = try await http.api(
        path + "sync",
        [
          "baseRevision": capture.revision,
          "clientMutationId": capture.id.uuidString,
          "summary": "iOS 设备同步",
          "state": stateObj,
        ])
    }

    guard answer.str("spaceId") == s.space, answer.num("revision") >= s.revision else {
      throw Failure("服务器回执异常")
    }

    // Re-read latest local state & commit atomically with optimistic lock retry
    // so edits made during async domain validation/replay are never overwritten.
    let reply: String
    if answer["upToDate"] as? Bool == true, let ack = s.acknowledged {
      reply = ack
    } else {
      guard let remote = answer["state"] as? JSON, remote["entries"] != nil else {
        throw Failure("服务器回执缺少状态")
      }
      reply = try await domain.run("validate", encode(remote))
    }

    s.revision = answer.num("revision")
    if !answer.str("spaceName").isEmpty { s.spaceName = answer.str("spaceName") }
    s.pending = nil
    s.acknowledged = reply
    s.lastSyncAt = Date()
    s.lastError = nil

    var committedLocal = reply
    var committed = false
    for _ in 0..<4 {
      guard let latestBook = (try? sqlite?.loadWorkspace(id: workspaceId)) ?? (book.id == workspaceId ? book : nil)
      else { throw Failure("目标工作区不存在") }
      let local: String
      if latestBook.state == capture.state {
        local = reply
      } else {
        local = try await domain.run(
          "replay", latestBook.state,
          ["base": try json(capture.state), "remote": try json(reply)])
      }
      do {
        _ = try updateWorkspace(
          id: workspaceId,
          expectedRevision: latestBook.localRevision,
          bumpRevision: local != latestBook.state
        ) {
          $0.server = s
          $0.state = local
        }
        committedLocal = local
        committed = true
        break
      } catch SQLiteStoreError.staleRevision {
        continue
      }
    }
    guard committed else {
      throw Failure("编辑并发频繁，请稍后重试同步（本机数据已保留）")
    }

    let mergeNote = answer.str("mergeNote")
    evidence = .serverConfirmed
    phase = committedLocal != reply ? .pendingUpload : .idle
    status = "服务器已确认版本 r\(s.revision)" + (mergeNote.isEmpty ? "" : " · " + mergeNote)
    logSync(
      workspaceId: workspaceId, mode: "协同服务器", phase: "confirmed",
      detail: "r\(s.revision) \(mergeNote)")
    if committedLocal != reply { auto("edit") }
  }

  // MARK: - Incremental WebDAV Sync v3

  func davSync(_ binding: DAV, workspaceId: UUID, auditObjects: Int) async throws {
    guard let db = sqlite else { throw Failure("本机数据库未就绪") }
    var d = binding
    let http = try HTTP(
      d.url, "Basic " + Vault.read(d.secret), allowInsecureHTTP: d.allowInsecureHTTP)
    let root = d.format == 4 ? "dormpanel-sync-v3-shared/" : "dormpanel-sync-v3/"
    let budget = V3RoundBudget()
    let engine = V3IndexEngine(store: db, connId: d.id.uuidString)

    func send(
      _ path: String, _ method: String, _ bytes: Data? = nil, _ allow: [Int]
    ) async throws -> (Data, Int) {
      try budget.chargeCall()
      try Task.checkCancellation()
      if method == "PUT" {
        try budget.chargeBytes(bytes?.count ?? 0)
        d.mark(path)
        _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
      }
      let r: (Data, Int)
      do {
        r = try await http.request(root + path, method, data: bytes, allow: allow)
      } catch let error as URLError where method == "PUT" && DAV.notSent(error.code) {
        d.reject(path)
        _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
        throw error
      }
      if method == "PUT", DAV.rejected(r.1) {
        d.reject(path)
        _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
        throw Failure("HTTP \(r.1) 拒绝写入，修复连接后可重试")
      }
      try budget.chargeBytes(r.0.count)
      return r
    }

    func propfind(_ dir: String) async throws -> [(String, Bool)] {
      let xml = Data("<propfind xmlns=\"DAV:\"><prop><resourcetype/></prop></propfind>".utf8)
      let res = try await send(dir, "PROPFIND", xml, [207])
      return try Listing().read(res.0, at: http.base.appendingPathComponent(root + dir))
    }

    func loadObjectBytes(_ path: String, expectedHash: String? = nil) async throws -> Data {
      let receiptHash = try db.v3ReceiptHash(connId: d.id.uuidString, path: path)
      if let expectedHash, let receiptHash, expectedHash != receiptHash {
        throw SQLiteStoreError.immutableObjectIdentityChanged(path: path)
      }
      let requiredHash = expectedHash ?? receiptHash

      if let cached = try db.getV3Object(connId: d.id.uuidString, path: path) {
        let inspected = try json(
          await domain.run(
            "davInspect", "{}",
            [
              "path": path, "bytes": cached.rawBytes.base64EncodedString(),
              "expectedFormat": d.format,
            ]))
        let actualHash = inspected.str("hash")
        if actualHash == cached.hash && (requiredHash == nil || actualHash == requiredHash) {
          return cached.rawBytes
        }
        // Local cache corrupted: quarantine blob ONLY (immutable receipt survives) and re-fetch
        try db.quarantineDamagedV3Object(connId: d.id.uuidString, path: path)
        logSync(
          workspaceId: workspaceId, mode: "WebDAV", phase: "cache-quarantine", targetPath: path,
          hash: cached.hash, detail: "本地缓存哈希损坏，已保留收据并从远端重新拉取验证")
      }
      let fetched = try await send(path, "GET", nil, [200]).0
      let inspected = try json(
        await domain.run(
          "davInspect", "{}",
          ["path": path, "bytes": fetched.base64EncodedString(), "expectedFormat": d.format]))
      let actualHash = inspected.str("hash")
      if let requiredHash, actualHash != requiredHash {
        throw Failure("远端对象哈希与不可变收据/引用不匹配：\(path)")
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
        try db.putV3Object(connId: d.id.uuidString, object: repaired)
      }
      return fetched
    }

    func loadObjectState(_ path: String, expectedHash: String? = nil) async throws -> JSON {
      let resolvedHash = try expectedHash ?? engine.node(path)?.hash
      let bytes = try await loadObjectBytes(path, expectedHash: resolvedHash)
      let inspected = try json(
        await domain.run(
          "davInspect", "{}",
          ["path": path, "bytes": bytes.base64EncodedString(), "expectedFormat": d.format]))
      guard let state = inspected["state"] as? JSON else {
        throw Failure("对象缺少状态载荷：\(path)")
      }
      return state
    }

    func decodeNodeMeta(_ obj: JSON) throws -> V3NodeMeta {
      let refs = obj.list("refs").map { r in
        V3NodeRef(
          role: r.num("role"), type: r.num("type"), epochId: r.str("epochId"),
          epochNumber: r.num("epochNumber"), objectId: r.str("objectId"), hash: r.str("hash"))
      }
      return V3NodeMeta(
        path: obj.str("path"),
        objectId: obj.str("objectId"),
        hash: obj.str("hash"),
        type: obj.num("type"),
        format: obj.num("format"),
        datasetId: obj.str("datasetId"),
        epochId: obj.str("epochId"),
        epochNumber: obj.num("epochNumber"),
        descriptorHash: obj.str("descriptorHash"),
        refs: refs,
        businessHash: obj["businessHash"] as? String,
        size: obj.num("size"),
        root: obj["root"] as? String,
        depth: obj.num("depth"),
        jumps: obj["jumps"] as? [String] ?? []
      )
    }

    func nodeToJSON(_ n: V3NodeMeta) -> JSON {
      var dict: JSON = [
        "path": n.path, "objectId": n.objectId, "hash": n.hash, "type": n.type,
        "format": n.format, "datasetId": n.datasetId, "epochId": n.epochId,
        "epochNumber": n.epochNumber, "descriptorHash": n.descriptorHash,
        "size": n.size, "depth": n.depth, "jumps": n.jumps,
        "refs": n.refs.map { r -> JSON in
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

    /// Recursively verifies `path` and its unverified causal ancestors using persistent SQLite cache.
    func verifyPath(
      _ targetPath: String, expectedHash: String? = nil, preloadedBytes: Data? = nil
    ) async throws {
      guard let dsId = d.datasetId, let descHash = d.descriptorHash else {
        throw Failure("缺少数据集描述身份")
      }
      if let existing = try engine.node(targetPath) {
        if let expectedHash, existing.hash != expectedHash {
          throw Failure("对象哈希与引用不匹配：\(targetPath)")
        }
        try db.indexRemove(connId: d.id.uuidString, ns: "todo", key: targetPath)
        return
      }

      var stack: [(path: String, expectedHash: String?, bytes: Data?, inspected: JSON?)] = [
        (targetPath, expectedHash, preloadedBytes, nil)
      ]
      var visiting = Set<String>()

      while let top = stack.last {
        if let existing = try engine.node(top.path) {
          if let exp = top.expectedHash, existing.hash != exp {
            throw Failure("对象哈希与引用不匹配：\(top.path)")
          }
          stack.removeLast()
          visiting.remove(top.path)
          continue
        }
        let bytes: Data
        let inspected: JSON
        if let b = top.bytes, let ins = top.inspected {
          bytes = b
          inspected = ins
        } else {
          bytes =
            if let preloaded = top.bytes { preloaded }
            else { try await loadObjectBytes(top.path, expectedHash: top.expectedHash) }
          inspected = try json(
            await domain.run(
              "davInspect", "{}",
              [
                "path": top.path, "bytes": bytes.base64EncodedString(),
                "expectedFormat": d.format,
              ]))
          if let exp = top.expectedHash, inspected.str("hash") != exp {
            throw Failure("对象哈希与引用不匹配：\(top.path)")
          }
          stack[stack.count - 1].bytes = bytes
          stack[stack.count - 1].inspected = inspected
          visiting.insert(top.path)
        }

        if inspected.num("type") == 1 {
          let meta = try decodeNodeMeta(inspected)
          try engine.recordVerifiedNode(meta, rawBytes: bytes)
          stack.removeLast()
          visiting.remove(top.path)
          continue
        }

        let refPaths = inspected.list("refPaths")
        if let missing = refPaths.first(where: { (try? engine.node($0.str("path"))) == nil }) {
          let childPath = missing.str("path")
          guard !visiting.contains(childPath) else { throw Failure("检测到历史循环引用") }
          stack.append((childPath, missing.str("hash"), nil, nil))
          continue
        }

        // All references are verified in SQLite index. Prepare verification payload.
        var refNodes = JSON()
        var refStates = JSON()
        var checkpointCommonState: JSON? = nil
        var redundantCheckpoint = false
        var lateCommonCandidates = [String]()

        for r in refPaths {
          let rp = r.str("path")
          guard let rn = try engine.node(rp) else { throw Failure("缺少父节点元数据：\(rp)") }
          refNodes[rp] = nodeToJSON(rn)
        }

        let type = inspected.num("type")
        if type == 2 && inspected.num("epochNumber") > 1 {
          let sourcePaths = refPaths.filter { $0.num("role") == 2 }.map { $0.str("path") }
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
          let latePaths = refPaths.filter { $0.num("role") == 3 }.map { $0.str("path") }
          if !latePaths.isEmpty {
            let parentPaths = refPaths.filter { $0.num("role") == 1 }.map { $0.str("path") }
            lateCommonCandidates = try engine.commonCandidates(parentPaths + latePaths)
          }
        }

        let causalRefPaths = refPaths.filter { $0.num("role") >= 1 && $0.num("role") <= 3 }
        let primaryPath = causalRefPaths.first?.str("path")
        let jumps = try engine.computePrimaryJumps(primaryPath: primaryPath)
        let memberCount = try engine.epochMemberCount(inspected.str("epochId"))

        var verifyArg: JSON = [
          "path": top.path,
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

        let verifiedJSON = try json(await domain.run("davVerify", "{}", verifyArg))
        let meta = try decodeNodeMeta(verifiedJSON)
        try engine.recordVerifiedNode(meta, rawBytes: bytes)
        stack.removeLast()
        visiting.remove(top.path)
      }
    }

    func executePendingPublication() async throws -> Bool {
      guard let pending = d.pending else { return false }
      let plan = try json(pending)
      let objects = plan.list("objects")
      let planStatus = plan.str("status")

      // Backward compatibility for plans that only stored legacy `attempted`.
      if let last = d.attempted, let index = objects.firstIndex(where: { $0.str("path") == last }) {
        for object in objects.prefix(index) { d.mark(object.str("path")) }
      }

      for object in objects {
        let path = object.str("path")
        guard let data = Data(base64Encoded: object.str("bytes")) else {
          throw Failure("本机候选损坏")
        }
        if d.create || objects.count > 1 {
          var dir = ""
          for name in path.split(separator: "/").dropLast() {
            dir += name + "/"
            _ = try await send(dir, "MKCOL", nil, [201, 405])
          }
        }
        let old = try await send(path, "GET", nil, [200, 404])
        if old.1 == 404 {
          guard d.canCreate(path) else {
            throw Failure("上传结果不确定，暂时无法回读。保留本机候选，禁止再次上传同一路径。")
          }
          _ = try await send(path, "PUT", data, [200, 201, 204, 412] + DAV.refusals)
        }
        let verified = old.1 == 200 ? old.0 : try await send(path, "GET", nil, [200]).0
        guard verified == data else {
          throw Failure("共享对象回读不一致，已停止")
        }
        if d.canCreate(path) {
          d.mark(path)
          _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
        }

        // Persist confirmed immutable object into SQLite cache immediately
        let inspected = try json(
          await domain.run(
            "davInspect", "{}",
            ["path": path, "bytes": data.base64EncodedString(), "expectedFormat": d.format]))
        if inspected.num("type") == 1 {
          d.datasetId = inspected.str("datasetId")
          d.descriptorPath = path
          d.descriptorHash = inspected.str("hash")
          try engine.recordVerifiedNode(try decodeNodeMeta(inspected), rawBytes: data)
        } else {
          try await verifyPath(path, expectedHash: inspected.str("hash"), preloadedBytes: data)
        }
        logSync(
          workspaceId: workspaceId, mode: "WebDAV", phase: "readback-confirmed", targetPath: path,
          hash: inspected.str("hash"), detail: "远端回读校验通过")
      }
      try engine.drainActivation()

      // Handle ROTATE candidate: advance active epoch, clear rotation attempts, and trigger follow-up publish round
      if planStatus == "ROTATE" {
        let targetEpoch = plan.str("targetEpoch")
        if !targetEpoch.isEmpty { d.activeEpoch = targetEpoch }
        if plan["isConvergence"] as? Bool == true { d.convergenceRotations += 1 }
        d.finishRotation()
        d.lastSyncAt = Date()
        d.lastError = nil
        _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
        evidence = .remoteReadbackConfirmed
        status = "已完成分代换代，正在继续合并…"
        return true
      }

      // Handle CREATE or PUBLISH candidate: replay any concurrent edits made while uploading
      // using optimistic revision retry so edits during async replay are never lost.
      guard let rawPublishedState = plan["state"] as? JSON, !plan.str("baseline").isEmpty else {
        throw Failure("同步结果无效")
      }
      let captureSnapshot = d.pendingCapture?.capturedLocal
      let currentTips = (try? engine.tips()) ?? []

      d.finish()
      d.baseline = plan.str("baseline")
      if !plan.str("baselinePath").isEmpty { d.baselinePath = plan.str("baselinePath") }
      if !plan.str("activeEpoch").isEmpty { d.activeEpoch = plan.str("activeEpoch") }
      d.create = false
      d.lastSyncAt = Date()
      d.lastError = nil

      var finalNeedsFollowUp = false
      var committed = false
      for _ in 0..<4 {
        let latestBook = try db.loadWorkspace(id: workspaceId) ?? book
        var publishedState = rawPublishedState
        if d.format == 3 {
          publishedState["sharedRecords"] = try json(latestBook.state)["sharedRecords"] ?? []
        }
        let publishedStateJSON = try await domain.run("validate", encode(publishedState))
        let captureLocal = captureSnapshot ?? latestBook.state
        let replayRes = try json(
          await domain.run(
            "davReplay", latestBook.state,
            [
              "capturedLocal": try json(captureLocal),
              "publishedState": try json(publishedStateJSON),
              "format": d.format,
            ]))

        if replayRes["hasConflict"] as? Bool == true {
          let conflictPayload = try encode(
            [
              "kind": "dav-receipt-replay",
              "book": workspaceId.uuidString,
              "revision": latestBook.localRevision,
              "state": latestBook.state,
              "groups": replayRes.list("conflicts"),
              "base": replayRes["base"] ?? [:],
              "remote": replayRes["remote"] ?? [:],
            ] as JSON)
          do {
            _ = try updateWorkspace(
              id: workspaceId, expectedRevision: latestBook.localRevision, bumpRevision: false
            ) { $0.dav = d }
          } catch SQLiteStoreError.staleRevision {
            continue
          }
          try db.saveConflict(
            StoredConflict(
              id: UUID().uuidString,
              workspaceId: workspaceId.uuidString,
              kind: "dav-receipt-replay",
              payloadJson: conflictPayload,
              localRevision: latestBook.localRevision,
              createdAt: Date()
            ))
          refreshConflictState()
          phase = .conflict
          evidence = .remoteReadbackConfirmed
          status = "远端发布已确认，但上传期间的新编辑存在冲突，请处理"
          return false
        }

        var mergedState = replayRes["state"] as? JSON ?? publishedState
        if d.format == 3 {
          mergedState["sharedRecords"] = try json(latestBook.state)["sharedRecords"] ?? []
        }
        let finalState = try await domain.run("validate", encode(mergedState))
        let needsFollowUp = replayRes["needsFollowUpSync"] as? Bool == true
        let willBump = finalState != latestBook.state
        let nextRev = willBump ? latestBook.localRevision + 1 : latestBook.localRevision
        d.syncedLocalRevision = needsFollowUp ? nil : nextRev
        d.settledRevision = needsFollowUp ? nil : nextRev
        d.settledTips = needsFollowUp ? nil : currentTips

        do {
          _ = try updateWorkspace(
            id: workspaceId, expectedRevision: latestBook.localRevision, bumpRevision: willBump
          ) {
            $0.state = finalState
            $0.dav = d
          }
          finalNeedsFollowUp = needsFollowUp
          committed = true
          break
        } catch SQLiteStoreError.staleRevision {
          continue
        }
      }
      guard committed else {
        throw Failure("编辑并发频繁，远端发布已确认，请稍后重试以重放本机新编辑")
      }

      evidence = .remoteReadbackConfirmed
      phase = finalNeedsFollowUp ? .pendingUpload : .idle
      status =
        finalNeedsFollowUp
        ? "远端回读已确认，上传期间的新修改待继续同步"
        : "远端回读已确认（已检查本轮可见历史）"
      if finalNeedsFollowUp { auto("edit") }
      return false
    }

    // Step 1: Resume any persisted pending candidate first.
    if d.pending != nil {
      let rotated = try await executePendingPublication()
      if !rotated { return }
    }

    // Step 2: Create new shared dataset if requested.
    if d.create {
      _ = try await send("", "MKCOL", nil, [201, 405])
      let children = try await propfind("")
      guard children.isEmpty else { throw Failure("新建共享需要空目录") }
      let currentBook = try db.loadWorkspace(id: workspaceId) ?? book
      let planText = try await domain.run(
        "davPlan", currentBook.state,
        ["writerId": d.writer, "format": d.format, "create": true])
      d.pending = planText
      d.pendingCapture = DAVCapture(
        capturedLocal: currentBook.state, capturedRevision: currentBook.localRevision)
      _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
      _ = try await executePendingPublication()
      return
    }

    // Step 3: Ensure dataset descriptor is discovered & cached in SQLite.
    if d.datasetId == nil || d.descriptorPath == nil || d.descriptorHash == nil {
      let rootChildren = try await propfind("")
      let datasetDirs = rootChildren.filter {
        $0.1 && $0.0.range(of: "^dataset-[a-f0-9-]{36}$", options: .regularExpression) != nil
      }
      guard datasetDirs.count == 1 else {
        throw Failure(datasetDirs.isEmpty ? "共享目录中未找到 v3 数据集" : "检测到多个数据集目录，请选择单一数据集")
      }
      let dsDir = datasetDirs[0].0 + "/"
      let dsChildren = try await propfind(dsDir)
      let descFiles = dsChildren.filter {
        !$0.1 && $0.0.hasPrefix("descriptor-") && $0.0.hasSuffix(".dpv")
      }
      guard descFiles.count == 1 else { throw Failure("数据集缺少唯一 descriptor 对象") }
      let descPath = dsDir + descFiles[0].0
      let descBytes = try await loadObjectBytes(descPath)
      let descObj = try json(
        await domain.run(
          "davInspect", "{}",
          [
            "path": descPath, "bytes": descBytes.base64EncodedString(),
            "expectedFormat": d.format,
          ]))
      guard descObj.num("type") == 1 else { throw Failure("descriptor 对象类型错误") }
      d.datasetId = descObj.str("datasetId")
      d.descriptorPath = descPath
      d.descriptorHash = descObj.str("hash")
      try engine.recordVerifiedNode(try decodeNodeMeta(descObj), rawBytes: descBytes)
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
      _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
    }

    guard let dsId = d.datasetId, let descHash = d.descriptorHash else {
      throw Failure("数据集描述未就绪")
    }
    try engine.ensureRootScope("dataset-\(dsId)/")

    // Step 4: Dual-lane incremental directory discovery (bounded per round, resumable on restart).
    // During initial discovery, drain up to 16 pending directories without wasting budget on old audits.
    // Once initial discovery is complete, perform at most 1 background scope audit step per round.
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

    // Step 5: Always refresh active epochs (up to 8 most recent) so fresh commits are observed promptly.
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

    // Step 6: Incrementally verify pending `todo` objects (up to 64 per round, cache-first).
    let todos = try engine.nextTodoPaths(limit: 64)
    for todoPath in todos {
      try await verifyPath(todoPath)
    }
    try engine.drainActivation()

    // Step 7: Optional old-history object readback audit (when requested).
    if auditObjects > 0 {
      var cursor: V3AuditCursor
      if let raw = try db.indexGet(connId: d.id.uuidString, ns: "control", key: "objectAudit"),
        let decoded = try? JSONDecoder().decode(V3AuditCursor.self, from: Data(raw.utf8))
      {
        cursor = decoded
      } else {
        cursor = V3AuditCursor(
          seq: 0, ceiling: try db.indexLastSeq(connId: d.id.uuidString, ns: "node"))
      }
      var completedFullPass = false
      for _ in 0..<auditObjects {
        let rows = try db.indexPage(
          connId: d.id.uuidString, ns: "node", afterSeq: cursor.seq, limit: 1,
          ceiling: cursor.ceiling)
        guard let row = rows.first else {
          completedFullPass = true
          cursor = V3AuditCursor(
            seq: 0, ceiling: try db.indexLastSeq(connId: d.id.uuidString, ns: "node"))
          break
        }
        guard let meta = try engine.node(row.key) else { continue }
        let remoteBytes = try await send(row.key, "GET", nil, [200]).0
        let inspected = try json(
          await domain.run(
            "davInspect", "{}",
            [
              "path": row.key, "bytes": remoteBytes.base64EncodedString(),
              "expectedFormat": d.format,
            ]))
        guard inspected.str("hash") == meta.hash else {
          throw Failure("旧历史审计发现远端对象损坏：\(row.key)")
        }
        cursor.seq = row.seq
        let cursorData = try JSONEncoder().encode(cursor)
        try db.indexPut(
          connId: d.id.uuidString, ns: "control", key: "objectAudit",
          valueJson: String(decoding: cursorData, as: UTF8.self))
      }
      if completedFullPass {
        d.oldHistoryAuditComplete = true
        _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
      }
    }

    // Check if initial discovery/verification still has remaining work.
    let diag = try db.v3Diagnostics(connId: d.id.uuidString)
    if !diag.initialComplete || diag.pendingTodos > 0 {
      phase = .partialBudget
      status =
        "分轮检查推进中（待扫描目录 \(diag.pendingScans)，待验证对象 \(diag.pendingTodos)，已缓存 \(diag.cachedObjects)）"
      return
    }
    guard diag.observedErrors == 0 else {
      throw Failure("存在 \(diag.observedErrors) 项历史检查异常，已暂停发布以保护数据")
    }

    // Step 8: Frontier-only incremental planning (loads ONLY frontier + baseline + common states).
    let tips = try engine.tips()
    guard !tips.isEmpty else { throw Failure("未发现已激活的共享历史前沿") }

    // Strict baseline identity verification (mirrors Android SyncV3Engine.kt L218):
    // If local binding has a baseline hash, it MUST exist in verified history; never fall back to empty base.
    if d.baselinePath == nil, let baseHash = d.baseline {
      var after: Int64 = 0
      while true {
        let rows = try db.indexPage(connId: d.id.uuidString, ns: "node", afterSeq: after, limit: 64)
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
        throw Failure("无法在远端历史中验证本机基线（\(baseHash.prefix(12))），已安全停止以保护本机数据")
      }
    }
    if let bp = d.baselinePath {
      guard let baseNode = try engine.node(bp) else {
        throw Failure("本机基线节点缺失（\(bp)），已安全停止以保护本机数据")
      }
      if let baseHash = d.baseline, baseNode.hash != baseHash {
        throw Failure("本机基线哈希与远端历史不一致，已安全停止以保护本机数据")
      }
    }

    let currentBook = try db.loadWorkspace(id: workspaceId) ?? book

    // Settled fast-path (mirrors Android SyncV3Engine.kt L238):
    // Skip state loading and merge planning when neither local revision nor remote frontier changed.
    if d.settledRevision == currentBook.localRevision, d.settledTips == tips {
      d.lastSyncAt = Date()
      d.lastError = nil
      _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
      evidence = d.oldHistoryAuditComplete ? .oldHistoryAuditComplete : .visibleHistoryChecked
      phase = .idle
      status =
        d.oldHistoryAuditComplete
        ? "已核对可见历史 · 旧历史审计已完成"
        : "已核对本轮可见的 WebDAV 历史（其他设备接收状态未知）"
      return
    }

    var tipNodes = JSON()
    var tipStates = JSON()
    var epochCounts = [String: Int]()
    for p in tips {
      guard let n = try engine.node(p) else { throw Failure("前沿节点元数据缺失：\(p)") }
      tipNodes[p] = nodeToJSON(n)
      tipStates[p] = try await loadObjectState(p, expectedHash: n.hash)
      if epochCounts[n.epochId] == nil {
        epochCounts[n.epochId] = try engine.epochMemberCount(n.epochId)
      }
    }

    var tipCommonState: JSON? = nil
    var lateCommonPath: String? = nil
    if tips.count > 1 {
      let cPath = try engine.common(tips)
      lateCommonPath = cPath
      let cn = try engine.node(cPath)
      tipCommonState = try await loadObjectState(cPath, expectedHash: cn?.hash)
      if let cn { tipNodes[cPath] = nodeToJSON(cn) }
    }

    var localBaseState: JSON? = nil
    if let bp = d.baselinePath {
      let lbPath = try engine.common(tips + [bp])
      let lbn = try engine.node(lbPath)
      localBaseState = try await loadObjectState(lbPath, expectedHash: lbn?.hash)
    }

    var planArgs: JSON = [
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
    if let lbs = localBaseState { planArgs["localBaseState"] = lbs }
    if let lcp = lateCommonPath { planArgs["lateCommonPath"] = lcp }

    let planText = try await domain.run("davPlan", currentBook.state, planArgs)
    let planObj = try json(planText)
    let planStatus = planObj.str("status")

    if planStatus == "CONFLICT" {
      let conflictPayload = try encode(
        [
          "kind": "dav-merge",
          "args": planArgs,
          "book": workspaceId.uuidString,
          "revision": currentBook.localRevision,
          "state": currentBook.state,
          "groups": planObj.list("conflicts"),
        ] as JSON)
      try db.saveConflict(
        StoredConflict(
          id: UUID().uuidString,
          workspaceId: workspaceId.uuidString,
          kind: "dav-merge",
          payloadJson: conflictPayload,
          localRevision: currentBook.localRevision,
          createdAt: Date()
        ))
      refreshConflictState()
      phase = .conflict
      status = "存在关联记录冲突，请在同步中心逐组选择"
      return
    }

    if planStatus == "OBSERVED" || planStatus == "EQUIVALENT_FRONTIERS" {
      guard let rawRemoteState = planObj["state"] as? JSON else { throw Failure("远端状态无效") }
      d.baseline = planObj.str("baseline")
      d.baselinePath = planObj.str("baselinePath")
      d.activeEpoch = planObj.str("activeEpoch")
      d.lastSyncAt = Date()
      d.lastError = nil

      var needsFollowUp = false
      var committed = false
      for _ in 0..<4 {
        let latestBook = try db.loadWorkspace(id: workspaceId) ?? currentBook
        var remoteState = rawRemoteState
        if d.format == 3 {
          remoteState["sharedRecords"] = try json(latestBook.state)["sharedRecords"] ?? []
        }
        let validatedRemote = try await domain.run("validate", encode(remoteState))

        let finalState: String
        let followUp: Bool
        if latestBook.localRevision == currentBook.localRevision {
          finalState = validatedRemote
          followUp = false
        } else {
          // User edited locally while davPlan was running: replay concurrent edits instead of overwriting!
          let replayRes = try json(
            await domain.run(
              "davReplay", latestBook.state,
              [
                "capturedLocal": try json(currentBook.state),
                "publishedState": try json(validatedRemote),
                "format": d.format,
              ]))
          if replayRes["hasConflict"] as? Bool == true {
            let conflictPayload = try encode(
              [
                "kind": "dav-receipt-replay",
                "book": workspaceId.uuidString,
                "revision": latestBook.localRevision,
                "state": latestBook.state,
                "groups": replayRes.list("conflicts"),
                "base": replayRes["base"] ?? [:],
                "remote": replayRes["remote"] ?? [:],
              ] as JSON)
            try db.saveConflict(
              StoredConflict(
                id: UUID().uuidString,
                workspaceId: workspaceId.uuidString,
                kind: "dav-receipt-replay",
                payloadJson: conflictPayload,
                localRevision: latestBook.localRevision,
                createdAt: Date()
              ))
            _ = try updateWorkspace(id: workspaceId) { $0.dav = d }
            refreshConflictState()
            phase = .conflict
            status = "同步检查期间的新编辑与远端存在冲突，请处理"
            return
          }
          var mergedState = replayRes["state"] as? JSON ?? remoteState
          if d.format == 3 {
            mergedState["sharedRecords"] = try json(latestBook.state)["sharedRecords"] ?? []
          }
          finalState = try await domain.run("validate", encode(mergedState))
          followUp = replayRes["needsFollowUpSync"] as? Bool == true
        }

        let willBump = finalState != latestBook.state
        let nextRev = willBump ? latestBook.localRevision + 1 : latestBook.localRevision
        d.syncedLocalRevision = followUp ? nil : nextRev
        d.settledRevision = followUp ? nil : nextRev
        d.settledTips = followUp ? nil : tips

        do {
          _ = try updateWorkspace(
            id: workspaceId, expectedRevision: latestBook.localRevision, bumpRevision: willBump
          ) {
            $0.state = finalState
            $0.dav = d
          }
          needsFollowUp = followUp
          committed = true
          break
        } catch SQLiteStoreError.staleRevision {
          continue
        }
      }
      guard committed else {
        throw Failure("编辑并发频繁，请稍后重试同步（本机数据已保留）")
      }

      evidence = d.oldHistoryAuditComplete ? .oldHistoryAuditComplete : .visibleHistoryChecked
      phase = needsFollowUp ? .pendingUpload : .idle
      status =
        needsFollowUp
        ? "已核对可见历史，检查期间的新修改待上传"
        : (d.oldHistoryAuditComplete
          ? "已核对可见历史 · 旧历史审计已完成"
          : "已核对本轮可见的 WebDAV 历史（其他设备接收状态未知）")
      if needsFollowUp { auto("edit") }
      return
    }

    // ROTATE or PUBLISH: persist candidate + capture BEFORE any network write!
    d.pending = planText
    d.pendingCapture = DAVCapture(
      capturedLocal: currentBook.state, capturedRevision: currentBook.localRevision)
    _ = try updateWorkspace(id: workspaceId) { $0.dav = d }

    let rotated = try await executePendingPublication()
    if rotated {
      // One follow-up pass to publish local changes on the newly activated epoch.
      if let refreshed = try db.loadWorkspace(id: workspaceId)?.dav {
        try await davSync(refreshed, workspaceId: workspaceId, auditObjects: 0)
      }
    }
  }
}

extension Store {
  func listen() async {
    guard book.mode == "协同服务器", let s = book.server,
      let http = try? HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP),
      let token = try? Vault.read(s.secret),
      var c = URLComponents(
        url: http.base.appendingPathComponent("api/ws"), resolvingAgainstBaseURL: false)
    else {
      wsConnected = false
      return
    }
    c.scheme = c.scheme == "https" ? "wss" : "ws"
    c.queryItems = [URLQueryItem(name: "spaceId", value: s.space)]
    guard let url = c.url else { return }
    var req = URLRequest(url: url)
    req.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
    var delay = 2
    while !Task.isCancelled && book.server?.secret == s.secret && book.mode == "协同服务器" {
      let socket = HTTP.session.webSocketTask(with: req)
      socket.resume()
      wsConnected = true
      await withTaskCancellationHandler {
        do {
          while !Task.isCancelled {
            let frame = try await socket.receive()
            guard case let .string(text) = frame, let obj = try? json(text),
              obj.str("spaceId") == s.space
            else { continue }
            delay = 2
            if obj.num("revision") > (book.server?.revision ?? 0) { auto("push") }
          }
        } catch {
          socket.cancel(with: .goingAway, reason: nil)
        }
      } onCancel: {
        socket.cancel(with: .goingAway, reason: nil)
      }
      wsConnected = false
      try? await Task.sleep(for: .seconds(delay))
      delay = min(60, delay * 2)
    }
    wsConnected = false
  }
}
