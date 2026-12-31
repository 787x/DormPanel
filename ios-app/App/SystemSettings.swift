import ActivityKit
import DormCore
import EventKit
import SwiftUI
import UserNotifications

struct ReminderSettings: View {
  @EnvironmentObject var store: Store
  @AppStorage("leads") var leads = "10"
  @AppStorage("liveLead") var lead = 15
  @AppStorage("systemStatus") var status = "尚未刷新"
  @AppStorage("refreshCount") var count = 0
  @State var lessons = [Lesson]()
  @State var message = ""
  @State var revision = 0
  var body: some View {
    Form {
      Section("锁屏与搜索 · 默认隐藏") {
        setting("通知显示详情", "notificationDetails")
        setting("允许小组件读取内容", "widgetDetails")
        setting("实时活动显示详情", "liveDetails")
        setting("允许 Spotlight 索引", "searchDetails")
        Text("启用应用锁会覆盖以上设置，提醒仅显示通用内容。系统可能暂时保留旧画面。").font(.caption)
      }
      Section("通知 · 所有空间共用系统额度") {
        setting("全局静音", "muteAll")
        ForEach(AppleServices.reminders, id: \.self) { setting($0, $0) }
        TextField("课前分钟，例如 0,10,30", text: $leads)
        Text("提前 \(Agenda.leads(leads).map { String($0) }.joined(separator: "、")) 分钟").font(
          .caption)
        Button("授权并刷新") {
          Task {
            do {
              _ = try await AppleServices.center.requestAuthorization(options: [.alert, .sound])
              AppleServices.refresh(store)
            } catch { message = "授权失败，请检查系统设置" }
          }
        }
        Button("5 秒后发送测试通知") {
          Task {
            let c = UNMutableNotificationContent()
            c.title = "DormPanel"
            c.body = "测试提醒"
            c.sound = .default
            do {
              try await AppleServices.center.add(
                UNNotificationRequest(
                  identifier: "test", content: c,
                  trigger: UNTimeIntervalNotificationTrigger(timeInterval: 5, repeats: false)))
              message = "已提交，请退到后台查看"
            } catch { message = "提交失败，请检查权限" }
          }
        }
        Text(status + " · 刷新 \(count) 次").font(.caption)
        if !message.isEmpty { Text(message) }
      }
      Section("静音课程 · 本周及下周") {
        ForEach(lessons) { l in
          setting(l.title + " · " + l.room + " · " + l.start.formatted(), l.muteKey(store.book.id))
        }
      }
      Section("实时活动") {
        setting("前台自动显示默认空间", "liveAuto")
        Stepper("提前 \(lead) 分钟", value: $lead, in: 1...120)
        Button("显示本空间当前或下一节课") {
          guard AppleServices.visible("liveDetails"),
            ActivityAuthorizationInfo().areActivitiesEnabled,
            lessonsAvailable
          else {
            message = "请确认应用锁、实时活动权限及未来八小时的课程"
            return
          }
          AppleServices.manual = store.book.id
          AppleServices.refresh(store)
        }
        Button("结束并关闭自动显示") {
          AppleServices.manual = nil
          UserDefaults.standard.set(false, forKey: "liveAuto")
          revision += 1
          AppleServices.refresh(store)
        }
      }
      Section("本机性能 · 毫秒") {
        let prefs = UserDefaults.standard
        Text(
          "初始化至首页出现 \(prefs.integer(forKey: "launchMs")) · 上次未缓存周投影 \(prefs.integer(forKey: "projectionMs"))"
        )
        if let end = prefs.object(forKey: "metricEnd") as? Date {
          Text("MetricKit 截至 " + end.formatted())
          Text(
            "峰值 \(prefs.integer(forKey: "peakMB")) MB · 后台 \(prefs.integer(forKey: "backgroundSeconds")) 秒"
          )
        } else {
          Text("等待系统提供 MetricKit 汇总")
        }
      }
      Section("快捷指令使用的空间 UUID") { Text(store.book.id.uuidString).textSelection(.enabled) }
    }.navigationTitle("通知与实时活动")
      .onAppear {
        var seen = Set<String>()
        lessons = rows.map(Lesson.init).filter { seen.insert($0.series).inserted }
        AppleServices.refresh(store)
      }.onDisappear { AppleServices.refresh(store) }
  }
  var rows: [JSON] {
    [Date.now, Week.add(.now, 7)].flatMap { (try? store.view($0).list("rows")) ?? [] }
  }
  var lessonsAvailable: Bool {
    rows.map(Lesson.init).contains { $0.end > Date.now && $0.start.timeIntervalSinceNow < 28800 }
  }
  func setting(_ title: String, _ key: String) -> some View {
    let _ = revision
    return Toggle(
      title,
      isOn: Binding(
        get: { AppleServices.enabled(key) },
        set: { value in
          UserDefaults.standard.set(value, forKey: key)
          revision += 1
          AppleServices.refresh(store)
        }))
  }
}

struct CalendarTransfer: View {
  @EnvironmentObject var store: Store
  let rows: [JSON]
  @State private var db = EKEventStore()
  @State private var calendars = [EKCalendar]()
  @State private var selected = ""
  @State private var confirm = false
  @State private var export = false
  @State private var message = ""
  @State private var workspace: UUID?
  @State private var revision: Int?
  var body: some View {
    Form {
      Section("所选课程 · \(rows.count) 次") {
        if !calendars.isEmpty {
          Picker("目标日历", selection: $selected) {
            ForEach(calendars, id: \.calendarIdentifier) { calendar in
              Text(calendar.source.title + " · " + calendar.title).tag(calendar.calendarIdentifier)
            }
          }
          Button("写入或更新") { apply(false) }
          Button("删除已写入事件", role: .destructive) { confirm = true }
            .confirmationDialog("仅删除本空间在所选日历中有回执的对应事件？", isPresented: $confirm) {
              Button("确认删除", role: .destructive) { apply(true) }
            }
        }
        if !message.isEmpty { Text(message) }
        Button("改用 ICS 导出") { export = true }
      }
    }.navigationTitle("系统日历")
      .sheet(isPresented: $export) {
        ICSExportSheet(initialDate: rows.first.map { Lesson($0).start } ?? .now)
      }
      .task {
        workspace = store.book.id
        revision = store.book.localRevision
        if (try? await db.requestFullAccessToEvents()) == true {
          calendars = db.calendars(for: .event).filter { $0.allowsContentModifications }
          selected = calendars.first?.calendarIdentifier ?? ""
        }
        if calendars.isEmpty { message = "无可写日历或未获完整权限，可导出 ICS" }
      }
  }
  private func apply(_ deleting: Bool) {
    guard let calendar = calendars.first(where: { $0.calendarIdentifier == selected }),
      EKEventStore.authorizationStatus(for: .event) == .fullAccess,
      workspace == store.book.id, revision == store.book.localRevision
    else {
      message = "空间、内容或权限已变化，请重新打开"
      return
    }
    let defaults = UserDefaults.standard
    var done = 0
    var skipped = 0
    for l in rows.map(Lesson.init) {
      let key = "calendar2." + store.book.id.uuidString + "." + selected + "." + l.id
      let receipt = defaults.stringArray(forKey: key)
      let event: EKEvent
      if let receipt {
        guard receipt.count == 2, !receipt[0].isEmpty,
          let found = db.event(withIdentifier: receipt[0]),
          found.calendar.calendarIdentifier == selected, found.url?.absoluteString == receipt[1],
          !found.hasRecurrenceRules, !found.hasAttendees
        else {
          skipped += 1
          continue
        }
        event = found
      } else {
        if deleting { continue }
        event = EKEvent(eventStore: db)
        event.calendar = calendar
        event.url = URL(string: "dormpanel://calendar/" + UUID().uuidString)
      }
      do {
        if deleting {
          try db.remove(event, span: .thisEvent)
          defaults.removeObject(forKey: key)
        } else {
          event.title = l.title
          event.location = l.room
          event.startDate = l.start
          event.endDate = l.end
          guard let marker = event.url?.absoluteString else {
            skipped += 1
            continue
          }
          defaults.set(["", marker], forKey: key)
          try db.save(event, span: .thisEvent)
          guard let id = event.eventIdentifier else {
            skipped += 1
            continue
          }
          defaults.set([id, marker], forKey: key)
        }
        done += 1
      } catch {
        if let receipt { defaults.set(receipt, forKey: key) }
        skipped += 1
      }
    }
    message = "成功 \(done) · 失败或身份无法核实 \(skipped)"
  }
}
