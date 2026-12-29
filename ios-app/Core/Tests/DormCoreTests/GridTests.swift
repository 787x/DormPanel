import XCTest

@testable import DormCore

final class GridTests: XCTestCase {
  func testWeekend() {
    XCTAssertEqual(Week.key(Week.monday(Week.date("2026-01-04")!)), "2025-12-29")
    XCTAssertEqual(Week.count(mode: 0, weekend: true), 7)
    XCTAssertEqual(Week.count(mode: 5, weekend: true), 5)
    XCTAssertEqual(Week.count(mode: 0, weekend: false), 5)
  }
  func testColumns() {
    let v = Slot.arrange([Slot(0, 0, 45), Slot(1, 30, 60), Slot(2, 45, 65), Slot(3, 65, 80)])
    XCTAssertEqual(v.map(\.lanes), [2, 2, 2, 1])
    XCTAssertEqual(v.map(\.lane), [0, 1, 0, 0])
  }
  func testClock() {
    let axis = Axis([480..<525, 780..<825])
    XCTAssertEqual(axis.y(780) - axis.y(525), 16, accuracy: 0.001)
    XCTAssertTrue(Axis([1..<5, 4..<9]).periods.isEmpty)
  }
  func testCapture() throws {
    let saved = Capture(state: "A", revision: 3)
    let restored = try JSONDecoder().decode(Capture.self, from: JSONEncoder().encode(saved))
    XCTAssertEqual(saved, restored)
    XCTAssertEqual(restored.receipt(current: "B", response: "C") { $0 + $1 + $2 }, "ABC")
  }
}
