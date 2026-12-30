import ActivityKit
import AppIntents
import CoreSpotlight
import DormCore
import EventKit
import SwiftUI
import UniformTypeIdentifiers
import UserNotifications
import WidgetKit

struct NextClassIntent: AppIntent {
  static var title: LocalizedStringResource = "查询下一节课"
  func perform() async throws -> some IntentResult & ProvidesDialog {
    let next = Snapshot.all.first?.lessons.first { $0.end > Date.now }
    let text = next.map { $0.title + " " + $0.room + " " + $0.start.formatted() } ?? "暂无可用课程"
    return .result(dialog: "\(text)")
  }
}
struct Shortcuts: AppShortcutsProvider {
  static var appShortcuts: [AppShortcut] {
    AppShortcut(
      intent: NextClassIntent(), phrases: ["用\(.applicationName)查询下一节课"], shortTitle: "下一节课",
      systemImageName: "calendar")
  }
}
extension Lesson {
  init(_ row: JSON) {
    title = row.str("title")
    room = row.str("location")
    start = Date(timeIntervalSince1970: Double(row.num("start")) / 1000)
    end = Date(timeIntervalSince1970: Double(row.num("end")) / 1000)
  }
}
@MainActor enum AppleServices {
  static func calendar(_ r: JSON) {
    Task {
      let db = EKEventStore()
      do {
        guard try await db.requestWriteOnlyAccessToEvents() else { throw Failure("请在系统设置中允许写入日历") }
        let event = EKEvent(eventStore: db)
        let lesson = Lesson(r)
        event.title = lesson.title
        event.location = lesson.room
        event.startDate = lesson.start
        event.endDate = lesson.end
        event.calendar = db.defaultCalendarForNewEvents
        try db.save(event, span: .thisEvent)
        result = "已加入系统日历"
      } catch { result = error.localizedDescription }
    }
  }
  static var result: String? {
    didSet { NotificationCenter.default.post(name: .init("CalendarResult"), object: result) }
  }
  static let reminders = ["课前提醒", "下课提醒", "下一节教室", "考试倒计时", "作业截止", "待办到期", "每日概览", "调课停课"]
  static func refresh(_ store: Store) {
    guard !store.preview else { return }
    let defaults = UserDefaults.standard
    let center = UNUserNotificationCenter.current()
    center.removeAllPendingNotificationRequests()
    let index = CSSearchableIndex.default()
    index.deleteAllSearchableItems(completionHandler: nil)
    var snapshots = [Snapshot]()
    if !defaults.bool(forKey: "lock") {
      let books = [store.book] + store.library.books.filter { $0.id != store.book.id }
      for b in books {
        func project(_ date: Date) -> JSON {
          (try? json(
            store.domain.call(
              "view", b.state,
              ["first": Week.key(Week.monday(date)), "zone": TimeZone.current.identifier]))) ?? [:]
        }
        let data = project(.now)
        let lessons = (data.list("rows") + project(Week.add(.now, 7)).list("rows")).map {
          Lesson($0)
        }
        let tasks = data.list("tasks").filter { $0["completed"] as? Bool != true }
        let academic = data.list("academics").filter { $0["completed"] as? Bool != true }
        let exams = academic.compactMap { r -> String? in
          guard r.str("kind") == "EXAM", let due = r["due"] as? JSON,
            let d = Week.date(due.str("date"))
          else { return nil }
          let days =
            Week.calendar.dateComponents([.day], from: Week.calendar.startOfDay(for: .now), to: d)
            .day ?? 0
          return days >= 0 ? "\(days) 天 · " + r.str("title") : nil
        }
        snapshots.append(
          Snapshot(
            id: b.id.uuidString, name: b.name, lessons: lessons,
            todos: tasks.map { $0.str("text") }, exams: exams))
        if b.id != store.book.id { continue }
        let searchable = lessons.enumerated().map { i, v in
          let a = CSSearchableItemAttributeSet(contentType: .text)
          a.title = v.title
          a.contentDescription = v.room + " " + v.start.formatted()
          return CSSearchableItem(
            uniqueIdentifier: "lesson-\(i)", domainIdentifier: "courses", attributeSet: a)
        }
        index.indexSearchableItems(searchable, completionHandler: nil)
        var queue = [(Date, String)]()
        func add(_ n: Int, _ date: Date, _ text: String) {
          if defaults.bool(forKey: reminders[n]), date > Date.now { queue.append((date, text)) }
        }
        var seen = Set<String>()
        for (i, l) in lessons.enumerated() {
          if defaults.bool(forKey: "mute." + l.title) { continue }
          add(0, l.start.addingTimeInterval(-600), l.title + " · " + l.room)
          add(1, l.end, l.title + " 已下课")
          if i + 1 < lessons.count, Week.calendar.isDate(l.start, inSameDayAs: lessons[i + 1].start)
          {
            add(2, l.end, "下一节 · " + lessons[i + 1].title + " " + lessons[i + 1].room)
          }
          if seen.insert(Week.key(l.start)).inserted {
            let today = lessons.filter { Week.calendar.isDate($0.start, inSameDayAs: l.start) }
            add(
              6, Week.calendar.startOfDay(for: l.start).addingTimeInterval(7 * 3600),
              today.map(\.title).joined(separator: "、"))
          }
        }
        for r in academic + tasks {
          guard let due = r["due"] as? JSON, let day = Week.date(due.str("date")) else { continue }
          let deadline = day.addingTimeInterval(
            Double(due.str("time").isEmpty ? 540 : minute(due.str("time"))) * 60)
          let exam = r.str("kind") == "EXAM"
          add(
            exam ? 3 : r.str("kind").isEmpty ? 5 : 4,
            deadline.addingTimeInterval(exam ? -86400 : 0), r.str("title") + r.str("text"))
        }
        for r in data.list("adjustments") {
          if let d = Week.date(r.str("date")) {
            add(7, d.addingTimeInterval(-14400), "明天" + (r.str("mode") == "none" ? "停课" : "有补课"))
          }
        }
        for (i, p) in queue.sorted(by: { $0.0 < $1.0 }).prefix(60).enumerated() {
          let c = UNMutableNotificationContent()
          c.title = "DormPanel"
          c.body = p.1
          c.sound = .default
          let trigger = UNCalendarNotificationTrigger(
            dateMatching: Week.calendar.dateComponents(
              [.year, .month, .day, .hour, .minute], from: p.0), repeats: false)
          center.add(
            UNNotificationRequest(identifier: "schedule.\(i)", content: c, trigger: trigger),
            withCompletionHandler: nil)
        }
      }
    }
    Snapshot.all = snapshots
    WidgetCenter.shared.reloadAllTimelines()
  }
}
struct ReminderSettings: View {
  @EnvironmentObject var store: Store
  @State var enabled = Set<String>()
  @State var lessons = [Lesson]()
  var body: some View {
    Form {
      Section("通知 · 默认关闭") {
        ForEach(AppleServices.reminders, id: \.self) { label in
          Toggle(label, isOn: toggle(label))
        }
        Button("授权并刷新通知") {
          Task {
            do {
              guard
                try await UNUserNotificationCenter.current().requestAuthorization(options: [
                  .alert, .sound,
                ])
              else { throw Failure("通知权限未开启") }
              AppleServices.refresh(store)
            } catch { store.message = error.localizedDescription }
          }
        }
      }
      Section("静音课程") {
        ForEach(Array(Set(lessons.map(\.title))).sorted(), id: \.self) { title in
          Toggle(title, isOn: toggle("mute." + title))
        }
      }
      Section("实时活动") {
        Button("显示当前或下一节课") {
          store.attempt {
            guard let l = lessons.first, l.start.timeIntervalSinceNow < 8 * 3600 else {
              throw Failure("未来八小时内没有课程")
            }
            let state = LessonLive.ContentState(lesson: l, next: lessons.dropFirst().first)
            _ = try Activity<LessonLive>.request(
              attributes: LessonLive(name: store.book.name),
              content: ActivityContent(state: state, staleDate: l.end))
          }
        }
        Button("结束实时活动") {
          Task {
            for a in Activity<LessonLive>.activities {
              await a.end(nil, dismissalPolicy: .immediate)
            }
          }
        }
      }
    }.navigationTitle("通知与实时活动")
      .onAppear {
        AppleServices.refresh(store)
        lessons = Snapshot.all.first?.lessons.filter { $0.end > Date.now } ?? []
        enabled = Set(
          UserDefaults.standard.dictionaryRepresentation().compactMap {
            $0.value as? Bool == true ? $0.key : nil
          })
      }.onDisappear { AppleServices.refresh(store) }
  }
  func toggle(_ key: String) -> Binding<Bool> {
    Binding(
      get: { enabled.contains(key) },
      set: { v in
        if v { enabled.insert(key) } else { enabled.remove(key) }
        UserDefaults.standard.set(v, forKey: key)
      })
  }
}
