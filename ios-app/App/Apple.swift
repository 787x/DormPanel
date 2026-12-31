import ActivityKit
import CoreSpotlight
import DormCore
import SwiftUI
import UniformTypeIdentifiers
import UserNotifications
import WidgetKit

extension Lesson {
  init(_ row: JSON) {
    let owner = row.str("colorSeriesId")
    series = Lesson.identity([
      row["sourceId"] as? String, owner.isEmpty ? row.str("seriesId") : owner,
    ])
    day = row.str("date")
    id = Lesson.identity([
      series, row.str("id"), row.str("anchorDate"), row.str("copiedFrom"),
      row.str("copiedFrom").isEmpty ? "" : row.str("date"),
    ])
    title = row.str("title")
    room = row.str("location")
    start = Date(timeIntervalSince1970: Double(row.num("start")) / 1000)
    end = Date(timeIntervalSince1970: Double(row.num("end")) / 1000)
    rgb = row["sharedRgb"] as? Int ?? palette[row.num("paletteIndex") & 15]
  }
  func muteKey(_ book: UUID) -> String { "mute2." + book.uuidString + series }
}
extension AgendaItem {
  init(_ r: JSON) {
    id = r.str("id")
    title = r.str("text").isEmpty ? r.str("title") : r.str("text")
    occurrence = (r["plan"] as? JSON)?.num("occurrence") ?? 0
    let fields = r["due"] as? JSON ?? [:]
    let date = fields.str("date")
    let time = fields.str("time")
    let offset = fields.str("offset")
    if !offset.isEmpty && !time.isEmpty {
      due = ISO8601DateFormatter().date(from: date + "T" + time + ":00" + offset)
    } else {
      let m = time.isEmpty ? 540 : minute(time)
      due = Week.date(date).flatMap {
        Week.calendar.date(bySettingHour: m / 60, minute: m % 60, second: 0, of: $0)
      }
    }
  }
}

@MainActor enum AppleServices {
  static let defaults = UserDefaults.standard
  static let center = UNUserNotificationCenter.current()
  static let index = CSSearchableIndex.default()
  static let reminders = ["课前提醒", "下课提醒", "下一节教室", "考试倒计时", "作业截止", "待办到期", "每日概览", "调课停课"]
  static var work: Task<Void, Never>?
  static var timer: Task<Void, Never>?
  static var manual: UUID?
  static func enabled(_ key: String) -> Bool { defaults.bool(forKey: key) }
  static func visible(_ key: String) -> Bool { !enabled("lock") && enabled(key) }
  static func refresh(_ store: Store) {
    guard !store.preview, store.ready else { return }
    let previous = work
    previous?.cancel()
    timer?.cancel()
    let ids = Set(store.library.books.map { $0.id.uuidString })
    let oldIDs = Set(defaults.stringArray(forKey: "systemBooks") ?? [])
    let removed = !oldIDs.isSubset(of: ids)
    if removed || !visible("widgetDetails") {
      Agenda.clear()
      WidgetCenter.shared.reloadAllTimelines()
    }
    if removed || !visible("notificationDetails") {
      center.removeAllDeliveredNotifications()
    }
    work = Task {
      await previous?.value
      guard !Task.isCancelled else { return }
      do {
        if removed {
          center.removeAllPendingNotificationRequests()
          try? await index.deleteAllSearchableItems()
          for a in Activity<LessonLive>.activities where !ids.contains(a.attributes.book.uuidString)
          {
            await a.end(nil, dismissalPolicy: .immediate)
          }
        }
        try await rebuild(store)
        defaults.set(Array(ids), forKey: "systemBooks")
      } catch is CancellationError {} catch {
        defaults.set("刷新失败，请重新核对权限和存储空间", forKey: "systemStatus")
      }
    }
  }
  static func rebuild(_ store: Store) async throws {
    let now = Date.now
    let books = store.library.books
    let active = books.first(where: { $0.isDefaultLaunch }) ?? books.first
    let auth = await center.notificationSettings().authorizationStatus
    let allowed = [.authorized, .provisional, .ephemeral].contains(auth)
    try Task.checkCancellation()
    if !visible("liveDetails") || !ActivityAuthorizationInfo().areActivitiesEnabled {
      manual = nil
      await stop()
    }
    if !visible("searchDetails") { try? await index.deleteAllSearchableItems() }
    if !allowed { center.removeAllDeliveredNotifications() }
    if !allowed || enabled("muteAll")
      || (defaults.object(forKey: "hadDetailedNotifications") as? Bool ?? true)
        && !visible("notificationDetails")
    {
      center.removeAllPendingNotificationRequests()
    }
    let needsNotifications = allowed && !enabled("muteAll") && reminders.contains(where: enabled)
    guard
      needsNotifications || visible("widgetDetails") || visible("searchDetails")
        || visible("liveDetails")
    else {
      center.removeAllPendingNotificationRequests()
      defaults.set("通知\(allowed ? "已授权" : "未授权") · 未安排提醒", forKey: "systemStatus")
      return
    }
    var snapshots = [Snapshot]()
    var queue = [(Date, String, Destination)]()
    var searchable = [CSSearchableItem]()
    func search(_ route: Destination, _ title: String, _ detail: String) {
      guard visible("searchDetails") else { return }
      let a = CSSearchableItemAttributeSet(contentType: .text)
      a.title = title
      a.contentDescription = detail
      let item = CSSearchableItem(
        uniqueIdentifier: route.url.absoluteString,
        domainIdentifier: route.book.uuidString, attributeSet: a)
      item.expirationDate = Week.add(now, 2)
      searchable.append(item)
    }
    func add(_ n: Int, _ date: Date, _ body: String, _ route: Destination) {
      if allowed && !enabled("muteAll") && enabled(reminders[n]) && date > now {
        queue.append((date, body, route))
      }
    }
    for b in books {
      try Task.checkCancellation()
      let data = try json(
        await store.domain.run(
          "agenda", b.state,
          ["first": Week.key(Week.monday(now)), "zone": TimeZone.current.identifier]))
      var identities = Set<String>()
      let rows = data.list("rows").filter { identities.insert(Lesson($0).id).inserted }
      let lessons = rows.map(Lesson.init).sorted { $0.start < $1.start }
      let tasks = data.list("tasks").filter { $0["completed"] as? Bool != true }
      let academic = data.list("academics").filter { $0["completed"] as? Bool != true }
      let exams = academic.filter { $0.str("kind") == "EXAM" }.map(AgendaItem.init)
        .filter { ($0.due ?? .distantPast) >= Week.calendar.startOfDay(for: now) }
        .sorted { $0.due! < $1.due! }
      snapshots.append(
        Snapshot(
          id: b.id, name: b.name, revision: b.localRevision, lessons: lessons,
          todos: Array(tasks.prefix(32)).map(AgendaItem.init), exams: Array(exams.prefix(32)),
          cancelledDays: Set(
            data.list("adjustments").filter { $0.str("mode") == "none" }.map { $0.str("date") })))
      for r in rows {
        let l = Lesson(r)
        search(
          l.destination(b.id), l.title,
          [b.name, r.str("teacher"), l.room, l.day].joined(separator: " "))
      }
      var seen = Set<String>()
      for (i, l) in lessons.enumerated() {
        guard !enabled(l.muteKey(b.id)) else { continue }
        let route = l.destination(b.id)
        for lead in Agenda.leads(defaults.string(forKey: "leads") ?? "") {
          add(0, l.start.addingTimeInterval(-Double(lead) * 60), l.title + " · " + l.room, route)
        }
        add(1, l.end, l.title + " 已下课", route)
        if i + 1 < lessons.count {
          let next = lessons[i + 1]
          if Week.calendar.isDate(l.start, inSameDayAs: next.start), !next.room.isEmpty,
            next.room != l.room, !enabled(next.muteKey(b.id))
          {
            add(2, l.end, "换教室 · " + next.title + " " + next.room, next.destination(b.id))
          }
        }
        if seen.insert(Week.key(l.start)).inserted {
          let today = lessons.filter {
            Week.calendar.isDate($0.start, inSameDayAs: l.start) && !enabled($0.muteKey(b.id))
          }
          if let morning = Week.calendar.date(bySettingHour: 7, minute: 0, second: 0, of: l.start) {
            add(
              6, morning, today.map(\.title).joined(separator: "、"),
              Destination(book: b.id, kind: .grid, day: Week.key(l.start)))
          }
        }
      }
      for r in academic + tasks {
        let item = AgendaItem(r)
        let task = r.str("kind").isEmpty
        let route = Destination(book: b.id, kind: task ? .todo : .academic, key: item.id)
        if !task { search(route, item.title, b.name + " " + r.str("location")) }
        guard let due = item.due else { continue }
        let exam = r.str("kind") == "EXAM"
        add(exam ? 3 : task ? 5 : 4, exam ? Week.add(due, -1) : due, item.title, route)
      }
      for r in data.list("adjustments") {
        if let d = Week.date(r.str("date")) {
          add(
            7, d.addingTimeInterval(-14400), "明天" + (r.str("mode") == "none" ? "停课" : "有补课"),
            Destination(book: b.id, kind: .grid, day: r.str("date")))
        }
      }
    }
    try Task.checkCancellation()
    snapshots.sort { $0.id == active?.id && $1.id != active?.id }
    var failures = 0
    if visible("widgetDetails") {
      Agenda.group?.removeObject(forKey: "books")
      let agenda = Agenda(
        generated: now, expires: Week.add(now, 2), zone: TimeZone.current.identifier,
        locked: false, books: snapshots)
      do {
        guard let file = Agenda.file else { throw Failure("App Group 不可用") }
        try JSONEncoder().encode(agenda).write(
          to: file, options: [.atomic, .completeFileProtection])
        Agenda.group?.set(true, forKey: "visible")
      } catch {
        Agenda.clear()
        failures += 1
      }
      WidgetCenter.shared.reloadAllTimelines()
    }
    if let id = manual, !books.contains(where: { $0.id == id }) { manual = nil }
    if visible("liveDetails"), let s = snapshots.first(where: { $0.id == (manual ?? active?.id) }) {
      do { try await coordinate(s, store) } catch { failures += 1 }
    } else {
      await stop()
    }
    try Task.checkCancellation()
    if visible("searchDetails") {
      do {
        try await index.deleteAllSearchableItems()
        try Task.checkCancellation()
        if !searchable.isEmpty { try await index.indexSearchableItems(searchable) }
      } catch { failures += 1 }
    }
    try Task.checkCancellation()
    let pending = await center.pendingNotificationRequests()
    try Task.checkCancellation()
    // Replace in place so cancellation halfway through a refresh cannot
    // empty the entire reminder queue.
    var obsolete = Set(pending.map(\.identifier).filter { $0.hasPrefix("schedule.") })
    defaults.set(visible("notificationDetails"), forKey: "hadDetailedNotifications")
    var count = 0
    for (slot, candidate) in Agenda.reminderWindow(queue, now: .now).enumerated() {
      let (date, text, route) = candidate
      try Task.checkCancellation()
      guard date > Date.now else { continue }
      let c = UNMutableNotificationContent()
      c.title = "DormPanel"
      c.body = Agenda.reminderText(
        text, locked: enabled("lock"), show: enabled("notificationDetails"))
      c.sound = .default
      c.userInfo = ["url": route.url.absoluteString]
      let trigger = UNCalendarNotificationTrigger(
        dateMatching: Week.calendar.dateComponents(
          [.timeZone, .year, .month, .day, .hour, .minute, .second], from: date), repeats: false)
      do {
        let identifier = "schedule.\(slot)"
        try await center.add(
          UNNotificationRequest(identifier: identifier, content: c, trigger: trigger))
        obsolete.remove(identifier)
        count += 1
      } catch { failures += 1 }
    }
    try Task.checkCancellation()
    center.removePendingNotificationRequests(withIdentifiers: Array(obsolete))
    defaults.set(
      "通知\(allowed ? "已授权" : "未授权") · 已排 \(count)/\(queue.count) · 失败 \(failures)",
      forKey: "systemStatus")
    defaults.set(defaults.integer(forKey: "refreshCount") + 1, forKey: "refreshCount")
  }

  static func stop() async {
    for a in Activity<LessonLive>.activities { await a.end(nil, dismissalPolicy: .immediate) }
  }
  static func coordinate(_ snapshot: Snapshot, _ store: Store) async throws {
    let now = Date.now
    let status = snapshot.status(at: now)
    let lessons = snapshot.lessons.filter { $0.end > now }
    if let first = lessons.first, first.start.timeIntervalSinceNow > 8 * 3600 { manual = nil }
    if lessons.isEmpty { manual = nil }
    let lead = manual == nil ? (defaults.object(forKey: "liveLead") as? Int ?? 15) * 60 : 8 * 3600
    guard let l = lessons.first, manual != nil || enabled("liveAuto"),
      ActivityAuthorizationInfo().areActivitiesEnabled
    else {
      await stop()
      return
    }
    let start = l.start.addingTimeInterval(-Double(lead))
    let deadline = start > now ? start : l.start > now ? l.start : l.end
    let wake = min(deadline, status.change)
    timer = Task { [weak store] in
      try? await Task.sleep(for: .seconds(max(1, wake.timeIntervalSinceNow)))
      if !Task.isCancelled, let store, UIApplication.shared.applicationState == .active {
        refresh(store)
      }
    }
    guard start <= now else {
      await stop()
      return
    }
    let next = lessons.dropFirst().first.flatMap {
      Week.calendar.isDate($0.start, inSameDayAs: l.start) ? $0 : nil
    }
    let previous = snapshot.lessons.last {
      $0.end <= Date.now && l.start.timeIntervalSince($0.end) <= 3600
    }
    let label =
      status.phase == .active
      ? "距离下课"
      : status.phase != .recess || previous == nil
        ? "距离上课" : previous?.room == l.room ? "课间" : "课间 · 换教室"
    let state = LessonLive.ContentState(lesson: l, next: next, label: label, deadline: deadline)
    let content = ActivityContent(state: state, staleDate: deadline)
    var kept = false
    for activity in Activity<LessonLive>.activities {
      if !kept && activity.attributes.book == snapshot.id {
        kept = true
        if activity.content.state != state { await activity.update(content) }
      } else {
        await activity.end(nil, dismissalPolicy: .immediate)
      }
    }
    if !kept && UIApplication.shared.applicationState == .active {
      _ = try Activity<LessonLive>.request(
        attributes: LessonLive(book: snapshot.id), content: content)
    }
  }
}
