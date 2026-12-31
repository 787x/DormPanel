import ActivityKit
import AppIntents
import DormCore
import Foundation
import WidgetKit

extension Agenda {
  static let group = UserDefaults(suiteName: "group.com.dormpanel.timetable")
  static var file: URL? {
    FileManager.default.containerURL(
      forSecurityApplicationGroupIdentifier: "group.com.dormpanel.timetable")?
      .appendingPathComponent("agenda-v2.json")
  }
  static func read() -> Agenda? {
    guard group?.bool(forKey: "visible") == true, let file, let data = try? Data(contentsOf: file)
    else { return nil }
    return try? JSONDecoder().decode(Self.self, from: data)
  }
  static func clear() {
    group?.set(false, forKey: "visible")
    group?.removeObject(forKey: "books")
    if let file { try? FileManager.default.removeItem(at: file) }
  }
}
struct LessonLive: ActivityAttributes {
  struct ContentState: Codable, Hashable {
    var lesson: Lesson
    var next: Lesson?
    var label: String
    var deadline: Date
  }
  var book: UUID
}
struct BookOptions: DynamicOptionsProvider {
  func results() async throws -> [String] {
    guard let agenda = Agenda.read(), agenda.resolve(nil, at: .now).0 != nil else { return [] }
    return agenda.books.map { $0.name + " · " + $0.id.uuidString }
  }
}
struct BookIntent: WidgetConfigurationIntent {
  static var title: LocalizedStringResource = "选择课表"
  @Parameter(title: "课表", optionsProvider: BookOptions()) var book: String?
  @Parameter(title: "周课表显示周末", default: true) var weekends: Bool
}

struct FinishTask: LiveActivityIntent {
  static var title: LocalizedStringResource = "完成本期待办"
  static var isDiscoverable: Bool { false }
  static var authenticationPolicy: IntentAuthenticationPolicy = .requiresAuthentication
  @Parameter(title: "空间") var book: String
  @Parameter(title: "任务") var task: String
  @Parameter(title: "期次") var occurrence: Int
  init() {}
  init(_ id: UUID, _ item: AgendaItem) {
    book = id.uuidString
    task = item.id
    occurrence = item.occurrence
  }
  @MainActor func perform() async throws -> some IntentResult {
    #if DORM_APP
      try Store.intentStore(book).finish(task, occurrence)
      await AppleServices.work?.value
    #else
      try requireAppProcess()
    #endif
    return .result()
  }
}

#if !DORM_APP
  private func requireAppProcess() throws { throw CocoaError(.featureUnsupported) }
#endif

extension Snapshot {
  func status(at date: Date) -> CourseStatus {
    CourseStatus(
      lessons.compactMap { l in
        l.end > l.start ? DateInterval(start: l.start, end: l.end) : nil
      }, zone: .current, now: date, cancelled: cancelledDays.contains(Week.key(date)))
  }
}
