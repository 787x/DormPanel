import Foundation

public func canSync(ready: Bool, unlocked: Bool) -> Bool { ready && unlocked }

/// Sync evidence level — strictly distinguishes local durability, readback confirmation,
/// active history observation, old-history audit, and unknown peer delivery.
public enum SyncEvidenceLevel: String, Codable, Equatable, Sendable {
  case localOnly = "本机已保存"
  case pendingCandidate = "候选待确认"
  case remoteReadbackConfirmed = "远端回读已确认"
  case visibleHistoryChecked = "已检查可见历史"
  case oldHistoryAuditComplete = "旧历史审计完成"
  case serverConfirmed = "服务器已确认版本"
  case otherDevicesUnknown = "其他设备接收状态未知"
}

public enum SyncPhase: String, Codable, Equatable, Sendable {
  case idle = "已就绪"
  case offline = "离线（本机可用）"
  case syncing = "同步中"
  case pendingUpload = "有本机修改待上传"
  case pendingReceipt = "候选回执待确认"
  case conflict = "存在冲突待处理"
  case partialBudget = "分轮推进中（进度已保存）"
  case error = "同步失败（本机数据已保留）"
}

public struct Server: Codable, Equatable, Identifiable, Sendable {
  public var id: UUID
  public var label: String
  public var url: String
  public var space: String
  public var spaceName: String
  public var secret: String
  public var revision: Int
  public var acknowledged: String?
  public var pending: Capture?
  public var allowInsecureHTTP: Bool
  public var lastSyncAt: Date?
  public var lastError: String?
  public var username: String?

  public init(
    url: String,
    space: String,
    secret: String,
    id: UUID = UUID(),
    label: String = "",
    spaceName: String = "",
    allowInsecureHTTP: Bool = false,
    username: String? = nil
  ) {
    self.id = id
    self.label = label
    self.url = url
    self.space = space
    self.spaceName = spaceName
    self.secret = secret
    self.revision = 0
    self.acknowledged = nil
    self.pending = nil
    self.allowInsecureHTTP = allowInsecureHTTP
    self.lastSyncAt = nil
    self.lastError = nil
    self.username = username
  }

  private enum CodingKeys: String, CodingKey {
    case id, label, url, space, spaceName, secret, revision, acknowledged, pending
    case allowInsecureHTTP, lastSyncAt, lastError, username
  }

  public init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decodeIfPresent(UUID.self, forKey: .id) ?? UUID()
    label = try c.decodeIfPresent(String.self, forKey: .label) ?? ""
    url = try c.decode(String.self, forKey: .url)
    space = try c.decode(String.self, forKey: .space)
    spaceName = try c.decodeIfPresent(String.self, forKey: .spaceName) ?? ""
    secret = try c.decode(String.self, forKey: .secret)
    revision = try c.decodeIfPresent(Int.self, forKey: .revision) ?? 0
    acknowledged = try c.decodeIfPresent(String.self, forKey: .acknowledged)
    pending = try c.decodeIfPresent(Capture.self, forKey: .pending)
    allowInsecureHTTP = try c.decodeIfPresent(Bool.self, forKey: .allowInsecureHTTP) ?? false
    lastSyncAt = try c.decodeIfPresent(Date.self, forKey: .lastSyncAt)
    lastError = try c.decodeIfPresent(String.self, forKey: .lastError)
    username = try c.decodeIfPresent(String.self, forKey: .username)
  }

  public mutating func renew(spaces: [String], save: () throws -> String) rethrows -> Bool {
    guard spaces.contains(space) else { return false }
    secret = try save()
    lastError = nil
    return true
  }
}

/// Captures local snapshot & revision before a WebDAV publish so edits made while uploading
/// can be replayed deterministically once readback confirms the published candidate.
public struct DAVCapture: Codable, Equatable, Sendable {
  public let capturedLocal: String
  public let capturedRevision: Int
  public let createdAt: Date

  public init(capturedLocal: String, capturedRevision: Int, createdAt: Date = Date()) {
    self.capturedLocal = capturedLocal
    self.capturedRevision = capturedRevision
    self.createdAt = createdAt
  }
}

public struct DAV: Codable, Equatable, Identifiable, Sendable {
  public var id: UUID
  public var label: String
  public var url: String
  public var secret: String
  public var format: Int
  public var writer: String
  public var datasetId: String?
  public var descriptorPath: String?
  public var descriptorHash: String?
  public var baseline: String?
  public var baselinePath: String?
  public var activeEpoch: String?
  public var pending: String?
  public var pendingCapture: DAVCapture?
  public var attempted: String?
  private var attempts: Set<String>?
  public var create: Bool
  public var allowInsecureHTTP: Bool
  public var lastSyncAt: Date?
  public var lastError: String?
  public var oldHistoryAuditComplete: Bool
  public var convergenceRotations: Int
  public var syncedLocalRevision: Int?
  public var settledRevision: Int?
  public var settledTips: [String]?

  public init(
    url: String,
    secret: String,
    format: Int,
    create: Bool,
    id: UUID = UUID(),
    label: String = "",
    allowInsecureHTTP: Bool = false
  ) {
    self.id = id
    self.label = label
    self.url = url
    self.secret = secret
    self.format = format
    self.writer = UUID().uuidString.lowercased()
    self.create = create
    self.allowInsecureHTTP = allowInsecureHTTP
    self.oldHistoryAuditComplete = false
    self.convergenceRotations = 0
    self.syncedLocalRevision = nil
    self.settledRevision = nil
    self.settledTips = nil
  }

  private enum CodingKeys: String, CodingKey {
    case id, label, url, secret, format, writer, datasetId, descriptorPath, descriptorHash
    case baseline, baselinePath, activeEpoch, pending, pendingCapture, attempted, attempts
    case create, allowInsecureHTTP, lastSyncAt, lastError, oldHistoryAuditComplete
    case convergenceRotations, syncedLocalRevision, settledRevision, settledTips
  }

  public init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decodeIfPresent(UUID.self, forKey: .id) ?? UUID()
    label = try c.decodeIfPresent(String.self, forKey: .label) ?? ""
    url = try c.decode(String.self, forKey: .url)
    secret = try c.decode(String.self, forKey: .secret)
    format = try c.decode(Int.self, forKey: .format)
    writer = try c.decodeIfPresent(String.self, forKey: .writer) ?? UUID().uuidString.lowercased()
    datasetId = try c.decodeIfPresent(String.self, forKey: .datasetId)
    descriptorPath = try c.decodeIfPresent(String.self, forKey: .descriptorPath)
    descriptorHash = try c.decodeIfPresent(String.self, forKey: .descriptorHash)
    baseline = try c.decodeIfPresent(String.self, forKey: .baseline)
    baselinePath = try c.decodeIfPresent(String.self, forKey: .baselinePath)
    activeEpoch = try c.decodeIfPresent(String.self, forKey: .activeEpoch)
    pending = try c.decodeIfPresent(String.self, forKey: .pending)
    pendingCapture = try c.decodeIfPresent(DAVCapture.self, forKey: .pendingCapture)
    attempted = try c.decodeIfPresent(String.self, forKey: .attempted)
    attempts = try c.decodeIfPresent(Set<String>.self, forKey: .attempts)
    create = try c.decodeIfPresent(Bool.self, forKey: .create) ?? false
    allowInsecureHTTP = try c.decodeIfPresent(Bool.self, forKey: .allowInsecureHTTP) ?? false
    lastSyncAt = try c.decodeIfPresent(Date.self, forKey: .lastSyncAt)
    lastError = try c.decodeIfPresent(String.self, forKey: .lastError)
    oldHistoryAuditComplete = try c.decodeIfPresent(Bool.self, forKey: .oldHistoryAuditComplete) ?? false
    convergenceRotations = try c.decodeIfPresent(Int.self, forKey: .convergenceRotations) ?? 0
    syncedLocalRevision = try c.decodeIfPresent(Int.self, forKey: .syncedLocalRevision)
    settledRevision = try c.decodeIfPresent(Int.self, forKey: .settledRevision)
    settledTips = try c.decodeIfPresent([String].self, forKey: .settledTips)
  }

  public var attemptedPaths: Set<String> {
    var result = attempts ?? []
    if let attempted { result.insert(attempted) }
    return result
  }

  public func canCreate(_ path: String) -> Bool {
    attempted != path && attempts?.contains(path) != true
  }

  public mutating func mark(_ path: String) {
    attempts = (attempts ?? []).union([path])
  }

  public mutating func reject(_ path: String) {
    attempts?.remove(path)
    if attempted == path { attempted = nil }
  }

  public mutating func finishRotation() {
    pending = nil
    pendingCapture = nil
    attempted = nil
    attempts = nil
  }

  /// Explicitly quarantines an unconfirmable pending candidate while preserving `attempts`
  /// so previously attempted immutable paths can never be blind-retried with PUT.
  public mutating func quarantinePending() {
    pending = nil
    pendingCapture = nil
    lastError = "已隔离未确认的旧候选路径（历史路径已保留防重传），可重新检查同步"
  }

  public mutating func finish() {
    pending = nil
    pendingCapture = nil
    attempted = nil
    attempts = nil
    convergenceRotations = 0
  }

  public static let refusals = [400, 401, 403, 404, 405, 409, 411, 413, 415, 423, 429, 507]
  public static func rejected(_ code: Int) -> Bool { refusals.contains(code) }
  public static func notSent(_ code: URLError.Code) -> Bool {
    [
      .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed, .notConnectedToInternet,
      .appTransportSecurityRequiresSecureConnection, .badURL, .unsupportedURL,
    ].contains(code)
  }
}

public struct WorkspaceDisplayPrefs: Codable, Equatable, Sendable {
  public var startHour: Int
  public var endHour: Int
  public var fontSize: Double
  public var gap: Double
  public var radius: Double
  public var zoom: Double
  public var labels: Bool
  public var teacher: Bool
  public var times: Bool
  public var countdown: Bool

  public init(
    startHour: Int = 8,
    endHour: Int = 22,
    fontSize: Double = 11.0,
    gap: Double = 2.0,
    radius: Double = 6.0,
    zoom: Double = 1.25,
    labels: Bool = true,
    teacher: Bool = true,
    times: Bool = true,
    countdown: Bool = true
  ) {
    self.startHour = startHour
    self.endHour = endHour
    self.fontSize = fontSize
    self.gap = gap
    self.radius = radius
    self.zoom = zoom
    self.labels = labels
    self.teacher = teacher
    self.times = times
    self.countdown = countdown
  }

  public static let defaults = WorkspaceDisplayPrefs()
}

public struct WorkspaceDeletionImpact: Equatable, Sendable {
  public let workspaceId: UUID
  public let name: String
  public let mode: String
  public let hasUnsyncedLocalChanges: Bool
  public let hasPendingReceipt: Bool
  public let hasActiveConflict: Bool
  public let savedConnectionCount: Int
  public let willDeleteRemoteShare: Bool

  public init(
    workspaceId: UUID,
    name: String,
    mode: String,
    hasUnsyncedLocalChanges: Bool,
    hasPendingReceipt: Bool,
    hasActiveConflict: Bool,
    savedConnectionCount: Int
  ) {
    self.workspaceId = workspaceId
    self.name = name
    self.mode = mode
    self.hasUnsyncedLocalChanges = hasUnsyncedLocalChanges
    self.hasPendingReceipt = hasPendingReceipt
    self.hasActiveConflict = hasActiveConflict
    self.savedConnectionCount = savedConnectionCount
    self.willDeleteRemoteShare = false
  }
}

public struct WorkspaceBook: Codable, Equatable, Identifiable, Sendable {
  public var id: UUID
  public var name: String
  public var state: String
  public var localRevision: Int
  public var mode: String
  public var server: Server?
  public var dav: DAV?
  public var savedServers: [Server]
  public var savedDavs: [DAV]
  public var days: Int
  public var periods: Bool
  public var term: String
  public var displayPrefs: WorkspaceDisplayPrefs
  public var updatedAt: Date
  public var lastOpenedAt: Date
  public var isDefaultLaunch: Bool

  public init(
    id: UUID = UUID(),
    name: String = "我的课表",
    state: String = "{}",
    localRevision: Int = 0,
    mode: String = "本机",
    server: Server? = nil,
    dav: DAV? = nil,
    savedServers: [Server] = [],
    savedDavs: [DAV] = [],
    days: Int = 0,
    periods: Bool = false,
    term: String = "",
    displayPrefs: WorkspaceDisplayPrefs = .defaults,
    updatedAt: Date = Date(),
    lastOpenedAt: Date = Date(),
    isDefaultLaunch: Bool = false
  ) {
    self.id = id
    self.name = name
    self.state = state
    self.localRevision = localRevision
    self.mode = mode
    self.server = server
    self.dav = dav
    self.savedServers = savedServers
    self.savedDavs = savedDavs
    self.days = days
    self.periods = periods
    self.term = term
    self.displayPrefs = displayPrefs
    self.updatedAt = updatedAt
    self.lastOpenedAt = lastOpenedAt
    self.isDefaultLaunch = isDefaultLaunch
  }

  private enum CodingKeys: String, CodingKey {
    case id, name, state, localRevision, mode, server, dav, savedServers, savedDavs
    case days, periods, term, displayPrefs, updatedAt, lastOpenedAt, isDefaultLaunch
  }

  public init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decodeIfPresent(UUID.self, forKey: .id) ?? UUID()
    name = try c.decodeIfPresent(String.self, forKey: .name) ?? "我的课表"
    state = try c.decodeIfPresent(String.self, forKey: .state) ?? "{}"
    localRevision = try c.decodeIfPresent(Int.self, forKey: .localRevision) ?? 0
    mode = try c.decodeIfPresent(String.self, forKey: .mode) ?? "本机"
    server = try c.decodeIfPresent(Server.self, forKey: .server)
    dav = try c.decodeIfPresent(DAV.self, forKey: .dav)
    var servers = try c.decodeIfPresent([Server].self, forKey: .savedServers) ?? []
    if let s = server, !servers.contains(where: { $0.id == s.id }) { servers.append(s) }
    savedServers = servers
    var davs = try c.decodeIfPresent([DAV].self, forKey: .savedDavs) ?? []
    if let d = dav, !davs.contains(where: { $0.id == d.id }) { davs.append(d) }
    savedDavs = davs
    days = try c.decodeIfPresent(Int.self, forKey: .days) ?? 0
    periods = try c.decodeIfPresent(Bool.self, forKey: .periods) ?? false
    term = try c.decodeIfPresent(String.self, forKey: .term) ?? ""
    displayPrefs = try c.decodeIfPresent(WorkspaceDisplayPrefs.self, forKey: .displayPrefs) ?? .defaults
    let updated = try c.decodeIfPresent(Date.self, forKey: .updatedAt) ?? Date()
    updatedAt = updated
    lastOpenedAt = try c.decodeIfPresent(Date.self, forKey: .lastOpenedAt) ?? updated
    isDefaultLaunch = try c.decodeIfPresent(Bool.self, forKey: .isDefaultLaunch) ?? false
  }

  /// Sync active server/dav changes back into savedServers/savedDavs lists.
  public mutating func syncSavedConnections() {
    if let s = server {
      if let idx = savedServers.firstIndex(where: { $0.id == s.id }) {
        savedServers[idx] = s
      } else {
        savedServers.append(s)
      }
    }
    if let d = dav {
      if let idx = savedDavs.firstIndex(where: { $0.id == d.id }) {
        savedDavs[idx] = d
      } else {
        savedDavs.append(d)
      }
    }
  }

  /// Returns a fresh independent local workspace copy stripping all sync bindings,
  /// writer identities, device tokens, and pending publish candidates.
  public func duplicatedAsLocalCopy(name newName: String) -> WorkspaceBook {
    let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
    let now = Date()
    return WorkspaceBook(
      id: UUID(),
      name: trimmed.isEmpty ? "\(self.name) · 副本" : trimmed,
      state: self.state,
      localRevision: 0,
      mode: "本机",
      server: nil,
      dav: nil,
      savedServers: [],
      savedDavs: [],
      days: self.days,
      periods: self.periods,
      term: self.term,
      displayPrefs: self.displayPrefs,
      updatedAt: now,
      lastOpenedAt: now,
      isDefaultLaunch: false
    )
  }

  /// Collects all Keychain secret references owned by this workspace.
  public var allSecretIds: [String] {
    var ids = Set<String>()
    if let s = server, !s.secret.isEmpty { ids.insert(s.secret) }
    for s in savedServers where !s.secret.isEmpty { ids.insert(s.secret) }
    if let d = dav, !d.secret.isEmpty { ids.insert(d.secret) }
    for d in savedDavs where !d.secret.isEmpty { ids.insert(d.secret) }
    return Array(ids).sorted()
  }

  public var allDavConnectionIds: [String] {
    var ids = Set<String>()
    if let d = dav { ids.insert(d.id.uuidString) }
    for d in savedDavs { ids.insert(d.id.uuidString) }
    return Array(ids).sorted()
  }
}

public struct WorkspaceLibrary: Codable, Equatable, Sendable {
  public var books: [WorkspaceBook]
  public var index: Int

  public init(books: [WorkspaceBook] = [WorkspaceBook()], index: Int = 0) {
    self.books = books
    self.index = index
  }
}
