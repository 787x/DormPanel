import DormCore
import XCTest

final class TodayTests: XCTestCase {
  func testTransitions() {
    let zone = TimeZone(secondsFromGMT: 28800)!
    let midnight = Date(timeIntervalSince1970: -28800)
    func at(_ n: Int) -> Date { midnight.addingTimeInterval(Double(n) * 60) }
    let rows = [(-10, 10), (5, 15), (20, 30), (20, 40)].map {
      DateInterval(start: at($0.0), end: at($0.1))
    }
    func status(_ n: Int) -> CourseStatus { CourseStatus(rows, zone: zone, now: at(n)) }
    XCTAssertEqual(status(0).change, at(5))
    XCTAssertEqual(status(5).current, [0, 1])
    XCTAssertEqual(status(10).current, [1])
    XCTAssertEqual(status(15).phase, .recess)
    XCTAssertEqual(status(15).next, [2, 3])
    XCTAssertEqual(status(40).phase, .finished)
    XCTAssertEqual(status(40).change, at(1440))
    XCTAssertEqual(status(1440).phase, .empty)
    XCTAssertEqual(status(-11).phase, .before)
    XCTAssertEqual(CourseStatus([], zone: zone, now: at(5), cancelled: true).phase, .cancelled)
  }
  func testLayout() {
    for width in [374, 375, 376, 599, 600, 601, 899, 900, 901, 1199, 1200, 1201] {
      XCTAssertEqual(
        GridLayout.showsPanel(
          width: Double(width), height: 700, panel: 305,
          scale: 1, threshold: 900, compact: false, wide: true), width >= 900)
    }
    XCTAssertFalse(
      GridLayout.showsPanel(
        width: 900, height: 500, panel: 380,
        scale: 2, threshold: 900, compact: true, wide: true))
    for axis in [Axis([]), Axis([480..<525, 540..<585, 840..<900])] {
      for m in 0...1440 { XCTAssertEqual(axis.minute(at: axis.y(m)), m) }
    }
  }
}
