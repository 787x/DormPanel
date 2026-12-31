import Foundation

public enum ExportTheme: String, CaseIterable, Identifiable, Codable, Sendable {
  case light = "浅色"
  case dark = "深色"
  case printBW = "黑白打印"
  public var id: String { rawValue }
}

public enum ExportPaperSize: String, CaseIterable, Identifiable, Codable, Sendable {
  case a4Portrait = "A4 竖向"
  case a4Landscape = "A4 横向"
  case compactMobile = "长图海报"
  public var id: String { rawValue }

  public var pixelSize: (width: Double, height: Double) {
    switch self {
    case .a4Portrait: return (1240, 1754)
    case .a4Landscape: return (1754, 1240)
    case .compactMobile: return (1080, 1920)
    }
  }
}

public struct ScheduleExportStyle: Codable, Equatable, Sendable {
  public var theme: ExportTheme
  public var paperSize: ExportPaperSize
  public var daysMode: Int // 0=auto, 5=five, 7=seven
  public var fontScale: Double
  public var showLocation: Bool
  public var showTeacher: Bool
  public var showTime: Bool
  public var showPeriodLabel: Bool
  public var showEvents: Bool
  public var startHour: Int
  public var endHour: Int

  public init(
    theme: ExportTheme = .light,
    paperSize: ExportPaperSize = .a4Portrait,
    daysMode: Int = 0,
    fontScale: Double = 1.0,
    showLocation: Bool = true,
    showTeacher: Bool = true,
    showTime: Bool = true,
    showPeriodLabel: Bool = true,
    showEvents: Bool = true,
    startHour: Int = 8,
    endHour: Int = 22
  ) {
    self.theme = theme
    self.paperSize = paperSize
    self.daysMode = daysMode
    self.fontScale = fontScale
    self.showLocation = showLocation
    self.showTeacher = showTeacher
    self.showTime = showTime
    self.showPeriodLabel = showPeriodLabel
    self.showEvents = showEvents
    self.startHour = startHour
    self.endHour = endHour
  }
}

public struct ExportSegmentInput: Equatable, Sendable {
  public let id: Int
  public let dateKey: String
  public let startMinute: Int
  public let endMinute: Int
  public let isOvernightContinuation: Bool

  public init(
    id: Int,
    dateKey: String,
    startMinute: Int,
    endMinute: Int,
    isOvernightContinuation: Bool = false
  ) {
    self.id = id
    self.dateKey = dateKey
    self.startMinute = startMinute
    self.endMinute = endMinute
    self.isOvernightContinuation = isOvernightContinuation
  }
}

public struct ExportPageSpec: Equatable, Sendable {
  public let pageIndex: Int
  public let weekIndex: Int
  public let startMinute: Int
  public let endMinute: Int
  public let daysCount: Int

  public init(pageIndex: Int, weekIndex: Int, startMinute: Int, endMinute: Int, daysCount: Int) {
    self.pageIndex = pageIndex
    self.weekIndex = weekIndex
    self.startMinute = startMinute
    self.endMinute = endMinute
    self.daysCount = daysCount
  }
}

public enum ExportLayoutCalculator {
  /// Computes effective visible hour bounds expanding automatically for early/late/overnight courses.
  public static func visibleMinuteRange(
    segments: [ExportSegmentInput],
    configuredStartHour: Int,
    configuredEndHour: Int
  ) -> (startMinute: Int, endMinute: Int) {
    let baseStart = max(0, min(23, configuredStartHour)) * 60
    let baseEnd = max(baseStart + 60, min(24, configuredEndHour) * 60)
    let minSeg = segments.map(\.startMinute).min() ?? baseStart
    let maxSeg = segments.map { $0.endMinute > $0.startMinute ? $0.endMinute : 1440 }.max() ?? baseEnd
    let start = min(baseStart, (minSeg / 60) * 60)
    let end = min(1440, max(baseEnd, ((maxSeg + 59) / 60) * 60))
    return (start, max(start + 60, end))
  }

  /// Plans PDF pages across multiple weeks, splitting ultra-tall 24h schedules into 2 half-day pages if needed.
  public static func planPages(
    weekCount: Int,
    weekSegments: [[ExportSegmentInput]],
    style: ScheduleExportStyle,
    maxMinutesPerPage: Int = 1080
  ) -> [ExportPageSpec] {
    var pages = [ExportPageSpec]()
    for w in 0..<weekCount {
      let segs = w < weekSegments.count ? weekSegments[w] : []
      let weekendDates = Set(segs.map(\.dateKey)).sorted()
      let hasWeekend = weekendDates.count > 5
      let days = Week.count(mode: style.daysMode, weekend: hasWeekend)
      let range = visibleMinuteRange(
        segments: segs,
        configuredStartHour: style.startHour,
        configuredEndHour: style.endHour
      )
      let span = range.endMinute - range.startMinute
      if span > maxMinutesPerPage {
        let mid = range.startMinute + ((span / 2 + 59) / 60) * 60
        pages.append(
          ExportPageSpec(
            pageIndex: pages.count, weekIndex: w, startMinute: range.startMinute, endMinute: mid,
            daysCount: days))
        pages.append(
          ExportPageSpec(
            pageIndex: pages.count, weekIndex: w, startMinute: mid, endMinute: range.endMinute,
            daysCount: days))
      } else {
        pages.append(
          ExportPageSpec(
            pageIndex: pages.count, weekIndex: w, startMinute: range.startMinute,
            endMinute: range.endMinute, daysCount: days))
      }
    }
    return pages
  }
}
