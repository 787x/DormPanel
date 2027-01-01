import os
import DormCore
import JavaScriptCore
import SwiftUI
import UIKit

typealias JSON = [String: Any]
typealias Book = WorkspaceBook
typealias Library = WorkspaceLibrary

struct Failure: LocalizedError {
  var errorDescription: String?
  init(_ text: String) { errorDescription = text }
}

func encode(_ obj: Any) throws -> String {
  String(
    decoding: try JSONSerialization.data(
      withJSONObject: obj, options: [.fragmentsAllowed, .sortedKeys]), as: UTF8.self)
}

func json(_ text: String) throws -> JSON {
  guard let obj = try JSONSerialization.jsonObject(with: Data(text.utf8)) as? JSON else {
    throw Failure("无效数据")
  }
  return obj
}

extension Dictionary where Key == String, Value == Any {
  func list(_ key: String) -> [JSON] { self[key] as? [JSON] ?? [] }
  func str(_ key: String) -> String { self[key] as? String ?? "" }
  func num(_ key: String) -> Int { self[key] as? Int ?? 0 }
}

/// Dedicated serial execution environment for JavaScriptCore domain operations.
/// Guarantees thread-safe JSContext access and keeps heavy merge/projection work isolated.
final class Domain: @unchecked Sendable {
  private let queue = DispatchQueue(label: "DormPanel.Domain.Serial", qos: .userInitiated)
  private var js: JSContext?
  private var startup: String?

  init() {
    queue.sync {
      let ctx = JSContext()!
      let uuid: @convention(block) () -> String = { UUID().uuidString.lowercased() }
      let gb: @convention(block) (String) -> String? = { raw in
        guard let data = Data(base64Encoded: raw) else { return nil }
        return String(
          data: data,
          encoding: String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(
              CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))))
      }
      ctx.setObject(uuid, forKeyedSubscript: "nativeUUID" as NSString)
      ctx.setObject(gb, forKeyedSubscript: "nativeGB" as NSString)
      do {
        guard let url = Bundle.main.url(forResource: "Domain", withExtension: "js") else {
          throw Failure("缺少课程组件")
        }
        ctx.evaluateScript(try String(contentsOf: url, encoding: .utf8))
        startup = ctx.exception?.toString()
      } catch { startup = error.localizedDescription }
      js = ctx
    }
  }

  private func executeOnQueue(_ op: String, _ state: String, _ arg: JSON) throws -> String {
    if let startup { throw Failure(startup) }
    guard let js else { throw Failure("课程引擎未初始化") }
    let input = try encode(["op": op, "state": try json(state), "arg": arg] as JSON)
    js.exception = nil
    let result = js.objectForKeyedSubscript("runDomain")?.call(withArguments: [input])
    if let reason = js.exception?.toString() { throw Failure(reason) }
    guard let text = result?.toString(), text != "undefined" else { throw Failure("课程处理失败") }
    return text
  }

  func call(_ op: String, _ state: String, _ arg: JSON = [:]) throws -> String {
    try queue.sync { try executeOnQueue(op, state, arg) }
  }

  func run(_ op: String, _ state: String, _ arg: JSON = [:]) async throws -> String {
    let encodedArg = try encode(arg)
    return try await withCheckedThrowingContinuation { cont in
      queue.async {
        do {
          let parsedArg = try json(encodedArg)
          let out = try self.executeOnQueue(op, state, parsedArg)
          cont.resume(returning: out)
        } catch {
          cont.resume(throwing: error)
        }
      }
    }
  }
}

private struct ProjectionKey: Hashable {
  let workspaceId: UUID
  let revision: Int
  let stateHash: Int
  let weekStart: String
  let timeZone: String
}

@MainActor final class Store: ObservableObject {
  @Published private(set) var library = Library()
  @Published var status = "本机数据"
  @Published var phase: SyncPhase = .idle
  @Published var evidence: SyncEvidenceLevel = .localOnly
  @Published var isOnline = true
  @Published var wsConnected = false
  @Published var lastDiagnostic: NetworkDiagnostic?
  @Published var message: String?
  @Published private(set) var activeDecision: StoredConflict?
  var conflict: String? { activeDecision?.payloadJson }
  @Published private(set) var ready = false

  // Shared across all windows so writes serialize through one SQLite transaction entry.
  private static let windows = NSHashTable<Store>.weakObjects()
  private static var sharedSQLite: SQLiteStore?
  private static let sharedDomain = Domain()

  @Published private var running = false
  var busy: Bool {
    get { running }
    set {
      if preview {
        running = newValue
        return
      }
      for window in Self.windows.allObjects { window.running = newValue }
    }
  }

  var domain: Domain { Self.sharedDomain }
  var sqlite: SQLiteStore? { preview ? nil : Self.sharedSQLite }
  var book: Book {
    guard library.books.indices.contains(library.index) else { return Book() }
    return library.books[library.index]
  }
  var debounce: Task<Void, Never>?

  private var projectionCache = [ProjectionKey: JSON]()
  private var projectionOrder = [ProjectionKey]()

  private static var supportDirectory: URL {
    FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
  }
  private static var legacyJSONURL: URL {
    supportDirectory.appending(path: "DormPanel.json")
  }
  private static var databaseURL: URL {
    supportDirectory.appending(path: "DormPanel.sqlite")
  }

  let preview: Bool

  init(preview: Bool = false) {
    self.preview = preview
    if preview {
      ready = true
      select(nil, name: "示例课表", sample: true)
      return
    }
    running = Self.windows.allObjects.contains { $0.running }
    Self.windows.add(self)
    loadIfAvailable()
  }

  var hasPendingLocalChanges: Bool {
    if book.mode == "协同服务器", let s = book.server {
      return s.pending != nil || s.acknowledged != book.state
    }
    if book.mode == "WebDAV", let d = book.dav {
      return d.pending != nil || d.baseline == nil || d.syncedLocalRevision != book.localRevision
    }
    return false
  }

  func restore(_ id: String) {
    if !id.isEmpty, let index = library.books.firstIndex(where: { $0.id.uuidString == id }) {
      library.index = index
    } else if let defIdx = library.books.firstIndex(where: { $0.isDefaultLaunch }) {
      library.index = defIdx
    }
    if !preview, let db = sqlite, library.books.indices.contains(library.index) {
      try? db.touchWorkspaceOpened(id: library.books[library.index].id)
    }
    refreshConflictState()
    refreshSyncIndicators()
  }

  func setOnline(_ online: Bool) {
    let wasOffline = !isOnline
    isOnline = online
    if !online && !busy {
      phase = .offline
    } else if online && wasOffline {
      refreshSyncIndicators()
      auto("network")
    }
  }

  private static func protectDatabaseFiles(at dbURL: URL) {
    let fm = FileManager.default
    let paths = [dbURL.path, dbURL.path + "-wal", dbURL.path + "-shm"]
    for p in paths where fm.fileExists(atPath: p) {
      try? fm.setAttributes(
        [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
        ofItemAtPath: p)
    }
  }

  func loadIfAvailable() {
    guard !ready, UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      try FileManager.default.createDirectory(
        at: Self.supportDirectory, withIntermediateDirectories: true)
      let db: SQLiteStore
      if let existing = Self.sharedSQLite {
        db = existing
      } else {
        db = try SQLiteStore(url: Self.databaseURL)
        Self.protectDatabaseFiles(at: Self.databaseURL)
        Self.sharedSQLite = db
      }
      _ = try db.migrateFromLegacyJSONIfNeeded(
        jsonURL: Self.legacyJSONURL, isUnlocked: UIApplication.shared.isProtectedDataAvailable)
      Self.protectDatabaseFiles(at: Self.databaseURL)
      library = try db.loadLibrary()
      ready = true
      refreshConflictState()
      refreshSyncIndicators()
    } catch {
      ready = false
      message = "本机数据无法读取，已阻止覆盖。" + error.localizedDescription
    }
  }

  func refreshConflictState() {
    guard !preview, let db = sqlite else { return }
    do {
      activeDecision = try db.activeConflict(workspaceId: book.id.uuidString)
    } catch {
      ready = false
      message = "无法读取冲突记录，已暂停同步。" + error.localizedDescription
    }
  }

  func auditCurrent(_ dav: DAV) -> Bool {
    guard let db = sqlite, let diag = try? db.v3Diagnostics(connId: dav.id.uuidString),
      diag.initialComplete, diag.pendingScans == 0, diag.pendingTodos == 0, diag.observedErrors == 0 else { return false }
    return (try? db.auditCurrent(dav.id.uuidString)) == true
  }

  func refreshSyncIndicators() {
    if !isOnline && book.mode != "本机" {
      phase = .offline
      return
    }
    if conflict != nil {
      phase = .conflict
      return
    }
    if book.mode == "本机" {
      phase = .idle
      evidence = .localOnly
      return
    }
    if book.mode == "协同服务器", let s = book.server {
      if s.pending != nil {
        phase = .pendingReceipt
        evidence = .pendingCandidate
      } else if s.acknowledged != book.state {
        phase = .pendingUpload
        evidence = .localOnly
      } else if s.revision > 0 {
        phase = .idle
        evidence = .serverConfirmed
      } else {
        phase = .idle
        evidence = .localOnly
      }
      return
    }
    if book.mode == "WebDAV", let d = book.dav {
      if d.pending != nil {
        phase = .pendingReceipt
        evidence = .pendingCandidate
      } else if d.baseline != nil && d.syncedLocalRevision != book.localRevision {
        phase = .pendingUpload
        evidence = .localOnly
      } else if auditCurrent(d) {
        phase = .idle
        evidence = .oldHistoryAuditComplete
      } else if d.baseline != nil {
        phase = .idle
        evidence = .visibleHistoryChecked
      } else {
        phase = .idle
        evidence = .localOnly
      }
    }
  }

  private func broadcastLibrary(_ next: Library) {
    for window in Self.windows.allObjects where window !== self && window.ready {
      var snapshot = next
      snapshot.index = next.books.firstIndex { $0.id == window.book.id } ?? next.index
      window.library = snapshot
      window.refreshConflictState()
      window.refreshSyncIndicators()
    }
    library = next
    refreshConflictState()
    refreshSyncIndicators()
  }

  func reloadFromSQLite() {
    guard !preview, let db = sqlite, var reloaded = try? db.loadLibrary() else { return }
    let currentId = book.id
    reloaded.index = reloaded.books.firstIndex { $0.id == currentId } ?? reloaded.index
    broadcastLibrary(reloaded)
  }

  func deleteV3ConnectionDataIfUnused(connId: String) {
    guard !preview, let db = sqlite else { return }
    let stillUsed = library.books.contains { $0.allDavConnectionIds.contains(connId) }
    if !stillUsed {
      try? db.deleteV3ConnectionData(connId: connId)
    }
  }

  func persist(_ next: Library) throws {
    if preview {
      library = next
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else {
      throw Failure("存储只读")
    }
    try db.inTransaction {
      let existing = try db.loadLibrary()
      let existingIds = Set(existing.books.map(\.id))
      for book in next.books {
        if existingIds.contains(book.id) {
          try db.commitWorkspaceEdit(workspaceId: book.id, expectedRevision: nil, bumpRevision: false)
          { current in
            current = book
          }
        } else {
          _ = try db.createWorkspace(book, select: false)
        }
      }
      try db.setActiveIndex(next.index)
    }
    let reloaded = try db.loadLibrary()
    var synced = reloaded
    if next.books.indices.contains(next.index) {
      let targetId = next.books[next.index].id
      synced.index = reloaded.books.firstIndex { $0.id == targetId } ?? reloaded.index
    }
    broadcastLibrary(synced)
  }

  /// Atomically updates a specific workspace by ID, preventing cross-window selection changes
  /// from redirecting in-flight sync receipts or concurrent edits.
  @discardableResult
  func updateWorkspace(
    id: UUID,
    expectedRevision: Int? = nil,
    bumpRevision: Bool = false,
    conflictChange: ConflictChange = .unchanged,
    _ edit: (inout Book) throws -> Void
  ) throws -> Book {
    if preview {
      var next = library
      guard let idx = next.books.firstIndex(where: { $0.id == id }) else {
        throw Failure("目标课表空间不存在")
      }
      if let expected = expectedRevision, next.books[idx].localRevision != expected {
        throw SQLiteStoreError.staleRevision(expected: expected, actual: next.books[idx].localRevision)
      }
      try edit(&next.books[idx])
      if bumpRevision { next.books[idx].localRevision += 1 }
      next.books[idx].syncSavedConnections()
      library = next
      return next.books[idx]
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else {
      throw Failure("存储只读")
    }
    let updated = try db.commitWorkspaceEdit(
      workspaceId: id, expectedRevision: expectedRevision, bumpRevision: bumpRevision,
      conflictChange: conflictChange, transform: edit)
    var reloaded = try db.loadLibrary()
    let currentSelectedId = book.id
    reloaded.index = reloaded.books.firstIndex { $0.id == currentSelectedId } ?? reloaded.index
    broadcastLibrary(reloaded)
    return updated
  }

  func update(_ edit: (inout Book) -> Void) throws {
    _ = try updateWorkspace(id: book.id, expectedRevision: nil, bumpRevision: false, edit)
  }

  @discardableResult func attempt(_ action: () throws -> Void) -> Bool {
    do {
      try action()
      return true
    } catch {
      message = error.localizedDescription
      return false
    }
  }

  func change(_ edit: (inout Book) -> Void) { attempt { try update(edit) } }

  func select(_ index: Int?, name: String = "", sample: Bool = false) {
    guard conflict == nil else { return }
    var next = library
    if let index, next.books.indices.contains(index) {
      next.index = index
      next.books[index].lastOpenedAt = Date()
      if !preview, let db = sqlite {
        try? db.setActiveIndex(index)
        try? db.touchWorkspaceOpened(id: next.books[index].id)
      }
      library = next
      refreshConflictState()
      refreshSyncIndicators()
      status = book.mode == "本机" ? "本机数据" : status
      auto("foreground")
      return
    }
    guard !busy else { return }
    next.index = next.books.count
    next.books.append(Book(name: name))
    attempt {
      if sample {
        var state = "{}"
        for (day, title) in [(1, "高等数学"), (3, "大学英语"), (6, "实验课")] {
          state = try domain.call(
            "course", state,
            [
              "title": title, "day": day,
              "location": "示例楼 201", "startMinute": 480 + day * 30, "endMinute": 570 + day * 30,
            ])
        }
        next.books[next.index].state = state
      }
      try persist(next)
      status = "本机数据"
      auto("foreground")
    }
  }

  func query(_ op: String, _ arg: JSON = [:], workspaceId: UUID? = nil) throws -> JSON {
    let target = workspaceId.flatMap { id in library.books.first { $0.id == id } } ?? book
    return try json(domain.call(op, target.state, arg))
  }

  func queryAsync(_ op: String, _ arg: JSON = [:], workspaceId: UUID? = nil) async throws -> JSON {
    let target = workspaceId.flatMap { id in library.books.first { $0.id == id } } ?? book
    return try json(await domain.run(op, target.state, arg))
  }

  func renameWorkspace(id: UUID, name: String) throws {
    if preview {
      _ = try updateWorkspace(id: id) { $0.name = name.trimmingCharacters(in: .whitespacesAndNewlines) }
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else { throw Failure("存储只读") }
    _ = try db.renameWorkspace(id: id, newName: name)
    var reloaded = try db.loadLibrary()
    let currentId = book.id
    reloaded.index = reloaded.books.firstIndex { $0.id == currentId } ?? reloaded.index
    broadcastLibrary(reloaded)
  }

  @discardableResult
  func duplicateWorkspace(id: UUID, name: String) throws -> Book {
    if preview {
      guard let orig = library.books.first(where: { $0.id == id }) else {
        throw SQLiteStoreError.workspaceNotFound(id)
      }
      let copy = orig.duplicatedAsLocalCopy(name: name)
      var next = library
      next.books.append(copy)
      library = next
      return copy
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else { throw Failure("存储只读") }
    let copy = try db.duplicateWorkspace(id: id, newName: name)
    var reloaded = try db.loadLibrary()
    let currentId = book.id
    reloaded.index = reloaded.books.firstIndex { $0.id == currentId } ?? reloaded.index
    broadcastLibrary(reloaded)
    return copy
  }

  func workspaceDeletionImpact(id: UUID) throws -> WorkspaceDeletionImpact {
    if preview {
      guard let b = library.books.first(where: { $0.id == id }) else {
        throw SQLiteStoreError.workspaceNotFound(id)
      }
      return WorkspaceDeletionImpact(
        workspaceId: id, name: b.name, mode: b.mode,
        hasUnsyncedLocalChanges: false, hasPendingReceipt: false,
        hasActiveConflict: false, savedConnectionCount: 0)
    }
    guard let db = sqlite else { throw Failure("存储不可用") }
    return try db.workspaceDeletionImpact(id: id)
  }

  func deleteWorkspace(id: UUID) throws {
    guard !busy else { throw Failure("正在同步，请稍后再删除课表空间") }
    if preview {
      guard library.books.count > 1 else { throw SQLiteStoreError.cannotDeleteLastWorkspace }
      var next = library
      next.books.removeAll { $0.id == id }
      next.index = min(next.index, next.books.count - 1)
      library = next
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else { throw Failure("存储只读") }
    let (reloaded, removedSecrets) = try db.deleteWorkspace(id: id)
    for secretId in removedSecrets { Vault.delete(secretId) }
    broadcastLibrary(reloaded)
  }

  func setDefaultWorkspace(id: UUID) throws {
    if preview {
      var next = library
      for i in next.books.indices { next.books[i].isDefaultLaunch = (next.books[i].id == id) }
      library = next
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else { throw Failure("存储只读") }
    try db.setDefaultWorkspace(id: id)
    var reloaded = try db.loadLibrary()
    let currentId = book.id
    reloaded.index = reloaded.books.firstIndex { $0.id == currentId } ?? reloaded.index
    broadcastLibrary(reloaded)
  }

  func importRestoredWorkspaces(_ books: [Book]) throws {
    guard !books.isEmpty else { return }
    if preview {
      var next = library
      next.index = next.books.count
      next.books.append(contentsOf: books)
      library = next
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable),
      let db = sqlite
    else { throw Failure("存储只读") }
    let reloaded = try db.importRestoredWorkspaces(books, selectFirst: true)
    broadcastLibrary(reloaded)
  }

  func updateDisplayPrefs(_ edit: (inout WorkspaceDisplayPrefs) -> Void) {
    change { edit(&$0.displayPrefs) }
  }

  var systemRevision: [String] {
    library.books.map { "\($0.id)-\($0.localRevision)-\($0.name)-\($0.isDefaultLaunch)-\($0.updatedAt.timeIntervalSince1970)" }
  }

  func releaseProjections() {
    projectionCache.removeAll()
    projectionOrder.removeAll()
  }

  func view(_ date: Date) throws -> JSON {
    let weekKey = Week.key(Week.monday(date))
    let zone = TimeZone.current.identifier
    let cacheKey = ProjectionKey(
      workspaceId: book.id,
      revision: book.localRevision,
      stateHash: book.state.hashValue,
      weekStart: weekKey,
      timeZone: zone
    )
    if let cached = projectionCache[cacheKey] {
      return cached
    }
    let start = ProcessInfo.processInfo.systemUptime
    os_signpost(.begin, log: SystemMetrics.log, name: "Week projection")
    defer {
      os_signpost(.end, log: SystemMetrics.log, name: "Week projection")
      if !preview {
        UserDefaults.standard.set(Int((ProcessInfo.processInfo.systemUptime - start) * 1000), forKey: "projectionMs")
      }
    }
    let result = try json(
      domain.call("view", book.state, ["first": weekKey, "zone": zone]))
    projectionCache[cacheKey] = result
    projectionOrder.append(cacheKey)
    if projectionOrder.count > 32 {
      let oldest = projectionOrder.removeFirst()
      projectionCache.removeValue(forKey: oldest)
    }
    return result
  }

  /// Throwing edit variant allowing editors to catch `SQLiteStoreError.staleRevision`,
  /// preserve the user's draft, and show version-change diagnostics.
  func tryEdit(
    _ op: String,
    _ arg: JSON,
    workspaceId: UUID? = nil,
    expectedRevision: Int? = nil
  ) throws {
    let targetId = workspaceId ?? book.id
    guard let targetBook = library.books.first(where: { $0.id == targetId }) else {
      throw SQLiteStoreError.workspaceNotFound(targetId)
    }
    let rev = expectedRevision ?? targetBook.localRevision
    let result = try domain.call(op, targetBook.state, arg)
    _ = try updateWorkspace(id: targetId, expectedRevision: rev, bumpRevision: true) {
      $0.state = result
    }
    status = book.mode == "本机" ? "已保存到本机" : "已保存到本机 · 待上传"
    evidence = .localOnly
    if book.mode != "本机" && isOnline {
      phase = .pendingUpload
    }
    auto("edit")
  }

  /// Commits a local domain edit atomically.
  /// WebDAV pending publication NO LONGER blocks local editing — edits made while uploading
  /// are replayed deterministically once readback confirms the published candidate.
  @discardableResult func edit(
    _ op: String, _ arg: JSON, workspaceId: UUID? = nil, expectedRevision: Int? = nil
  ) -> Bool {
    attempt {
      try tryEdit(op, arg, workspaceId: workspaceId, expectedRevision: expectedRevision)
    }
  }

  func logSync(
    workspaceId: UUID,
    mode: String,
    phase: String,
    targetPath: String? = nil,
    hash: String? = nil,
    detail: String
  ) {
    guard !preview, let db = sqlite else { return }
    try? db.appendPublishLog(
      workspaceId: workspaceId.uuidString,
      mode: mode,
      phase: phase,
      targetPath: targetPath,
      hash: hash,
      detail: detail
    )
  }

  func recentLogs(limit: Int = 40) -> [PublishLogEntry] {
    guard !preview, let db = sqlite else { return [] }
    return (try? db.recentPublishLogs(workspaceId: book.id.uuidString, limit: limit)) ?? []
  }

  func v3Diagnostics() -> V3IndexDiagnostics? {
    guard !preview, let db = sqlite, let dav = book.dav else { return nil }
    return try? db.v3Diagnostics(connId: dav.id.uuidString)
  }

  func auto(_ key: String) {
    guard book.mode != "本机", isOnline,
      UserDefaults.standard.object(forKey: key) as? Bool != false
    else {
      return
    }
    debounce?.cancel()
    debounce = Task {
      try? await Task.sleep(for: .seconds(1))
      if !Task.isCancelled && !busy { await sync() }
    }
  }
}
