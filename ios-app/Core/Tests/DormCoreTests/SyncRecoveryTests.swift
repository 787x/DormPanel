import Foundation
import XCTest
@testable import DormCore

final class SyncRecoveryTests: XCTestCase {
  private func database() throws -> URL {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    addTeardownBlock { try FileManager.default.removeItem(at: dir) }
    return dir.appendingPathComponent("recovery.sqlite")
  }

  func testReceiptAndResolutionRollbackAndStaleWindow() throws {
    let url = try database()
    let db = try SQLiteStore(url: url)
    let book = try db.loadLibrary().books[0]
    let id = book.id
    var dav = DAV(url: "https://example.org", secret: "test", format: 4, create: false)
    dav.pending = "immutable bytes"
    dav.pendingCapture = DAVCapture(capturedLocal: "before", capturedRevision: 0)
    try db.commitWorkspaceEdit(workspaceId: id) { $0.dav = dav }
    let row = StoredConflict(id: "first", workspaceId: id.uuidString, kind: "dav-receipt-replay",
      payloadJson: "{}", localRevision: 0, createdAt: Date())
    func receive() throws {
      try db.commitWorkspaceEdit(workspaceId: id, expectedRevision: 0, conflictChange: .create(row)) {
        $0.dav?.finish()
        $0.dav?.baseline = "confirmed"
      }
    }
    try db.exec("CREATE TEMP TRIGGER interrupt BEFORE INSERT ON conflicts BEGIN SELECT RAISE(ABORT,'fault'); END")
    XCTAssertThrowsError(try receive())
    let reopened = try SQLiteStore(url: url)
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.dav, dav)
    XCTAssertNil(try reopened.activeConflict(workspaceId: id.uuidString))
    try db.exec("DROP TRIGGER interrupt")
    try receive()
    XCTAssertNil(try reopened.loadWorkspace(id: id)?.dav?.pending)
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.dav?.baseline, "confirmed")
    func resolve(_ token: String) throws {
      try db.commitWorkspaceEdit(workspaceId: id, expectedRevision: 0, bumpRevision: true,
        conflictChange: .replace(token, nil)) { $0.state = "chosen" }
    }
    try db.exec("CREATE TEMP TRIGGER interrupt BEFORE UPDATE ON conflicts BEGIN SELECT RAISE(ABORT,'fault'); END")
    XCTAssertThrowsError(try resolve(row.id))
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.state, book.state)
    XCTAssertEqual(try reopened.activeConflict(workspaceId: id.uuidString)?.id, row.id)
    try db.exec("DROP TRIGGER interrupt")

    let next = StoredConflict(id: "second", workspaceId: id.uuidString, kind: row.kind,
      payloadJson: "{}", localRevision: 0, createdAt: Date())
    try db.commitWorkspaceEdit(workspaceId: id, conflictChange: .replace(row.id, next)) { _ in }
    XCTAssertThrowsError(try resolve(row.id))
    try resolve(next.id)
    XCTAssertNil(try reopened.activeConflict(workspaceId: id.uuidString))
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.state, "chosen")
    XCTAssertThrowsError(try resolve(next.id))
  }

  func testFullDiskPreservesCommittedSnapshot() throws {
    let url = try database()
    let db = try SQLiteStore(url: url)
    let book = try db.loadLibrary().books[0]
    try db.exec("PRAGMA max_page_count=1")
    XCTAssertThrowsError(try db.commitWorkspaceEdit(workspaceId: book.id, bumpRevision: true) {
      $0.state = String(repeating: "x", count: 2_000_000)
    }) { error in
      guard case SQLiteStoreError.sqliteError(code: 13, message: _) = error else {
        return XCTFail("Expected SQLITE_FULL, got \(error)")
      }
    }
    let saved = try SQLiteStore(url: url).loadWorkspace(id: book.id)
    XCTAssertEqual(saved?.state, book.state)
    XCTAssertEqual(saved?.localRevision, book.localRevision)
  }

  @MainActor func testAuditRestartGrowthAndCorruption() async throws {
    let url = try database()
    let db = try SQLiteStore(url: url)
    let id = "audit"
    for key in ["a","b"] { try db.indexPut(connId: id, ns: "node", key: key, valueJson: "{}") }
    var reads = [String]()
    try await db.auditObjects(connId: id, limit: 1) { reads.append($0) }
    let other = try SQLiteStore(url: url)
    try await other.auditObjects(connId: id, limit: 1) { reads.append($0) }
    XCTAssertTrue(try db.auditCurrent(id))
    try db.indexPut(connId: id, ns: "node", key: "c", valueJson: "{}")
    XCTAssertFalse(try db.auditCurrent(id))
    do {
      try await other.auditObjects(connId: id, limit: 16) { key in
        reads.append(key)
        if key == "b" { throw URLError(.cannotDecodeContentData) }
      }
      XCTFail("corruption accepted")
    } catch URLError.cannotDecodeContentData {}
    XCTAssertFalse(try db.auditCurrent(id))
    try await db.auditObjects(connId: id, limit: 16) { reads.append($0) }
    XCTAssertEqual(reads, ["a","b","a","b","b","c"])
    XCTAssertTrue(try other.auditCurrent(id))
  }
}
