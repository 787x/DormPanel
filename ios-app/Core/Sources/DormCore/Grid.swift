import Foundation

public enum Week {
  public static var calendar: Calendar {
    var c = Calendar(identifier: .iso8601)
    c.timeZone = .current
    return c
  }
  public static func monday(_ date: Date) -> Date {
    calendar.dateInterval(of: .weekOfYear, for: date)!.start
  }
  public static func add(_ date: Date, _ days: Int) -> Date {
    calendar.date(byAdding: .day, value: days, to: date)!
  }
  public static func key(_ date: Date) -> String {
    let c = calendar.dateComponents([.year, .month, .day], from: date)
    return String(format: "%04d-%02d-%02d", c.year!, c.month!, c.day!)
  }
  public static func date(_ key: String) -> Date? {
    let v = key.split(separator: "-").compactMap { Int($0) }
    guard v.count == 3 else { return nil }
    return calendar.date(from: DateComponents(year: v[0], month: v[1], day: v[2]))
  }
  public static func count(mode: Int, weekend: Bool) -> Int {
    mode == 7 || (mode == 0 && weekend) ? 7 : 5
  }
}

public struct Slot: Identifiable, Equatable {
  public let id: Int
  public let start, end: Int
  public var lane = 0, lanes = 1
  public init(_ id: Int, _ start: Int, _ end: Int) {
    self.id = id
    self.start = start
    self.end = end
  }
  public static func arrange(_ slots: [Slot]) -> [Slot] {
    var result = [Slot]()
    var group = [Slot]()
    var ends = [Int]()
    func flush() {
      for var item in group {
        item.lanes = ends.count
        result.append(item)
      }
      group.removeAll()
      ends.removeAll()
    }
    for var item in slots.sorted(by: { ($0.start, $0.id) < ($1.start, $1.id) }) {
      if item.start >= ends.max() ?? 0 { flush() }
      item.lane = ends.firstIndex(where: { $0 <= item.start }) ?? ends.count
      if item.lane == ends.count { ends.append(item.end) } else { ends[item.lane] = item.end }
      group.append(item)
    }
    flush()
    return result
  }
}

public struct Axis {
  public let periods: [Range<Int>]
  public init(_ input: [Range<Int>]) {
    var end = 0
    for p in input {
      guard p.lowerBound >= end, !p.isEmpty, p.upperBound <= 1440 else {
        periods = []
        return
      }
      end = p.upperBound
    }
    periods = input
  }
  public func y(_ minute: Int) -> Double {
    guard !periods.isEmpty else { return Double(minute) }
    var total = 0.0
    var last = 0
    for p in periods {
      let gap = p.lowerBound - last
      if gap > 0 {
        total += Double(min(minute, p.lowerBound) - last) * min(1, 16 / Double(gap))
      }
      if minute <= p.lowerBound { return total }
      total += 52 * Double(min(minute, p.upperBound) - p.lowerBound) / Double(p.count)
      if minute <= p.upperBound { return total }
      last = p.upperBound
    }
    return total + Double(minute - last)
  }
}

public struct Capture: Codable, Equatable, Sendable {
  public let id: UUID
  public let state: String
  public let revision: Int
  public init(state: String, revision: Int) {
    id = UUID()
    self.state = state
    self.revision = revision
  }
  public func receipt(
    current: String, response: String,
    replay: (String, String, String) throws -> String
  ) rethrows -> String {
    if current == state { return response }
    return try replay(state, current, response)
  }
}
