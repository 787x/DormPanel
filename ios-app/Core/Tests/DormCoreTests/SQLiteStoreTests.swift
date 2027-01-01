import Foundation
import XCTest

@testable import DormCore

final class SQLiteStoreTests: XCTestCase {
  private func tempDir() throws -> URL {
    let dir = URL(fileURLWithPath: NSTemporaryDirectory())
      .appendingPathComponent("dorm-sqlite-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  func testEndpointPolicy() throws {
    let https = try EndpointPolicy.validate("https://sync.example.com/dav")
    XCTAssertTrue(https.isHTTPS)
    XCTAssertFalse(https.isPrivateOrLocal)

    // Default ECS address is private/CGNAT and requires explicit HTTP confirmation
    XCTAssertThrowsError(
      try EndpointPolicy.validate("http://100.93.75.119:8780", allowInsecureLocalHTTP: false)
    ) { err in
      XCTAssertEqual(
        err as? EndpointPolicyError, .localHTTPRequiresConfirmation(host: "100.93.75.119"))
    }
    let ecs = try EndpointPolicy.validate("http://100.93.75.119:8780", allowInsecureLocalHTTP: true)
    XCTAssertFalse(ecs.isHTTPS)
    XCTAssertTrue(ecs.isKnownECSDefault)

    // Public HTTP must be rejected even if allowInsecureLocalHTTP is true
    XCTAssertThrowsError(
      try EndpointPolicy.validate("http://example.com:8780", allowInsecureLocalHTTP: true)
    ) { err in
      XCTAssertEqual(err as? EndpointPolicyError, .publicHTTPNotAllowed(host: "example.com"))
    }

    // Private LAN HTTP requires explicit confirmation
    XCTAssertThrowsError(
      try EndpointPolicy.validate("http://192.168.1.50:8780", allowInsecureLocalHTTP: false)
    ) { err in
      XCTAssertEqual(
        err as? EndpointPolicyError, .localHTTPRequiresConfirmation(host: "192.168.1.50"))
    }
    let lan = try EndpointPolicy.validate("http://192.168.1.50:8780", allowInsecureLocalHTTP: true)
    XCTAssertFalse(lan.isHTTPS)
    XCTAssertTrue(lan.isPrivateOrLocal)

    // Tailscale CGNAT HTTP allowed with confirmation
    let ts = try EndpointPolicy.validate("http://100.100.1.2:8780", allowInsecureLocalHTTP: true)
    XCTAssertTrue(ts.isPrivateOrLocal)

    // Credentials or query in URL rejected
    XCTAssertThrowsError(try EndpointPolicy.validate("https://user:pass@example.com")) { err in
      XCTAssertEqual(err as? EndpointPolicyError, .credentialsInURLNotAllowed)
    }
    XCTAssertThrowsError(try EndpointPolicy.validate("https://example.com?token=1")) { err in
      XCTAssertEqual(err as? EndpointPolicyError, .queryOrFragmentNotAllowed)
    }
  }

  func testNetworkDiagnostics() {
    let ats = NetworkDiagnostic.diagnose(
      error: URLError(.appTransportSecurityRequiresSecureConnection))
    XCTAssertTrue(ats.category.contains("ATS"))

    let tls = NetworkDiagnostic.diagnose(error: URLError(.serverCertificateUntrusted))
    XCTAssertTrue(tls.category.contains("TLS"))

    let http403 = NetworkDiagnostic.diagnoseHTTPStatus(403, serverMessage: "需要会话")
    XCTAssertTrue(http403.category.contains("403"))
    XCTAssertTrue(http403.suggestion.contains("账号会话"))
  }

  func testLegacyJSONMigrationPreservesPendingAndIsIdempotent() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let jsonURL = dir.appendingPathComponent("DormPanel.json")
    let dbURL = dir.appendingPathComponent("DormPanel.sqlite")

    var server = Server(url: "https://sync.example.com", space: "space-1", secret: "sec-1")
    server.revision = 7
    server.acknowledged = "{\"entries\":[]}"
    server.pending = Capture(state: "{\"entries\":[1]}", revision: 7)

    var dav = DAV(url: "https://dav.example.com", secret: "sec-2", format: 4, create: false)
    dav.baseline = "abc123"
    dav.pending = "{\"objects\":[{\"path\":\"p1\"}]}"
    dav.attempted = "legacy-p0"
    dav.mark("p1")

    let book1 = WorkspaceBook(
      name: "主课表", state: "{\"entries\":[1]}", mode: "协同服务器", server: server, dav: dav)
    let book2 = WorkspaceBook(name: "备份课表", state: "{}", mode: "本机")
    let legacy = WorkspaceLibrary(books: [book1, book2], index: 1)
    try JSONEncoder().encode(legacy).write(to: jsonURL)

    let store = try SQLiteStore(url: dbURL)

    // Locked device must refuse migration
    XCTAssertThrowsError(
      try store.migrateFromLegacyJSONIfNeeded(jsonURL: jsonURL, isUnlocked: false)
    ) { err in
      XCTAssertEqual(err as? SQLiteStoreError, .deviceLocked)
    }

    // Unlocked migration succeeds and preserves original JSON
    let outcome = try store.migrateFromLegacyJSONIfNeeded(jsonURL: jsonURL, isUnlocked: true)
    XCTAssertEqual(outcome, .migratedFromJSON(workspaceCount: 2))
    XCTAssertTrue(FileManager.default.fileExists(atPath: jsonURL.path))

    let loaded = try store.loadLibrary()
    XCTAssertEqual(loaded.books.count, 2)
    XCTAssertEqual(loaded.index, 1)
    XCTAssertEqual(loaded.books[0].server?.pending, server.pending)
    XCTAssertEqual(loaded.books[0].dav?.writer, dav.writer)
    XCTAssertEqual(loaded.books[0].dav?.pending, dav.pending)
    XCTAssertFalse(loaded.books[0].dav?.canCreate("p1") ?? true)
    XCTAssertFalse(loaded.books[0].dav?.canCreate("legacy-p0") ?? true)

    // Re-running migration on restart is a no-op
    let second = try store.migrateFromLegacyJSONIfNeeded(jsonURL: jsonURL, isUnlocked: true)
    XCTAssertEqual(second, .alreadyMigrated)
  }

  func testCorruptLegacyJSONRefusesEmptyOverwrite() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let jsonURL = dir.appendingPathComponent("DormPanel.json")
    let dbURL = dir.appendingPathComponent("DormPanel.sqlite")
    try Data("{corrupt json".utf8).write(to: jsonURL)

    let store = try SQLiteStore(url: dbURL)
    XCTAssertThrowsError(
      try store.migrateFromLegacyJSONIfNeeded(jsonURL: jsonURL, isUnlocked: true))
    XCTAssertNil(try store.getMeta("migrated_from_json"))
  }

  func testOptimisticRevisionLockingForMultiWindowEdits() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let store = try SQLiteStore(url: dir.appendingPathComponent("DormPanel.sqlite"))
    _ = try store.migrateFromLegacyJSONIfNeeded(
      jsonURL: dir.appendingPathComponent("missing.json"), isUnlocked: true)
    let lib = try store.loadLibrary()
    let id = lib.books[0].id

    // Window A reads revision 0 and commits -> revision 1
    let updated = try store.commitWorkspaceEdit(
      workspaceId: id, expectedRevision: 0, bumpRevision: true
    ) { $0.state = "{\"a\":1}" }
    XCTAssertEqual(updated.localRevision, 1)

    // Window B still holds revision 0 -> rejected with staleRevision
    XCTAssertThrowsError(
      try store.commitWorkspaceEdit(workspaceId: id, expectedRevision: 0, bumpRevision: true) {
        $0.state = "{\"b\":2}"
      }
    ) { err in
      XCTAssertEqual(err as? SQLiteStoreError, .staleRevision(expected: 0, actual: 1))
    }

    // State remains Window A's committed value
    XCTAssertEqual(try store.loadWorkspace(id: id)?.state, "{\"a\":1}")
  }

  func testV3ObjectCacheImmutabilityAndPagedIndex() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let store = try SQLiteStore(url: dir.appendingPathComponent("DormPanel.sqlite"))
    let conn = "conn-1"
    let obj = CachedV3Object(
      path: "dataset-1/descriptor-1.dpv",
      objectId: "obj-1",
      hash: "hash-a",
      type: 1,
      epochId: "00000000-0000-0000-0000-000000000000",
      epochNumber: 0,
      descriptorHash: String(repeating: "0", count: 64),
      businessHash: nil,
      rawBytes: Data([1, 2, 3, 4])
    )
    try store.putV3Object(connId: conn, object: obj)
    XCTAssertTrue(try store.hasV3Object(connId: conn, path: obj.path))
    XCTAssertEqual(try store.getV3Object(connId: conn, path: obj.path)?.rawBytes, Data([1, 2, 3, 4]))

    // Same path with different hash must be rejected
    let mutated = CachedV3Object(
      path: obj.path, objectId: "obj-1", hash: "hash-b", type: 1,
      epochId: obj.epochId, epochNumber: 0, descriptorHash: obj.descriptorHash,
      businessHash: nil, rawBytes: Data([9, 9, 9])
    )
    XCTAssertThrowsError(try store.putV3Object(connId: conn, object: mutated)) { err in
      XCTAssertEqual(
        err as? SQLiteStoreError, .immutableObjectIdentityChanged(path: obj.path))
    }

    // Paged index operations
    for i in 1...5 {
      try store.indexPut(connId: conn, ns: "scan", key: "dir-\(i)/", valueJson: "{\"i\":\(i)}")
    }
    let page1 = try store.indexPage(connId: conn, ns: "scan", afterSeq: 0, limit: 2)
    XCTAssertEqual(page1.map(\.key), ["dir-1/", "dir-2/"])
    let page2 = try store.indexPage(
      connId: conn, ns: "scan", afterSeq: page1.last!.seq, limit: 2)
    XCTAssertEqual(page2.map(\.key), ["dir-3/", "dir-4/"])
    XCTAssertEqual(try store.indexCount(connId: conn, ns: "scan"), 5)

    let diag = try store.v3Diagnostics(connId: conn)
    XCTAssertEqual(diag.cachedObjects, 1)
    XCTAssertEqual(diag.cachedBytes, 4)
    XCTAssertEqual(diag.pendingScans, 5)

    // Quarantine removes corrupted blob ONLY; immutable receipt survives and blocks tampered re-insert
    try store.quarantineDamagedV3Object(connId: conn, path: obj.path)
    XCTAssertFalse(try store.hasV3Object(connId: conn, path: obj.path))
    XCTAssertEqual(try store.v3ReceiptHash(connId: conn, path: obj.path), "hash-a")
    XCTAssertThrowsError(try store.putV3Object(connId: conn, object: mutated)) { err in
      XCTAssertEqual(
        err as? SQLiteStoreError, .immutableObjectIdentityChanged(path: obj.path))
    }
    // Re-inserting verified bytes with matching receipt hash succeeds
    try store.putV3Object(connId: conn, object: obj)
    XCTAssertTrue(try store.hasV3Object(connId: conn, path: obj.path))
  }

  func testDAVQuarantinePendingPreservesAttemptsAndFinishRotationClearsThem() {
    var dav = DAV(url: "https://dav.example.com", secret: "sec", format: 4, create: false)
    dav.pending = "{\"status\":\"PUBLISH\"}"
    dav.pendingCapture = DAVCapture(capturedLocal: "{}", capturedRevision: 1)
    dav.mark("dataset-1/epochs/aa/commit-1.dpv")
    XCTAssertFalse(dav.canCreate("dataset-1/epochs/aa/commit-1.dpv"))

    dav.quarantinePending()
    XCTAssertNil(dav.pending)
    XCTAssertNil(dav.pendingCapture)
    // Attempted path MUST remain locked against blind PUT retries
    XCTAssertFalse(dav.canCreate("dataset-1/epochs/aa/commit-1.dpv"))

    dav.finishRotation()
    XCTAssertTrue(dav.canCreate("dataset-1/epochs/aa/commit-1.dpv"))
  }

  func testV3StagingConnectionCleanupAndConflictTrimming() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let store = try SQLiteStore(url: dir.appendingPathComponent("DormPanel.sqlite"))
    let conn = "conn-clean"
    try store.putStagedV3Object(connId: conn, path: "p/a.dpv", hash: "h1", rawBytes: Data([1, 2]))
    XCTAssertEqual(try store.stagedV3ObjectCount(connId: conn), 1)
    XCTAssertEqual(try store.getStagedV3Object(connId: conn, path: "p/a.dpv")?.hash, "h1")
    try store.indexPut(connId: conn, ns: "scan", key: "dataset-1/", valueJson: "{}")

    try store.deleteV3ConnectionData(connId: conn)
    XCTAssertEqual(try store.stagedV3ObjectCount(connId: conn), 0)
    XCTAssertEqual(try store.indexCount(connId: conn, ns: "scan"), 0)

    // Resolved conflicts should compact payloads and trim beyond 20 rows.
    let wsId = try store.loadLibrary().books[0].id.uuidString
    for i in 0..<25 {
      let row = StoredConflict(
        id: "c-\(i)", workspaceId: wsId, kind: "dav-merge",
        payloadJson: String(repeating: "a", count: 1024),
        localRevision: i, createdAt: Date().addingTimeInterval(Double(i)))
      try store.saveConflict(row)
      try store.resolveConflict(id: row.id, choiceJson: "{\"k\":\"local\"}")
    }
    XCTAssertNil(try store.activeConflict(workspaceId: wsId))
  }
}
