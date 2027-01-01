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

private struct URLSessionDAVTransport: DAVTransport {
  let http: HTTP
  let root: String

  func request(path: String, method: String, data: Data?, allow: [Int]) async throws
    -> DAVTransportResponse
  {
    let (bytes, code) = try await http.request(root + path, method, data: data, allow: allow)
    return DAVTransportResponse(data: bytes, statusCode: code)
  }

  func propfind(dir: String) async throws -> [(name: String, isDir: Bool)] {
    let xml = Data("<propfind xmlns=\"DAV:\"><prop><resourcetype/></prop></propfind>".utf8)
    let (bytes, _) = try await http.request(root + dir, "PROPFIND", data: xml, allow: [207])
    return try Listing().read(bytes, at: http.base.appendingPathComponent(root + dir))
  }
}

private struct URLSessionServerTransport: ServerTransport {
  let http: HTTP

  func api(path: String, body: [String: Any]?, queryItems: [URLQueryItem]?) async throws
    -> [String: Any]
  {
    try await http.api(path, body, queryItems: queryItems)
  }
}

extension Store {
  func sync(workspaceId: UUID? = nil) async {
    loadIfAvailable()
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      !busy
    else { return }
    let targetBook: Book
    if let workspaceId {
      guard let matched = library.books.first(where: { $0.id == workspaceId }) else { return }
      targetBook = matched
    } else {
      targetBook = book
    }
    guard targetBook.mode != "本机" else { return }
    let isCurrent = targetBook.id == book.id
    if isCurrent && conflict != nil { return }
    if !isCurrent, let db = sqlite, (try? db.activeConflict(workspaceId: targetBook.id.uuidString)) != nil {
      return
    }
    if !isOnline {
      if isCurrent {
        phase = .offline
        status = "当前离线 · 本机数据已保留"
      }
      return
    }
    let targetWorkspaceId = targetBook.id
    let targetMode = targetBook.mode
    let targetServer = targetBook.server
    let targetDav = targetBook.dav

    busy = true
    if isCurrent {
      phase = .syncing
      lastDiagnostic = nil
      status = "正在检查共享数据…"
    }
    defer { busy = false }

    do {
      let result: SyncRunResult
      if targetMode == "协同服务器", let s = targetServer {
        result = try await serverSync(s, workspaceId: targetWorkspaceId)
      } else if let d = targetDav {
        result = try await davSync(d, workspaceId: targetWorkspaceId, auditObjects: 0)
      } else {
        throw Failure("未配置连接")
      }
      if targetWorkspaceId == book.id {
        phase = result.phase
        evidence = result.evidence
        status = result.status
      }
      if result.needsFollowUpSync && targetWorkspaceId == book.id {
        auto("edit")
      }
    } catch let budget as V3BudgetReached {
      if targetWorkspaceId == book.id {
        phase = .partialBudget
        status = budget.reason
      }
      logSync(workspaceId: targetWorkspaceId, mode: targetMode, phase: "budget", detail: budget.reason)
    } catch {
      let diag = NetworkDiagnostic.diagnose(error: error)
      if targetWorkspaceId == book.id {
        lastDiagnostic = diag
        phase = .error
        status = "本机数据保留 · " + error.localizedDescription
      }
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
    evidence = .localOnly
    status = "正在审计历史对象完整性…"
    defer { busy = false }
    do {
      let result = try await davSync(d, workspaceId: targetWorkspaceId, auditObjects: 16)
      if targetWorkspaceId == book.id {
        phase = result.phase
        evidence = result.evidence
        status = result.status
      }
    } catch let budget as V3BudgetReached {
      phase = .partialBudget
      status = budget.reason
    } catch {
      lastDiagnostic = NetworkDiagnostic.diagnose(error: error)
      phase = .error
      status = "历史审计中止 · " + error.localizedDescription
    }
  }

  private func serverSync(_ binding: Server, workspaceId: UUID) async throws -> SyncRunResult {
    guard let db = sqlite else { throw Failure("本机数据库未就绪") }
    let http = try HTTP(
      binding.url, "Bearer " + Vault.read(binding.secret),
      allowInsecureHTTP: binding.allowInsecureHTTP)
    let runner = ServerSyncRunner(
      store: db,
      workspaceId: workspaceId,
      transport: URLSessionServerTransport(http: http),
      runDomain: domain.run,
      onWorkspaceUpdated: { [weak self] in self?.reloadFromSQLite() },
      onLog: { [weak self] phase, detail in
        self?.logSync(workspaceId: workspaceId, mode: "协同服务器", phase: phase, detail: detail)
      }
    )
    return try await runner.run(binding: binding)
  }

  func davSync(_ binding: DAV, workspaceId: UUID, auditObjects: Int) async throws -> SyncRunResult {
    guard let db = sqlite else { throw Failure("本机数据库未就绪") }
    let http = try HTTP(
      binding.url, "Basic " + Vault.read(binding.secret),
      allowInsecureHTTP: binding.allowInsecureHTTP)
    let root = binding.format == 4 ? "dormpanel-sync-v3-shared/" : "dormpanel-sync-v3/"
    let runner = DAVSyncRunner(
      store: db,
      workspaceId: workspaceId,
      transport: URLSessionDAVTransport(http: http, root: root),
      runDomain: domain.run,
      onWorkspaceUpdated: { [weak self] in self?.reloadFromSQLite() },
      onLog: { [weak self] phase, path, hash, detail in
        self?.logSync(
          workspaceId: workspaceId, mode: "WebDAV", phase: phase,
          targetPath: path, hash: hash, detail: detail)
      }
    )
    return try await runner.run(binding: binding, auditObjects: auditObjects)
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
