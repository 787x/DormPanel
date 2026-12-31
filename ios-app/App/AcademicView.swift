import DormCore
import SwiftUI

enum AcademicFilterMode: String, CaseIterable, Identifiable {
  case all = "全部"
  case homework = "作业"
  case exam = "考试"
  case overdue = "逾期"
  case completed = "已完成"
  var id: String { rawValue }
}

struct AcademicView: View {
  @EnvironmentObject var store: Store
  let data: JSON

  @State private var filterMode: AcademicFilterMode = .all
  @State private var courseFilterKey = "" // "" = all, "__none__" = unlinked, else "sourceId|seriesId"
  @State private var search = ""
  @State private var editingItem: JSON?
  @State private var showCreate = false
  @State private var deleteTarget: JSON?
  @SceneStorage("academicTop") private var academicTop: String?

  private var allItems: [JSON] { data.list("academics") }
  private var courses: [JSON] { data.list("academicCourses") }

  private var courseTitleMap: [String: String] {
    var map = [String: String]()
    for c in courses {
      if let obj = c["course"] as? JSON {
        map[courseKey(obj)] = c.str("title")
      }
    }
    return map
  }

  private func courseKey(_ course: JSON?) -> String {
    guard let course else { return "__none__" }
    let src = course["sourceId"] as? String ?? ""
    return "\(src)|\(course.str("seriesId"))"
  }

  private func deadlineStatus(_ item: JSON) -> AcademicDeadlineState {
    let due = item["due"] as? JSON ?? [:]
    return ProductivityHelpers.academicStatus(
      dateKey: due.str("date"),
      time: due["time"] as? String,
      offset: due["offset"] as? String,
      completed: item["completed"] as? Bool == true)
  }

  private var filteredItems: [JSON] {
    allItems.filter { item in
      let kind = item.str("kind")
      let completed = item["completed"] as? Bool == true
      let status = deadlineStatus(item)

      switch filterMode {
      case .all: break
      case .homework: if kind != "HOMEWORK" { return false }
      case .exam: if kind != "EXAM" { return false }
      case .overdue: if !status.isOverdue { return false }
      case .completed: if !completed { return false }
      }

      if !courseFilterKey.isEmpty {
        let key = courseKey(item["course"] as? JSON)
        if key != courseFilterKey { return false }
      }

      if !search.isEmpty {
        let courseTitle = courseTitleMap[courseKey(item["course"] as? JSON)] ?? ""
        let matched = [item.str("title"), item.str("note"), courseTitle].contains {
          $0.localizedCaseInsensitiveContains(search)
        }
        if !matched { return false }
      }
      return true
    }
  }

  private var overdueItems: [JSON] {
    filteredItems.filter { deadlineStatus($0).isOverdue }
  }

  private var regularItems: [JSON] {
    if filterMode == .overdue { return filteredItems }
    return filteredItems.filter { !deadlineStatus($0).isOverdue }
  }

  var body: some View {
    List {
      Section {
        Picker("筛选", selection: $filterMode) {
          ForEach(AcademicFilterMode.allCases) { m in Text(m.rawValue).tag(m) }
        }
        .pickerStyle(.segmented)

        Picker("按课程筛选", selection: $courseFilterKey) {
          Text("全部课程").tag("")
          Text("未关联课程").tag("__none__")
          ForEach(courses.indices, id: \.self) { i in
            let c = courses[i]
            if let obj = c["course"] as? JSON {
              Text(c.str("title")).tag(courseKey(obj))
            }
          }
        }
      }

      if filteredItems.isEmpty {
        ContentUnavailableView(
          "暂无\(filterMode.rawValue)事项",
          systemImage: "graduationcap",
          description: Text("可点击右上角新增，或从课表课程详情页一键关联作业与考试"))
      } else {
        if filterMode != .overdue && !overdueItems.isEmpty {
          Section("已逾期（\(overdueItems.count)）") {
            ForEach(overdueItems.indices, id: \.self) { i in
              academicRow(overdueItems[i])
            }
          }
        }
        Section(filterMode == .exam ? "考试日程（按时间排序）" : "事项列表（\(regularItems.count)）") {
          ForEach(regularItems.indices, id: \.self) { i in
            academicRow(regularItems[i])
          }
        }
      }
    }
    .navigationTitle("作业与考试")
    .searchable(text: $search, prompt: "搜索标题、考场、备注或课程")
    .scrollPosition(id: $academicTop, anchor: .top)
    .refreshable { await store.sync() }
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button("新增", systemImage: "plus") { showCreate = true }
      }
    }
    .sheet(isPresented: $showCreate) {
      AcademicFormSheet(item: prefilledNewItem, courses: courses)
    }
    .sheet(item: Binding(
      get: { editingItem.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { editingItem = nil } }
    )) { target in
      AcademicFormSheet(item: target.value, courses: courses)
    }
    .confirmationDialog(
      "删除此学业事项？",
      isPresented: Binding(get: { deleteTarget != nil }, set: { if !$0 { deleteTarget = nil } })
    ) {
      Button("删除", role: .destructive) {
        if let t = deleteTarget {
          store.edit("edit", ["edits": [["action": "deleteAcademic", "id": t.str("id")] as JSON]])
        }
      }
    } message: {
      Text(deleteTarget?.str("title") ?? "")
    }
    .editorError(store)
  }

  private var prefilledNewItem: JSON {
    var obj: JSON = [:]
    if filterMode == .exam { obj["kind"] = "EXAM" }
    if !courseFilterKey.isEmpty && courseFilterKey != "__none__",
      let matched = courses.first(where: { courseKey($0["course"] as? JSON) == courseFilterKey }),
      let c = matched["course"] as? JSON
    {
      obj["course"] = c
    }
    return obj
  }

  @ViewBuilder
  private func academicRow(_ item: JSON) -> some View {
    let isExam = item.str("kind") == "EXAM"
    let completed = item["completed"] as? Bool == true
    let due = item["due"] as? JSON ?? [:]
    let status = deadlineStatus(item)
    let parsedNote: (location: String, body: String) =
      isExam
      ? ExamNoteCodec.split(note: item["note"] as? String)
      : (location: "", body: item.str("note"))
    let cTitle = (item["course"] as? JSON).map { courseTitleMap[courseKey($0)] ?? "已关联课程" }

    HStack(alignment: .top, spacing: 10) {
      if !isExam {
        Button {
          toggleHomework(item)
        } label: {
          Image(systemName: completed ? "checkmark.circle.fill" : "circle")
            .font(.title2)
            .foregroundStyle(completed ? .green : (status.isOverdue ? .red : .accentColor))
        }
        .buttonStyle(.borderless)
      } else {
        Image(systemName: "doc.text.magnifyingglass")
          .font(.title3)
          .foregroundStyle(status.isOverdue ? .red : .purple)
          .padding(.top, 2)
      }

      Button {
        editingItem = item
      } label: {
        VStack(alignment: .leading, spacing: 4) {
          HStack(spacing: 6) {
            Text(isExam ? "考试" : "作业")
              .font(.caption2.bold())
              .padding(.horizontal, 6)
              .padding(.vertical, 2)
              .background((isExam ? Color.purple : Color.blue).opacity(0.16), in: Capsule())
              .foregroundStyle(isExam ? .purple : .blue)
            Text(item.str("title"))
              .font(.headline)
              .strikethrough(completed)
              .foregroundStyle(completed ? .secondary : .primary)
            Spacer()
            Text(status.text)
              .font(.caption2.bold())
              .padding(.horizontal, 6)
              .padding(.vertical, 2)
              .background(statusColor(status).opacity(0.16), in: Capsule())
              .foregroundStyle(statusColor(status))
          }

          HStack(spacing: 8) {
            let dateStr = due.str("date") + (due.str("time").isEmpty ? "" : " " + due.str("time"))
            Label(dateStr, systemImage: "calendar.badge.clock")
            if let cTitle {
              Label(cTitle, systemImage: "book.closed")
            }
          }
          .font(.caption)
          .foregroundStyle(.secondary)

          if !parsedNote.location.isEmpty {
            Label("考场：\(parsedNote.location)", systemImage: "mappin.and.ellipse")
              .font(.caption)
              .foregroundStyle(.purple)
          }
          if !parsedNote.body.isEmpty {
            Text(parsedNote.body)
              .font(.caption2)
              .foregroundStyle(.secondary)
              .lineLimit(2)
          }
        }
      }
      .foregroundStyle(.primary)
    }
    .id(item.str("id"))
    .swipeActions {
      Button("删除", role: .destructive) { deleteTarget = item }
    }
  }

  private func statusColor(_ status: AcademicDeadlineState) -> Color {
    switch status {
    case .overdue: return .red
    case .today: return .orange
    case .upcoming: return .blue
    case .completed: return .green
    }
  }

  private func toggleHomework(_ item: JSON) {
    var edit: JSON = [
      "action": "editAcademic",
      "id": item.str("id"),
      "completed": item["completed"] as? Bool != true,
    ]
    for k in ["kind", "title", "note", "due", "course"] { edit[k] = item[k] ?? NSNull() }
    store.edit("edit", ["edits": [edit]])
  }
}

struct AcademicFormSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let item: JSON
  let courses: [JSON]

  @State private var title = ""
  @State private var kind = "HOMEWORK"
  @State private var dueDate = Date.now
  @State private var hasExactTime = false
  @State private var dueMinutes = 540
  @State private var examLocation = ""
  @State private var note = ""
  @State private var selectedCourseKey = ""
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?
  @State private var staleNotice: String?

  private var isNew: Bool { item.str("id").isEmpty }
  private var linkableCourses: [JSON] {
    courses.filter { $0["linkable"] as? Bool != false }
  }

  private func courseKey(_ course: JSON?) -> String {
    guard let course else { return "" }
    let src = course["sourceId"] as? String ?? ""
    return "\(src)|\(course.str("seriesId"))"
  }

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
        Section("事项信息") {
          Picker("类型", selection: $kind) {
            Text("作业").tag("HOMEWORK")
            Text("考试").tag("EXAM")
          }
          .pickerStyle(.segmented)
          TextField(kind == "EXAM" ? "考试名称" : "作业标题", text: $title)
          Picker("关联课程", selection: $selectedCourseKey) {
            Text("不关联课程").tag("")
            ForEach(linkableCourses.indices, id: \.self) { i in
              let c = linkableCourses[i]
              if let obj = c["course"] as? JSON {
                Text(c.str("title")).tag(courseKey(obj))
              }
            }
          }
          if !selectedCourseKey.isEmpty {
            Button("解除课程关联", role: .destructive) { selectedCourseKey = "" }
              .font(.caption)
          }
        }

        Section(kind == "EXAM" ? "考试时间与地点" : "截止时间") {
          DatePicker("日期", selection: $dueDate, displayedComponents: .date)
          Toggle("指定具体时间", isOn: $hasExactTime)
          if hasExactTime {
            MinuteTimePicker(label: "时间", minutes: $dueMinutes)
          }
          if kind == "EXAM" {
            TextField("考试地点 / 考场（如 教1-305）", text: $examLocation)
          }
        }

        Section("备注") {
          TextField("补充说明、提交方式、考试范围等（可选）", text: $note, axis: .vertical)
            .lineLimit(3...10)
        }
      }
      .navigationTitle(isNew ? (kind == "EXAM" ? "新增考试" : "新增作业") : "编辑事项")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("保存") { save() }
            .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
      }
      .onAppear { loadInitial() }
      .editorError(store)
    }
  }

  private func loadInitial() {
    guard openWorkspaceId == nil else { return }
    openWorkspaceId = store.book.id
    openRevision = store.book.localRevision
    title = item.str("title")
    if !item.str("kind").isEmpty { kind = item.str("kind") }
    if let d = item["due"] as? JSON {
      dueDate = Week.date(d.str("date")) ?? .now
      if let t = d["time"] as? String, !t.isEmpty {
        hasExactTime = true
        dueMinutes = minute(t)
      }
    }
    if kind == "EXAM" {
      let split = ExamNoteCodec.split(note: item["note"] as? String)
      examLocation = split.location
      note = split.body
    } else {
      note = item.str("note")
    }
    if let c = item["course"] as? JSON {
      let key = courseKey(c)
      if linkableCourses.contains(where: { courseKey($0["course"] as? JSON) == key }) {
        selectedCourseKey = key
      }
    }
  }

  private func save() {
    let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmedTitle.isEmpty else { return }
    let dKey = Week.key(dueDate)
    let dueObj: JSON
    if hasExactTime {
      let localDate = Week.calendar.date(
        bySettingHour: dueMinutes / 60, minute: dueMinutes % 60, second: 0, of: dueDate) ?? dueDate
      dueObj = [
        "date": dKey,
        "time": clock(dueMinutes),
        "offset": ProductivityHelpers.utcOffsetString(for: localDate),
      ]
    } else {
      dueObj = ["date": dKey, "time": NSNull(), "offset": NSNull()]
    }

    let finalNote: Any
    if kind == "EXAM" {
      let composed = ExamNoteCodec.compose(
        location: examLocation,
        body: note,
        hadExplicitEmptyNote: (item["note"] as? String) == "")
      finalNote = composed ?? NSNull()
    } else {
      if note.isEmpty {
        finalNote = (item["note"] as? String) == "" ? "" : NSNull()
      } else {
        finalNote = note
      }
    }

    let selectedCourseObj: Any
    if selectedCourseKey.isEmpty {
      selectedCourseObj = NSNull()
    } else if let match = linkableCourses.first(where: { courseKey($0["course"] as? JSON) == selectedCourseKey }),
      let c = match["course"] as? JSON
    {
      selectedCourseObj = c
    } else {
      selectedCourseObj = NSNull()
    }

    var value: JSON = [
      "typeId": "academic.item",
      "kind": kind,
      "title": trimmedTitle,
      "note": finalNote,
      "due": dueObj,
      "completed": kind == "EXAM" ? false : (item["completed"] as? Bool ?? false),
      "course": selectedCourseObj,
    ]
    let edits: [JSON]
    if !isNew {
      value["action"] = "editAcademic"
      value["id"] = item.str("id")
      edits = [value]
    } else {
      edits = [["action": "create", "value": value]]
    }

    do {
      try store.tryEdit(
        "edit", ["edits": edits], workspaceId: openWorkspaceId, expectedRevision: openRevision)
      dismiss()
    } catch SQLiteStoreError.staleRevision(let expected, let actual) {
      staleNotice = "编辑期间数据已由 r\(expected) 更新至 r\(actual)。你的草稿已完整保留，请核对后选择是否覆盖保存。"
    } catch {
      store.message = error.localizedDescription
    }
  }
}
