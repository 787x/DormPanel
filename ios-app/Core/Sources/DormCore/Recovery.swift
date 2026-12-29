import Foundation

public func canSync(ready: Bool, unlocked: Bool) -> Bool { ready && unlocked }

public struct Server: Codable {
  public var url: String, space: String, secret: String
  public init(url: String, space: String, secret: String) {
    self.url = url
    self.space = space
    self.secret = secret
  }
  public mutating func renew(spaces: [String], save: () throws -> String) rethrows -> Bool {
    guard spaces.contains(space) else { return false }
    secret = try save()
    return true
  }
  public var revision = 0
  public var acknowledged: String?
  public var pending: Capture?
}
public struct DAV: Codable {
  public var url: String, secret: String, format: Int
  public init(url: String, secret: String, format: Int, create: Bool) {
    self.url = url
    self.secret = secret
    self.format = format
    self.create = create
  }
  public var writer = UUID().uuidString.lowercased()
  public var baseline: String?
  public var pending: String?
  public var attempted: String?
  private var attempts: Set<String>?
  public func canCreate(_ path: String) -> Bool {
    attempted != path && attempts?.contains(path) != true
  }
  public mutating func mark(_ path: String) {
    attempts = (attempts ?? []).union([path])
  }
  public mutating func reject(_ path: String) { attempts?.remove(path) }
  public mutating func finish() {
    pending = nil
    attempted = nil
    attempts = nil
  }
  public static let refusals = [400, 401, 403, 404, 405, 409, 411, 413, 415, 423, 429, 507]
  public static func rejected(_ code: Int) -> Bool { refusals.contains(code) }
  public static func notSent(_ code: URLError.Code) -> Bool {
    [.cannotFindHost, .cannotConnectToHost, .dnsLookupFailed, .notConnectedToInternet,
     .appTransportSecurityRequiresSecureConnection, .badURL, .unsupportedURL].contains(code)
  }
  public var create = false
}
