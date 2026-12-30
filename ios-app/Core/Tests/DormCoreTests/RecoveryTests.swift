import XCTest
@testable import DormCore

final class RecoveryTests: XCTestCase {
  func testRecovery() throws {
    var dav = DAV(url: "https://dav", secret: "old", format: 4, create: true)
    dav.pending = "candidate"
    dav.mark("descriptor")
    dav.mark("root")
    dav.reject("root")
    dav.secret = "new"
    let saved = try JSONDecoder().decode(DAV.self, from: JSONEncoder().encode(dav))
    XCTAssertEqual(saved.pending, "candidate")
    XCTAssertFalse(saved.canCreate("descriptor"))
    XCTAssertTrue(saved.canCreate("root"))
    XCTAssertTrue(DAV.rejected(403))
    XCTAssertTrue(DAV.notSent(.cannotFindHost))
    XCTAssertFalse(DAV.notSent(.timedOut))
    XCTAssertFalse(DAV.notSent(.networkConnectionLost))
    XCTAssertFalse(DAV.notSent(.cancelled))
    for code in [408, 412, 500, 201] { XCTAssertFalse(DAV.rejected(code)) }
    var legacy = dav
    legacy.attempted = "root"
    XCTAssertFalse(legacy.canCreate("root"))
  }

  func testTokenRotation() throws {
    var s = Server(url: "https://host", space: "A", secret: "old")
    let original = Capture(state: "edit", revision: 3)
    s.pending = original
    s.revision = 3
    XCTAssertFalse(s.renew(spaces: ["B"]) { "wrong" })
    XCTAssertEqual(s.secret, "old")
    XCTAssertTrue(s.renew(spaces: ["A"]) { "new" })
    XCTAssertEqual(s.secret, "new")
    XCTAssertEqual(s.pending, original)
    XCTAssertEqual(s.revision, 3)
  }

  func testProtectedData() {
    XCTAssertFalse(canSync(ready: true, unlocked: false))
    XCTAssertFalse(canSync(ready: false, unlocked: true))
    XCTAssertTrue(canSync(ready: true, unlocked: true))
  }
}
