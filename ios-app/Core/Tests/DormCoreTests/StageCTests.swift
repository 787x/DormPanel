import Foundation
import XCTest

@testable import DormCore

final class StageCTests: XCTestCase {
  private func tempDir() throws -> URL {
    let dir = URL(fileURLWithPath: NSTemporaryDirectory())
      .appendingPathComponent("dorm-stagec-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  func testEncryptedAndPlainMultiWorkspaceBackupStripsSecretsAndWriters() throws {
    var server = Server(url: "https://sync.example.com", space: "sp-1", secret: "secret-server-token")
    server.revision = 12
    server.pending = Capture(state: "{\"entries\":[1]}", revision: 12)

    var dav = DAV(url: "https://dav.example.com/root/", secret: "secret-dav-pass", format: 4, create: false)
    dav.baseline = "hash-abc"
    dav.pending = "{\"objects\":[]}"

    var prefs = WorkspaceDisplayPrefs.defaults
    prefs.fontSize = 14
    prefs.startHour = 7

    let bookA = WorkspaceBook(
      name: "主课表",
      state: "{\"entries\":[{\"id\":\"c1\",\"title\":\"数学\"}]}",
      localRevision: 5,
      mode: "协同服务器",
      server: server,
      dav: dav,
      savedServers: [server],
      savedDavs: [dav],
      days: 7,
      periods: true,
      term: "2025-2026-2",
      displayPrefs: prefs
    )
    let bookB = WorkspaceBook(
      name: "选修课",
      state: "{\"entries\":[{\"id\":\"c2\",\"title\":\"艺术\"}]}",
      mode: "本机"
    )

    // 1. Plain multi-workspace archive
    let plainData = try BackupArchive.create(books: [bookA, bookB], password: nil)
    let plainText = String(decoding: plainData, as: UTF8.self)
    XCTAssertFalse(plainText.contains("secret-server-token"))
    XCTAssertFalse(plainText.contains("secret-dav-pass"))
    XCTAssertFalse(plainText.contains(dav.writer))
    XCTAssertFalse(plainText.contains("sync.example.com"))

    let plainInspection = try BackupArchive.inspect(plainData)
    XCTAssertEqual(plainInspection.kind, .v2Plain)
    XCTAssertEqual(plainInspection.workspaceCount, 2)

    let plainPayload = try BackupArchive.open(plainData)
    XCTAssertEqual(plainPayload.workspaces.count, 2)
    XCTAssertEqual(plainPayload.workspaces[0].displayPrefs.fontSize, 14)
    XCTAssertEqual(plainPayload.workspaces[0].originalModeHint, "协同服务器")

    // 2. Encrypted archive with fast test iteration count (10_000)
    let encData = try BackupArchive.create(
      books: [bookA, bookB], password: "StrongPassword!2026", iterations: 10_000)
    let encText = String(decoding: encData, as: UTF8.self)
    XCTAssertFalse(encText.contains("数学"))
    XCTAssertFalse(encText.contains("secret-server-token"))

    let encInspection = try BackupArchive.inspect(encData)
    XCTAssertEqual(encInspection.kind, .v2Encrypted)

    // Missing password -> passwordRequired
    XCTAssertThrowsError(try BackupArchive.open(encData, password: nil)) { err in
      XCTAssertEqual(err as? BackupArchiveError, .passwordRequired)
    }

    // Wrong password -> wrongPasswordOrTampered
    XCTAssertThrowsError(try BackupArchive.open(encData, password: "WrongPassword!999")) { err in
      XCTAssertEqual(err as? BackupArchiveError, .wrongPasswordOrTampered)
    }

    // Correct password succeeds and restores sanitized independent books
    let decrypted = try BackupArchive.open(encData, password: "StrongPassword!2026")
    let restored = BackupArchive.makeRestoredBooks(from: decrypted, selectedIndices: [0])
    XCTAssertEqual(restored.count, 1)
    XCTAssertNotEqual(restored[0].id, bookA.id)
    XCTAssertEqual(restored[0].mode, "本机")
    XCTAssertNil(restored[0].server)
    XCTAssertNil(restored[0].dav)
    XCTAssertTrue(restored[0].savedServers.isEmpty)
    XCTAssertTrue(restored[0].savedDavs.isEmpty)
    XCTAssertEqual(restored[0].localRevision, 0)
    XCTAssertEqual(restored[0].state, bookA.state)

    // Tampered encrypted archive must be rejected
    var tampered = encData
    if let range = String(decoding: tampered, as: UTF8.self).range(of: "\"workspaceCount\":2") {
      let idx = tampered.distance(from: tampered.startIndex, to: range.lowerBound)
      tampered[idx] ^= 0x01
    }
    XCTAssertThrowsError(try BackupArchive.open(tampered, password: "StrongPassword!2026"))
  }

  func testLegacyV1BackupCompatibilityAndCorruptRejection() throws {
    let legacyJSON = """
      {"version":1,"name":"旧版课表","state":{"entries":[]}}
      """
    let data = Data(legacyJSON.utf8)
    let info = try BackupArchive.inspect(data)
    XCTAssertEqual(info.kind, .legacyV1)
    let payload = try BackupArchive.open(data)
    XCTAssertEqual(payload.workspaces.count, 1)
    XCTAssertEqual(payload.workspaces[0].name, "旧版课表")

    // ICS content must be rejected as backup
    let ics = Data("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR\r\n".utf8)
    XCTAssertThrowsError(try BackupArchive.inspect(ics))
  }

  func testWorkspaceLifecycleRenameDuplicateDeleteImpactAndCleanInstallRestore() throws {
    let dir = try tempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let db = try SQLiteStore(url: dir.appendingPathComponent("DormPanel.sqlite"))
    _ = try db.migrateFromLegacyJSONIfNeeded(
      jsonURL: dir.appendingPathComponent("missing.json"), isUnlocked: true)

    var lib = try db.loadLibrary()
    XCTAssertEqual(lib.books.count, 1)
    let firstId = lib.books[0].id

    // Cannot delete the last remaining workspace
    XCTAssertThrowsError(try db.deleteWorkspace(id: firstId)) { err in
      XCTAssertEqual(err as? SQLiteStoreError, .cannotDeleteLastWorkspace)
    }

    // Configure sync binding + custom display prefs on first workspace
    let server = Server(url: "https://sync.example.com", space: "s1", secret: "kc-secret-1")
    try db.commitWorkspaceEdit(workspaceId: firstId, bumpRevision: true) {
      $0.name = "大二上"
      $0.state = "{\"entries\":[{\"id\":\"e1\"}]}"
      $0.mode = "协同服务器"
      $0.server = server
      $0.displayPrefs.fontSize = 15
    }

    // Rename
    let renamed = try db.renameWorkspace(id: firstId, newName: "大二上学期")
    XCTAssertEqual(renamed.name, "大二上学期")

    // Duplicate creates fresh local workspace without server binding or secret
    let copy = try db.duplicateWorkspace(id: firstId, newName: "大二上副本")
    XCTAssertNotEqual(copy.id, firstId)
    XCTAssertEqual(copy.mode, "本机")
    XCTAssertNil(copy.server)
    XCTAssertTrue(copy.allSecretIds.isEmpty)
    XCTAssertEqual(copy.displayPrefs.fontSize, 15)

    // Default launch + touch opened
    try db.setDefaultWorkspace(id: copy.id)
    try db.touchWorkspaceOpened(id: copy.id)
    lib = try db.loadLibrary()
    XCTAssertEqual(lib.books.first(where: { $0.id == copy.id })?.isDefaultLaunch, true)
    XCTAssertEqual(lib.books.first(where: { $0.id == firstId })?.isDefaultLaunch, false)

    // Deletion impact reports unsynced local changes and never deletes remote share
    let impact = try db.workspaceDeletionImpact(id: firstId)
    XCTAssertTrue(impact.hasUnsyncedLocalChanges)
    XCTAssertFalse(impact.willDeleteRemoteShare)
    XCTAssertEqual(impact.savedConnectionCount, 1)

    // Delete first workspace -> returns kc-secret-1 for Keychain cleanup
    let (afterDelete, removedSecrets) = try db.deleteWorkspace(id: firstId)
    XCTAssertEqual(afterDelete.books.count, 1)
    XCTAssertEqual(afterDelete.books[0].id, copy.id)
    XCTAssertEqual(removedSecrets, ["kc-secret-1"])

    // Clean install restore drill into brand-new SQLite database
    let freshDB = try SQLiteStore(url: dir.appendingPathComponent("FreshInstall.sqlite"))
    _ = try freshDB.migrateFromLegacyJSONIfNeeded(
      jsonURL: dir.appendingPathComponent("none.json"), isUnlocked: true)
    let backupBytes = try BackupArchive.create(books: [copy], password: "RestoreDrill!2026", iterations: 10_000)
    let opened = try BackupArchive.open(backupBytes, password: "RestoreDrill!2026")
    let restoredBooks = BackupArchive.makeRestoredBooks(from: opened)
    let restoredLib = try freshDB.importRestoredWorkspaces(restoredBooks)
    XCTAssertEqual(restoredLib.books.count, 2)
    XCTAssertEqual(restoredLib.books[1].state, copy.state)
    XCTAssertEqual(restoredLib.books[1].mode, "本机")
    XCTAssertNil(restoredLib.books[1].server)
  }

  func testProductivityAndExportHelpers() {
    // Exam note location codec preserves null vs ""
    XCTAssertNil(ExamNoteCodec.compose(location: "", body: "", hadExplicitEmptyNote: false))
    XCTAssertEqual(ExamNoteCodec.compose(location: "", body: "", hadExplicitEmptyNote: true), "")
    let composed = ExamNoteCodec.compose(location: "教1-305", body: "带计算器")
    XCTAssertEqual(composed, "地点：教1-305\n带计算器")
    let parsed = ExamNoteCodec.split(note: composed)
    XCTAssertEqual(parsed.location, "教1-305")
    XCTAssertEqual(parsed.body, "带计算器")

    // Recurrence summary
    let summary = ProductivityHelpers.recurrenceSummary(
      repeatKind: "WEEKLY", interval: 2, weekdaysMask: (1 << 0) | (1 << 2),
      monthEnd: false, until: nil, count: 6, occurrence: 1, ended: false)
    XCTAssertTrue(summary.contains("每 2 周"))
    XCTAssertTrue(summary.contains("周一、周三"))
    XCTAssertTrue(summary.contains("第 2/6 期"))

    // Memo conflict helper
    XCTAssertTrue(MemoConflictHelper.isConflictCopy(title: "笔记 (冲突副本 2026-03-02 10:00)"))
    XCTAssertEqual(MemoConflictHelper.baseTitle(from: "笔记 (冲突副本 2026-03-02 10:00)"), "笔记")

    // Period batch generator & overlap validation
    let generated = PeriodBatchGenerator.generate(
      startMinute: 480, count: 4, durationMinutes: 45, shortBreakMinutes: 10,
      longBreakEvery: 2, longBreakMinutes: 20)
    XCTAssertEqual(generated.count, 4)
    XCTAssertEqual(generated[0].startString, "08:00")
    XCTAssertEqual(generated[0].endString, "08:45")
    XCTAssertEqual(generated[1].startString, "08:55")
    XCTAssertEqual(generated[2].startString, "10:00")
    XCTAssertTrue(PeriodBatchGenerator.findOverlaps(generated).isEmpty)

    var bad = generated
    bad[1] = GeneratedPeriod(periodNumber: 2, startMinute: 510, endMinute: 555) // overlaps 08:45
    XCTAssertFalse(PeriodBatchGenerator.findOverlaps(bad).isEmpty)

    // Export layout pagination with overnight segment
    let segs = [
      ExportSegmentInput(id: 0, dateKey: "2026-03-02", startMinute: 60, endMinute: 120),
      ExportSegmentInput(id: 1, dateKey: "2026-03-02", startMinute: 1380, endMinute: 1440),
    ]
    let pages = ExportLayoutCalculator.planPages(
      weekCount: 1, weekSegments: [segs], style: ScheduleExportStyle(), maxMinutesPerPage: 1080)
    XCTAssertEqual(pages.count, 2)
    XCTAssertEqual(pages[0].startMinute, 60)
    XCTAssertEqual(pages[1].endMinute, 1440)
  }
}
