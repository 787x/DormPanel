import Foundation

public struct SyncRunnerError: LocalizedError, Equatable, Sendable {
  public let message: String
  public var errorDescription: String? { message }
  public init(_ message: String) { self.message = message }
}

public struct V3BudgetReached: Error, LocalizedError, Equatable, Sendable {
  public let reason: String
  public var errorDescription: String? { reason }
  public init(reason: String) { self.reason = reason }
}

public final class V3RoundBudget {
  public let maxCalls: Int
  public let maxBytes: Int
  public let maxSeconds: TimeInterval
  public let start: Date
  public private(set) var calls = 0
  public private(set) var bytes = 0

  public init(
    maxCalls: Int = 512,
    maxBytes: Int = 64 * 1024 * 1024,
    maxSeconds: TimeInterval = 90,
    start: Date = Date()
  ) {
    self.maxCalls = maxCalls
    self.maxBytes = maxBytes
    self.maxSeconds = maxSeconds
    self.start = start
  }

  public func chargeCall() throws {
    calls += 1
    if calls > maxCalls {
      throw V3BudgetReached(reason: "本轮请求次数达到 \(maxCalls) 次上限，已保存进度")
    }
    if Date().timeIntervalSince(start) >= maxSeconds {
      throw V3BudgetReached(reason: "本轮耗时达到 \(Int(maxSeconds)) 秒上限，已保存进度")
    }
  }

  public func chargeBytes(_ delta: Int) throws {
    bytes += delta
    if bytes > maxBytes {
      throw V3BudgetReached(reason: "本轮传输字节达到 \(maxBytes / (1024 * 1024)) MiB 上限，已保存进度")
    }
  }
}

public struct DAVTransportResponse: Sendable {
  public let data: Data
  public let statusCode: Int

  public init(data: Data, statusCode: Int) {
    self.data = data
    self.statusCode = statusCode
  }
}

public protocol DAVTransport {
  func request(path: String, method: String, data: Data?, allow: [Int]) async throws
    -> DAVTransportResponse
  func propfind(dir: String) async throws -> [(name: String, isDir: Bool)]
}

public protocol ServerTransport {
  func api(path: String, body: [String: Any]?, queryItems: [URLQueryItem]?) async throws
    -> [String: Any]
}

public typealias DomainRunner = (String, String, [String: Any]) async throws -> String

public struct SyncRunResult: Equatable, Sendable {
  public let phase: SyncPhase
  public let evidence: SyncEvidenceLevel
  public let status: String
  public let needsFollowUpSync: Bool
  public let rotated: Bool

  public init(
    phase: SyncPhase,
    evidence: SyncEvidenceLevel,
    status: String,
    needsFollowUpSync: Bool = false,
    rotated: Bool = false
  ) {
    self.phase = phase
    self.evidence = evidence
    self.status = status
    self.needsFollowUpSync = needsFollowUpSync
    self.rotated = rotated
  }
}
