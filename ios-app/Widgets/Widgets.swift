import ActivityKit
import SwiftUI
import WidgetKit

struct Entry: TimelineEntry {
  var date: Date
  var snapshot: Snapshot?
}
struct Provider: AppIntentTimelineProvider {
  func placeholder(in context: Context) -> Entry { Entry(date: .now, snapshot: nil) }
  func snapshot(for configuration: BookIntent, in context: Context) async -> Entry {
    Entry(
      date: .now,
      snapshot: Snapshot.all.first { $0.name == configuration.book } ?? Snapshot.all.first)
  }
  func timeline(for configuration: BookIntent, in context: Context) async -> Timeline<Entry> {
    let current = await snapshot(for: configuration, in: context)
    let changes =
      current.snapshot?.lessons.flatMap { [$0.start, $0.end] }.filter { $0 > Date.now }.sorted()
      .prefix(40) ?? []
    return Timeline(
      entries: [current] + changes.map { Entry(date: $0, snapshot: current.snapshot) },
      policy: .after(.now.addingTimeInterval(3600)))
  }
}
struct AgendaWidget: Widget {
  let mode: String

  init() { self.init(mode: "下一节课") }
  init(mode: String) { self.mode = mode }

  var body: some WidgetConfiguration {
    AppIntentConfiguration(kind: "Dorm." + mode, intent: BookIntent.self, provider: Provider()) {
      entry in
      AgendaView(entry: entry, mode: mode).containerBackground(.background, for: .widget)
    }.configurationDisplayName(Text(mode))
      .supportedFamilies([
        .systemSmall, .systemMedium, .systemLarge, .accessoryRectangular, .accessoryInline,
      ])
  }
}
struct AgendaView: View {
  @Environment(\.widgetFamily) var family
  let entry: Entry, mode: String
  var lines: [String] {
    guard let s = entry.snapshot else { return ["打开应用刷新"] }
    if mode == "待办" { return s.todos }
    if mode == "考试倒计时" { return s.exams }
    let lessons = s.lessons.filter { lesson in
      if mode == "下一节课" { return lesson.end > entry.date }
      let unit: Calendar.Component = mode == "周课表" ? .weekOfYear : .day
      return Calendar(identifier: .iso8601).isDate(
        lesson.start, equalTo: entry.date, toGranularity: unit)
    }
    return lessons.map { v in
      let prefix = mode == "周课表" ? v.start.formatted(.dateTime.weekday(.abbreviated)) + " " : ""
      return prefix + v.start.formatted(date: .omitted, time: .shortened) + " " + v.title + " "
        + v.room
    }
  }
  var body: some View {
    if family == .accessoryInline {
      Text(lines.first ?? "暂无安排")
    } else {
      VStack(alignment: .leading, spacing: 5) {
        Text(mode).font(.caption.bold()).foregroundStyle(.tint)
        if lines.isEmpty { Text("暂无安排") }
        ForEach(
          Array(lines.prefix(mode == "下一节课" ? 1 : family == .systemLarge ? 12 : 4).enumerated()),
          id: \.offset
        ) { _, text in
          Text(text).lineLimit(mode == "下一节课" ? 3 : 1).font(.subheadline)
        }
        Spacer(minLength: 0)
      }.frame(maxWidth: .infinity, alignment: .leading)
    }
  }
}
struct LiveView: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: LessonLive.self) { context in
      let s = context.state
      VStack(alignment: .leading) {
        Text(s.lesson.title + " · " + s.lesson.room).font(.headline)
        Text(timerInterval: s.lesson.start...s.lesson.end, countsDown: true)
        if let next = s.next { Text("下一节 · " + next.title + " " + next.room).font(.caption) }
      }.padding()
    } dynamicIsland: { context in
      let l = context.state.lesson
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) { Text(l.title) }
        DynamicIslandExpandedRegion(.trailing) { Text(l.room) }
        DynamicIslandExpandedRegion(.bottom) {
          Text(timerInterval: l.start...l.end, countsDown: true)
        }
      } compactLeading: {
        Image(systemName: "graduationcap")
      } compactTrailing: {
        Text(l.end, style: .timer).frame(width: 60)
      } minimal: {
        Image(systemName: "book")
      }
    }
  }
}
@main struct DormWidgets: WidgetBundle {
  var body: some Widget {
    AgendaWidget()
    AgendaWidget(mode: "今日课程")
    AgendaWidget(mode: "周课表")
    AgendaWidget(mode: "待办")
    AgendaWidget(mode: "考试倒计时")
    LiveView()
  }
}
