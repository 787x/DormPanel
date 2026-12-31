import DormCore
import SwiftUI

func courseMark(_ row: JSON) -> String {
  var label = row.str("copiedFrom").isEmpty ? "" : "补课 · "
  if row["thisWeekEdited"] as? Bool == true || row["allWeeksEdited"] as? Bool == true {
    label += "已调整 · "
  }
  return label
}

struct CourseDetail: View {
  @EnvironmentObject var store: Store
  @State private var academic = false
  var assignment: JSON {
    let owner = row.str("colorSeriesId")
    let course: JSON = [
      "seriesId": owner.isEmpty ? row.str("seriesId") : owner,
      "sourceId": row["sourceId"] ?? NSNull(),
    ]
    return ["course": course, "title": row.str("title") + " · "]
  }
  let row: JSON
  let edit: () -> Void
  var body: some View {
    List {
      Section {
        Text(courseMark(row) + row.str("title")).font(.title2.bold())
        Text(
          row.str("date") + "  " + clock(row.num("startMinute")) + " – "
            + clock(row.num("endMinute")))
        ForEach(["location", "teacher", "periodLabel", "note", "description"], id: \.self) { key in
          if !row.str(key).isEmpty { Text(row.str(key)) }
        }
      }
      Button("编辑或调课", systemImage: "pencil", action: edit)
      Button("复制课程信息", systemImage: "doc.on.doc") {
        UIPasteboard.general.string = [
          row.str("title"), row.str("date"),
          clock(row.num("startMinute")) + "–" + clock(row.num("endMinute")),
          row.str("location"), row.str("teacher"), row.str("note"),
        ].filter { !$0.isEmpty }.joined(separator: " ")
      }
      Button("关联新作业或考试", systemImage: "graduationcap") { academic = true }
      Button("加入系统日历", systemImage: "calendar.badge.plus") { AppleServices.calendar(row) }
        .disabled(store.preview)
    }.presentationDetents([.medium, .large])
      .sheet(isPresented: $academic) {
        RecordForm(row: assignment, page: .academic, list: "", count: 0)
      }
  }
}
struct CourseModal: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let item: CourseSheet
  @State var editing = false
  @State var title = ""
  @State var location = ""
  @State var teacher = ""
  @State var note = ""
  @State var start = 480
  @State var end = 525
  @State var date = Date.now
  @State var single = false
  @State var confirm = false
  @State var remove = false
  @State var rgb: Int?
  @State var openWorkspaceId: UUID?
  @State var openRevision: Int?
  @State var staleNotice: String?
  var row: JSON { item.row }
  var new: Bool { row.str("seriesId").isEmpty }
  var body: some View {
    Group {
      if (editing || item.edit) && !row.str("ownerSeries").isEmpty
        && row["replacesSeries"] is NSNull
      {
        Slots(row: row)
      } else if editing || item.edit {
        Form {
          if let staleNotice {
            Section("编辑期间收到更新（草稿已保留）") {
              Text(staleNotice).font(.caption).foregroundStyle(.orange)
              Button("以当前草稿覆盖最新课表") {
                if let targetId = openWorkspaceId,
                  let latest = store.library.books.first(where: { $0.id == targetId })
                {
                  openRevision = latest.localRevision
                  self.staleNotice = nil
                  save(reset: false)
                }
              }
            }
          }
          Section("课程信息") {
            TextField("课程名称", text: $title)
            TextField("教室", text: $location)
            TextField("教师", text: $teacher)
            TextField("备注", text: $note, axis: .vertical)
          }
          Section("上课安排") {
            if !new { NavigationLink("设置单双周、指定周与多个时段") { Slots(row: row) } }
            if !new {
              Picker("修改范围", selection: $single) {
                Text("全部周次").tag(false)
                Text("仅本次").tag(true)
              }.pickerStyle(.segmented)
            }
            DatePicker(single ? "上课日期" : "每周同一天", selection: $date, displayedComponents: .date)
            time("开始", $start)
            time("结束", $end)
          }
          Section("课程颜色 · 全部周次") {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 34))]) {
              ForEach(palette, id: \.self) { value in
                Button {
                  rgb = value
                } label: {
                  Circle().fill(courseTint(value)).frame(width: 30, height: 30).overlay {
                    if rgb == value {
                      Image(systemName: "checkmark.circle.fill").foregroundStyle(.white, .black)
                    }
                  }
                }.buttonStyle(.plain)
              }
            }
            Button("恢复自动颜色") { rgb = -1 }
          }
          if !new {
            Button("重置所选范围的覆盖") { save(reset: true) }
            if row.str("sourceId").isEmpty {
              Button("删除整门课程", role: .destructive) { remove = true }
            }
          }
        }.navigationTitle(new ? "新增课程" : "编辑课程")
          .toolbar {
            Button("预览") { confirm = true }.disabled(
              title.trimmingCharacters(in: .whitespaces).isEmpty || start >= end)
          }
          .confirmationDialog("保存课程", isPresented: $confirm) {
            Button("保存到本机") { save(reset: false) }
          } message: {
            Text(
              "\(title) · \(single ? Week.key(date):date.formatted(.dateTime.weekday(.wide))) · \(clock(start))–\(clock(end)) · \(location)"
            )
          }
          .confirmationDialog("删除全部周次？", isPresented: $remove) {
            Button("删除课程", role: .destructive) {
              do {
                try store.tryEdit(
                  "remove", ["id": row.str("seriesId")],
                  workspaceId: openWorkspaceId, expectedRevision: openRevision)
                dismiss()
              } catch SQLiteStoreError.staleRevision(let expected, let actual) {
                staleNotice = "课表版本已由 r\(expected) 变为 r\(actual)，已阻止陈旧删除并保留当前页面。"
              } catch {
                store.message = error.localizedDescription
              }
            }
          }
      } else {
        CourseDetail(row: row) { editing = true }
      }
    }
    .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
    .onAppear {
      guard openWorkspaceId == nil else { return }
      openWorkspaceId = store.book.id
      openRevision = store.book.localRevision
      title = row.str("title")
      location = row.str("location")
      teacher = row.str("teacher")
      note = row.str("note")
      date = Week.date(row.str("date")) ?? .now
      if row["startMinute"] != nil {
        start = row.num("startMinute")
        end = row.num("endMinute")
      }
    }
    .editorError(store)
  }
  func time(_ label: String, _ value: Binding<Int>) -> some View {
    DatePicker(
      label,
      selection: Binding(
        get: {
          Week.calendar.date(
            bySettingHour: value.wrappedValue / 60, minute: value.wrappedValue % 60, second: 0,
            of: date) ?? date
        },
        set: { d in
          value.wrappedValue =
            Week.calendar.component(.hour, from: d) * 60 + Week.calendar.component(.minute, from: d)
        }), displayedComponents: .hourAndMinute)
  }
  func save(reset: Bool) {
    let weekday = (Week.calendar.component(.weekday, from: date) + 5) % 7 + 1
    var a: JSON = ["reset": reset]
    if new {
      a = [
        "title": title, "location": location, "day": weekday, "startMinute": start,
        "endMinute": end,
      ]
    } else {
      for k in ["seriesId", "sourceId", "colorSeriesId"] { a[k] = row[k] }
      if single { a["anchorDate"] = row["anchorDate"] }
      if title != row.str("title") { a["title"] = title }
      if location != row.str("location") { a["location"] = location }
      if Week.key(date) != row.str("date") {
        if single { a["date"] = Week.key(date) } else { a["weekday"] = weekday }
      }
      if start != row.num("startMinute") || end != row.num("endMinute") {
        a["timingMode"] = "custom"
        a["startMinute"] = start
        a["endMinute"] = end
      }
    }
    if teacher != row.str("teacher") { a["teacher"] = teacher }
    if note != row.str("note") { a["note"] = note }
    if let rgb, !reset { if rgb < 0 { a["rgb"] = NSNull() } else { a["rgb"] = rgb } }
    do {
      try store.tryEdit(
        "course", a, workspaceId: openWorkspaceId, expectedRevision: openRevision)
      dismiss()
    } catch SQLiteStoreError.staleRevision(let expected, let actual) {
      staleNotice = "其他窗口或同步已在后台将课表从 r\(expected) 更新至 r\(actual)。你的修改草稿已完整保留，请核对后选择是否覆盖保存。"
    } catch {
      store.message = error.localizedDescription
    }
  }
}
extension View {
  func editorError(_ store: Store) -> some View {
    alert(
      "无法完成操作",
      isPresented: Binding(get: { store.message != nil }, set: { if !$0 { store.message = nil } })
    ) {
      Button("好") {}
    } message: {
      Text(store.message ?? "")
    }
  }
}
struct RecordSheet: Identifiable {
  let page: Page
  let list: String
  let count: Int
  let id = UUID()
  let row: JSON
}
struct Records: View {
  @EnvironmentObject var store: Store
  let page: Page
  let data: JSON
  @State var search = ""
  @State var list = ""
  @State var name = ""
  @Binding var sheet: RecordSheet?
  @SceneStorage("todoTop") var todoTop: String?
  @SceneStorage("memoTop") var memoTop: String?
  @SceneStorage("academicTop") var academicTop: String?
  var top: Binding<String?> {
    page == .todo ? $todoTop : page == .memo ? $memoTop : $academicTop
  }
  @State var creating = false
  var items: [JSON] {
    data.list(page == .todo ? "tasks" : page == .memo ? "memos" : "academics").filter { r in
      (list.isEmpty || r.str("listId") == list)
        && (search.isEmpty
          || ["text", "title", "body", "note"].contains {
            r.str($0).localizedCaseInsensitiveContains(search)
          })
    }
  }
  var body: some View {
    List {
      if page == .todo {
        Picker("清单", selection: $list) {
          Text("全部").tag("")
          ForEach(data.list("lists").indices, id: \.self) { i in
            let v = data.list("lists")[i]
            Text(v.str("name")).tag(v.str("id"))
          }
        }
      }
      if items.isEmpty {
        ContentUnavailableView(
          "暂无" + page.title, systemImage: page.icon, description: Text("点击右上角的加号添加"))
      }
      ForEach(items.indices, id: \.self) { i in
        let r = items[i]
        HStack {
          if page != .memo && r.str("kind") != "EXAM" {
            Button {
              toggle(r)
            } label: {
              Image(
                systemName: r["completed"] as? Bool == true ? "checkmark.circle.fill" : "circle"
              ).font(.title2)
            }.buttonStyle(.borderless)
          }
          Button {
            sheet = RecordSheet(page: page, list: list, count: items.count, row: r)
          } label: {
            VStack(alignment: .leading, spacing: 5) {
              Text(page == .todo ? r.str("text") : r.str("title")).font(.headline)
              if let due = r["due"] as? JSON {
                Text(
                  (r.str("kind") == "EXAM" ? "考试  " : "") + due.str("date") + " " + due.str("time")
                ).font(.caption).foregroundStyle(.secondary)
              }
              if page == .memo { Text(r.str("body")).foregroundStyle(.secondary).lineLimit(2) }
            }
          }.foregroundStyle(.primary)
        }.id(r.str("id")).swipeActions {
          Button("删除", role: .destructive) {
            let verb =
              page == .memo ? "deleteMemo" : page == .todo ? "deleteTask" : "deleteAcademic"
            store.edit("edit", ["edits": [["action": verb, "id": r.str("id")]]])
          }
        }
      }
    }.navigationTitle(page.title).searchable(text: $search)
      .scrollPosition(id: top, anchor: .top)
      .refreshable { await store.sync() }
      .toolbar {
        if page == .todo { Button("新清单", systemImage: "folder.badge.plus") { creating = true } }
        Button("新增", systemImage: "plus") {
          sheet = RecordSheet(page: page, list: list, count: items.count, row: [:])
        }
      }
      .alert("新清单", isPresented: $creating) {
        TextField("名称", text: $name)
        Button("取消", role: .cancel) {}
        Button("创建") {
          store.edit(
            "edit",
            [
              "edits": [
                ["action": "create", "value": ["typeId": "todo.list", "name": name]] as JSON
              ]
            ])
          name = ""
        }
      }
  }
  func toggle(_ r: JSON) {
    var e: JSON = ["id": r.str("id"), "completed": r["completed"] as? Bool != true]
    if page == .todo {
      e["action"] = "setTaskCompleted"
      if let plan = r["plan"] as? JSON, plan.str("repeat") != "NONE" {
        e["occurrence"] = plan.num("occurrence")
      }
    } else {
      e["action"] = "editAcademic"
      for k in ["kind", "title", "note", "due", "course"] { e[k] = r[k] }
    }
    store.edit("edit", ["edits": [e]])
  }
}
struct RecordForm: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let row: JSON, page: Page, list: String, count: Int
  @State var title = ""
  @State var text = ""
  @State var kind = "HOMEWORK"
  @State var openWorkspaceId: UUID?
  @State var openRevision: Int?
  @State var staleNotice: String?
  @State var date = Date.now
  @State var due = false
  @State var priority = "NORMAL"
  @State var cycle = "NONE"
  var body: some View {
    NavigationStack {
      Form {
        if let staleNotice {
          Section("编辑期间收到更新（草稿已保留）") {
            Text(staleNotice).font(.caption).foregroundStyle(.orange)
            Button("以当前草稿覆盖最新数据") {
              if let targetId = openWorkspaceId,
                let latest = store.library.books.first(where: { $0.id == targetId })
              {
                openRevision = latest.localRevision
                self.staleNotice = nil
                save()
              }
            }
          }
        }
        TextField("标题", text: $title)
        if page == .academic {
          Picker("类型", selection: $kind) {
            Text("作业").tag("HOMEWORK")
            Text("考试").tag("EXAM")
          }
        }
        if page == .todo {
          Toggle("截止日期", isOn: $due)
          Picker("优先级", selection: $priority) {
            Text("高").tag("HIGH")
            Text("普通").tag("NORMAL")
            Text("低").tag("LOW")
          }
          if due {
            Picker("重复", selection: $cycle) {
              Text("无").tag("NONE")
              Text("每天").tag("DAILY")
              Text("每周").tag("WEEKLY")
              Text("每月").tag("MONTHLY")
            }
          }
        }
        if page == .academic || due {
          DatePicker("日期", selection: $date, displayedComponents: .date)
        }
        if page != .todo { TextField("内容", text: $text, axis: .vertical).lineLimit(5...20) }
      }.navigationTitle(page.title)
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
          ToolbarItem(placement: .confirmationAction) {
            Button("保存") { save() }.disabled(title.isEmpty)
          }
        }
        .onAppear {
          guard openWorkspaceId == nil else { return }
          openWorkspaceId = store.book.id
          openRevision = store.book.localRevision
          title = row.str(page == .todo ? "text" : "title")
          text = row.str(page == .memo ? "body" : "note")
          if !row.str("kind").isEmpty { kind = row.str("kind") }
          if let d = row["due"] as? JSON {
            due = true
            date = Week.date(d.str("date")) ?? .now
          }
          if let p = row["plan"] as? JSON {
            priority = p.str("priority")
            cycle = p.str("repeat")
          }
        }.editorError(store)
    }
  }
  func save() {
    let id = row.str("id")
    var deadline: JSON = ["date": Week.key(date), "time": NSNull(), "offset": NSNull()]
    if let old = row["due"] as? JSON, old.str("date") == Week.key(date) { deadline = old }
    var value: JSON = [:]
    var edits = [JSON]()
    switch page {
    case .todo:
      var plan: JSON = [
        "priority": priority, "repeat": due ? cycle : "NONE", "occurrence": 0, "anchor": NSNull(),
      ]
      if due { plan["anchor"] = deadline }
      if let old = row["plan"] as? JSON, old.str("repeat") == cycle, due,
        let d = row["due"] as? JSON, d.str("date") == Week.key(date)
      {
        plan = old
        plan["priority"] = priority
      }
      value = [
        "typeId": "todo.task", "text": title, "completed": false, "position": count, "listId": list,
      ]
      edits = [
        id.isEmpty
          ? ["action": "create", "value": value, "plan": plan]
          : ["action": "editTask", "id": id, "text": title, "plan": plan]
      ]
    case .memo:
      value = ["typeId": "memo.text", "title": title, "body": text]
      if !id.isEmpty {
        edits = [
          ["action": "renameMemo", "id": id, "title": title],
          ["action": "editMemo", "id": id, "body": text],
        ]
      }
    default:
      value = [
        "typeId": "academic.item", "title": title, "kind": kind, "note": text, "due": deadline,
        "completed": row["completed"] ?? false, "course": row["course"] ?? NSNull(),
      ]
      if kind == "EXAM" { value["completed"] = false }
      if text.isEmpty { value["note"] = NSNull() }
      if !id.isEmpty {
        value["action"] = "editAcademic"
        value["id"] = id
        edits = [value]
      }
    }
    if edits.isEmpty { edits = [["action": "create", "value": value]] }
    do {
      try store.tryEdit(
        "edit", ["edits": edits], workspaceId: openWorkspaceId, expectedRevision: openRevision)
      dismiss()
    } catch SQLiteStoreError.staleRevision(let expected, let actual) {
      staleNotice = "编辑期间数据已由 r\(expected) 更新至 r\(actual)。你的草稿已保留，可确认后覆盖保存。"
    } catch {
      store.message = error.localizedDescription
    }
  }
}
