import Foundation

public struct CourseStatus {
  public enum Phase: String {
    case empty = "今日无课"
    case cancelled = "今日停课"
    case before = "课前"
    case active = "上课中"
    case recess = "课间"
    case finished = "今日课程已结束"
  }
  public let phase: Phase
  public let current, next: [Int]
  public let change: Date

  // Indices refer to the original projection, even for overnight and concurrent classes.
  public init(_ classes: [DateInterval], zone: TimeZone, now: Date, cancelled: Bool = false) {
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = zone
    let day = calendar.dateInterval(of: .day, for: now)!
    let today = classes.indices.filter {
      classes[$0].duration > 0 && classes[$0].start < day.end && classes[$0].end > day.start
    }
    let live = today.filter { classes[$0].start <= now && now < classes[$0].end }
    let upcoming = today.map { classes[$0].start }.filter { $0 > now }.min()
    current = live
    next = today.filter { classes[$0].start == upcoming }
    change = min(day.end, upcoming ?? day.end, live.map { classes[$0].end }.min() ?? day.end)
    if !live.isEmpty {
      phase = .active
    } else if today.isEmpty {
      phase = cancelled ? .cancelled : .empty
    } else if upcoming == nil {
      phase = .finished
    } else {
      phase = today.contains { classes[$0].end <= now } ? .recess : .before
    }
  }
}

extension Axis {
  public func minute(at coordinate: Double) -> Int {
    var low = 0
    var high = 1440
    while low < high {
      let mid = (low + high + 1) / 2
      if y(mid) <= coordinate { low = mid } else { high = mid - 1 }
    }
    return low
  }
}

public enum GridLayout {
  public static func showsPanel(
    width: Double, height: Double, panel: Double, scale: Double,
    threshold: Double, compact: Bool, wide: Bool
  ) -> Bool {
    width >= 600 && width - panel >= 356 * scale && height >= 360 * scale
      && (width >= threshold ? wide : compact)
  }
}
