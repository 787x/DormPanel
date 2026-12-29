import ActivityKit
import AppIntents
import Foundation
import WidgetKit

struct Lesson: Codable, Hashable, Identifiable {
  var title, room: String
  var start, end: Date
  var id: String { title + room + String(start.timeIntervalSince1970) }
}
struct Snapshot: Codable, Identifiable {
  var id, name: String
  var lessons: [Lesson]
  var todos, exams: [String]
  static let group = UserDefaults(suiteName: "group.com.dormpanel.timetable")
  static var all: [Snapshot] {
    get {
      (try? JSONDecoder().decode([Snapshot].self, from: group?.data(forKey: "books") ?? Data()))
        ?? []
    }
    set { group?.set(try? JSONEncoder().encode(newValue), forKey: "books") }
  }
}
struct LessonLive: ActivityAttributes {
  struct ContentState: Codable, Hashable {
    var lesson: Lesson
    var next: Lesson?
  }
  var name: String
}
struct BookOptions: DynamicOptionsProvider {
  func results() async throws -> [String] { Snapshot.all.map(\.name) }
}
struct BookIntent: WidgetConfigurationIntent {
  static var title: LocalizedStringResource = "选择课表"
  @Parameter(title: "课表", optionsProvider: BookOptions()) var book: String?
}
