import ActivityKit
import DormCore
import SwiftUI
import WidgetKit

struct Entry: TimelineEntry {
  let date: Date
  let snapshot: Snapshot?
  let status: String
  let weekends: Bool
}
struct Provider: AppIntentTimelineProvider {
  func placeholder(in context: Context) -> Entry {
    Entry(date: .now, snapshot: nil, status: "DormPanel", weekends: true)
  }
  func snapshot(for configuration: BookIntent, in context: Context) async -> Entry {
    make(Agenda.read(), configuration, .now)
  }
  func make(_ agenda: Agenda?, _ config: BookIntent, _ date: Date) -> Entry {
    let result = agenda?.resolve(config.book, at: date)
    return Entry(
      date: date, snapshot: result?.0, status: result?.1 ?? "内容已隐藏或请打开应用刷新",
      weekends: config.weekends)
  }
  func timeline(for configuration: BookIntent, in context: Context) async -> Timeline<Entry> {
    let agenda = Agenda.read()
    let now = Date.now
    let first = make(agenda, configuration, now)
    let dates = Agenda.timeline(
      first.snapshot?.lessons ?? [], now: now, expiry: agenda?.expires ?? now)
    return Timeline(
      entries: dates.map { make(agenda, configuration, $0) },
      policy: .after(now.addingTimeInterval(3600)))
  }
}
struct AgendaWidget: Widget {
  let mode: String
  init() { self.init(mode: "下一节课") }
  init(mode: String) { self.mode = mode }
  var families: [WidgetFamily] {
    if mode == "周课表" { return [.systemMedium, .systemLarge, .systemExtraLarge] }
    var sizes: [WidgetFamily] = [
      .systemSmall, .systemMedium, .accessoryRectangular, .accessoryInline,
    ]
    if mode != "下一节课" { sizes.append(.systemLarge) }
    if mode == "今日课程" { sizes.append(.systemExtraLarge) }
    return sizes
  }
  var body: some WidgetConfiguration {
    AppIntentConfiguration(kind: "Dorm." + mode, intent: BookIntent.self, provider: Provider()) {
      entry in
      AgendaView(entry: entry, mode: mode).containerBackground(.background, for: .widget)
    }.configurationDisplayName(Text(mode)).supportedFamilies(families)
  }
}
struct AgendaView: View {
  @Environment(\.widgetFamily) var family
  @Environment(\.colorScheme) var theme
  let entry: Entry, mode: String
  var cal: Calendar { Calendar(identifier: .iso8601) }
  var now: Date { entry.date }
  var limit: Int {
    switch family {
    case .accessoryInline, .accessoryRectangular: return 1
    case .systemLarge, .systemExtraLarge: return 9
    default: return 3
    }
  }
  func days(_ date: Date) -> Int {
    cal.dateComponents([.day], from: cal.startOfDay(for: now), to: cal.startOfDay(for: date)).day
      ?? 0
  }
  func week(_ s: Snapshot) -> some View {
    let monday = Week.monday(now)
    let dates = (0..<(entry.weekends ? 7 : 5)).map { Week.add(monday, $0) }
    let columns = dates.map { day in
      s.lessons.filter { $0.start < Week.add(day, 1) && $0.end > day }
    }
    let slots = dates.indices.map { i in
      Slot.arrange(
        columns[i].enumerated().map { index, l in
          let day = dates[i]
          let start = max(0, Int(l.start.timeIntervalSince(day) / 60))
          let end = min(Week.add(day, 1), l.end)
          return Slot(index, start, max(start + 1, Int(end.timeIntervalSince(day) / 60)))
        })
    }
    let all = slots.flatMap { $0 }
    let lower = all.map(\.start).min() ?? 0
    let upper = all.map(\.end).max() ?? 1440
    return HStack(alignment: .top, spacing: 2) {
      ForEach(dates.indices, id: \.self) { i in
        let day = dates[i]
        VStack(spacing: 3) {
          Link(destination: Destination(book: s.id, kind: .grid, day: Week.key(day)).url) {
            Text(day, format: .dateTime.weekday(.narrow).day()).bold(days(day) == 0)
          }
          GeometryReader { frame in
            let unit = frame.size.height / CGFloat(upper - lower)
            ZStack(alignment: .topLeading) {
              Color.secondary.opacity(days(day) == 0 ? 0.13 : 0.04)
              ForEach(slots[i]) { slot in
                let l = columns[i][slot.id]
                let width = frame.size.width / CGFloat(slot.lanes)
                Link(destination: l.destination(s.id).url) {
                  Text(l.title).lineLimit(2).minimumScaleFactor(0.7)
                    .frame(
                      width: max(1, width - 1),
                      height: max(1, CGFloat(slot.end - slot.start) * unit - 1)
                    )
                    .clipped()
                    .background(
                      courseTint(l.rgb, theme == .dark), in: RoundedRectangle(cornerRadius: 3)
                    )
                    .widgetAccentable()
                }
                .accessibilityLabel(l.title + " " + l.start.formatted() + " " + l.room)
                .offset(x: CGFloat(slot.lane) * width, y: CGFloat(slot.start - lower) * unit)
              }
            }
          }
        }.frame(maxWidth: .infinity)
      }
    }.font(.caption2).overlay { if all.isEmpty { Text("本周暂无课程") } }
  }
  @ViewBuilder func content(_ s: Snapshot) -> some View {
    let phase = s.status(at: now).phase
    let tasks = mode == "待办"
    let items = tasks ? s.todos : s.exams.filter { days($0.due ?? now) >= 0 }
    let next = mode == "下一节课"
    let lessons = s.lessons.filter {
      next ? $0.end > now : $0.end > cal.startOfDay(for: now) && days($0.start) <= 0
    }
    let first = items.first.map {
      Destination(book: s.id, kind: tasks ? .todo : .academic, key: $0.id)
    }
    let target = tasks || mode == "考试倒计时" ? first : lessons.first?.destination(s.id)
    if mode == "周课表" {
      week(s).widgetURL(Destination(book: s.id, kind: .grid).url)
    } else if family == .accessoryInline {
      Text((tasks || mode == "考试倒计时" ? items.first?.title : lessons.first?.title) ?? "暂无安排")
        .widgetURL(target?.url)
    } else {
      VStack(alignment: .leading, spacing: 4) {
        if limit > 1 {
          Text(mode == "今日课程" ? phase.rawValue : mode).font(.caption.bold()).widgetAccentable()
        }
        if tasks || mode == "考试倒计时" {
          if items.isEmpty { Text("暂无安排") }
          ForEach(items.prefix(limit)) { item in
            HStack {
              if tasks {
                Button(intent: FinishTask(s.id, item)) { Image(systemName: "circle") }
                  .buttonStyle(.plain).accessibilityLabel("完成" + item.title)
              }
              Link(
                destination: Destination(book: s.id, kind: tasks ? .todo : .academic, key: item.id)
                  .url
              ) {
                Text((tasks ? "" : "\(days(item.due ?? now)) 天 · ") + item.title).lineLimit(1)
              }
            }
          }
        } else {
          if lessons.isEmpty { Text(next ? "近期暂无课程" : phase.rawValue) }
          ForEach(lessons.prefix(next ? 1 : limit)) { l in
            let status =
              now >= l.end
              ? "已结束" : now >= l.start ? "课中" : l.start.formatted(.dateTime.hour().minute())
            Link(destination: l.destination(s.id).url) {
              Text(status + " " + l.title + " " + l.room).lineLimit(next ? 2 : 1)
                .opacity(l.end <= now ? 0.6 : 1)
            }
            if next { Text(now < l.start ? l.start : l.end, style: .timer).monospacedDigit() }
          }
        }
      }.font(.subheadline).frame(maxWidth: .infinity, alignment: .leading).widgetURL(target?.url)
    }
  }
  var body: some View {
    if let s = entry.snapshot {
      content(s).privacySensitive()
    } else {
      Text(entry.status).font(.caption)
    }
  }
}
struct LiveView: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: LessonLive.self) { context in
      let s = context.state
      VStack(alignment: .leading) {
        Text(s.lesson.title + " · " + s.lesson.room).font(.headline)
        Text(context.isStale ? "请打开应用刷新" : s.label)
        if !context.isStale { Text(s.deadline, style: .timer) }
        if let next = s.next { Text("下一节 · " + next.title + " " + next.room).font(.caption) }
      }.padding().privacySensitive().widgetURL(s.lesson.destination(context.attributes.book).url)
    } dynamicIsland: { context in
      let l = context.state.lesson
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) { Text(l.title) }
        DynamicIslandExpandedRegion(.trailing) { Text(l.room) }
        DynamicIslandExpandedRegion(.bottom) {
          if context.isStale {
            Text("已过期")
          } else {
            Text(context.state.label)
            Text(context.state.deadline, style: .timer)
          }
        }
      } compactLeading: {
        Image(systemName: "graduationcap")
      } compactTrailing: {
        if context.isStale {
          Text("—")
        } else {
          Text(context.state.deadline, style: .timer).frame(width: 60)
        }
      } minimal: {
        Image(systemName: "book")
      }.widgetURL(l.destination(context.attributes.book).url)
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
