import CSQLite
import Foundation

public enum SQLiteStoreError: LocalizedError, Equatable {
  case deviceLocked
  case openFailed(String)
  case sqliteError(code: Int32, message: String)
  case staleRevision(expected: Int, actual: Int)
  case workspaceNotFound(UUID)
  case migrationVerificationFailed(String)
  case legacyJSONCorrupt(String)
  case immutableObjectIdentityChanged(path: String)
  case cannotDeleteLastWorkspace
  case invalidWorkspaceName

  public var errorDescription: String? {
    switch self {
    case .deviceLocked:
      return "设备尚未解锁，存储处于保护只读状态"
    case .openFailed(let msg):
      return "无法打开本机数据库：\(msg)"
    case .sqliteError(let code, let msg):
      return "数据库操作失败（\(code)）：\(msg)"
    case .staleRevision(let expected, let actual):
      return "课表在编辑期间已更新（版本 \(expected) → \(actual)），已保留你的草稿"
    case .workspaceNotFound:
      return "目标课表空间不存在或已被删除"
    case .migrationVerificationFailed(let msg):
      return "数据迁移回读核验失败，已保留原文件：\(msg)"
    case .legacyJSONCorrupt(let msg):
      return "旧版课表文件无法解析，已阻止用空库覆盖：\(msg)"
    case .immutableObjectIdentityChanged(let path):
      return "不可变共享对象哈希不一致，已阻止写入：\(path)"
    case .cannotDeleteLastWorkspace:
      return "至少保留一个课表空间，无法删除最后一个课表"
    case .invalidWorkspaceName:
      return "课表名称不能为空"
    }
  }
}

public enum MigrationOutcome: Equatable, Sendable {
  case alreadyMigrated
  case initializedFresh
  case migratedFromJSON(workspaceCount: Int)
}

public struct CachedV3Object: Equatable, Sendable {
  public let path: String
  public let objectId: String
  public let hash: String
  public let type: Int
  public let epochId: String
  public let epochNumber: Int
  public let descriptorHash: String
  public let businessHash: String?
  public let rawBytes: Data
  public let verifiedAt: Date

  public init(
    path: String,
    objectId: String,
    hash: String,
    type: Int,
    epochId: String,
    epochNumber: Int,
    descriptorHash: String,
    businessHash: String?,
    rawBytes: Data,
    verifiedAt: Date = Date()
  ) {
    self.path = path
    self.objectId = objectId
    self.hash = hash
    self.type = type
    self.epochId = epochId
    self.epochNumber = epochNumber
    self.descriptorHash = descriptorHash
    self.businessHash = businessHash
    self.rawBytes = rawBytes
    self.verifiedAt = verifiedAt
  }
}

public struct IndexRow: Equatable, Sendable {
  public let key: String
  public let seq: Int64
  public let valueJson: String

  public init(key: String, seq: Int64, valueJson: String) {
    self.key = key
    self.seq = seq
    self.valueJson = valueJson
  }
}

public struct V3IndexDiagnostics: Equatable, Sendable {
  public let cachedObjects: Int
  public let cachedBytes: Int64
  public let verifiedNodes: Int
  public let frontierCount: Int
  public let pendingScans: Int
  public let pendingTodos: Int
  public let observedErrors: Int
  public let epochCount: Int
  public let initialComplete: Bool

  public init(
    cachedObjects: Int,
    cachedBytes: Int64,
    verifiedNodes: Int,
    frontierCount: Int,
    pendingScans: Int,
    pendingTodos: Int,
    observedErrors: Int,
    epochCount: Int,
    initialComplete: Bool
  ) {
    self.cachedObjects = cachedObjects
    self.cachedBytes = cachedBytes
    self.verifiedNodes = verifiedNodes
    self.frontierCount = frontierCount
    self.pendingScans = pendingScans
    self.pendingTodos = pendingTodos
    self.observedErrors = observedErrors
    self.epochCount = epochCount
    self.initialComplete = initialComplete
  }
}

public struct PublishLogEntry: Identifiable, Equatable, Sendable {
  public let id: Int64
  public let workspaceId: String
  public let mode: String
  public let phase: String
  public let targetPath: String?
  public let hash: String?
  public let detail: String
  public let createdAt: Date

  public init(
    id: Int64,
    workspaceId: String,
    mode: String,
    phase: String,
    targetPath: String?,
    hash: String?,
    detail: String,
    createdAt: Date
  ) {
    self.id = id
    self.workspaceId = workspaceId
    self.mode = mode
    self.phase = phase
    self.targetPath = targetPath
    self.hash = hash
    self.detail = detail
    self.createdAt = createdAt
  }
}

public struct StoredConflict: Identifiable, Equatable, Sendable {
  public let id: String
  public let workspaceId: String
  public let kind: String
  public let payloadJson: String
  public let localRevision: Int
  public let createdAt: Date

  public init(
    id: String,
    workspaceId: String,
    kind: String,
    payloadJson: String,
    localRevision: Int,
    createdAt: Date
  ) {
    self.id = id
    self.workspaceId = workspaceId
    self.kind = kind
    self.payloadJson = payloadJson
    self.localRevision = localRevision
    self.createdAt = createdAt
  }
}

public final class SQLiteStore {
  private var db: OpaquePointer?
  private let lock = NSRecursiveLock()
  private var txDepth = 0
  private let encoder = JSONEncoder()
  private let decoder = JSONDecoder()

  public let databaseURL: URL

  public init(url: URL) throws {
    self.databaseURL = url
    try FileManager.default.createDirectory(
      at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    var handle: OpaquePointer?
    let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX
    let rc = sqlite3_open_v2(url.path, &handle, flags, nil)
    guard rc == SQLITE_OK, let opened = handle else {
      let msg = handle.flatMap { String(cString: sqlite3_errmsg($0)) } ?? "code \(rc)"
      if let handle { sqlite3_close(handle) }
      throw SQLiteStoreError.openFailed(msg)
    }
    self.db = opened
    try configureAndCreateSchema()
  }

  deinit {
    lock.lock()
    if let db { sqlite3_close(db) }
    db = nil
    lock.unlock()
  }

  private func configureAndCreateSchema() throws {
    try exec("PRAGMA journal_mode = WAL;")
    try exec("PRAGMA synchronous = FULL;")
    try exec("PRAGMA foreign_keys = ON;")
    try exec("PRAGMA busy_timeout = 5000;")

    try inTransaction {
      try exec("""
        CREATE TABLE IF NOT EXISTS meta (
          key TEXT PRIMARY KEY,
          value TEXT NOT NULL
        );
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS workspaces (
          id TEXT PRIMARY KEY,
          sort_order INTEGER NOT NULL,
          name TEXT NOT NULL,
          state TEXT NOT NULL,
          local_revision INTEGER NOT NULL DEFAULT 0,
          mode TEXT NOT NULL,
          days INTEGER NOT NULL DEFAULT 0,
          periods INTEGER NOT NULL DEFAULT 0,
          term TEXT NOT NULL DEFAULT '',
          active_server_json TEXT,
          active_dav_json TEXT,
          saved_servers_json TEXT NOT NULL DEFAULT '[]',
          saved_davs_json TEXT NOT NULL DEFAULT '[]',
          updated_at REAL NOT NULL,
          display_prefs_json TEXT,
          last_opened_at REAL,
          is_default INTEGER NOT NULL DEFAULT 0
        );
        """)
      try ensureWorkspaceColumns()
      try exec("""
        CREATE TABLE IF NOT EXISTS v3_objects (
          conn_id TEXT NOT NULL,
          path TEXT NOT NULL,
          object_id TEXT NOT NULL,
          hash TEXT NOT NULL,
          type INTEGER NOT NULL,
          epoch_id TEXT NOT NULL,
          epoch_number INTEGER NOT NULL,
          descriptor_hash TEXT NOT NULL,
          business_hash TEXT,
          size INTEGER NOT NULL,
          raw_bytes BLOB NOT NULL,
          verified_at REAL NOT NULL,
          pinned INTEGER NOT NULL DEFAULT 1,
          PRIMARY KEY (conn_id, path)
        );
        """)
      try exec("""
        CREATE INDEX IF NOT EXISTS idx_v3_objects_objid
        ON v3_objects(conn_id, object_id);
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS v3_receipts (
          conn_id TEXT NOT NULL,
          path TEXT NOT NULL,
          hash TEXT NOT NULL,
          recorded_at REAL NOT NULL,
          PRIMARY KEY (conn_id, path)
        );
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS v3_index (
          conn_id TEXT NOT NULL,
          ns TEXT NOT NULL,
          key TEXT NOT NULL,
          seq INTEGER NOT NULL,
          value_json TEXT NOT NULL,
          PRIMARY KEY (conn_id, ns, key)
        );
        """)
      try exec("""
        CREATE INDEX IF NOT EXISTS idx_v3_index_seq
        ON v3_index(conn_id, ns, seq);
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS conflicts (
          id TEXT PRIMARY KEY,
          workspace_id TEXT NOT NULL,
          kind TEXT NOT NULL,
          payload_json TEXT NOT NULL,
          local_revision INTEGER NOT NULL,
          created_at REAL NOT NULL,
          resolved_at REAL,
          choice_json TEXT
        );
        """)
      try exec("""
        CREATE INDEX IF NOT EXISTS idx_conflicts_ws
        ON conflicts(workspace_id, resolved_at);
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS publish_log (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          workspace_id TEXT NOT NULL,
          mode TEXT NOT NULL,
          phase TEXT NOT NULL,
          target_path TEXT,
          hash TEXT,
          detail TEXT NOT NULL,
          created_at REAL NOT NULL
        );
        """)
      try exec("""
        CREATE TABLE IF NOT EXISTS v3_staging (
          conn_id TEXT NOT NULL,
          path TEXT NOT NULL,
          hash TEXT NOT NULL,
          raw_bytes BLOB NOT NULL,
          updated_at REAL NOT NULL,
          PRIMARY KEY (conn_id, path)
        );
        """)
      try exec("""
        CREATE INDEX IF NOT EXISTS idx_publish_log_ws
        ON publish_log(workspace_id, id DESC);
        """)
      try setMeta("schema_version", "3")
    }
  }

  private func ensureWorkspaceColumns() throws {
    let stmt = try prepare("PRAGMA table_info(workspaces);")
    defer { sqlite3_finalize(stmt) }
    var columns = Set<String>()
    while try hasRow(stmt) {
      if let name = colText(stmt, 1) { columns.insert(name) }
    }
    if !columns.contains("display_prefs_json") {
      try exec("ALTER TABLE workspaces ADD COLUMN display_prefs_json TEXT;")
    }
    if !columns.contains("last_opened_at") {
      try exec("ALTER TABLE workspaces ADD COLUMN last_opened_at REAL;")
    }
    if !columns.contains("is_default") {
      try exec("ALTER TABLE workspaces ADD COLUMN is_default INTEGER NOT NULL DEFAULT 0;")
    }
  }

  // MARK: - Transaction & Low-Level Helpers

  public func inTransaction<T>(_ body: () throws -> T) throws -> T {
    lock.lock()
    defer { lock.unlock() }
    let outer = txDepth == 0
    let savepoint = "sp_\(txDepth)"
    // SQLITE_FULL can automatically roll back the entire transaction. Never
    // let a nested call accidentally start a new write in that case.
    if !outer, let db, sqlite3_get_autocommit(db) != 0 {
      throw SQLiteStoreError.sqliteError(code: SQLITE_ABORT, message: "事务已回滚")
    }
    try exec(outer ? "BEGIN IMMEDIATE;" : "SAVEPOINT \(savepoint);")
    txDepth += 1
    defer { txDepth -= 1 }
    do {
      let result = try body()
      try exec(outer ? "COMMIT;" : "RELEASE SAVEPOINT \(savepoint);")
      return result
    } catch {
      if outer {
        try? exec("ROLLBACK;")
      } else {
        try? exec("ROLLBACK TO SAVEPOINT \(savepoint);")
        try? exec("RELEASE SAVEPOINT \(savepoint);")
      }
      throw error
    }
  }

  func exec(_ sql: String) throws {
    guard let db else { throw SQLiteStoreError.openFailed("closed") }
    var errPtr: UnsafeMutablePointer<CChar>?
    let rc = sqlite3_exec(db, sql, nil, nil, &errPtr)
    if rc != SQLITE_OK {
      let msg = errPtr.map { String(cString: $0) } ?? String(cString: sqlite3_errmsg(db))
      sqlite3_free(errPtr)
      throw SQLiteStoreError.sqliteError(code: rc, message: msg)
    }
  }

  private func prepare(_ sql: String) throws -> OpaquePointer {
    guard let db else { throw SQLiteStoreError.openFailed("closed") }
    var stmt: OpaquePointer?
    let rc = sqlite3_prepare_v2(db, sql, -1, &stmt, nil)
    guard rc == SQLITE_OK, let prepared = stmt else {
      throw SQLiteStoreError.sqliteError(code: rc, message: String(cString: sqlite3_errmsg(db)))
    }
    return prepared
  }

  private func bindText(_ stmt: OpaquePointer, _ idx: Int32, _ value: String?) throws {
    let rc: Int32
    if let value {
      rc = sqlite3_bind_text(stmt, idx, value, -1, dorm_sqlite_transient())
    } else {
      rc = sqlite3_bind_null(stmt, idx)
    }
    guard rc == SQLITE_OK else {
      throw SQLiteStoreError.sqliteError(code: rc, message: "bindText failed")
    }
  }

  private func bindBlob(_ stmt: OpaquePointer, _ idx: Int32, _ data: Data) throws {
    let rc = data.withUnsafeBytes { ptr in
      sqlite3_bind_blob(stmt, idx, ptr.baseAddress, Int32(data.count), dorm_sqlite_transient())
    }
    guard rc == SQLITE_OK else {
      throw SQLiteStoreError.sqliteError(code: rc, message: "bindBlob failed")
    }
  }

  private func colText(_ stmt: OpaquePointer, _ idx: Int32) -> String? {
    guard sqlite3_column_type(stmt, idx) != SQLITE_NULL,
      let ptr = sqlite3_column_text(stmt, idx)
    else { return nil }
    return String(cString: ptr)
  }

  private func colBlob(_ stmt: OpaquePointer, _ idx: Int32) -> Data {
    guard let ptr = sqlite3_column_blob(stmt, idx) else { return Data() }
    let count = Int(sqlite3_column_bytes(stmt, idx))
    return Data(bytes: ptr, count: count)
  }

  private func hasRow(_ stmt: OpaquePointer) throws -> Bool {
    let rc = sqlite3_step(stmt)
    if rc == SQLITE_ROW { return true }
    if rc == SQLITE_DONE { return false }
    throw SQLiteStoreError.sqliteError(code: rc, message: db.map { String(cString: sqlite3_errmsg($0)) } ?? "read error")
  }

  private func stepDone(_ stmt: OpaquePointer) throws {
    let rc = sqlite3_step(stmt)
    guard rc == SQLITE_DONE else {
      let msg = db.map { String(cString: sqlite3_errmsg($0)) } ?? "step error"
      throw SQLiteStoreError.sqliteError(code: rc, message: msg)
    }
  }

  // MARK: - Meta

  public func getMeta(_ key: String) throws -> String? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("SELECT value FROM meta WHERE key = ?1;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, key)
    if try hasRow(stmt) {
      return colText(stmt, 0)
    }
    return nil
  }

  public func setMeta(_ key: String, _ value: String) throws {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("INSERT OR REPLACE INTO meta(key, value) VALUES(?1, ?2);")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, key)
    try bindText(stmt, 2, value)
    try stepDone(stmt)
  }

  // MARK: - Legacy JSON Migration

  /// Safe, verified, idempotent migration from DormPanel.json to SQLite.
  /// Preserves the original JSON file intact. Never overwrites with an empty database on failure.
  public func migrateFromLegacyJSONIfNeeded(
    jsonURL: URL,
    isUnlocked: Bool
  ) throws -> MigrationOutcome {
    guard isUnlocked else { throw SQLiteStoreError.deviceLocked }
    return try inTransaction {
      if try getMeta("migrated_from_json") == "1" {
        return .alreadyMigrated
      }

      let existingCount = try workspaceCount()
      if existingCount > 0 {
        try setMeta("migrated_from_json", "1")
        return .alreadyMigrated
      }

      guard FileManager.default.fileExists(atPath: jsonURL.path) else {
        let initial = WorkspaceBook()
        try upsertWorkspaceRow(initial, sortOrder: 0)
        try setMeta("active_index", "0")
        try setMeta("migrated_from_json", "1")
        return .initializedFresh
      }

      let rawData: Data
      do {
        rawData = try Data(contentsOf: jsonURL)
      } catch {
        throw SQLiteStoreError.legacyJSONCorrupt(error.localizedDescription)
      }

      let legacy: WorkspaceLibrary
      do {
        legacy = try decoder.decode(WorkspaceLibrary.self, from: rawData)
        guard !legacy.books.isEmpty, legacy.books.indices.contains(legacy.index) else {
          throw SQLiteStoreError.legacyJSONCorrupt("课表列表为空或索引越界")
        }
      } catch let err as SQLiteStoreError {
        throw err
      } catch {
        throw SQLiteStoreError.legacyJSONCorrupt(error.localizedDescription)
      }

      for (idx, var book) in legacy.books.enumerated() {
        book.syncSavedConnections()
        try upsertWorkspaceRow(book, sortOrder: idx)
      }
      try setMeta("active_index", String(legacy.index))

      // Read-back verification for every single workspace before committing migration.
      let verified = try loadLibrary()
      guard verified.books.count == legacy.books.count, verified.index == legacy.index else {
        throw SQLiteStoreError.migrationVerificationFailed("工作区数量或索引不一致")
      }
      for (expected, actual) in zip(legacy.books, verified.books) {
        guard expected.id == actual.id,
          expected.name == actual.name,
          expected.state == actual.state,
          expected.mode == actual.mode,
          expected.server?.url == actual.server?.url,
          expected.server?.space == actual.server?.space,
          expected.server?.secret == actual.server?.secret,
          expected.server?.revision == actual.server?.revision,
          expected.server?.pending == actual.server?.pending,
          expected.server?.acknowledged == actual.server?.acknowledged,
          expected.dav?.url == actual.dav?.url,
          expected.dav?.secret == actual.dav?.secret,
          expected.dav?.writer == actual.dav?.writer,
          expected.dav?.format == actual.dav?.format,
          expected.dav?.baseline == actual.dav?.baseline,
          expected.dav?.pending == actual.dav?.pending,
          expected.dav?.attempted == actual.dav?.attempted,
          expected.dav?.attemptedPaths == actual.dav?.attemptedPaths,
          expected.dav?.create == actual.dav?.create
        else {
          throw SQLiteStoreError.migrationVerificationFailed("工作区 \(expected.name) 字段核验不一致")
        }
      }

      try setMeta("migrated_from_json", "1")
      return .migratedFromJSON(workspaceCount: verified.books.count)
    }
  }

  // MARK: - Workspaces CRUD & Optimistic Locking

  private func workspaceCount() throws -> Int {
    let stmt = try prepare("SELECT COUNT(*) FROM workspaces;")
    defer { sqlite3_finalize(stmt) }
    return try hasRow(stmt) ? Int(sqlite3_column_int64(stmt, 0)) : 0
  }

  private func encodeOptionalJSON<T: Encodable>(_ value: T?) throws -> String? {
    guard let value else { return nil }
    return String(decoding: try encoder.encode(value), as: UTF8.self)
  }

  private func decodeOptionalJSON<T: Decodable>(_ text: String?, as type: T.Type) throws -> T? {
    guard let text, !text.isEmpty else { return nil }
    return try decoder.decode(type, from: Data(text.utf8))
  }

  private static let workspaceSelectColumns = """
    id, sort_order, name, state, local_revision, mode, days, periods, term,
    active_server_json, active_dav_json, saved_servers_json, saved_davs_json, updated_at,
    display_prefs_json, last_opened_at, is_default
    """

  private func upsertWorkspaceRow(_ book: WorkspaceBook, sortOrder: Int) throws {
    let stmt = try prepare("""
      INSERT OR REPLACE INTO workspaces(
        id, sort_order, name, state, local_revision, mode, days, periods, term,
        active_server_json, active_dav_json, saved_servers_json, saved_davs_json, updated_at,
        display_prefs_json, last_opened_at, is_default
      ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17);
      """)
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, book.id.uuidString)
    sqlite3_bind_int64(stmt, 2, Int64(sortOrder))
    try bindText(stmt, 3, book.name)
    try bindText(stmt, 4, book.state)
    sqlite3_bind_int64(stmt, 5, Int64(book.localRevision))
    try bindText(stmt, 6, book.mode)
    sqlite3_bind_int64(stmt, 7, Int64(book.days))
    sqlite3_bind_int64(stmt, 8, book.periods ? 1 : 0)
    try bindText(stmt, 9, book.term)
    try bindText(stmt, 10, try encodeOptionalJSON(book.server))
    try bindText(stmt, 11, try encodeOptionalJSON(book.dav))
    try bindText(stmt, 12, String(decoding: try encoder.encode(book.savedServers), as: UTF8.self))
    try bindText(stmt, 13, String(decoding: try encoder.encode(book.savedDavs), as: UTF8.self))
    sqlite3_bind_double(stmt, 14, book.updatedAt.timeIntervalSince1970)
    try bindText(stmt, 15, try encodeOptionalJSON(book.displayPrefs))
    sqlite3_bind_double(stmt, 16, book.lastOpenedAt.timeIntervalSince1970)
    sqlite3_bind_int64(stmt, 17, book.isDefaultLaunch ? 1 : 0)
    try stepDone(stmt)
  }

  private func readWorkspaceRow(_ stmt: OpaquePointer) throws -> (book: WorkspaceBook, sortOrder: Int) {
    let idStr = colText(stmt, 0) ?? ""
    guard let id = UUID(uuidString: idStr) else {
      throw SQLiteStoreError.migrationVerificationFailed("无效工作区 ID: \(idStr)")
    }
    let sortOrder = Int(sqlite3_column_int64(stmt, 1))
    let name = colText(stmt, 2) ?? "我的课表"
    let state = colText(stmt, 3) ?? "{}"
    let localRevision = Int(sqlite3_column_int64(stmt, 4))
    let mode = colText(stmt, 5) ?? "本机"
    let days = Int(sqlite3_column_int64(stmt, 6))
    let periods = sqlite3_column_int64(stmt, 7) != 0
    let term = colText(stmt, 8) ?? ""
    let server = try decodeOptionalJSON(colText(stmt, 9), as: Server.self)
    let dav = try decodeOptionalJSON(colText(stmt, 10), as: DAV.self)
    let savedServers = try decodeOptionalJSON(colText(stmt, 11), as: [Server].self) ?? []
    let savedDavs = try decodeOptionalJSON(colText(stmt, 12), as: [DAV].self) ?? []
    let updatedAt = Date(timeIntervalSince1970: sqlite3_column_double(stmt, 13))
    let displayPrefs =
      try decodeOptionalJSON(colText(stmt, 14), as: WorkspaceDisplayPrefs.self) ?? .defaults
    let lastOpenedAt: Date
    if sqlite3_column_type(stmt, 15) == SQLITE_NULL {
      lastOpenedAt = updatedAt
    } else {
      lastOpenedAt = Date(timeIntervalSince1970: sqlite3_column_double(stmt, 15))
    }
    let isDefaultLaunch = sqlite3_column_int64(stmt, 16) != 0
    let book = WorkspaceBook(
      id: id,
      name: name,
      state: state,
      localRevision: localRevision,
      mode: mode,
      server: server,
      dav: dav,
      savedServers: savedServers,
      savedDavs: savedDavs,
      days: days,
      periods: periods,
      term: term,
      displayPrefs: displayPrefs,
      updatedAt: updatedAt,
      lastOpenedAt: lastOpenedAt,
      isDefaultLaunch: isDefaultLaunch
    )
    return (book, sortOrder)
  }

  public func loadLibrary() throws -> WorkspaceLibrary {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "SELECT \(Self.workspaceSelectColumns) FROM workspaces ORDER BY sort_order ASC;")
    defer { sqlite3_finalize(stmt) }
    var books = [WorkspaceBook]()
    while try hasRow(stmt) {
      books.append(try readWorkspaceRow(stmt).book)
    }
    if books.isEmpty {
      let fresh = WorkspaceBook()
      try upsertWorkspaceRow(fresh, sortOrder: 0)
      books = [fresh]
    }
    let rawIndex = Int(try getMeta("active_index") ?? "0") ?? 0
    let safeIndex = books.indices.contains(rawIndex) ? rawIndex : 0
    return WorkspaceLibrary(books: books, index: safeIndex)
  }

  public func loadWorkspace(id: UUID) throws -> WorkspaceBook? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "SELECT \(Self.workspaceSelectColumns) FROM workspaces WHERE id = ?1;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, id.uuidString)
    if try hasRow(stmt) {
      return try readWorkspaceRow(stmt).book
    }
    return nil
  }

  /// Atomically modifies a specific workspace inside a SQLite write transaction.
  /// If `expectedRevision` is provided, rejects the commit with `.staleRevision` if another
  /// window or sync receipt modified the workspace in the meantime.
  @discardableResult
  public func commitWorkspaceEdit(
    workspaceId: UUID,
    expectedRevision: Int? = nil,
    bumpRevision: Bool = false,
    conflictChange: ConflictChange = .unchanged,
    transform: (inout WorkspaceBook) throws -> Void
  ) throws -> WorkspaceBook {
    try inTransaction {
      let stmt = try prepare(
        "SELECT \(Self.workspaceSelectColumns) FROM workspaces WHERE id = ?1;")
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, workspaceId.uuidString)
      guard try hasRow(stmt) else {
        throw SQLiteStoreError.workspaceNotFound(workspaceId)
      }
      var (book, sortOrder) = try readWorkspaceRow(stmt)
      if let expected = expectedRevision, book.localRevision != expected {
        throw SQLiteStoreError.staleRevision(expected: expected, actual: book.localRevision)
      }
      try transform(&book)
      if bumpRevision {
        book.localRevision += 1
      }
      book.updatedAt = Date()
      book.syncSavedConnections()
      try upsertWorkspaceRow(book, sortOrder: sortOrder)
      try applyConflictChange(conflictChange, to: book)
      return book
    }
  }

  @discardableResult
  public func createWorkspace(_ book: WorkspaceBook, select: Bool = true) throws -> WorkspaceLibrary {
    try inTransaction {
      let count = try workspaceCount()
      var copy = book
      copy.syncSavedConnections()
      try upsertWorkspaceRow(copy, sortOrder: count)
      if select {
        try setMeta("active_index", String(count))
      }
      return try loadLibrary()
    }
  }

  @discardableResult
  public func renameWorkspace(id: UUID, newName: String) throws -> WorkspaceBook {
    let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { throw SQLiteStoreError.invalidWorkspaceName }
    return try commitWorkspaceEdit(workspaceId: id, expectedRevision: nil, bumpRevision: false) {
      $0.name = trimmed
    }
  }

  /// Duplicates a workspace into a brand-new independent local copy without cloning
  /// writer identities, device tokens, sync connections, or pending candidates.
  @discardableResult
  public func duplicateWorkspace(id: UUID, newName: String) throws -> WorkspaceBook {
    try inTransaction {
      guard let original = try loadWorkspace(id: id) else {
        throw SQLiteStoreError.workspaceNotFound(id)
      }
      let copy = original.duplicatedAsLocalCopy(name: newName)
      let count = try workspaceCount()
      try upsertWorkspaceRow(copy, sortOrder: count)
      return copy
    }
  }

  /// Computes deletion impact before deleting a local workspace. Remote shared directories are never deleted.
  public func workspaceDeletionImpact(id: UUID) throws -> WorkspaceDeletionImpact {
    lock.lock()
    defer { lock.unlock() }
    guard let book = try loadWorkspace(id: id) else {
      throw SQLiteStoreError.workspaceNotFound(id)
    }
    let hasUnsynced: Bool
    let hasPending: Bool
    if book.mode == "协同服务器", let s = book.server {
      hasPending = s.pending != nil
      hasUnsynced = hasPending || s.acknowledged != book.state
    } else if book.mode == "WebDAV", let d = book.dav {
      hasPending = d.pending != nil
      hasUnsynced = hasPending || d.baseline == nil || d.syncedLocalRevision != book.localRevision
    } else {
      hasPending = false
      hasUnsynced = false
    }
    let hasConflict = (try activeConflict(workspaceId: id.uuidString)) != nil
    let savedCount = book.savedServers.count + book.savedDavs.count
    return WorkspaceDeletionImpact(
      workspaceId: id,
      name: book.name,
      mode: book.mode,
      hasUnsyncedLocalChanges: hasUnsynced,
      hasPendingReceipt: hasPending,
      hasActiveConflict: hasConflict,
      savedConnectionCount: savedCount
    )
  }

  /// Deletes a workspace from local SQLite only (never deletes remote WebDAV or server spaces).
  /// Returns the updated library and Keychain secret IDs belonging exclusively to the deleted workspace.
  public func deleteWorkspace(id: UUID) throws -> (library: WorkspaceLibrary, removedSecretIds: [String]) {
    try inTransaction {
      let current = try loadLibrary()
      guard current.books.count > 1 else {
        throw SQLiteStoreError.cannotDeleteLastWorkspace
      }
      guard let targetIdx = current.books.firstIndex(where: { $0.id == id }) else {
        throw SQLiteStoreError.workspaceNotFound(id)
      }
      let target = current.books[targetIdx]
      let remaining = current.books.filter { $0.id != id }
      let remainingSecrets = Set(remaining.flatMap(\.allSecretIds))
      let removedSecrets = target.allSecretIds.filter { !remainingSecrets.contains($0) }

      let remainingDavIds = Set(remaining.flatMap(\.allDavConnectionIds))
      let removedDavIds = target.allDavConnectionIds.filter { !remainingDavIds.contains($0) }

      for table in ["v3_objects", "v3_receipts", "v3_index", "v3_staging"] {
        for connId in removedDavIds {
          let stmt = try prepare("DELETE FROM \(table) WHERE conn_id = ?1;")
          defer { sqlite3_finalize(stmt) }
          try bindText(stmt, 1, connId)
          try stepDone(stmt)
        }
      }
      for table in ["conflicts", "publish_log"] {
        let stmt = try prepare("DELETE FROM \(table) WHERE workspace_id = ?1;")
        defer { sqlite3_finalize(stmt) }
        try bindText(stmt, 1, id.uuidString)
        try stepDone(stmt)
      }
      let delStmt = try prepare("DELETE FROM workspaces WHERE id = ?1;")
      defer { sqlite3_finalize(delStmt) }
      try bindText(delStmt, 1, id.uuidString)
      try stepDone(delStmt)

      // Re-compact sort_order cleanly
      for (order, book) in remaining.enumerated() {
        let upd = try prepare("UPDATE workspaces SET sort_order = ?1 WHERE id = ?2;")
        defer { sqlite3_finalize(upd) }
        sqlite3_bind_int64(upd, 1, Int64(order))
        try bindText(upd, 2, book.id.uuidString)
        try stepDone(upd)
      }

      let newActiveIndex: Int
      if current.index == targetIdx {
        newActiveIndex = min(targetIdx, remaining.count - 1)
      } else if current.index > targetIdx {
        newActiveIndex = current.index - 1
      } else {
        newActiveIndex = current.index
      }
      try setMeta("active_index", String(max(0, min(newActiveIndex, remaining.count - 1))))
      return (try loadLibrary(), removedSecrets)
    }
  }

  public func setDefaultWorkspace(id: UUID) throws {
    try inTransaction {
      guard try loadWorkspace(id: id) != nil else {
        throw SQLiteStoreError.workspaceNotFound(id)
      }
      try exec("UPDATE workspaces SET is_default = 0;")
      let stmt = try prepare("UPDATE workspaces SET is_default = 1 WHERE id = ?1;")
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, id.uuidString)
      try stepDone(stmt)
    }
  }

  public func touchWorkspaceOpened(id: UUID, at date: Date = Date()) throws {
    try inTransaction {
      let stmt = try prepare("UPDATE workspaces SET last_opened_at = ?1 WHERE id = ?2;")
      defer { sqlite3_finalize(stmt) }
      sqlite3_bind_double(stmt, 1, date.timeIntervalSince1970)
      try bindText(stmt, 2, id.uuidString)
      try stepDone(stmt)
    }
  }

  /// Atomically imports one or more sanitized restored workspaces as fresh independent local spaces.
  @discardableResult
  public func importRestoredWorkspaces(
    _ books: [WorkspaceBook],
    selectFirst: Bool = true
  ) throws -> WorkspaceLibrary {
    guard !books.isEmpty else { return try loadLibrary() }
    return try inTransaction {
      let startOrder = try workspaceCount()
      for (offset, raw) in books.enumerated() {
        let sanitized = WorkspaceBook(
          id: UUID(),
          name: raw.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "恢复的课表" : raw.name,
          state: raw.state,
          localRevision: 0,
          mode: "本机",
          server: nil,
          dav: nil,
          savedServers: [],
          savedDavs: [],
          days: raw.days,
          periods: raw.periods,
          term: raw.term,
          displayPrefs: raw.displayPrefs,
          updatedAt: Date(),
          lastOpenedAt: Date(),
          isDefaultLaunch: false
        )
        try upsertWorkspaceRow(sanitized, sortOrder: startOrder + offset)
      }
      if selectFirst {
        try setMeta("active_index", String(startOrder))
      }
      return try loadLibrary()
    }
  }

  public func setActiveIndex(_ index: Int) throws {
    try inTransaction {
      let count = try workspaceCount()
      guard index >= 0 && index < count else { return }
      try setMeta("active_index", String(index))
    }
  }

  // MARK: - V3 Immutable Object Cache & Receipts

  public func v3ReceiptHash(connId: String, path: String) throws -> String? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("SELECT hash FROM v3_receipts WHERE conn_id = ?1 AND path = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, path)
    return try hasRow(stmt) ? colText(stmt, 0) : nil
  }

  public func putV3Object(connId: String, object: CachedV3Object) throws {
    try inTransaction {
      // Receipt first (mirrors Android SyncV3Cache .ref): immutable identity survives blob quarantine.
      if let receiptHash = try v3ReceiptHash(connId: connId, path: object.path) {
        if receiptHash != object.hash {
          throw SQLiteStoreError.immutableObjectIdentityChanged(path: object.path)
        }
      } else {
        let receiptStmt = try prepare("""
          INSERT INTO v3_receipts(conn_id, path, hash, recorded_at)
          VALUES(?1, ?2, ?3, ?4);
          """)
        defer { sqlite3_finalize(receiptStmt) }
        try bindText(receiptStmt, 1, connId)
        try bindText(receiptStmt, 2, object.path)
        try bindText(receiptStmt, 3, object.hash)
        sqlite3_bind_double(receiptStmt, 4, object.verifiedAt.timeIntervalSince1970)
        try stepDone(receiptStmt)
      }

      let check = try prepare("SELECT hash FROM v3_objects WHERE conn_id = ?1 AND path = ?2;")
      defer { sqlite3_finalize(check) }
      try bindText(check, 1, connId)
      try bindText(check, 2, object.path)
      if sqlite3_step(check) == SQLITE_ROW {
        let existingHash = colText(check, 0)
        if existingHash != object.hash {
          throw SQLiteStoreError.immutableObjectIdentityChanged(path: object.path)
        }
        return
      }
      let stmt = try prepare("""
        INSERT INTO v3_objects(
          conn_id, path, object_id, hash, type, epoch_id, epoch_number,
          descriptor_hash, business_hash, size, raw_bytes, verified_at, pinned
        ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, 1);
        """)
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, connId)
      try bindText(stmt, 2, object.path)
      try bindText(stmt, 3, object.objectId)
      try bindText(stmt, 4, object.hash)
      sqlite3_bind_int64(stmt, 5, Int64(object.type))
      try bindText(stmt, 6, object.epochId)
      sqlite3_bind_int64(stmt, 7, Int64(object.epochNumber))
      try bindText(stmt, 8, object.descriptorHash)
      try bindText(stmt, 9, object.businessHash)
      sqlite3_bind_int64(stmt, 10, Int64(object.rawBytes.count))
      try bindBlob(stmt, 11, object.rawBytes)
      sqlite3_bind_double(stmt, 12, object.verifiedAt.timeIntervalSince1970)
      try stepDone(stmt)
    }
  }

  public func getV3Object(connId: String, path: String) throws -> CachedV3Object? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("""
      SELECT path, object_id, hash, type, epoch_id, epoch_number,
             descriptor_hash, business_hash, raw_bytes, verified_at
      FROM v3_objects WHERE conn_id = ?1 AND path = ?2;
      """)
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, path)
    guard try hasRow(stmt) else { return nil }
    return CachedV3Object(
      path: colText(stmt, 0) ?? path,
      objectId: colText(stmt, 1) ?? "",
      hash: colText(stmt, 2) ?? "",
      type: Int(sqlite3_column_int64(stmt, 3)),
      epochId: colText(stmt, 4) ?? "",
      epochNumber: Int(sqlite3_column_int64(stmt, 5)),
      descriptorHash: colText(stmt, 6) ?? "",
      businessHash: colText(stmt, 7),
      rawBytes: colBlob(stmt, 8),
      verifiedAt: Date(timeIntervalSince1970: sqlite3_column_double(stmt, 9))
    )
  }

  public func hasV3Object(connId: String, path: String) throws -> Bool {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("SELECT 1 FROM v3_objects WHERE conn_id = ?1 AND path = ?2 LIMIT 1;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, path)
    return try hasRow(stmt)
  }

  /// Removes only the corrupted raw blob from `v3_objects` while preserving the immutable
  /// hash receipt in `v3_receipts` so remote re-fetch must match the original verified hash.
  public func quarantineDamagedV3Object(connId: String, path: String) throws {
    try inTransaction {
      let stmt = try prepare("DELETE FROM v3_objects WHERE conn_id = ?1 AND path = ?2;")
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, connId)
      try bindText(stmt, 2, path)
      try stepDone(stmt)
    }
  }

  /// Stores downloaded but not-yet-ancestor-verified bytes on disk so bounded multi-round
  /// cold-join verification never re-downloads objects or holds deep chains in memory.
  /// Never writes to `v3_receipts` or `v3_objects` until full verification succeeds.
  public func putStagedV3Object(connId: String, path: String, hash: String, rawBytes: Data) throws {
    try inTransaction {
      if let receiptHash = try v3ReceiptHash(connId: connId, path: path), receiptHash != hash {
        throw SQLiteStoreError.immutableObjectIdentityChanged(path: path)
      }
      let stmt = try prepare("""
        INSERT OR REPLACE INTO v3_staging(conn_id, path, hash, raw_bytes, updated_at)
        VALUES(?1, ?2, ?3, ?4, ?5);
        """)
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, connId)
      try bindText(stmt, 2, path)
      try bindText(stmt, 3, hash)
      try bindBlob(stmt, 4, rawBytes)
      sqlite3_bind_double(stmt, 5, Date().timeIntervalSince1970)
      try stepDone(stmt)
    }
  }

  public func getStagedV3Object(connId: String, path: String) throws -> (hash: String, rawBytes: Data)? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "SELECT hash, raw_bytes FROM v3_staging WHERE conn_id = ?1 AND path = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, path)
    guard try hasRow(stmt) else { return nil }
    return (colText(stmt, 0) ?? "", colBlob(stmt, 1))
  }

  public func removeStagedV3Object(connId: String, path: String) throws {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("DELETE FROM v3_staging WHERE conn_id = ?1 AND path = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, path)
    try stepDone(stmt)
  }

  public func stagedV3ObjectCount(connId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("SELECT COUNT(*) FROM v3_staging WHERE conn_id = ?1;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    return try hasRow(stmt) ? Int(sqlite3_column_int64(stmt, 0)) : 0
  }

  /// Removes all cached V3 objects, receipts, staging blobs, and index rows for a removed connection.
  public func deleteV3ConnectionData(connId: String) throws {
    try inTransaction {
      for table in ["v3_objects", "v3_receipts", "v3_index", "v3_staging"] {
        let stmt = try prepare("DELETE FROM \(table) WHERE conn_id = ?1;")
        defer { sqlite3_finalize(stmt) }
        try bindText(stmt, 1, connId)
        try stepDone(stmt)
      }
    }
  }

  // MARK: - V3 Paged Incremental Index

  public func indexGet(connId: String, ns: String, key: String) throws -> String? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "SELECT value_json FROM v3_index WHERE conn_id = ?1 AND ns = ?2 AND key = ?3;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    try bindText(stmt, 3, key)
    return try hasRow(stmt) ? colText(stmt, 0) : nil
  }

  public func indexPut(connId: String, ns: String, key: String, valueJson: String) throws {
    try inTransaction {
      let nextSeq = try indexLastSeq(connId: connId, ns: ns) + 1
      let stmt = try prepare("""
        INSERT INTO v3_index(conn_id, ns, key, seq, value_json)
        VALUES(?1, ?2, ?3, ?4, ?5)
        ON CONFLICT(conn_id, ns, key) DO UPDATE SET
          value_json = excluded.value_json;
        """)
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, connId)
      try bindText(stmt, 2, ns)
      try bindText(stmt, 3, key)
      sqlite3_bind_int64(stmt, 4, nextSeq)
      try bindText(stmt, 5, valueJson)
      try stepDone(stmt)
    }
  }

  public func indexRemove(connId: String, ns: String, key: String) throws {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "DELETE FROM v3_index WHERE conn_id = ?1 AND ns = ?2 AND key = ?3;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    try bindText(stmt, 3, key)
    try stepDone(stmt)
  }

  public func indexRemoveNamespace(connId: String, ns: String) throws {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("DELETE FROM v3_index WHERE conn_id = ?1 AND ns = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    try stepDone(stmt)
  }

  public func indexPage(
    connId: String,
    ns: String,
    afterSeq: Int64 = 0,
    limit: Int = 64,
    ceiling: Int64? = nil
  ) throws -> [IndexRow] {
    lock.lock()
    defer { lock.unlock() }
    let sql =
      ceiling == nil
      ? "SELECT key, seq, value_json FROM v3_index WHERE conn_id = ?1 AND ns = ?2 AND seq > ?3 ORDER BY seq ASC LIMIT ?4;"
      : "SELECT key, seq, value_json FROM v3_index WHERE conn_id = ?1 AND ns = ?2 AND seq > ?3 AND seq <= ?5 ORDER BY seq ASC LIMIT ?4;"
    let stmt = try prepare(sql)
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    sqlite3_bind_int64(stmt, 3, afterSeq)
    sqlite3_bind_int64(stmt, 4, Int64(limit))
    if let ceiling {
      sqlite3_bind_int64(stmt, 5, ceiling)
    }
    var rows = [IndexRow]()
    while try hasRow(stmt) {
      rows.append(
        IndexRow(
          key: colText(stmt, 0) ?? "",
          seq: sqlite3_column_int64(stmt, 1),
          valueJson: colText(stmt, 2) ?? "{}"
        ))
    }
    return rows
  }

  public func indexCount(connId: String, ns: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("SELECT COUNT(*) FROM v3_index WHERE conn_id = ?1 AND ns = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    return try hasRow(stmt) ? Int(sqlite3_column_int64(stmt, 0)) : 0
  }

  public func indexLastSeq(connId: String, ns: String) throws -> Int64 {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare(
      "SELECT COALESCE(MAX(seq), 0) FROM v3_index WHERE conn_id = ?1 AND ns = ?2;")
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, connId)
    try bindText(stmt, 2, ns)
    return try hasRow(stmt) ? sqlite3_column_int64(stmt, 0) : 0
  }

  public func v3Diagnostics(connId: String) throws -> V3IndexDiagnostics {
    lock.lock()
    defer { lock.unlock() }
    let objStmt = try prepare(
      "SELECT COUNT(*), COALESCE(SUM(size), 0) FROM v3_objects WHERE conn_id = ?1;")
    defer { sqlite3_finalize(objStmt) }
    try bindText(objStmt, 1, connId)
    var cachedObjects = 0
    var cachedBytes: Int64 = 0
    if try hasRow(objStmt) {
      cachedObjects = Int(sqlite3_column_int64(objStmt, 0))
      cachedBytes = sqlite3_column_int64(objStmt, 1)
    }
    let initialRaw = try indexGet(connId: connId, ns: "control", key: "initialComplete")
    let initialComplete = initialRaw?.contains("true") == true
    return V3IndexDiagnostics(
      cachedObjects: cachedObjects,
      cachedBytes: cachedBytes,
      verifiedNodes: try indexCount(connId: connId, ns: "node"),
      frontierCount: try indexCount(connId: connId, ns: "frontier"),
      pendingScans: try indexCount(connId: connId, ns: "scan"),
      pendingTodos: try indexCount(connId: connId, ns: "todo"),
      observedErrors: try indexCount(connId: connId, ns: "error"),
      epochCount: try indexCount(connId: connId, ns: "epoch"),
      initialComplete: initialComplete
    )
  }

  // MARK: - Conflicts & Publish Log

  public func saveConflict(_ conflict: StoredConflict) throws {
    try inTransaction {
      let stmt = try prepare("""
        INSERT OR REPLACE INTO conflicts(
          id, workspace_id, kind, payload_json, local_revision, created_at, resolved_at, choice_json
        ) VALUES(?1, ?2, ?3, ?4, ?5, ?6, NULL, NULL);
        """)
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, conflict.id)
      try bindText(stmt, 2, conflict.workspaceId)
      try bindText(stmt, 3, conflict.kind)
      try bindText(stmt, 4, conflict.payloadJson)
      sqlite3_bind_int64(stmt, 5, Int64(conflict.localRevision))
      sqlite3_bind_double(stmt, 6, conflict.createdAt.timeIntervalSince1970)
      try stepDone(stmt)
    }
  }

  public func activeConflict(workspaceId: String) throws -> StoredConflict? {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("""
      SELECT id, workspace_id, kind, payload_json, local_revision, created_at
      FROM conflicts
      WHERE workspace_id = ?1 AND resolved_at IS NULL
      ORDER BY created_at DESC LIMIT 1;
      """)
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, workspaceId)
    guard try hasRow(stmt) else { return nil }
    return StoredConflict(
      id: colText(stmt, 0) ?? "",
      workspaceId: colText(stmt, 1) ?? workspaceId,
      kind: colText(stmt, 2) ?? "dav",
      payloadJson: colText(stmt, 3) ?? "{}",
      localRevision: Int(sqlite3_column_int64(stmt, 4)),
      createdAt: Date(timeIntervalSince1970: sqlite3_column_double(stmt, 5))
    )
  }

  public func resolveConflict(id: String, choiceJson: String?) throws {
    try inTransaction {
      let wsStmt = try prepare("SELECT workspace_id FROM conflicts WHERE id = ?1;")
      defer { sqlite3_finalize(wsStmt) }
      try bindText(wsStmt, 1, id)
      let workspaceId = try hasRow(wsStmt) ? colText(wsStmt, 0) : nil

      let stmt = try prepare(
        "UPDATE conflicts SET resolved_at = ?2, choice_json = ?3, payload_json = '{}' WHERE id = ?1;")
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, id)
      sqlite3_bind_double(stmt, 2, Date().timeIntervalSince1970)
      try bindText(stmt, 3, choiceJson)
      try stepDone(stmt)

      if let workspaceId {
        try trimResolvedConflicts(workspaceId: workspaceId)
      }
    }
  }

  public func clearActiveConflicts(workspaceId: String) throws {
    try inTransaction {
      let stmt = try prepare(
        "UPDATE conflicts SET resolved_at = ?2, payload_json = '{}' WHERE workspace_id = ?1 AND resolved_at IS NULL;")
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, workspaceId)
      sqlite3_bind_double(stmt, 2, Date().timeIntervalSince1970)
      try stepDone(stmt)
      try trimResolvedConflicts(workspaceId: workspaceId)
    }
  }

  private func trimResolvedConflicts(workspaceId: String, keep: Int = 20) throws {
    let trim = try prepare("""
      DELETE FROM conflicts
      WHERE workspace_id = ?1 AND resolved_at IS NOT NULL AND id NOT IN (
        SELECT id FROM conflicts
        WHERE workspace_id = ?1 AND resolved_at IS NOT NULL
        ORDER BY resolved_at DESC LIMIT ?2
      );
      """)
    defer { sqlite3_finalize(trim) }
    try bindText(trim, 1, workspaceId)
    sqlite3_bind_int64(trim, 2, Int64(keep))
    try stepDone(trim)
  }

  public func appendPublishLog(
    workspaceId: String,
    mode: String,
    phase: String,
    targetPath: String? = nil,
    hash: String? = nil,
    detail: String
  ) throws {
    try inTransaction {
      let stmt = try prepare("""
        INSERT INTO publish_log(workspace_id, mode, phase, target_path, hash, detail, created_at)
        VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7);
        """)
      defer { sqlite3_finalize(stmt) }
      try bindText(stmt, 1, workspaceId)
      try bindText(stmt, 2, mode)
      try bindText(stmt, 3, phase)
      try bindText(stmt, 4, targetPath)
      try bindText(stmt, 5, hash)
      try bindText(stmt, 6, String(detail.prefix(512)))
      sqlite3_bind_double(stmt, 7, Date().timeIntervalSince1970)
      try stepDone(stmt)

      // Keep recent 500 entries per workspace to bound storage growth.
      let trim = try prepare("""
        DELETE FROM publish_log
        WHERE workspace_id = ?1 AND id NOT IN (
          SELECT id FROM publish_log WHERE workspace_id = ?1 ORDER BY id DESC LIMIT 500
        );
        """)
      defer { sqlite3_finalize(trim) }
      try bindText(trim, 1, workspaceId)
      try stepDone(trim)
    }
  }

  public func recentPublishLogs(workspaceId: String, limit: Int = 50) throws -> [PublishLogEntry] {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepare("""
      SELECT id, workspace_id, mode, phase, target_path, hash, detail, created_at
      FROM publish_log WHERE workspace_id = ?1
      ORDER BY id DESC LIMIT ?2;
      """)
    defer { sqlite3_finalize(stmt) }
    try bindText(stmt, 1, workspaceId)
    sqlite3_bind_int64(stmt, 2, Int64(limit))
    var result = [PublishLogEntry]()
    while try hasRow(stmt) {
      result.append(
        PublishLogEntry(
          id: sqlite3_column_int64(stmt, 0),
          workspaceId: colText(stmt, 1) ?? workspaceId,
          mode: colText(stmt, 2) ?? "",
          phase: colText(stmt, 3) ?? "",
          targetPath: colText(stmt, 4),
          hash: colText(stmt, 5),
          detail: colText(stmt, 6) ?? "",
          createdAt: Date(timeIntervalSince1970: sqlite3_column_double(stmt, 7))
        ))
    }
    return result
  }
}
