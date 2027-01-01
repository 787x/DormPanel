import Foundation

/// Production Server-Coordinated Sync runner decoupled from UIKit/URLSession/JavaScriptCore.
/// Enforces strict binding identity checks, idempotent pending retry, and optimistic-lock replay.
@MainActor public struct ServerSyncRunner {
  public typealias JSONObject = [String: Any]

  public let store: SQLiteStore
  public let workspaceId: UUID
  public let transport: ServerTransport
  public let runDomain: DomainRunner
  public let onWorkspaceUpdated: (() -> Void)?
  public let onLog: ((String, String) -> Void)?

  public init(
    store: SQLiteStore,
    workspaceId: UUID,
    transport: ServerTransport,
    runDomain: @escaping DomainRunner,
    onWorkspaceUpdated: (() -> Void)? = nil,
    onLog: ((String, String) -> Void)? = nil
  ) {
    self.store = store
    self.workspaceId = workspaceId
    self.transport = transport
    self.runDomain = runDomain
    self.onWorkspaceUpdated = onWorkspaceUpdated
    self.onLog = onLog
  }

  public func run(binding: Server) async throws -> SyncRunResult {
    var s = binding
    let path = "spaces/" + s.space + "/"

    func parseJSON(_ raw: String) throws -> JSONObject {
      guard let obj = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? JSONObject else {
        throw SyncRunnerError("无效数据")
      }
      return obj
    }

    func encodeJSON(_ obj: Any) throws -> String {
      String(
        decoding: try JSONSerialization.data(
          withJSONObject: obj, options: [.fragmentsAllowed, .sortedKeys]), as: UTF8.self)
    }

    func str(_ obj: JSONObject, _ key: String) -> String { obj[key] as? String ?? "" }
    func num(_ obj: JSONObject, _ key: String) -> Int { obj[key] as? Int ?? 0 }

    @discardableResult
    func commitServer(
      expectedRevision: Int? = nil,
      bumpRevision: Bool = false,
      _ edit: (inout WorkspaceBook) throws -> Void
    ) throws -> WorkspaceBook {
      let updated = try store.commitWorkspaceEdit(
        workspaceId: workspaceId,
        expectedRevision: expectedRevision,
        bumpRevision: bumpRevision
      ) { target in
        guard target.mode == "协同服务器", target.server?.id == s.id else {
          throw SyncRecoveryError.staleDecision
        }
        try edit(&target)
      }
      onWorkspaceUpdated?()
      return updated
    }

    guard let currentBook = try store.loadWorkspace(id: workspaceId) else {
      throw SQLiteStoreError.workspaceNotFound(workspaceId)
    }

    let capture = s.pending ?? Capture(state: currentBook.state, revision: s.revision)
    let answer: JSONObject
    if s.pending == nil && s.acknowledged == currentBook.state {
      let query =
        s.revision > 0 ? [URLQueryItem(name: "sinceRevision", value: String(s.revision))] : nil
      answer = try await transport.api(path: path + "state", body: nil, queryItems: query)
    } else {
      let validated = try await runDomain("validate", capture.state, [:])
      let stateObj = try parseJSON(validated)
      s.pending = capture
      _ = try commitServer { $0.server = s }
      onLog?("stage", "提交本地修改（基线 r\(capture.revision)）")
      answer = try await transport.api(
        path: path + "sync",
        body: [
          "baseRevision": capture.revision,
          "clientMutationId": capture.id.uuidString,
          "summary": "iOS 设备同步",
          "state": stateObj,
        ],
        queryItems: nil)
    }

    guard str(answer, "spaceId") == s.space, num(answer, "revision") >= s.revision else {
      throw SyncRunnerError("服务器回执异常")
    }

    let reply: String
    if answer["upToDate"] as? Bool == true, let ack = s.acknowledged {
      reply = ack
    } else {
      guard let remote = answer["state"] as? JSONObject, remote["entries"] != nil else {
        throw SyncRunnerError("服务器回执缺少状态")
      }
      reply = try await runDomain("validate", encodeJSON(remote), [:])
    }

    s.revision = num(answer, "revision")
    if !str(answer, "spaceName").isEmpty { s.spaceName = str(answer, "spaceName") }
    s.pending = nil
    s.acknowledged = reply
    s.lastSyncAt = Date()
    s.lastError = nil

    var committedLocal = reply
    var committed = false
    for _ in 0..<4 {
      guard let latestBook = try store.loadWorkspace(id: workspaceId) else {
        throw SQLiteStoreError.workspaceNotFound(workspaceId)
      }
      let local: String
      if latestBook.state == capture.state {
        local = reply
      } else {
        local = try await runDomain(
          "replay", latestBook.state,
          ["base": try parseJSON(capture.state), "remote": try parseJSON(reply)])
      }
      do {
        _ = try commitServer(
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
      throw SyncRunnerError("编辑并发频繁，请稍后重试同步（本机数据已保留）")
    }

    let mergeNote = str(answer, "mergeNote")
    let needsFollowUp = committedLocal != reply
    onLog?("confirmed", "r\(s.revision) \(mergeNote)")
    return SyncRunResult(
      phase: needsFollowUp ? .pendingUpload : .idle,
      evidence: .serverConfirmed,
      status: "服务器已确认版本 r\(s.revision)" + (mergeNote.isEmpty ? "" : " · " + mergeNote),
      needsFollowUpSync: needsFollowUp
    )
  }
}
