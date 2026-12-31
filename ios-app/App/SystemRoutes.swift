import AppIntents
import DormCore
import SwiftUI
import UserNotifications

@MainActor final class RouteInbox: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
  static let shared = RouteInbox()
  @Published var pending: URL?
  nonisolated func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse
  ) async {
    if let text = response.notification.request.content.userInfo["url"] as? String {
      await MainActor.run { self.pending = URL(string: text) }
    }
  }
}

extension Root {
  func navigate() {
    guard store.ready, !lock || unlocked, let url = inbox.pending else { return }
    inbox.pending = nil
    if url.isFileURL {
      file = url
      return
    }
    guard let target = Destination.parse(url),
      store.library.books.contains(where: { $0.id == target.book })
    else {
      store.message = "目标空间已删除或链接无效"
      return
    }
    store.restore(target.book.uuidString)
    guard target.day.isEmpty || (Week.date(target.day).map { Week.key($0) == target.day } == true)
    else {
      store.message = "日期无效"
      return
    }
    let day = Week.date(target.day) ?? .now
    stamp = day.timeIntervalSince1970
    route = ""
    reload()
    switch target.kind {
    case .grid: page = Page.grid.id
    case .lesson:
      page = Page.grid.id
      if let row = snapshot.list("rows").first(where: { Lesson($0).id == target.key }) {
        course = CourseSheet(row: row)
      } else {
        store.message = "课程已变更或删除"
      }
    case .academic, .todo:
      let todo = target.kind == .todo
      page = todo ? Page.todo.id : Page.academic.id
      if let row = snapshot.list(todo ? "tasks" : "academics").first(where: {
        $0.str("id") == target.key
      }) {
        routed = IdentifiableJSON(value: row)
      } else {
        store.message = "事项已变更或删除"
      }
    }
  }
}

extension Store {
  static func intentStore(_ id: String? = nil) throws -> Store {
    guard !UserDefaults.standard.bool(forKey: "lock"), UIApplication.shared.isProtectedDataAvailable
    else { throw Failure("内容已锁定，请在应用中操作") }
    let store = Store()
    guard store.ready, !store.library.books.isEmpty,
      id == nil || store.library.books.contains(where: { $0.id.uuidString == id })
    else {
      throw Failure("空间不可用")
    }
    store.restore(id ?? "")
    return store
  }
  func finish(_ id: String, _ occurrence: Int) throws {
    guard let row = try view(.now).list("tasks").first(where: { $0.str("id") == id }),
      AgendaItem(row).canFinish(
        id: id, occurrence: occurrence, completed: row["completed"] as? Bool != false,
        ended: (row["plan"] as? JSON)?["ended"] as? Bool == true)
    else { throw Failure("待办已变更，请刷新后重试") }
    var edit: JSON = ["action": "setTaskCompleted", "id": id, "completed": true]
    if let plan = row["plan"] as? JSON, plan.str("repeat") != "NONE" {
      edit["occurrence"] = occurrence
    }
    try tryEdit("edit", ["edits": [edit]])
    AppleServices.refresh(self)
  }
}

enum QueryMode: String, AppEnum {
  case current, next, today, tomorrow, date, exam
  static var typeDisplayRepresentation: TypeDisplayRepresentation = "查询范围"
  static var caseDisplayRepresentations: [Self: DisplayRepresentation] = [
    .current: "当前", .next: "下一节", .today: "今天", .tomorrow: "明天", .date: "指定日期", .exam: "下一场考试",
  ]
}
struct NextClassIntent: AppIntent {
  static var title: LocalizedStringResource = "查询课程或考试"
  static var authenticationPolicy: IntentAuthenticationPolicy = .requiresAuthentication
  @Parameter(title: "范围", default: .next) var mode: QueryMode
  @Parameter(title: "日期") var date: Date?
  @Parameter(title: "空间 UUID（留空使用默认）") var workspace: String?
  @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
    let store = try Store.intentStore(workspace)
    let now = Date.now
    if mode == .date && date == nil { throw $date.needsValueError() }
    let day = mode == .date ? date! : mode == .tomorrow ? Week.add(now, 1) : now
    let data = try store.view(day)
    var text = ""
    if mode == .exam {
      let exams = data.list("academics").filter {
        $0.str("kind") == "EXAM" && $0["completed"] as? Bool != true
      }
      .map(AgendaItem.init).filter { ($0.due ?? .distantPast) >= now }.sorted { $0.due! < $1.due! }
      if let exam = exams.first { text = exam.title + " " + exam.due!.formatted() }
    } else {
      var rows = data.list("rows")
      if mode == .next { rows += try store.view(Week.add(day, 7)).list("rows") }
      let lessons = rows.map(Lesson.init).sorted { $0.start < $1.start }.filter {
        switch mode {
        case .current: return $0.start <= now && now < $0.end
        case .next: return $0.start > now
        default:
          return $0.end > Week.calendar.startOfDay(for: day)
            && $0.start < Week.add(Week.calendar.startOfDay(for: day), 1)
        }
      }
      text = lessons.prefix(mode == .next ? 1 : lessons.count).map {
        $0.title + " " + $0.room + " " + $0.start.formatted()
      }.joined(separator: "；")
    }
    if text.isEmpty { text = mode == .next ? "本周和下周暂无后续课程" : "暂无安排" }
    return .result(dialog: "\(text)")
  }
}
enum CaptureKind: String, AppEnum {
  case task, memo
  static var typeDisplayRepresentation: TypeDisplayRepresentation = "类型"
  static var caseDisplayRepresentations: [Self: DisplayRepresentation] = [.task: "待办", .memo: "备忘"]
}
struct CaptureIntent: AppIntent {
  static var title: LocalizedStringResource = "新增待办或备忘"
  static var authenticationPolicy: IntentAuthenticationPolicy = .requiresAuthentication
  @Parameter(title: "类型", default: .task) var kind: CaptureKind
  @Parameter(title: "内容") var text: String
  @Parameter(title: "空间 UUID（留空使用默认）") var workspace: String?
  @MainActor func perform() async throws -> some IntentResult {
    let store = try Store.intentStore(workspace)
    let content = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !content.isEmpty else { throw Failure("内容不能为空") }
    var edit: JSON = ["action": "create"]
    if kind == .memo {
      edit["value"] = ["typeId": "memo.text", "title": String(content.prefix(40)), "body": content]
    } else {
      let data = try store.view(.now)
      let list = data.list("lists").first?.str("id") ?? ""
      let position =
        data.list("tasks").filter { $0.str("listId") == list }.map { $0.num("position") }.max()
        ?? -1
      edit["value"] =
        [
          "typeId": "todo.task", "text": content, "completed": false,
          "position": position + 1, "listId": list,
        ] as JSON
      edit["plan"] =
        ["priority": "NORMAL", "repeat": "NONE", "occurrence": 0, "anchor": NSNull()] as JSON
    }
    try store.tryEdit("edit", ["edits": [edit]])
    AppleServices.refresh(store)
    await AppleServices.work?.value
    return .result()
  }
}
struct OpenScheduleIntent: AppIntent {
  static var title: LocalizedStringResource = "打开课表或课程"
  static var openAppWhenRun = true
  @Parameter(title: "打开当前或下一节详情", default: false) var detail: Bool
  @Parameter(title: "空间 UUID（留空使用默认）") var workspace: String?
  @MainActor func perform() async throws -> some IntentResult {
    let store = try Store.intentStore(workspace)
    var target = Destination(book: store.book.id, kind: .grid)
    if detail {
      let rows = try store.view(.now).list("rows") + store.view(Week.add(.now, 7)).list("rows")
      guard
        let lesson = rows.map(Lesson.init).sorted(by: { $0.start < $1.start }).first(where: {
          $0.end > .now
        })
      else { throw Failure("本周和下周暂无课程") }
      target = lesson.destination(store.book.id)
    }
    RouteInbox.shared.pending = target.url
    return .result()
  }
}
struct Shortcuts: AppShortcutsProvider {
  static var appShortcuts: [AppShortcut] {
    AppShortcut(
      intent: NextClassIntent(), phrases: ["用\(.applicationName)查询下一节课"],
      shortTitle: "下一节课", systemImageName: "calendar")
    AppShortcut(
      intent: OpenScheduleIntent(), phrases: ["打开\(.applicationName)课表"],
      shortTitle: "打开课表", systemImageName: "calendar.day.timeline.left")
  }
}

// The occurrence is part of the shortcut's saved identity. Resolving an old
// shortcut must never substitute the next occurrence of a repeating task.
struct ShortcutTask: AppEntity {
  static var typeDisplayRepresentation: TypeDisplayRepresentation = "待办期次"
  static var defaultQuery = ShortcutTaskQuery()
  let workspace: UUID
  let name: String
  let task: AgendaItem
  var id: String { Lesson.identity([workspace.uuidString, task.id, String(task.occurrence)]) }
  var displayRepresentation: DisplayRepresentation {
    DisplayRepresentation(
      title: "\(task.title)",
      subtitle: "\(name) · \(String(workspace.uuidString.prefix(6))) · 第 \(task.occurrence + 1) 期")
  }
}
struct ShortcutTaskQuery: EntityQuery {
  func entities(for identifiers: [String]) async throws -> [ShortcutTask] {
    let ids = Set(identifiers)
    return try await suggestedEntities().filter { ids.contains($0.id) }
  }
  @MainActor func suggestedEntities() async throws -> [ShortcutTask] {
    let store = try Store.intentStore()
    var results = [ShortcutTask]()
    for book in store.library.books {
      let rows = try store.query(
        "view",
        [
          "first": Week.key(Week.monday(.now)),
          "zone": TimeZone.current.identifier,
        ], workspaceId: book.id)
      for row in rows.list("tasks")
      where row["completed"] as? Bool == false && (row["plan"] as? JSON)?["ended"] as? Bool != true
      {
        results.append(ShortcutTask(workspace: book.id, name: book.name, task: AgendaItem(row)))
      }
    }
    return results
  }
}
struct CompleteTaskIntent: AppIntent {
  static var title: LocalizedStringResource = "完成待办"
  static var authenticationPolicy: IntentAuthenticationPolicy = .requiresAuthentication
  @Parameter(title: "待办期次") var item: ShortcutTask
  @MainActor func perform() async throws -> some IntentResult {
    try Store.intentStore(item.workspace.uuidString).finish(item.task.id, item.task.occurrence)
    await AppleServices.work?.value
    return .result()
  }
}
