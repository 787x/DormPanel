import Foundation

/// Structured exam location storage inside `academic.item.note` preserving 100% DPV3/4 wire compatibility
/// with Android and fnOS clients (`地点：xxx` first-line convention).
public enum ExamNoteCodec {
  private static let prefixes = ["地点：", "地点:", "考场：", "考场:"]

  public static func split(note: String?) -> (location: String, body: String) {
    guard let note, !note.isEmpty else { return ("", "") }
    let lines = note.components(separatedBy: "\n")
    guard let first = lines.first else { return ("", note) }
    for prefix in prefixes {
      if first.hasPrefix(prefix) {
        let loc = String(first.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
        let rest = lines.dropFirst().joined(separator: "\n")
        return (loc, rest)
      }
    }
    return ("", note)
  }

  public static func compose(location: String, body: String, hadExplicitEmptyNote: Bool = false) -> String? {
    let trimmedLoc = location.trimmingCharacters(in: .whitespacesAndNewlines)
    let hasBody = !body.isEmpty
    if trimmedLoc.isEmpty && !hasBody {
      return hadExplicitEmptyNote ? "" : nil
    }
    if trimmedLoc.isEmpty {
      return body
    }
    if !hasBody {
      return "地点：\(trimmedLoc)"
    }
    return "地点：\(trimmedLoc)\n\(body)"
  }
}

public enum AcademicDeadlineState: Equatable, Sendable {
  case overdue(days: Int, label: String)
  case today(label: String)
  case upcoming(days: Int, label: String)
  case completed

  public var isOverdue: Bool {
    if case .overdue = self { return true }
    return false
  }

  public var text: String {
    switch self {
    case .overdue(_, let label), .today(let label), .upcoming(_, let label):
      return label
    case .completed:
      return "已完成"
    }
  }
}

public enum ProductivityHelpers {
  /// Formats a local Date's UTC offset as `±HH:mm` (replacing `-00:00` with `+00:00` per protocol).
  public static func utcOffsetString(for date: Date, in timeZone: TimeZone = .current) -> String {
    let seconds = timeZone.secondsFromGMT(for: date)
    let sign = seconds < 0 ? "-" : "+"
    let absMin = abs(seconds) / 60
    let hours = absMin / 60
    let minutes = absMin % 60
    if hours == 0 && minutes == 0 { return "+00:00" }
    return String(format: "%@%02d:%02d", sign, hours, minutes)
  }

  /// Evaluates countdown / overdue status for an academic item (homework or exam).
  public static func academicStatus(
    dateKey: String,
    time: String?,
    offset: String?,
    completed: Bool,
    now: Date = Date(),
    timeZone: TimeZone = .current
  ) -> AcademicDeadlineState {
    if completed { return .completed }
    var cal = Calendar(identifier: .iso8601)
    cal.timeZone = timeZone

    if let time, !time.isEmpty, let offset, !offset.isEmpty {
      let iso = "\(dateKey)T\(time):00\(offset)"
      let parser = ISO8601DateFormatter()
      parser.formatOptions = [.withInternetDateTime]
      if let target = parser.date(from: iso) {
        let diff = target.timeIntervalSince(now)
        if diff < 0 {
          let hours = Int(ceil(-diff / 3600))
          if hours < 24 {
            return .overdue(days: 0, label: "已逾期 \(max(1, hours)) 小时")
          }
          let days = Int(ceil(-diff / 86400))
          return .overdue(days: days, label: "已逾期 \(days) 天")
        }
        let hours = Int(ceil(diff / 3600))
        if hours < 24 {
          let mins = Int(ceil(diff / 60))
          if mins < 60 { return .today(label: "剩余 \(max(1, mins)) 分钟") }
          return .today(label: "剩余 \(hours) 小时")
        }
        let days = Int(ceil(diff / 86400))
        return .upcoming(days: days, label: "还有 \(days) 天")
      }
    }

    guard let dueDate = Week.date(dateKey) else { return .upcoming(days: 0, label: dateKey) }
    let todayStart = cal.startOfDay(for: now)
    let dueStart = cal.startOfDay(for: dueDate)
    let days = cal.dateComponents([.day], from: todayStart, to: dueStart).day ?? 0
    if days < 0 {
      return .overdue(days: -days, label: "已逾期 \(-days) 天")
    }
    if days == 0 {
      return .today(label: "今天到期")
    }
    if days == 1 {
      return .upcoming(days: 1, label: "明天")
    }
    return .upcoming(days: days, label: "还有 \(days) 天")
  }

  /// Formats a human-readable recurrence summary matching DPV3/4 todo.plan v1/v2 rules.
  public static func recurrenceSummary(
    repeatKind: String,
    interval: Int,
    weekdaysMask: Int,
    monthEnd: Bool,
    until: String?,
    count: Int?,
    occurrence: Int,
    ended: Bool
  ) -> String {
    guard repeatKind != "NONE" else { return "" }
    let unit: String
    switch repeatKind {
    case "DAILY": unit = interval == 1 ? "每天" : "每 \(interval) 天"
    case "WEEKLY": unit = interval == 1 ? "每周" : "每 \(interval) 周"
    case "MONTHLY": unit = interval == 1 ? "每月" : "每 \(interval) 月"
    case "YEARLY": unit = interval == 1 ? "每年" : "每 \(interval) 年"
    default: unit = repeatKind
    }
    var parts = [unit]
    if repeatKind == "WEEKLY" && weekdaysMask > 0 {
      let names = ["一", "二", "三", "四", "五", "六", "日"]
      let selected = (0..<7).compactMap { (weekdaysMask & (1 << $0)) != 0 ? "周\(names[$0])" : nil }
      if !selected.isEmpty { parts.append(selected.joined(separator: "、")) }
    }
    if repeatKind == "MONTHLY" && monthEnd {
      parts.append("月末")
    }
    if let until, !until.isEmpty {
      parts.append("至 \(until)")
    } else if let count, count > 0 {
      parts.append("第 \(min(occurrence + 1, count))/\(count) 期")
    } else if occurrence > 0 {
      parts.append("第 \(occurrence + 1) 期")
    }
    if ended { parts.append("已结束") }
    return parts.joined(separator: " · ")
  }
}

public enum MemoConflictHelper {
  public static func isConflictCopy(title: String) -> Bool {
    title.contains("(冲突副本 ") || title.contains("(离线副本 ")
  }

  public static func baseTitle(from title: String) -> String {
    for marker in [" (冲突副本 ", " (离线副本 "] {
      if let range = title.range(of: marker) {
        return String(title[..<range.lowerBound])
      }
    }
    return title
  }

  public struct DiffSummary: Equatable, Sendable {
    public let addedLines: Int
    public let removedLines: Int
    public let preview: String
  }

  public static func diffSummary(local: String, remote: String) -> DiffSummary {
    let localLines = local.components(separatedBy: "\n")
    let remoteLines = remote.components(separatedBy: "\n")
    let localSet = Set(localLines)
    let remoteSet = Set(remoteLines)
    let added = localLines.filter { !remoteSet.contains($0) }.count
    let removed = remoteLines.filter { !localSet.contains($0) }.count
    let preview = "你的草稿有 \(local.count) 字（新增/修改约 \(added) 行），远端最新有 \(remote.count) 字（差异约 \(removed) 行）"
    return DiffSummary(addedLines: added, removedLines: removed, preview: preview)
  }
}

public struct GeneratedPeriod: Identifiable, Equatable, Sendable {
  public var id: Int { periodNumber }
  public var periodNumber: Int
  public var startMinute: Int
  public var endMinute: Int

  public init(periodNumber: Int, startMinute: Int, endMinute: Int) {
    self.periodNumber = periodNumber
    self.startMinute = startMinute
    self.endMinute = endMinute
  }

  public var startString: String {
    String(format: "%02d:%02d", startMinute / 60, startMinute % 60)
  }

  public var endString: String {
    String(format: "%02d:%02d", endMinute / 60, endMinute % 60)
  }
}

public enum PeriodBatchGenerator {
  /// Generates ordered non-overlapping periods with configurable lesson duration, short break, and periodic long break.
  public static func generate(
    startMinute: Int,
    count: Int,
    durationMinutes: Int,
    shortBreakMinutes: Int,
    longBreakEvery: Int = 2,
    longBreakMinutes: Int = 20,
    startingNumber: Int = 1
  ) -> [GeneratedPeriod] {
    guard count > 0, durationMinutes > 0, startMinute >= 0 else { return [] }
    var result = [GeneratedPeriod]()
    var cursor = startMinute
    for i in 0..<count {
      let num = startingNumber + i
      guard num <= 30 else { break }
      let end = cursor + durationMinutes
      guard end <= 1439 else { break }
      result.append(GeneratedPeriod(periodNumber: num, startMinute: cursor, endMinute: end))
      let isLongBreak = longBreakEvery > 0 && ((i + 1) % longBreakEvery == 0)
      cursor = end + max(0, isLongBreak ? longBreakMinutes : shortBreakMinutes)
    }
    return result
  }

  /// Validates an ordered list of periods for invalid bounds or overlaps.
  public static func findOverlaps(_ periods: [GeneratedPeriod]) -> [String] {
    var issues = [String]()
    let sorted = periods.sorted { $0.periodNumber < $1.periodNumber }
    var prevEnd = -1
    var prevNum = 0
    for p in sorted {
      if p.periodNumber < 1 || p.periodNumber > 30 {
        issues.append("第 \(p.periodNumber) 节编号超出 1–30 范围")
      }
      if p.periodNumber == prevNum {
        issues.append("存在重复节次编号：第 \(p.periodNumber) 节")
      }
      if p.endMinute <= p.startMinute || p.startMinute < 0 || p.endMinute > 1439 {
        issues.append("第 \(p.periodNumber) 节时间范围无效（\(p.startString)–\(p.endString)）")
      } else if p.startMinute < prevEnd {
        issues.append("第 \(p.periodNumber) 节（\(p.startString)–\(p.endString)）与第 \(prevNum) 节重叠")
      }
      prevEnd = max(prevEnd, p.endMinute)
      prevNum = p.periodNumber
    }
    return issues
  }
}
