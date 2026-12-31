import DormCore
import SwiftUI

enum TodoSmartView: String, CaseIterable, Identifiable {
  case today = "今天"
  case scheduled = "计划"
  case all = "全部"
  case completed = "已完成"
  var id: String { rawValue }
  var icon: String {
    switch self {
    case .today: return "sun.max"
    case .scheduled: return "calendar"
    case .all: return "tray.full"
    case .completed: return "checkmark.circle"
    }
  }
}

struct TodoView: View {
  @EnvironmentObject var store: Store
  let data: JSON

  @State private var smartView: TodoSmartView = .all
  @State private var selectedListId = ""
  @State private var search = ""
  @State private var quickText = ""
  @State private var editingTask: JSON?
  @State private var showCreateTask = false
  @State private var showListManager = false
  @State private var movingTask: JSON?
  @State private var stopRepeatTarget: JSON?
  @State private var deleteTaskTarget: JSON?
  @SceneStorage("todoTop") private var todoTop: String?

  private var lists: [JSON] { data.list("lists") }
  private var allTasks: [JSON] { data.list("tasks") }
  private var todayKey: String { Week.key(.now) }

  private var listNameById: [String: String] {
    Dictionary(uniqueKeysWithValues: lists.map { ($0.str("id"), $0.str("name")) })
  }

  private func isEndedOrDone(_ task: JSON) -> Bool {
    if task["completed"] as? Bool == true { return true }
    if let plan = task["plan"] as? JSON, plan["ended"] as? Bool == true { return true }
    return false
  }

  private var filteredTasks: [JSON] {
    allTasks.filter { t in
      if !selectedListId.isEmpty && t.str("listId") != selectedListId { return false }
      if !search.isEmpty && !t.str("text").localizedCaseInsensitiveContains(search) { return false }
      let done = isEndedOrDone(t)
      let dueDate = (t["due"] as? JSON)?.str("date") ?? ""
      switch smartView {
      case .today:
        return !done && !dueDate.isEmpty && dueDate <= todayKey
      case .scheduled:
        return !done && !dueDate.isEmpty
      case .all:
        return !done
      case .completed:
        return done
      }
    }
  }

  private var canReorderInPlace: Bool {
    !selectedListId.isEmpty && smartView == .all && search.isEmpty
  }

  var body: some View {
    List {
      // Smart views & list filter
      Section {
        Picker("视图", selection: $smartView) {
          ForEach(TodoSmartView.allCases) { v in
            Text(v.rawValue).tag(v)
          }
        }
        .pickerStyle(.segmented)

        HStack {
          Picker("清单", selection: $selectedListId) {
            Text("全部清单").tag("")
            ForEach(lists.indices, id: \.self) { i in
              let l = lists[i]
              Text(l.str("name")).tag(l.str("id"))
            }
          }
          Spacer()
          Button("管理清单") { showListManager = true }
            .font(.caption)
        }
      }

      // Quick add bar
      if smartView != .completed {
        Section {
          HStack(spacing: 8) {
            TextField("快速新增待办…", text: $quickText)
              .submitLabel(.done)
              .onSubmit { quickAdd() }
            Button("添加", systemImage: "plus.circle.fill") { quickAdd() }
              .labelStyle(.iconOnly)
              .disabled(quickText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
          }
        }
      }

      // Tasks list
      Section(header: HStack {
        Text("\(smartView.rawValue)（\(filteredTasks.count)）")
        Spacer()
        if canReorderInPlace {
          Text("支持拖动排序").font(.caption2).foregroundStyle(.secondary)
        }
      }) {
        if filteredTasks.isEmpty {
          ContentUnavailableView(
            "暂无\(smartView.rawValue)待办",
            systemImage: smartView.icon,
            description: Text("在上方快速输入，或点击右上角设置截止时间与重复规则"))
        } else {
          ForEach(filteredTasks, id: \.taskIdentity) { task in
            taskRow(task)
              .id(task.str("id"))
          }
          .onMove(perform: canReorderInPlace ? moveRows : nil)
        }
      }
    }
    .navigationTitle("待办")
    .searchable(text: $search, prompt: "搜索待办事项")
    .scrollPosition(id: $todoTop, anchor: .top)
    .refreshable { await store.sync() }
    .toolbar {
      ToolbarItemGroup(placement: .topBarTrailing) {
        if canReorderInPlace { EditButton() }
        Button("管理清单", systemImage: "folder") { showListManager = true }
        Button("新增待办", systemImage: "plus") { showCreateTask = true }
      }
    }
    .sheet(isPresented: $showCreateTask) {
      TodoTaskFormSheet(
        task: nil,
        defaultListId: selectedListId.isEmpty ? (lists.first?.str("id") ?? "") : selectedListId,
        lists: lists,
        defaultDueToday: smartView == .today,
        nextPosition: nextPosition(for: selectedListId.isEmpty ? (lists.first?.str("id") ?? "") : selectedListId)
      )
    }
    .sheet(item: Binding(
      get: { editingTask.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { editingTask = nil } }
    )) { target in
      TodoTaskFormSheet(
        task: target.value,
        defaultListId: target.value.str("listId"),
        lists: lists,
        defaultDueToday: false,
        nextPosition: target.value.num("position")
      )
    }
    .sheet(isPresented: $showListManager) {
      TodoListManagerSheet(lists: lists, allTasks: allTasks, selectedListId: $selectedListId)
    }
    .confirmationDialog(
      "移动到其他清单",
      isPresented: Binding(get: { movingTask != nil }, set: { if !$0 { movingTask = nil } })
    ) {
      if let task = movingTask {
        ForEach(lists.indices, id: \.self) { i in
          let l = lists[i]
          if l.str("id") != task.str("listId") {
            Button(l.str("name")) {
              store.edit("moveTask", ["id": task.str("id"), "targetListId": l.str("id")])
            }
          }
        }
      }
    }
    .confirmationDialog(
      "停止此任务的后续重复？",
      isPresented: Binding(get: { stopRepeatTarget != nil }, set: { if !$0 { stopRepeatTarget = nil } })
    ) {
      Button("停止重复", role: .destructive) {
        if let t = stopRepeatTarget, let plan = t["plan"] as? JSON {
          store.edit(
            "edit",
            [
              "edits": [
                ["action": "stopTaskRepeat", "id": t.str("id"), "occurrence": plan.num("occurrence")]
                  as JSON
              ]
            ])
        }
      }
    } message: {
      Text("保留当前截止日期与任务正文，取消后续重复周期。")
    }
    .confirmationDialog(
      "删除待办任务？",
      isPresented: Binding(get: { deleteTaskTarget != nil }, set: { if !$0 { deleteTaskTarget = nil } })
    ) {
      Button("删除", role: .destructive) {
        if let t = deleteTaskTarget {
          store.edit("edit", ["edits": [["action": "deleteTask", "id": t.str("id")] as JSON]])
        }
      }
    } message: {
      Text(deleteTaskTarget?.str("text") ?? "")
    }
    .editorError(store)
  }

  @ViewBuilder
  private func taskRow(_ t: JSON) -> some View {
    let plan = t["plan"] as? JSON
    let repeatKind = plan?.str("repeat") ?? "NONE"
    let ended = plan?["ended"] as? Bool == true
    let completed = t["completed"] as? Bool == true
    let priority = plan?.str("priority") ?? "NORMAL"
    let due = t["due"] as? JSON
    let nextDue = t["nextDue"] as? JSON
    let rule = plan?["rule"] as? JSON
    let repeatText = ProductivityHelpers.recurrenceSummary(
      repeatKind: repeatKind,
      interval: rule?["interval"] as? Int ?? 1,
      weekdaysMask: rule?["weekdays"] as? Int ?? 0,
      monthEnd: rule?["monthEnd"] as? Bool == true,
      until: rule?["until"] as? String,
      count: rule?["count"] as? Int,
      occurrence: plan?.num("occurrence") ?? 0,
      ended: ended
    )
    let isOverdue = !completed && !ended && !(due?.str("date") ?? "").isEmpty && (due?.str("date") ?? "") < todayKey

    HStack(alignment: .top, spacing: 10) {
      if !ended {
        Button {
          toggleComplete(t)
        } label: {
          Image(systemName: completed ? "checkmark.circle.fill" : "circle")
            .font(.title2)
            .foregroundStyle(completed ? .green : priorityColor(priority))
        }
        .buttonStyle(.borderless)
      } else {
        Image(systemName: completed ? "checkmark.circle.fill" : "forward.end.circle")
          .font(.title2)
          .foregroundStyle(.secondary)
      }

      Button {
        editingTask = t
      } label: {
        VStack(alignment: .leading, spacing: 4) {
          HStack(spacing: 6) {
            if priority == "HIGH" {
              Text("高").font(.caption2.bold()).padding(.horizontal, 5).padding(.vertical, 1)
                .background(.red.opacity(0.16), in: Capsule()).foregroundStyle(.red)
            } else if priority == "LOW" {
              Text("低").font(.caption2).padding(.horizontal, 5).padding(.vertical, 1)
                .background(.gray.opacity(0.16), in: Capsule()).foregroundStyle(.secondary)
            }
            Text(t.str("text"))
              .font(.body)
              .strikethrough(completed)
              .foregroundStyle(completed ? .secondary : .primary)
          }

          HStack(spacing: 8) {
            if selectedListId.isEmpty, let lname = listNameById[t.str("listId")] {
              Label(lname, systemImage: "folder").font(.caption2).foregroundStyle(.secondary)
            }
            if let due {
              let label = due.str("date") + (due.str("time").isEmpty ? "" : " " + due.str("time"))
              Label(label, systemImage: "clock")
                .font(.caption2)
                .foregroundStyle(isOverdue ? .red : .secondary)
            }
            if !repeatText.isEmpty {
              Label(repeatText, systemImage: "repeat")
                .font(.caption2)
                .foregroundStyle(.blue)
            }
          }

          if let nextDue, !ended {
            Text("下一期：\(nextDue.str("date")) \(nextDue.str("time"))")
              .font(.caption2)
              .foregroundStyle(.secondary)
          }
        }
      }
      .foregroundStyle(.primary)
    }
    .swipeActions(edge: .trailing) {
      Button("删除", role: .destructive) { deleteTaskTarget = t }
      if lists.count > 1 {
        Button("移动") { movingTask = t }.tint(.indigo)
      }
    }
    .swipeActions(edge: .leading) {
      if repeatKind != "NONE" && !ended {
        Button("跳过本期") { skipOccurrence(t) }.tint(.orange)
        Button("停止重复") { stopRepeatTarget = t }.tint(.purple)
      }
    }
    .contextMenu {
      Button("编辑任务", systemImage: "pencil") { editingTask = t }
      if !ended {
        Button(
          repeatKind != "NONE" ? "完成本期" : (completed ? "取消完成" : "标为完成"),
          systemImage: "checkmark.circle"
        ) { toggleComplete(t) }
      }
      if repeatKind != "NONE" && !ended {
        Button("跳过本期", systemImage: "forward.frame") { skipOccurrence(t) }
        Button("停止重复", systemImage: "stop.circle") { stopRepeatTarget = t }
      }
      if lists.count > 1 {
        Button("移动到清单…", systemImage: "folder") { movingTask = t }
      }
      Button("删除", systemImage: "trash", role: .destructive) { deleteTaskTarget = t }
    }
  }

  private func priorityColor(_ p: String) -> Color {
    switch p {
    case "HIGH": return .red
    case "LOW": return .gray
    default: return .accentColor
    }
  }

  private func nextPosition(for listId: String) -> Int {
    let maxPos = allTasks.filter { $0.str("listId") == listId }.map { $0.num("position") }.max() ?? -1
    return maxPos + 1
  }

  private func quickAdd() {
    let trimmed = quickText.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    let listId = selectedListId.isEmpty ? (lists.first?.str("id") ?? "") : selectedListId
    var plan: JSON = ["priority": "NORMAL", "repeat": "NONE", "occurrence": 0, "anchor": NSNull()]
    if smartView == .today {
      plan["anchor"] = ["date": todayKey, "time": NSNull(), "offset": NSNull()] as JSON
    }
    let val: JSON = [
      "typeId": "todo.task",
      "text": trimmed,
      "completed": false,
      "position": nextPosition(for: listId),
      "listId": listId,
    ]
    if store.edit("edit", ["edits": [["action": "create", "value": val, "plan": plan] as JSON]]) {
      quickText = ""
    }
  }

  private func toggleComplete(_ t: JSON) {
    var e: JSON = [
      "action": "setTaskCompleted",
      "id": t.str("id"),
      "completed": t["completed"] as? Bool != true,
    ]
    if let plan = t["plan"] as? JSON, plan.str("repeat") != "NONE" {
      e["completed"] = true
      e["occurrence"] = plan.num("occurrence")
    }
    store.edit("edit", ["edits": [e]])
  }

  private func skipOccurrence(_ t: JSON) {
    guard let plan = t["plan"] as? JSON else { return }
    store.edit(
      "edit",
      ["edits": [["action": "skipTask", "id": t.str("id"), "occurrence": plan.num("occurrence")] as JSON]])
  }

  private func moveRows(from source: IndexSet, to destination: Int) {
    var active = filteredTasks
    active.move(fromOffsets: source, toOffset: destination)
    let activeIds = Set(active.map { $0.str("id") })
    let rest = allTasks.filter { $0.str("listId") == selectedListId && !activeIds.contains($0.str("id")) }
    let orderedIds = active.map { $0.str("id") } + rest.map { $0.str("id") }
    store.edit("reorderTasks", ["listId": selectedListId, "orderedIds": orderedIds])
  }
}

private extension Dictionary where Key == String, Value == Any {
  var taskIdentity: String { self["id"] as? String ?? UUID().uuidString }
}

struct TodoListManagerSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let lists: [JSON]
  let allTasks: [JSON]
  @Binding var selectedListId: String

  @State private var newName = ""
  @State private var renamingList: JSON?
  @State private var renameText = ""
  @State private var deletingList: JSON?

  var body: some View {
    NavigationStack {
      Form {
        Section("新建清单") {
          HStack {
            TextField("清单名称", text: $newName)
            Button("创建") {
              let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
              guard !trimmed.isEmpty else { return }
              if store.edit(
                "edit",
                ["edits": [["action": "create", "value": ["typeId": "todo.list", "name": trimmed] as JSON] as JSON]])
              {
                newName = ""
              }
            }
            .disabled(newName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
          }
        }
        Section("全部清单（\(lists.count)）") {
          ForEach(lists.indices, id: \.self) { i in
            let l = lists[i]
            let count = allTasks.filter { $0.str("listId") == l.str("id") }.count
            HStack {
              VStack(alignment: .leading) {
                Text(l.str("name")).font(.headline)
                Text("\(count) 项任务").font(.caption).foregroundStyle(.secondary)
              }
              Spacer()
              Button("重命名") {
                renamingList = l
                renameText = l.str("name")
              }
              .font(.caption)
            }
            .swipeActions {
              Button("删除", role: .destructive) { deletingList = l }
            }
          }
        }
      }
      .navigationTitle("待办清单管理")
      .toolbar {
        ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
      }
      .alert(
        "重命名清单",
        isPresented: Binding(get: { renamingList != nil }, set: { if !$0 { renamingList = nil } })
      ) {
        TextField("新名称", text: $renameText)
        Button("取消", role: .cancel) {}
        Button("保存") {
          if let l = renamingList {
            store.edit(
              "edit",
              [
                "edits": [
                  [
                    "action": "renameList", "id": l.str("id"),
                    "name": renameText.trimmingCharacters(in: .whitespacesAndNewlines),
                  ] as JSON
                ]
              ])
          }
        }
      }
      .confirmationDialog(
        "删除清单及其中全部任务？",
        isPresented: Binding(get: { deletingList != nil }, set: { if !$0 { deletingList = nil } })
      ) {
        Button("确认删除", role: .destructive) {
          if let l = deletingList {
            let listId = l.str("id")
            let taskIds = allTasks.filter { $0.str("listId") == listId }.map { $0.str("id") }
            if store.edit(
              "edit",
              ["edits": [["action": "deleteList", "id": listId, "taskIds": taskIds] as JSON]])
            {
              if selectedListId == listId { selectedListId = "" }
            }
          }
        }
      } message: {
        if let l = deletingList {
          let cnt = allTasks.filter { $0.str("listId") == l.str("id") }.count
          Text("将永久删除「\(l.str("name"))」及其中的 \(cnt) 项任务。")
        }
      }
      .editorError(store)
    }
  }
}

struct TodoTaskFormSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let task: JSON?
  let defaultListId: String
  let lists: [JSON]
  let defaultDueToday: Bool
  let nextPosition: Int

  @State private var text = ""
  @State private var listId = ""
  @State private var priority = "NORMAL"
  @State private var hasDue = false
  @State private var dueDate = Date.now
  @State private var hasExactTime = false
  @State private var dueMinutes = 540
  @State private var repeatKind = "NONE"
  @State private var interval = 1
  @State private var weekdays = Set<Int>()
  @State private var monthEnd = false
  @State private var endMode = 0 // 0=never, 1=until, 2=count
  @State private var untilDate = Week.add(.now, 30)
  @State private var repeatCount = 10
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?
  @State private var staleNotice: String?

  private var isNew: Bool { task == nil }

  var body: some View {
    NavigationStack {
      Form {
        if let staleNotice {
          Section("编辑期间收到更新（草稿已保留）") {
            Text(staleNotice).font(.caption).foregroundStyle(.orange)
            Button("以当前草稿覆盖最新数据") {
              if let tid = openWorkspaceId,
                let latest = store.library.books.first(where: { $0.id == tid })
              {
                openRevision = latest.localRevision
                self.staleNotice = nil
                save()
              }
            }
          }
        }
        Section("任务内容") {
          TextField("任务正文", text: $text, axis: .vertical).lineLimit(2...6)
          if !lists.isEmpty {
            Picker("所属清单", selection: $listId) {
              ForEach(lists.indices, id: \.self) { i in
                Text(lists[i].str("name")).tag(lists[i].str("id"))
              }
            }
          }
          Picker("优先级", selection: $priority) {
            Text("高").tag("HIGH")
            Text("普通").tag("NORMAL")
            Text("低").tag("LOW")
          }
          .pickerStyle(.segmented)
        }

        Section("截止时间") {
          Toggle("设置截止日期", isOn: $hasDue)
          if hasDue {
            DatePicker("日期", selection: $dueDate, displayedComponents: .date)
            Toggle("指定具体时间", isOn: $hasExactTime)
            if hasExactTime {
              MinuteTimePicker(label: "时间", minutes: $dueMinutes)
              Text("时区：\(TimeZone.current.identifier) (\(ProductivityHelpers.utcOffsetString(for: dueDate)))")
                .font(.caption2).foregroundStyle(.secondary)
            }
          }
        }

        if hasDue {
          Section("重复规则") {
            Picker("频率", selection: $repeatKind) {
              Text("不重复").tag("NONE")
              Text("按天").tag("DAILY")
              Text("按周").tag("WEEKLY")
              Text("按月").tag("MONTHLY")
              Text("按年").tag("YEARLY")
            }
            if repeatKind != "NONE" {
              Stepper("间隔：每 \(interval) \(unitLabel)", value: $interval, in: 1...365)

              if repeatKind == "WEEKLY" {
                VStack(alignment: .leading, spacing: 6) {
                  Text("指定星期（留空则按开始日期所在星期）").font(.caption).foregroundStyle(.secondary)
                  HStack(spacing: 6) {
                    ForEach(1...7, id: \.self) { w in
                      let label = String(Array("一二三四五六日")[w - 1])
                      Button(label) {
                        if !weekdays.insert(w).inserted { weekdays.remove(w) }
                      }
                      .buttonStyle(.borderedProminent)
                      .tint(weekdays.contains(w) ? Color.accentColor : Color.gray.opacity(0.35))
                      .font(.caption)
                    }
                  }
                }
              }

              if repeatKind == "MONTHLY" {
                Toggle("固定在每月最后一天（月末）", isOn: $monthEnd)
              }

              Picker("结束条件", selection: $endMode) {
                Text("永不结束").tag(0)
                Text("按截止日期").tag(1)
                Text("按总期次").tag(2)
              }
              .pickerStyle(.segmented)

              if endMode == 1 {
                DatePicker("重复截止日期", selection: $untilDate, in: dueDate..., displayedComponents: .date)
              } else if endMode == 2 {
                Stepper("总期次：\(repeatCount) 次", value: $repeatCount, in: 1...3650)
              }
            }
          }
        }
      }
      .navigationTitle(isNew ? "新增待办" : "编辑待办")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("保存") { save() }
            .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
      }
      .onAppear { loadInitial() }
      .editorError(store)
    }
  }

  private var unitLabel: String {
    switch repeatKind {
    case "DAILY": return "天"
    case "WEEKLY": return "周"
    case "MONTHLY": return "月"
    case "YEARLY": return "年"
    default: return ""
    }
  }

  private func loadInitial() {
    guard openWorkspaceId == nil else { return }
    openWorkspaceId = store.book.id
    openRevision = store.book.localRevision
    listId = defaultListId.isEmpty ? (lists.first?.str("id") ?? "") : defaultListId
    guard let task else {
      hasDue = defaultDueToday
      return
    }
    text = task.str("text")
    listId = task.str("listId")
    if let plan = task["plan"] as? JSON {
      priority = plan.str("priority").isEmpty ? "NORMAL" : plan.str("priority")
      repeatKind = plan.str("repeat").isEmpty ? "NONE" : plan.str("repeat")
      if let anchor = plan["anchor"] as? JSON {
        hasDue = true
        dueDate = Week.date(anchor.str("date")) ?? .now
        if let t = anchor["time"] as? String, !t.isEmpty {
          hasExactTime = true
          dueMinutes = minute(t)
        }
      }
      if let rule = plan["rule"] as? JSON {
        interval = max(1, rule["interval"] as? Int ?? 1)
        let mask = rule["weekdays"] as? Int ?? 0
        weekdays = Set((1...7).filter { (mask & (1 << ($0 - 1))) != 0 })
        monthEnd = rule["monthEnd"] as? Bool == true
        if let until = rule["until"] as? String, let d = Week.date(until) {
          endMode = 1
          untilDate = d
        } else if let cnt = rule["count"] as? Int, cnt > 0 {
          endMode = 2
          repeatCount = cnt
        }
      }
    }
  }

  private func save() {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }

    var anchor: Any = NSNull()
    if hasDue {
      let dKey = Week.key(dueDate)
      if hasExactTime {
        let localDate = Week.calendar.date(
          bySettingHour: dueMinutes / 60, minute: dueMinutes % 60, second: 0, of: dueDate) ?? dueDate
        anchor = [
          "date": dKey,
          "time": clock(dueMinutes),
          "offset": ProductivityHelpers.utcOffsetString(for: localDate),
        ] as JSON
      } else {
        anchor = ["date": dKey, "time": NSNull(), "offset": NSNull()] as JSON
      }
    }

    let effectiveRepeat = hasDue ? repeatKind : "NONE"
    var plan: JSON = [
      "anchor": anchor,
      "priority": priority,
      "repeat": effectiveRepeat,
      "occurrence": 0,
    ]
    if effectiveRepeat != "NONE" {
      var mask = 0
      if effectiveRepeat == "WEEKLY" {
        for w in weekdays { mask |= (1 << (w - 1)) }
      }
      let rule: JSON = [
        "interval": interval,
        "weekdays": effectiveRepeat == "WEEKLY" ? mask : 0,
        "monthEnd": effectiveRepeat == "MONTHLY" ? monthEnd : false,
        "until": endMode == 1 ? Week.key(untilDate) : NSNull(),
        "count": endMode == 2 ? repeatCount : NSNull(),
        "zone": hasExactTime ? TimeZone.current.identifier : NSNull(),
      ]
      plan["rule"] = rule
    }

    var edits = [JSON]()
    if let task {
      let id = task.str("id")
      edits.append(["action": "editTask", "id": id, "text": trimmed, "plan": plan])
      if !listId.isEmpty && listId != task.str("listId") {
        edits.append(["action": "moveTask", "id": id, "targetListId": listId])
      }
    } else {
      let value: JSON = [
        "typeId": "todo.task",
        "text": trimmed,
        "completed": false,
        "position": nextPosition,
        "listId": listId,
      ]
      edits.append(["action": "create", "value": value, "plan": plan])
    }

    do {
      try store.tryEdit(
        "edit", ["edits": edits], workspaceId: openWorkspaceId, expectedRevision: openRevision)
      dismiss()
    } catch SQLiteStoreError.staleRevision(let expected, let actual) {
      staleNotice = "编辑期间数据已由 r\(expected) 更新至 r\(actual)。你的草稿已完整保留，请核对后决定是否覆盖保存。"
    } catch {
      store.message = error.localizedDescription
    }
  }
}
