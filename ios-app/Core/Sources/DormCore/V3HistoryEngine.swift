import Foundation

public struct V3NodeRef: Codable, Equatable, Sendable {
  public let role: Int
  public let type: Int
  public let epochId: String
  public let epochNumber: Int
  public let objectId: String
  public let hash: String

  public init(
    role: Int, type: Int, epochId: String, epochNumber: Int, objectId: String, hash: String
  ) {
    self.role = role
    self.type = type
    self.epochId = epochId
    self.epochNumber = epochNumber
    self.objectId = objectId
    self.hash = hash
  }

  public func objectPath(datasetId: String) -> String {
    let prefix = "dataset-\(datasetId)/"
    let leaf: String
    if type == 1 {
      leaf = ""
    } else {
      let hex = epochId.replacingOccurrences(of: "-", with: "")
      var shards = [String]()
      var idx = hex.startIndex
      while idx < hex.endIndex {
        let next = hex.index(idx, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
        shards.append(String(hex[idx..<next]))
        idx = next
      }
      leaf = "epochs/" + shards.joined(separator: "/") + "/"
    }
    let kind: String
    switch type {
    case 1: kind = "descriptor"
    case 2: kind = "genesis"
    case 3: kind = "commit"
    case 4: kind = "transition"
    default: kind = "unknown"
    }
    return "\(prefix)\(leaf)\(kind)-\(objectId).dpv"
  }
}

public struct V3NodeMeta: Codable, Equatable, Sendable {
  public let path: String
  public let objectId: String
  public let hash: String
  public let type: Int
  public let format: Int
  public let datasetId: String
  public let epochId: String
  public let epochNumber: Int
  public let descriptorHash: String
  public let refs: [V3NodeRef]
  public let businessHash: String?
  public let size: Int
  public let root: String?
  public let depth: Int
  public let jumps: [String]

  public init(
    path: String,
    objectId: String,
    hash: String,
    type: Int,
    format: Int,
    datasetId: String,
    epochId: String,
    epochNumber: Int,
    descriptorHash: String,
    refs: [V3NodeRef],
    businessHash: String?,
    size: Int,
    root: String?,
    depth: Int,
    jumps: [String]
  ) {
    self.path = path
    self.objectId = objectId
    self.hash = hash
    self.type = type
    self.format = format
    self.datasetId = datasetId
    self.epochId = epochId
    self.epochNumber = epochNumber
    self.descriptorHash = descriptorHash
    self.refs = refs
    self.businessHash = businessHash
    self.size = size
    self.root = root
    self.depth = depth
    self.jumps = jumps
  }

  public var causalRefs: [V3NodeRef] {
    refs.filter { $0.role >= 1 && $0.role <= 3 }
  }
}

public struct V3EpochMeta: Codable, Equatable, Sendable {
  public let root: String
  public let number: Int
  public var active: Bool

  public init(root: String, number: Int, active: Bool) {
    self.root = root
    self.number = number
    self.active = active
  }
}

public struct V3AuditCursor: Codable, Equatable, Sendable {
  public var seq: Int64
  public var ceiling: Int64

  public init(seq: Int64, ceiling: Int64) {
    self.seq = seq
    self.ceiling = ceiling
  }
}

public struct V3ScanTask: Equatable, Sendable {
  public let scope: String
  public let isAudit: Bool
  public let nextLane: Int
  public let auditCursor: V3AuditCursor?
}

public enum V3IndexError: LocalizedError, Equatable {
  case duplicateObjectId(String)
  case immutableIdentityChanged(String)
  case epochCapacityExceeded(String)
  case multipleGenesis(String)
  case multipleInitialGenesis
  case missingTargetEpoch(String)
  case activationBudgetReached
  case frontierBudgetExceeded
  case unverifiedAncestor(String)
  case ambiguousCommonBaseline

  public var errorDescription: String? {
    switch self {
    case .duplicateObjectId(let id): return "对象身份重复：\(id)"
    case .immutableIdentityChanged(let path): return "对象哈希漂移，已阻止覆盖：\(path)"
    case .epochCapacityExceeded(let epoch): return "分代 \(epoch) 对象数量超过 256 上限"
    case .multipleGenesis(let epoch): return "分代 \(epoch) 存在重复创世根"
    case .multipleInitialGenesis: return "存在多个创世对象"
    case .missingTargetEpoch(let epoch): return "换代证明指向未知目标分代：\(epoch)"
    case .activationBudgetReached: return "本轮激活预算已达上限，进度已保存，请继续同步"
    case .frontierBudgetExceeded: return "并发前沿分支数量超过 64 上限"
    case .unverifiedAncestor(let path): return "缺少已验证的祖先节点：\(path)"
    case .ambiguousCommonBaseline: return "无法确定唯一共同基线"
    }
  }
}

/// Persistent incremental discovery queue, verified node index, frontier tracker, and
/// binary-lifting ancestry engine backed by SQLiteStore.
/// Mirrors fnos-app/src/v3-history.mjs semantics with zero cumulative object limit.
public final class V3IndexEngine {
  public let store: SQLiteStore
  public let connId: String
  private let encoder = JSONEncoder()
  private let decoder = JSONDecoder()

  public init(store: SQLiteStore, connId: String) {
    self.store = store
    self.connId = connId
  }

  private func encodeJSON<T: Encodable>(_ value: T) throws -> String {
    String(decoding: try encoder.encode(value), as: UTF8.self)
  }

  private func decodeJSON<T: Decodable>(_ raw: String, as type: T.Type) throws -> T {
    try decoder.decode(type, from: Data(raw.utf8))
  }

  // MARK: - Discovery Queue

  public func ensureRootScope(_ scope: String) throws {
    if try store.indexGet(connId: connId, ns: "scope", key: scope) == nil {
      try store.inTransaction {
        let payload = try encodeJSON(["path": scope])
        try store.indexPut(connId: connId, ns: "scope", key: scope, valueJson: payload)
        try store.indexPut(connId: connId, ns: "scan", key: scope, valueJson: payload)
      }
    }
  }

  /// Maximum valid directory depth for a V3 dataset:
  /// `dataset-<uuid>/` (1) -> `epochs/` (2) -> 16 two-hex-char shards (3..18).
  public static let maxScopeDepth = 18

  /// Validates a directory entry returned by WebDAV PROPFIND for a given `scope`.
  /// Returns the normalized relative child path to record, or `nil` if non-.dpv file should be ignored.
  /// Throws if a directory appears at or beyond leaf depth (18) or violates v3 directory naming.
  public static func validateDirectoryEntry(
    scope: String, name: String, isDir: Bool
  ) throws -> String? {
    let depth = scope.split(separator: "/").count
    guard depth >= 1 && depth <= maxScopeDepth else {
      throw V3IndexError.unverifiedAncestor("目录层级越界：\(scope)")
    }
    if isDir {
      guard depth < maxScopeDepth else {
        throw V3IndexError.unverifiedAncestor("分代叶子目录不允许包含子目录：\(name)")
      }
      let pattern = depth == 1 ? "^epochs$" : "^[0-9a-f]{2}$"
      guard name.range(of: pattern, options: .regularExpression) != nil else {
        throw V3IndexError.unverifiedAncestor("未知 v3 目录：\(name)")
      }
      return scope + name + "/"
    } else {
      guard name.hasSuffix(".dpv") else { return nil }
      return scope + name
    }
  }

  /// Picks the next scope to scan, alternating between newly discovered directories (`scan`)
  /// and periodic audit of previously discovered directories (`scope`).
  public func nextScanTask(includeAudit: Bool = true) throws -> V3ScanTask? {
    let pending = try store.indexPage(connId: connId, ns: "scan", afterSeq: 0, limit: 1)
    let laneRaw = try store.indexGet(connId: connId, ns: "control", key: "discoveryLane")
    let lane = (laneRaw.flatMap { try? decodeJSON($0, as: [String: Int].self)["value"] }) ?? 0

    if !includeAudit {
      if let p = pending.first {
        return V3ScanTask(scope: p.key, isAudit: false, nextLane: 1 - lane, auditCursor: nil)
      }
      return nil
    }

    var cursor: V3AuditCursor
    if let raw = try store.indexGet(connId: connId, ns: "control", key: "scopeAudit"),
      let decoded = try? decodeJSON(raw, as: V3AuditCursor.self)
    {
      cursor = decoded
    } else {
      cursor = V3AuditCursor(seq: 0, ceiling: try store.indexLastSeq(connId: connId, ns: "scope"))
    }

    var auditRow = try store.indexPage(
      connId: connId, ns: "scope", afterSeq: cursor.seq, limit: 1, ceiling: cursor.ceiling
    ).first
    if auditRow == nil {
      let ceiling = try store.indexLastSeq(connId: connId, ns: "scope")
      cursor = V3AuditCursor(seq: 0, ceiling: ceiling)
      auditRow = try store.indexPage(
        connId: connId, ns: "scope", afterSeq: 0, limit: 1, ceiling: ceiling
      ).first
    }

    if let p = pending.first, lane == 0 || auditRow == nil {
      return V3ScanTask(scope: p.key, isAudit: false, nextLane: 1 - lane, auditCursor: nil)
    }
    if let a = auditRow {
      return V3ScanTask(
        scope: a.key,
        isAudit: true,
        nextLane: 1 - lane,
        auditCursor: V3AuditCursor(seq: a.seq, ceiling: cursor.ceiling)
      )
    }
    return nil
  }

  /// Atomically records observed children of `scope`.
  /// Missing children in a listing NEVER delete previously observed witnesses or cached objects.
  public func observe(scope: String, children: [String], task: V3ScanTask? = nil) throws {
    try store.inTransaction {
      for child in children {
        if child.hasSuffix("/") {
          if try store.indexGet(connId: connId, ns: "scope", key: child) == nil {
            let p = try encodeJSON(["path": child])
            try store.indexPut(connId: connId, ns: "scope", key: child, valueJson: p)
            try store.indexPut(connId: connId, ns: "scan", key: child, valueJson: p)
          }
        } else {
          if try store.indexGet(connId: connId, ns: "observed", key: child) == nil {
            let p = try encodeJSON(["path": child])
            try store.indexPut(connId: connId, ns: "observed", key: child, valueJson: p)
            if try store.indexGet(connId: connId, ns: "node", key: child) == nil {
              try store.indexPut(connId: connId, ns: "todo", key: child, valueJson: p)
            }
          }
        }
      }
      try store.indexPut(
        connId: connId, ns: "listing", key: scope, valueJson: try encodeJSON(children))
      try store.indexRemove(connId: connId, ns: "scan", key: scope)
      try store.indexRemove(connId: connId, ns: "error", key: scope)
      if try store.indexPage(connId: connId, ns: "scan", afterSeq: 0, limit: 1).isEmpty {
        try store.indexPut(
          connId: connId, ns: "control", key: "initialComplete",
          valueJson: try encodeJSON(["value": true]))
      }
      if let task {
        try store.indexPut(
          connId: connId, ns: "control", key: "discoveryLane",
          valueJson: try encodeJSON(["value": task.nextLane]))
        if let cursor = task.auditCursor {
          try store.indexPut(
            connId: connId, ns: "control", key: "scopeAudit", valueJson: try encodeJSON(cursor))
        }
      }
    }
  }

  public func recordObservedError(key: String, reason: String) throws {
    try store.indexPut(
      connId: connId, ns: "error", key: key,
      valueJson: try encodeJSON(["reason": String(reason.prefix(512))]))
  }

  public func nextTodoPaths(limit: Int = 32) throws -> [String] {
    try store.indexPage(connId: connId, ns: "todo", afterSeq: 0, limit: limit).map(\.key)
  }

  public func isInitialScanComplete() throws -> Bool {
    guard let raw = try store.indexGet(connId: connId, ns: "control", key: "initialComplete") else {
      return false
    }
    return (try? decodeJSON(raw, as: [String: Bool].self)["value"]) == true
  }

  // MARK: - Verified Node Index & Frontier

  public func node(_ path: String) throws -> V3NodeMeta? {
    guard let raw = try store.indexGet(connId: connId, ns: "node", key: path) else { return nil }
    return try decodeJSON(raw, as: V3NodeMeta.self)
  }

  public func epochMemberCount(_ epochId: String) throws -> Int {
    try store.indexCount(connId: connId, ns: "members:\(epochId)")
  }

  public func computePrimaryJumps(primaryPath: String?) throws -> [String] {
    guard let primaryPath else { return [] }
    var jumps = [primaryPath]
    var idx = 0
    while idx < jumps.count {
      guard let prev = try node(jumps[idx]), idx < prev.jumps.count else { break }
      jumps.append(prev.jumps[idx])
      idx += 1
    }
    return jumps
  }

  public func recordVerifiedNode(_ meta: V3NodeMeta, rawBytes: Data) throws {
    try store.inTransaction {
      let cached = CachedV3Object(
        path: meta.path,
        objectId: meta.objectId,
        hash: meta.hash,
        type: meta.type,
        epochId: meta.epochId,
        epochNumber: meta.epochNumber,
        descriptorHash: meta.descriptorHash,
        businessHash: meta.businessHash,
        rawBytes: rawBytes
      )
      try store.putV3Object(connId: connId, object: cached)

      if let idRaw = try store.indexGet(connId: connId, ns: "identity", key: meta.objectId),
        let existing = try? decodeJSON(idRaw, as: [String: String].self),
        existing["path"] != meta.path
      {
        throw V3IndexError.duplicateObjectId(meta.objectId)
      }
      if let oldNode = try node(meta.path) {
        if oldNode.hash != meta.hash {
          throw V3IndexError.immutableIdentityChanged(meta.path)
        }
        try store.indexRemove(connId: connId, ns: "todo", key: meta.path)
        try store.indexRemove(connId: connId, ns: "error", key: meta.path)
        return
      }

      if meta.type != 1 {
        let count = try epochMemberCount(meta.epochId)
        if count >= 256 {
          throw V3IndexError.epochCapacityExceeded(meta.epochId)
        }
      }

      if meta.type == 2 {
        if let existingRaw = try store.indexGet(connId: connId, ns: "epoch", key: meta.epochId),
          let existingEpoch = try? decodeJSON(existingRaw, as: V3EpochMeta.self)
        {
          if existingEpoch.root != meta.path {
            throw V3IndexError.multipleGenesis(meta.epochId)
          }
        } else {
          if meta.epochNumber == 1 {
            if let initRaw = try store.indexGet(connId: connId, ns: "control", key: "initial"),
              let existingInit = try? decodeJSON(initRaw, as: [String: String].self),
              existingInit["path"] != meta.path
            {
              throw V3IndexError.multipleInitialGenesis
            }
            try store.indexPut(
              connId: connId, ns: "control", key: "initial",
              valueJson: try encodeJSON(["path": meta.path]))
          }
          let epoch = V3EpochMeta(
            root: meta.path, number: meta.epochNumber, active: meta.epochNumber == 1)
          try store.indexPut(
            connId: connId, ns: "epoch", key: meta.epochId, valueJson: try encodeJSON(epoch))
        }
      }

      try store.indexPut(
        connId: connId, ns: "identity", key: meta.objectId,
        valueJson: try encodeJSON(["path": meta.path, "hash": meta.hash]))
      try store.indexPut(
        connId: connId, ns: "node", key: meta.path, valueJson: try encodeJSON(meta))
      try store.indexRemove(connId: connId, ns: "todo", key: meta.path)
      try store.indexRemove(connId: connId, ns: "error", key: meta.path)

      if meta.type != 1 {
        let pathPayload = try encodeJSON(["path": meta.path])
        try store.indexPut(
          connId: connId, ns: "members:\(meta.epochId)", key: meta.path, valueJson: pathPayload)
        if let epochRaw = try store.indexGet(connId: connId, ns: "epoch", key: meta.epochId),
          let epoch = try? decodeJSON(epochRaw, as: V3EpochMeta.self),
          epoch.active
        {
          try store.indexPut(
            connId: connId, ns: "activate", key: meta.path, valueJson: pathPayload)
        }
      }
    }
  }

  public func drainActivation(maxSteps: Int = 256) throws {
    for _ in 0..<maxSteps {
      guard let task = try store.indexPage(connId: connId, ns: "activate", afterSeq: 0, limit: 1).first
      else {
        return
      }
      guard let n = try node(task.key) else {
        throw V3IndexError.unverifiedAncestor(task.key)
      }
      try store.inTransaction {
        if n.type == 2 || n.type == 3 {
          if try store.indexGet(connId: connId, ns: "covered", key: task.key) == nil {
            try store.indexPut(
              connId: connId, ns: "frontier", key: task.key,
              valueJson: try encodeJSON(["path": task.key]))
          }
          for r in n.causalRefs {
            let p = r.objectPath(datasetId: n.datasetId)
            try store.indexPut(
              connId: connId, ns: "covered", key: p, valueJson: try encodeJSON(["by": task.key]))
            try store.indexRemove(connId: connId, ns: "frontier", key: p)
          }
        } else if n.type == 4 {
          if let targetRef = n.refs.first(where: { $0.role == 5 }) {
            guard
              let epochRaw = try store.indexGet(connId: connId, ns: "epoch", key: targetRef.epochId),
              var epoch = try? decodeJSON(epochRaw, as: V3EpochMeta.self)
            else {
              throw V3IndexError.missingTargetEpoch(targetRef.epochId)
            }
            if !epoch.active {
              epoch.active = true
              try store.indexPut(
                connId: connId, ns: "epoch", key: targetRef.epochId,
                valueJson: try encodeJSON(epoch))
              let members = try store.indexPage(
                connId: connId, ns: "members:\(targetRef.epochId)", afterSeq: 0, limit: 256)
              for row in members {
                try store.indexPut(
                  connId: connId, ns: "activate", key: row.key,
                  valueJson: try encodeJSON(["path": row.key]))
              }
            }
          }
        }
        try store.indexRemove(connId: connId, ns: "activate", key: task.key)
      }
    }
    if !(try store.indexPage(connId: connId, ns: "activate", afterSeq: 0, limit: 1).isEmpty) {
      throw V3IndexError.activationBudgetReached
    }
  }

  public func tips() throws -> [String] {
    try drainActivation()
    let rows = try store.indexPage(connId: connId, ns: "frontier", afterSeq: 0, limit: 65)
    guard rows.count <= 64 else { throw V3IndexError.frontierBudgetExceeded }
    return rows.map(\.key).sorted()
  }

  public func activeEpochs() throws -> [String] {
    let currentTips = try tips()
    var seen = Set<String>()
    var ordered = [String]()
    for p in currentTips {
      if let n = try node(p), seen.insert(n.epochId).inserted {
        ordered.append(n.epochId)
      }
    }
    return ordered
  }

  // MARK: - Ancestry & Common Baseline

  public func primaryAncestor(_ a: String, _ b: String) throws -> Bool {
    guard let left = try node(a), let right = try node(b) else {
      throw V3IndexError.unverifiedAncestor(a)
    }
    if left.depth > right.depth { return false }
    var distance = right.depth - left.depth
    var path = b
    var bit = 0
    while distance > 0 {
      if distance % 2 == 1 {
        guard let cur = try node(path), bit < cur.jumps.count else { return false }
        path = cur.jumps[bit]
      }
      distance /= 2
      bit += 1
    }
    return path == a
  }

  public func commonCandidates(_ rawPaths: [String]) throws -> [String] {
    let paths = Array(Set(rawPaths)).sorted()
    guard !paths.isEmpty && paths.count <= 128 else {
      throw V3IndexError.ambiguousCommonBaseline
    }
    for p in paths {
      var allDescend = true
      for other in paths {
        if !(try primaryAncestor(p, other)) {
          allDescend = false
          break
        }
      }
      if allDescend { return [p] }
    }

    // Bounded multi-source BFS over causal parent edges
    var seenBits = [String: Set<Int>]()
    var queue = [(path: String, bit: Int)]()
    var commonTips = Set<String>()
    var coveredCommon = Set<String>()

    for (bit, path) in paths.enumerated() {
      queue.append((path, bit))
    }

    var cursor = 0
    var work = 0
    while cursor < queue.count {
      work += 1
      if work > 32768 { throw V3IndexError.ambiguousCommonBaseline }
      let item = queue[cursor]
      cursor += 1
      guard let n = try node(item.path) else {
        throw V3IndexError.unverifiedAncestor(item.path)
      }
      var bits = seenBits[item.path] ?? []
      if bits.insert(item.bit).inserted {
        seenBits[item.path] = bits
        if bits.count == paths.count {
          if !coveredCommon.contains(item.path) {
            commonTips.insert(item.path)
          }
          for r in n.causalRefs {
            let parent = r.objectPath(datasetId: n.datasetId)
            coveredCommon.insert(parent)
            commonTips.remove(parent)
          }
        }
        for r in n.causalRefs {
          let parent = r.objectPath(datasetId: n.datasetId)
          if seenBits[parent]?.contains(item.bit) != true {
            queue.append((parent, item.bit))
          }
        }
      }
    }

    let result = commonTips.sorted()
    guard !result.isEmpty && result.count <= 64 else {
      throw V3IndexError.ambiguousCommonBaseline
    }
    let hashes = Set(try result.compactMap { try node($0)?.businessHash })
    guard hashes.count == 1 else {
      throw V3IndexError.ambiguousCommonBaseline
    }
    return result
  }

  public func isAncestor(_ a: String, _ b: String) throws -> Bool {
    if try primaryAncestor(a, b) { return true }
    return try commonCandidates([a, b]).contains(a)
  }

  public func common(_ paths: [String]) throws -> String {
    guard let first = try commonCandidates(paths).first else {
      throw V3IndexError.ambiguousCommonBaseline
    }
    return first
  }

  public func epochScope(datasetId: String, epochId: String) -> String {
    let hex = epochId.replacingOccurrences(of: "-", with: "")
    var shards = [String]()
    var idx = hex.startIndex
    while idx < hex.endIndex {
      let next = hex.index(idx, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
      shards.append(String(hex[idx..<next]))
      idx = next
    }
    return "dataset-\(datasetId)/epochs/" + shards.joined(separator: "/") + "/"
  }
}
