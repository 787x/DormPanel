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
    let row = StoredConflict(
      id: "first", workspaceId: id.uuidString, kind: "dav-receipt-replay",
      payloadJson: "{}", localRevision: 0, createdAt: Date())
    func receive() throws {
      try db.commitWorkspaceEdit(workspaceId: id, expectedRevision: 0, conflictChange: .create(row))
      {
        $0.dav?.finish()
        $0.dav?.baseline = "confirmed"
      }
    }
    try db.exec(
      "CREATE TEMP TRIGGER interrupt BEFORE INSERT ON conflicts BEGIN SELECT RAISE(ABORT,'fault'); END"
    )
    XCTAssertThrowsError(try receive())
    let reopened = try SQLiteStore(url: url)
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.dav, dav)
    XCTAssertNil(try reopened.activeConflict(workspaceId: id.uuidString))
    try db.exec("DROP TRIGGER interrupt")
    try receive()
    XCTAssertNil(try reopened.loadWorkspace(id: id)?.dav?.pending)
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.dav?.baseline, "confirmed")
    func resolve(_ token: String) throws {
      try db.commitWorkspaceEdit(
        workspaceId: id, expectedRevision: 0, bumpRevision: true,
        conflictChange: .replace(token, nil)
      ) { $0.state = "chosen" }
    }
    try db.exec(
      "CREATE TEMP TRIGGER interrupt BEFORE UPDATE ON conflicts BEGIN SELECT RAISE(ABORT,'fault'); END"
    )
    XCTAssertThrowsError(try resolve(row.id))
    XCTAssertEqual(try reopened.loadWorkspace(id: id)?.state, book.state)
    XCTAssertEqual(try reopened.activeConflict(workspaceId: id.uuidString)?.id, row.id)
    try db.exec("DROP TRIGGER interrupt")

    let next = StoredConflict(
      id: "second", workspaceId: id.uuidString, kind: row.kind,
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
    XCTAssertThrowsError(
      try db.commitWorkspaceEdit(workspaceId: book.id, bumpRevision: true) {
        $0.state = String(repeating: "x", count: 2_000_000)
      }
    ) { error in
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
    for key in ["a", "b"] { try db.indexPut(connId: id, ns: "node", key: key, valueJson: "{}") }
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
    XCTAssertEqual(reads, ["a", "b", "a", "b", "b", "c"])
    XCTAssertTrue(try other.auditCurrent(id))
  }

  #if os(Linux)
    func testSIGKILLAtReceiptBoundary() throws {
      // Run the exact same XCTest in a child, with a private WAL database.
      let env = ProcessInfo.processInfo.environment
      if let path = env["DORM_TEST_CHILD_DATABASE"], let stage = env["DORM_TEST_KILL_POINT"] {
        let db = try SQLiteStore(url: URL(fileURLWithPath: path))
        let id = try db.loadLibrary().books[0].id
        let row = StoredConflict(
          id: "receipt", workspaceId: id.uuidString,
          kind: "dav-receipt-replay", payloadJson: "{}", localRevision: 0, createdAt: Date())
        try db.inTransaction {
          try db.commitWorkspaceEdit(
            workspaceId: id, expectedRevision: 0, conflictChange: .create(row)
          ) {
            $0.dav?.finish()
            $0.dav?.baseline = "new"
          }
          if stage == "before" { kill(getpid(), SIGKILL) }
        }
        kill(getpid(), SIGKILL)
        return
      }
      let url = try database()
      let id: UUID
      do {
        let db = try SQLiteStore(url: url)
        id = try db.loadLibrary().books[0].id
        var dav = DAV(url: "https://example.org", secret: "test", format: 4, create: false)
        dav.pending = "candidate"
        dav.pendingCapture = DAVCapture(capturedLocal: "before", capturedRevision: 0)
        dav.mark("path")
        try db.commitWorkspaceEdit(workspaceId: id) { $0.dav = dav }
      }
      for point in ["before", "after"] {
        let child = Process()
        child.executableURL = URL(fileURLWithPath: CommandLine.arguments[0])
        child.arguments = ["DormCoreTests.SyncRecoveryTests/testSIGKILLAtReceiptBoundary"]
        child.environment = env.merging([
          "DORM_TEST_CHILD_DATABASE": url.path, "DORM_TEST_KILL_POINT": point,
        ]) { _, new in new }
        try child.run()
        child.waitUntilExit()
        XCTAssertEqual(child.terminationReason, .uncaughtSignal)
        XCTAssertEqual(child.terminationStatus, SIGKILL)
        let reopened = try SQLiteStore(url: url)
        let dav = try XCTUnwrap(reopened.loadWorkspace(id: id)?.dav)
        let conflict = try reopened.activeConflict(workspaceId: id.uuidString)
        if point == "before" {
          XCTAssertEqual(dav.pending, "candidate")
          XCTAssertEqual(dav.pendingCapture?.capturedLocal, "before")
          XCTAssertFalse(dav.canCreate("path"))
          XCTAssertNil(dav.baseline)
          XCTAssertNil(conflict)
        } else {
          XCTAssertNil(dav.pending)
          XCTAssertNil(dav.pendingCapture)
          XCTAssertEqual(dav.baseline, "new")
          XCTAssertEqual(conflict?.id, "receipt")
        }
      }
    }
  #endif

  @MainActor func testTimeoutLostResponseAndStale404DoNotRepeatPut() async throws {
    let bytes = Data([1, 2, 3])
    var attempts = 0
    var remote: Data?
    func publish() async throws {
      try await ImmutablePublication.confirm(bytes: bytes, canCreate: attempts == 0) {
        remote
      } put: {
        attempts += 1
        throw URLError(.timedOut)
      }
    }
    do {
      try await publish()
      XCTFail("expected timeout")
    } catch URLError.timedOut {}
    do {
      try await publish()
      XCTFail("unexpected retry")
    } catch SyncRecoveryError.uncertainUpload {}
    remote = Data([3, 2, 1])
    do {
      try await publish()
      XCTFail("corrupt receipt")
    } catch SyncRecoveryError.readbackMismatch {}
    remote = bytes
    try await publish()
    XCTAssertEqual(attempts, 1)
  }

  @MainActor func testReceiptReplayAndRecheckWithNewEdits() async throws {
    var dav = DAV(url: "https://example.org", secret: "test", format: 3, create: false)
    dav.baseline = "verified"
    dav.pending = "candidate"
    dav.pendingCapture = DAVCapture(capturedLocal: "{}", capturedRevision: 0)
    var book = WorkspaceBook(
      state: #"{"sharedRecords":["private"]}"#, localRevision: 1, mode: "WebDAV", dav: dav)
    let receipt = try await DAVReceipt.plan(
      snapshot: book, binding: dav, captured: "{}",
      published: ["entries": []], tips: ["tip"]
    ) { op, state, _ in
      if op == "validate" { return state }
      XCTAssertEqual(op, "davReplay")
      return
        #"{"hasConflict":true,"conflicts":[{"key":"field"}],"base":{},"remote":{"entries":[]}}"#
    }
    XCTAssertEqual(receipt.outcome, .conflict)
    try receipt.apply(to: &book)
    guard case .create(let row) = receipt.change else { return XCTFail("missing receipt") }
    XCTAssertThrowsError(try receipt.apply(to: &book))
    book.localRevision += 1
    XCTAssertThrowsError(
      try SyncDecision.plan(for: book, row: row, choices: ["field": "local"]) { _, _, _ in
        XCTFail("stale choices reached planner")
        return "{}"
      })
    let checked = try SyncDecision.plan(for: book, row: row, choices: nil) { op, state, args in
      if op == "validate" { return state }
      XCTAssertNil(args["choice"])
      XCTAssertNotNil(args["capturedLocal"])
      return #"{"hasConflict":true,"conflicts":[{"key":"new"}]}"#
    }
    guard case .replace(_, let next?) = checked.change else { return XCTFail("lost conflict") }
    let resolved = try SyncDecision.plan(for: book, row: next, choices: ["new": "remote"]) {
      op, state, _ in
      if op == "validate" { return state }
      return #"{"hasConflict":false,"state":{"entries":[]}}"#
    }
    XCTAssertTrue(resolved.state.contains("private"))
    XCTAssertFalse(resolved.needsReview)
  }

  func testDecisionContinuesAfterReopenAndStagesExactCapture() throws {
    let url = try database()
    let db = try SQLiteStore(url: url)
    let id = try db.loadLibrary().books[0].id
    let payload = """
      {"kind":"dav-merge","revision":0,"book":"\(id.uuidString)","state":"{}",
       "groups":[{"key":"remote:1:a"}],"args":{}}
      """
    let row = StoredConflict(
      id: "first", workspaceId: id.uuidString, kind: "dav-merge",
      payloadJson: payload, localRevision: 0, createdAt: Date())
    let book = try db.commitWorkspaceEdit(workspaceId: id, conflictChange: .create(row)) {
      $0.mode = "WebDAV"
      $0.dav = DAV(url: "https://example.org", secret: "test", format: 4, create: false)
    }
    let step = try SyncDecision.plan(for: book, row: row, choices: ["remote:1:a": "remote"]) {
      _, _, _ in
      #"{"status":"CONFLICT","conflictScope":"local","conflicts":[{"key":"local:0:a"}]}"#
    }
    XCTAssertTrue(step.needsReview)
    try db.commitWorkspaceEdit(workspaceId: id, expectedRevision: 0, conflictChange: step.change) {
      $0.dav = step.dav
    }
    let other = try SQLiteStore(url: url)
    let next = try XCTUnwrap(other.activeConflict(workspaceId: id.uuidString))
    let result = try SyncDecision.plan(for: book, row: next, choices: ["local:0:a": "local"]) {
      _, _, args in
      XCTAssertEqual(
        args["choice"] as? [String: String], ["remote:1:a": "remote", "local:0:a": "local"])
      return #"{"status":"PUBLISH","objects":[{"path":"a","bytes":"YQ=="}]}"#
    }
    try other.commitWorkspaceEdit(
      workspaceId: id, expectedRevision: 0, conflictChange: result.change
    ) {
      $0.dav = result.dav
    }
    XCTAssertNil(try db.activeConflict(workspaceId: id.uuidString))
    let pending = try XCTUnwrap(db.loadWorkspace(id: id)?.dav)
    XCTAssertEqual(pending.pendingCapture?.capturedLocal, book.state)
    XCTAssertEqual(pending.pending, result.dav.pending)
  }
}
