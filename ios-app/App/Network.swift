import DormCore
import Foundation
import Security
import UIKit

enum Vault {
  static func query(_ id: String) -> JSON {
    [
      kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "DormPanel.iOS",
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
}
final class NoRedirect: NSObject, URLSessionTaskDelegate {
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
    completionHandler: @escaping @Sendable (URLRequest?) -> Void
  ) { completionHandler(nil) }
}
struct HTTP {
  static let session = URLSession(
    configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
  let base: URL
  let auth: String
  init(_ raw: String, _ auth: String = "") throws {
    guard let url = URL(string: raw), url.host != nil, url.user == nil, url.password == nil,
      url.query == nil, url.fragment == nil,
      url.scheme == "https" || (url.scheme == "http" && url.host == "100.93.75.119")
    else { throw Failure("请使用 HTTPS 地址或内网协同服务器地址") }
    self.base = url
    self.auth = auth
  }
  func request(_ path: String, _ method: String = "GET", data: Data? = nil, allow: [Int] = [200])
    async throws -> (Data, Int)
  {
    let url = base.appendingPathComponent(path)
    var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 25)
    req.httpMethod = method
    req.httpBody = data
    if !auth.isEmpty { req.setValue(auth, forHTTPHeaderField: "Authorization") }
    if method == "POST" { req.setValue("application/json", forHTTPHeaderField: "Content-Type") }
    if method == "PROPFIND" {
      req.setValue("1", forHTTPHeaderField: "Depth")
      req.setValue("application/xml", forHTTPHeaderField: "Content-Type")
    }
    if method == "PUT" { req.setValue("*", forHTTPHeaderField: "If-None-Match") }
    let (bytes, response) = try await Self.session.data(for: req)
    guard let http = response as? HTTPURLResponse, bytes.count <= 48 * 1024 * 1024 else {
      throw Failure("响应过大或无效")
    }
    guard allow.contains(http.statusCode) else {
      let error = (try? json(String(decoding: bytes, as: UTF8.self)).str("error")) ?? ""
      throw Failure("HTTP \(http.statusCode) " + error)
    }
    return (bytes, http.statusCode)
  }
  func api(_ path: String, _ body: JSON? = nil) async throws -> JSON {
    let data = try body.map { Data(try encode($0).utf8) }
    let (bytes, _) = try await request(
      "api/" + path, body == nil ? "GET" : "POST", data: data, allow: [200, 201])
    return try json(String(decoding: bytes, as: UTF8.self))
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
      guard path == root + "/" + name, seen.insert(name).inserted,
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
extension Store {
  func sync() async {
    loadIfAvailable()
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      !busy, book.mode != "本机", conflict == nil else { return }
    busy = true
    defer { busy = false }
    status = "正在检查共享数据…"
    do {
      if book.mode == "协同服务器", let s = book.server {
        try await serverSync(s)
      } else if let d = book.dav {
        try await davSync(d)
      } else {
        throw Failure("未配置连接")
      }
    } catch { status = "本机数据保留 · " + error.localizedDescription }
  }
  private func serverSync(_ binding: Server) async throws {
    var s = binding
    let http = try HTTP(s.url, "Bearer " + Vault.read(s.secret))
    let path = "spaces/" + s.space + "/"
    let capture = s.pending ?? Capture(state: book.state, revision: s.revision)
    let answer: JSON
    if s.pending == nil && s.acknowledged == book.state {
      answer = try await http.api(path + "state")
    } else {
      let state = try json(domain.call("validate", capture.state))
      s.pending = capture
      try update { $0.server = s }
      answer = try await http.api(
        path + "sync",
        [
          "baseRevision": capture.revision, "clientMutationId": capture.id.uuidString,
          "summary": "iOS 设备同步", "state": state,
        ])
    }
    guard answer.str("spaceId") == s.space, answer.num("revision") >= s.revision,
      let remote = answer["state"] as? JSON, remote["entries"] != nil
    else { throw Failure("服务器回执异常") }
    let reply = try domain.call("validate", encode(remote))
    let local = try capture.receipt(current: book.state, response: reply) { old, now, new in
      try domain.call("replay", now, ["base": try json(old), "remote": try json(new)])
    }
    s.revision = answer.num("revision")
    s.pending = nil
    s.acknowledged = reply
    try update {
      $0.server = s
      $0.state = local
    }
    status = "服务器已确认版本 \(s.revision) " + answer.str("mergeNote")
    if local != reply { auto("edit") }
  }

  func davSync(_ binding: DAV) async throws {
    var d = binding
    let http = try HTTP(d.url, "Basic " + Vault.read(d.secret))
    let root = d.format == 4 ? "dormpanel-sync-v3-shared/" : "dormpanel-sync-v3/"
    var calls = 0
    var total = 0
    let start = Date()
    func send(_ path: String, _ method: String, _ bytes: Data? = nil, _ allow: [Int]) async throws
      -> (Data, Int)
    {
      calls += 1
      guard calls <= 512, Date().timeIntervalSince(start) < 90 else { throw Failure("本轮预算已用完") }
      try Task.checkCancellation()
      if method == "PUT" {
        guard total + (bytes?.count ?? 0) <= 64 * 1024 * 1024 else { throw Failure("超过同步字节预算") }
        d.mark(path)
        try update { $0.dav = d }
      }
      let r: (Data, Int)
      do {
        r = try await http.request(root + path, method, data: bytes, allow: allow)
      } catch let error as URLError where method == "PUT" && DAV.notSent(error.code) {
        d.reject(path)
        try update { $0.dav = d }
        throw error
      }
      if method == "PUT", DAV.rejected(r.1) {
        d.reject(path)
        try update { $0.dav = d }
        throw Failure("HTTP \(r.1) 拒绝写入，修复连接后可重试")
      }
      total += r.0.count + (bytes?.count ?? 0)
      guard total <= 64 * 1024 * 1024 else { throw Failure("超过同步字节预算") }
      return r
    }
    if d.pending == nil {
      if d.create { _ = try await send("", "MKCOL", nil, [201, 405]) }
      var files = [String: String]()
      var dirs = [""]
      while let dir = dirs.popLast() {
        let xml = Data("<propfind xmlns=\"DAV:\"><prop><resourcetype/></prop></propfind>".utf8)
        let result = try await send(dir, "PROPFIND", xml, [207])
        let children = try Listing().read(
          result.0, at: http.base.appendingPathComponent(root + dir))
        if d.create && !children.isEmpty { throw Failure("新建共享需要空目录") }
        for (name, isDir) in children {
          let path = dir + name
          if isDir {
            let depth = dir.split(separator: "/").count
            let pattern =
              depth == 0 ? "^dataset-[a-f0-9-]{36}$" : depth == 1 ? "^epochs$" : "^[0-9a-f]{2}$"
            guard depth < 18, name.range(of: pattern, options: .regularExpression) != nil else {
              throw Failure("未知 v3 目录")
            }
            dirs.append(path + "/")
          } else {
            guard name.hasSuffix(".dpv"), files.count < 481 else { throw Failure("目录过大或存在未知对象") }
            files[path] = try await send(path, "GET", nil, [200]).0.base64EncodedString()
          }
        }
      }
      var args: JSON = [
        "files": files, "writerId": d.writer, "create": d.create, "format": d.format,
      ]
      args["baseline"] = d.baseline
      let plan = try domain.call("dav", book.state, args)
      if !(try json(plan)).list("conflicts").isEmpty {
        conflict = try encode(
          [
            "args": args, "state": book.state, "book": book.id.uuidString,
            "groups": try json(plan).list("conflicts"),
          ] as JSON)
        status = "存在冲突，请在我的页面处理"
        return
      }
      d.pending = plan
      try update { $0.dav = d }
    }
    guard let pending = d.pending else { return }
    let plan = try json(pending)
    let objects = plan.list("objects")
    // Older plans stored only the last path. Earlier objects were already verified.
    if let last = d.attempted, let index = objects.firstIndex(where: { $0.str("path") == last }) {
      for object in objects.prefix(index) { d.mark(object.str("path")) }
    }
    for object in objects {
      let path = object.str("path")
      guard let data = Data(base64Encoded: object.str("bytes")) else { throw Failure("本机候选损坏") }
      if d.create || plan.list("objects").count > 1 {
        var dir = ""
        for name in path.split(separator: "/").dropLast() {
          dir += name + "/"
          _ = try await send(dir, "MKCOL", nil, [201, 405])
        }
      }
      let old = try await send(path, "GET", nil, [200, 404])
      if old.1 == 404 {
        guard d.canCreate(path) else { throw Failure("上传结果不确定，暂时无法回读。保留本机候选，禁止再次上传同一路径。") }
        _ = try await send(path, "PUT", data, [200, 201, 204, 412] + DAV.refusals)
      }
      let verified = old.1 == 200 ? old.0 : try await send(path, "GET", nil, [200]).0
      guard verified == data else {
        throw Failure("共享对象回读不一致，已停止")
      }
      if d.canCreate(path) {
        // A previous GET may have found an existing matching immutable object.
        d.mark(path)
        try update { $0.dav = d }
      }
    }
    guard var state = plan["state"] as? JSON, !plan.str("baseline").isEmpty else {
      throw Failure("同步结果无效")
    }
    if d.format == 3 { state["sharedRecords"] = try json(book.state)["sharedRecords"] ?? [] }
    let next = try domain.call("validate", encode(state))
    d.finish()
    d.baseline = plan.str("baseline")
    d.create = false
    try update {
      $0.state = next
      $0.dav = d
    }
    status = "已核对本轮可见的 WebDAV 版本"
  }
}
extension Store {
  func listen() async {
    guard book.mode == "协同服务器", let s = book.server,
      let http = try? HTTP(s.url), let token = try? Vault.read(s.secret),
      var c = URLComponents(
        url: http.base.appendingPathComponent("api/ws"), resolvingAgainstBaseURL: false)
    else { return }
    c.scheme = c.scheme == "https" ? "wss" : "ws"
    c.queryItems = [URLQueryItem(name: "spaceId", value: s.space)]
    guard let url = c.url else { return }
    var req = URLRequest(url: url)
    req.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
    var delay = 2
    while !Task.isCancelled && book.server?.secret == s.secret && book.mode == "协同服务器" {
      let socket = HTTP.session.webSocketTask(with: req)
      socket.resume()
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
        } catch { socket.cancel(with: .goingAway, reason: nil) }
      } onCancel: {
        socket.cancel(with: .goingAway, reason: nil)
      }
      try? await Task.sleep(for: .seconds(delay))
      delay = min(60, delay * 2)
    }
  }
}
