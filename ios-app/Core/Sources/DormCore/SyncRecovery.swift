import Foundation

public enum ConflictChange {
  case unchanged
  case create(StoredConflict)
  /// The token must be the exact row shown to this window, even if the local revision is unchanged.
  case replace(String, StoredConflict?)
}

public enum SyncRecoveryError: LocalizedError {
  case staleDecision, invalidAudit, uncertainUpload, readbackMismatch, missingCapture

  public var errorDescription: String? {
    switch self {
    case .staleDecision: return "冲突或连接已变化，请重新检查后再确认"
    case .invalidAudit: return "历史审计范围异常，请重新核对历史"
    case .uncertainUpload: return "无法确认上传结果，已保留候选并阻止重复写入"
    case .readbackMismatch: return "共享对象回读不一致，已停止"
    case .missingCapture: return "缺少上传前的本机快照，已保留候选并停止覆盖"
    }
  }
}

extension SQLiteStore {
  func applyConflictChange(_ change: ConflictChange, to book: WorkspaceBook) throws {
    let workspace = book.id.uuidString
    let next: StoredConflict?
    switch change {
    case .unchanged: return
    case .create(let row):
      guard try activeConflict(workspaceId: workspace) == nil else {
        throw SyncRecoveryError.staleDecision
      }
      next = row
    case .replace(let id, let row):
      guard try activeConflict(workspaceId: workspace)?.id == id, row?.id != id else {
        throw SyncRecoveryError.staleDecision
      }
      try resolveConflict(id: id, choiceJson: nil)
      next = row
    }
    if let next {
      guard next.workspaceId == workspace, next.localRevision == book.localRevision else {
        throw SyncRecoveryError.staleDecision
      }
      try saveConflict(next)
    }
  }

  // v2 deliberately disregards legacy end-of-pass cursors (they may never have reset).
  private func auditProgress(_ id: String) throws -> V3AuditCursor {
    guard let raw = try indexGet(connId: id, ns: "control", key: "readbackV2") else {
      return V3AuditCursor(seq: 0, ceiling: 0)
    }
    let cursor = try JSONDecoder().decode(V3AuditCursor.self, from: Data(raw.utf8))
    guard cursor.seq >= 0, cursor.seq <= cursor.ceiling else {
      throw SyncRecoveryError.invalidAudit
    }
    return cursor
  }

  public func auditCurrent(_ id: String) throws -> Bool {
    let cursor = try auditProgress(id)
    return try cursor.ceiling > 0 && cursor.seq == cursor.ceiling
      && cursor.ceiling == indexLastSeq(connId: id, ns: "node")
  }

  /// Freeze the ceiling during a pass. Save the restart before any I/O, and
  /// advance only after verification. No network call holds a SQLite lock.
  @MainActor public func auditObjects(
    connId: String, limit: Int, verify: (String) async throws -> Void
  ) async throws {
    guard limit > 0 else { return }
    var cursor = try auditProgress(connId)
    func save() throws {
      try indexPut(
        connId: connId, ns: "control", key: "readbackV2",
        valueJson: String(decoding: try JSONEncoder().encode(cursor), as: UTF8.self))
    }
    if cursor.seq == cursor.ceiling {
      cursor = V3AuditCursor(seq: 0, ceiling: try indexLastSeq(connId: connId, ns: "node"))
      try save()
    }
    for _ in 0..<limit {
      if cursor.seq == cursor.ceiling { break }
      guard
        let row = try indexPage(
          connId: connId, ns: "node", afterSeq: cursor.seq,
          limit: 1, ceiling: cursor.ceiling
        ).first
      else { throw SyncRecoveryError.invalidAudit }
      try Task.checkCancellation()
      try await verify(row.key)
      cursor.seq = row.seq
      try save()
    }
  }
}

public enum ImmutablePublication {
  /// A nil read means a confirmed HTTP 404. Only the transport's durable
  /// attempt marker may authorize a PUT. A timeout must leave that marker set.
  @MainActor public static func confirm(
    bytes: Data, canCreate: Bool, read: () async throws -> Data?,
    put: () async throws -> Void
  ) async throws {
    let observed: Data?
    if let existing = try await read() {
      observed = existing
    } else {
      guard canCreate else { throw SyncRecoveryError.uncertainUpload }
      try Task.checkCancellation()
      try await put()
      observed = try await read()
    }
    guard observed == bytes else { throw SyncRecoveryError.readbackMismatch }
  }
}
