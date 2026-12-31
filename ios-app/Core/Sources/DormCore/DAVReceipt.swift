import Foundation

/// Shared by confirmed publications and observed frontiers. Never mutate the
/// stored binding until both the replay and its conflict record are ready.
public struct DAVReceipt {
  public enum Outcome: Equatable { case settled, pendingUpload, conflict }
  public let outcome: Outcome
  public let change: ConflictChange
  public let state: String
  public let binding: DAV
  public let revision: Int
  private let expectedPending: String?

  public func apply(to book: inout WorkspaceBook) throws {
    guard book.mode == "WebDAV", book.dav?.id == binding.id,
      book.dav?.pending == expectedPending, book.localRevision == revision
    else {
      throw SyncRecoveryError.staleDecision
    }
    book.state = state
    book.dav = binding
  }

  @MainActor public static func plan(
    snapshot: WorkspaceBook, binding: DAV, captured: String, published: [String: Any],
    tips: [String], run: (String, String, [String: Any]) async throws -> String
  ) async throws -> DAVReceipt {
    typealias Object = [String: Any]
    func parse(_ raw: String) throws -> Object {
      let data = try JSONSerialization.jsonObject(with: Data(raw.utf8))
      guard let obj = data as? Object else { throw SyncRecoveryError.staleDecision }
      return obj
    }
    func encode(_ object: Object) throws -> String {
      String(
        decoding: try JSONSerialization.data(withJSONObject: object, options: .sortedKeys),
        as: UTF8.self)
    }
    var dav = binding
    guard let baseline = dav.baseline, !baseline.isEmpty,
      snapshot.dav?.id == dav.id, snapshot.dav?.pending == dav.pending
    else {
      throw SyncRecoveryError.staleDecision
    }
    if dav.pending != nil {
      guard dav.pendingCapture?.capturedLocal == captured else {
        throw SyncRecoveryError.missingCapture
      }
      dav.finish()
    }
    dav.lastSyncAt = Date()
    dav.lastError = nil
    dav.syncedLocalRevision = nil
    dav.settledRevision = nil
    dav.settledTips = nil

    let local = try parse(snapshot.state)
    func validate(_ raw: Object) async throws -> String {
      var state = raw
      if dav.format == 3 { state["sharedRecords"] = local["sharedRecords"] ?? [] }
      return try await run("validate", encode(state), [:])
    }
    var state = try await validate(published)
    var outcome = Outcome.settled
    var change = ConflictChange.unchanged
    if captured != snapshot.state {
      let reply = try await run(
        "davReplay", snapshot.state,
        [
          "capturedLocal": try parse(captured), "publishedState": try parse(state),
          "format": dav.format,
        ])
      let result = try parse(reply)
      if result["hasConflict"] as? Bool == true {
        guard let groups = result["conflicts"] as? [Object], !groups.isEmpty,
          let base = result["base"] as? Object, let remote = result["remote"] as? Object
        else {
          throw SyncRecoveryError.staleDecision
        }
        let payload = try encode([
          "kind": "dav-receipt-replay", "book": snapshot.id.uuidString,
          "revision": snapshot.localRevision, "state": snapshot.state,
          "groups": groups, "base": base, "remote": remote,
        ])
        change = .create(
          StoredConflict(
            id: UUID().uuidString, workspaceId: snapshot.id.uuidString,
            kind: "dav-receipt-replay", payloadJson: payload,
            localRevision: snapshot.localRevision, createdAt: Date()))
        state = snapshot.state
        outcome = .conflict
      } else {
        guard let merged = result["state"] as? Object,
          let followUp = result["needsFollowUpSync"] as? Bool
        else { throw SyncRecoveryError.staleDecision }
        state = try await validate(merged)
        if followUp { outcome = .pendingUpload }
      }
    }
    if outcome == .settled {
      let next = snapshot.localRevision + (state == snapshot.state ? 0 : 1)
      dav.syncedLocalRevision = next
      dav.settledRevision = next
      dav.settledTips = tips
    }
    return DAVReceipt(
      outcome: outcome, change: change, state: state, binding: dav,
      revision: snapshot.localRevision, expectedPending: binding.pending)
  }
}
