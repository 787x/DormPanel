import Foundation

/// Pure planning against an immutable displayed conflict. Persist the result
/// with both its workspace revision and decision token, or discard it.
public struct SyncDecision {
  public let change: ConflictChange
  public let state: String
  public let dav: DAV
  public let needsReview: Bool

  public static func plan(
    for book: WorkspaceBook, row: StoredConflict, choices: [String: String]?,
    run: (String, String, [String: Any]) throws -> String
  ) throws -> SyncDecision {
    typealias Object = [String: Any]
    func parse(_ raw: String) throws -> Object {
      let parsed = try JSONSerialization.jsonObject(with: Data(raw.utf8))
      guard let value = parsed as? Object else {
        throw SyncRecoveryError.staleDecision
      }
      return value
    }
    func encode(_ object: Object) throws -> String {
      String(
        decoding: try JSONSerialization.data(withJSONObject: object, options: .sortedKeys),
        as: UTF8.self)
    }
    var payload = try parse(row.payloadJson)
    guard var dav = book.dav, dav.pending == nil, row.workspaceId == book.id.uuidString,
      payload["book"] as? String == row.workspaceId, payload["kind"] as? String == row.kind
    else {
      throw SyncRecoveryError.staleDecision
    }
    if let choices {
      guard row.localRevision == book.localRevision,
        payload["revision"] as? Int == book.localRevision,
        payload["state"] as? String == book.state,
        let groups = payload["groups"] as? [Object], !groups.isEmpty,
        choices.count == groups.count,
        groups.allSatisfy({ group in
          guard let key = group["key"] as? String, let side = choices[key] else { return false }
          return side == "local" || side == "remote"
        })
      else { throw SyncRecoveryError.staleDecision }
    }

    var state = book.state
    var next: StoredConflict?
    func review(_ groups: Any?) throws {
      guard let groups = groups as? [Object], !groups.isEmpty else {
        throw SyncRecoveryError.staleDecision
      }
      payload["groups"] = groups
      payload["revision"] = book.localRevision
      payload["state"] = book.state
      next = StoredConflict(
        id: UUID().uuidString, workspaceId: row.workspaceId, kind: row.kind,
        payloadJson: try encode(payload), localRevision: book.localRevision, createdAt: Date())
    }
    switch row.kind {
    case "dav-receipt-replay":
      // Never cancel by erasing an acknowledged receipt. Re-evaluate the original
      // capture against the latest edits without reusing any stale choice.
      guard let base = payload["base"] as? Object, let remote = payload["remote"] as? Object else {
        throw SyncRecoveryError.missingCapture
      }
      var args: Object = ["capturedLocal": base, "publishedState": remote, "format": dav.format]
      args["choice"] = choices
      let result = try parse(run("davReplay", state, args))
      if result["hasConflict"] as? Bool == true {
        try review(result["conflicts"])
      } else {
        guard var resolved = result["state"] as? Object else {
          throw SyncRecoveryError.staleDecision
        }
        if dav.format == 3 { resolved["sharedRecords"] = try parse(state)["sharedRecords"] ?? [] }
        state = try run("validate", encode(resolved), [:])
      }
    case "dav-merge":
      // No receipt yet. Recheck cancels this plan and starts fresh discovery.
      guard let choices else { break }
      guard var args = payload["args"] as? Object else { throw SyncRecoveryError.staleDecision }
      var accumulated = args["choice"] as? [String: String] ?? [:]
      accumulated.merge(choices) { _, new in new }
      args["choice"] = accumulated
      let raw = try run("davPlan", state, args)
      let result = try parse(raw)
      switch result["status"] as? String {
      case "CONFLICT":
        payload["args"] = args
        payload["scope"] = result["conflictScope"]
        try review(result["conflicts"])
      case "PUBLISH":
        dav.pending = raw
        dav.pendingCapture = DAVCapture(capturedLocal: state, capturedRevision: book.localRevision)
      case "OBSERVED", "EQUIVALENT_FRONTIERS":
        guard var resolved = result["state"] as? Object, let hash = result["baseline"] as? String,
          let path = result["baselinePath"] as? String
        else { throw SyncRecoveryError.staleDecision }
        if dav.format == 3 { resolved["sharedRecords"] = try parse(state)["sharedRecords"] ?? [] }
        state = try run("validate", encode(resolved), [:])
        dav.baseline = hash
        dav.baselinePath = path
        dav.activeEpoch = result["activeEpoch"] as? String
      default: throw SyncRecoveryError.staleDecision
      }
    default: throw SyncRecoveryError.staleDecision
    }
    return SyncDecision(
      change: .replace(row.id, next), state: state, dav: dav, needsReview: next != nil)
  }

  public static func planAsync(
    for book: WorkspaceBook, row: StoredConflict, choices: [String: String]?,
    run: (String, String, [String: Any]) async throws -> String
  ) async throws -> SyncDecision {
    typealias Object = [String: Any]
    func parse(_ raw: String) throws -> Object {
      let parsed = try JSONSerialization.jsonObject(with: Data(raw.utf8))
      guard let value = parsed as? Object else {
        throw SyncRecoveryError.staleDecision
      }
      return value
    }
    func encode(_ object: Object) throws -> String {
      String(
        decoding: try JSONSerialization.data(withJSONObject: object, options: .sortedKeys),
        as: UTF8.self)
    }
    var payload = try parse(row.payloadJson)
    guard var dav = book.dav, dav.pending == nil, row.workspaceId == book.id.uuidString,
      payload["book"] as? String == row.workspaceId, payload["kind"] as? String == row.kind
    else {
      throw SyncRecoveryError.staleDecision
    }
    if let choices {
      guard row.localRevision == book.localRevision,
        payload["revision"] as? Int == book.localRevision,
        payload["state"] as? String == book.state,
        let groups = payload["groups"] as? [Object], !groups.isEmpty,
        choices.count == groups.count,
        groups.allSatisfy({ group in
          guard let key = group["key"] as? String, let side = choices[key] else { return false }
          return side == "local" || side == "remote"
        })
      else { throw SyncRecoveryError.staleDecision }
    }

    var state = book.state
    var next: StoredConflict?
    func review(_ groups: Any?) throws {
      guard let groups = groups as? [Object], !groups.isEmpty else {
        throw SyncRecoveryError.staleDecision
      }
      payload["groups"] = groups
      payload["revision"] = book.localRevision
      payload["state"] = book.state
      next = StoredConflict(
        id: UUID().uuidString, workspaceId: row.workspaceId, kind: row.kind,
        payloadJson: try encode(payload), localRevision: book.localRevision, createdAt: Date())
    }
    switch row.kind {
    case "dav-receipt-replay":
      guard let base = payload["base"] as? Object, let remote = payload["remote"] as? Object else {
        throw SyncRecoveryError.missingCapture
      }
      var args: Object = ["capturedLocal": base, "publishedState": remote, "format": dav.format]
      args["choice"] = choices
      let result = try parse(await run("davReplay", state, args))
      if result["hasConflict"] as? Bool == true {
        try review(result["conflicts"])
      } else {
        guard var resolved = result["state"] as? Object else {
          throw SyncRecoveryError.staleDecision
        }
        if dav.format == 3 { resolved["sharedRecords"] = try parse(state)["sharedRecords"] ?? [] }
        state = try await run("validate", encode(resolved), [:])
      }
    case "dav-merge":
      guard let choices else { break }
      guard var args = payload["args"] as? Object else { throw SyncRecoveryError.staleDecision }
      var accumulated = args["choice"] as? [String: String] ?? [:]
      accumulated.merge(choices) { _, new in new }
      args["choice"] = accumulated
      let raw = try await run("davPlan", state, args)
      let result = try parse(raw)
      switch result["status"] as? String {
      case "CONFLICT":
        payload["args"] = args
        payload["scope"] = result["conflictScope"]
        try review(result["conflicts"])
      case "PUBLISH":
        dav.pending = raw
        dav.pendingCapture = DAVCapture(capturedLocal: state, capturedRevision: book.localRevision)
      case "OBSERVED", "EQUIVALENT_FRONTIERS":
        guard var resolved = result["state"] as? Object, let hash = result["baseline"] as? String,
          let path = result["baselinePath"] as? String
        else { throw SyncRecoveryError.staleDecision }
        if dav.format == 3 { resolved["sharedRecords"] = try parse(state)["sharedRecords"] ?? [] }
        state = try await run("validate", encode(resolved), [:])
        dav.baseline = hash
        dav.baselinePath = path
        dav.activeEpoch = result["activeEpoch"] as? String
      default: throw SyncRecoveryError.staleDecision
      }
    default: throw SyncRecoveryError.staleDecision
    }
    return SyncDecision(
      change: .replace(row.id, next), state: state, dav: dav, needsReview: next != nil)
  }
}
