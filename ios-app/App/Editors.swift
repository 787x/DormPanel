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
  @State private var showDuplicateAlert = false
  @State private var duplicateSuffix = "（副本）"

  let row: JSON
  let edit: () -> Void

  private var ownerSeries: String {
    let owner = row.str("colorSeriesId")
    return owner.isEmpty ? row.str("seriesId") : owner
  }

  private var canLinkAcademic: Bool {
    !ownerSeries.isEmpty && !ownerSeries.contains("\0") && !row.str("sourceId").contains("\0")
  }

  private var linkedAcademics: [JSON] {
    guard let v = try? store.view(.now) else { return [] }
    let srcId = row["sourceId"] as? String
    return v.list("academics").filter { item in
      guard let c = item["course"] as? JSON else { return false }
      let cSrc = c["sourceId"] as? String
      return cSrc == srcId && c.str("seriesId") == ownerSeries
    }
  }

  private var assignment: JSON {
    let course: JSON = [
      "seriesId": ownerSeries,
      "sourceId": row["sourceId"] ?? NSNull(),
    ]
    return ["course": course, "title": row.str("title") + " · "]
  }

  var body: some View {
    List {
      Section {
        VStack(alignment: .leading, spacing: 6) {
          Text(courseMark(row) + row.str("title")).font(.title2.bold())
          HStack(spacing: 6) {
            if !row.str("copiedFrom").isEmpty {
              tag("补课（原 \(row.str("copiedFrom"))）", color: .purple)
            }
            if row["thisWeekEdited"] as? Bool == true {
              tag("本周单次调整", color: .orange)
            }
            if row["allWeeksEdited"] as? Bool == true {
              tag("全周覆盖", color: .blue)
            }
          }
        }
        LabeledContent(
          "时间",
          value: row.str("date") + "  " + clock(row.num("startMinute")) + " – "
            + clock(row.num("endMinute")))
        if !row.str("location").isEmpty { LabeledContent("教室", value: row.str("location")) }
        if !row.str("teacher").isEmpty { LabeledContent("教师", value: row.str("teacher")) }
        if !row.str("periodLabel").isEmpty { LabeledContent("节次", value: row.str("periodLabel")) }
        if !row.str("note").isEmpty {
          VStack(alignment: .leading, spacing: 3) {
            Text("备注").font(.caption).foregroundStyle(.secondary)
            Text(row.str("note"))
          }
        }
        if !row.str("description").isEmpty {
          VStack(alignment: .leading, spacing: 3) {
            Text("原始说明").font(.caption).foregroundStyle(.secondary)
            Text(row.str("description")).font(.footnote).foregroundStyle(.secondary)
          }
        }
      }

      if !linkedAcademics.isEmpty {
        Section("关联作业与考试（\(linkedAcademics.count)）") {
          ForEach(linkedAcademics.indices, id: \.self) { i in
            let item = linkedAcademics[i]
            let due = item["due"] as? JSON ?? [:]
            let status = ProductivityHelpers.academicStatus(
              dateKey: due.str("date"),
              time: due["time"] as? String,
              offset: due["offset"] as? String,
              completed: item["completed"] as? Bool == true)
            HStack {
              Text(item.str("kind") == "EXAM" ? "考试" : "作业")
                .font(.caption2)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(
                  (item.str("kind") == "EXAM" ? Color.red : Color.blue).opacity(0.15),
                  in: Capsule())
              VStack(alignment: .leading, spacing: 2) {
                Text(item.str("title")).font(.subheadline)
                Text(due.str("date") + (due.str("time").isEmpty ? "" : " " + due.str("time")))
                  .font(.caption2).foregroundStyle(.secondary)
              }
              Spacer()
              Text(status.text)
                .font(.caption2.bold())
                .foregroundStyle(status.isOverdue ? .red : .secondary)
            }
          }
        }
      }

      Section("操作") {
        Button("编辑或调课", systemImage: "pencil", action: edit)
        Button("复制课程信息", systemImage: "doc.on.doc") {
          UIPasteboard.general.string = [
            row.str("title"), row.str("date"),
            clock(row.num("startMinute")) + "–" + clock(row.num("endMinute")),
            row.str("location"), row.str("teacher"), row.str("note"),
          ].filter { !$0.isEmpty }.joined(separator: " ")
        }
        Button("复制为独立新课程", systemImage: "plus.square.on.square") {
          duplicateSuffix = "（副本）"
          showDuplicateAlert = true
        }
        if canLinkAcademic {
          Button("关联新作业或考试", systemImage: "graduationcap") { academic = true }
        } else {
          Text("此 ICS 导入课程的序列标识不支持直接关联作业／考试，可先独立创建事项")
            .font(.caption2).foregroundStyle(.secondary)
        }
        Button("加入系统日历", systemImage: "calendar.badge.plus") { AppleServices.calendar(row) }
          .disabled(store.preview)
      }
    }
    .presentationDetents([.medium, .large])
    .sheet(isPresented: $academic) {
      let courses = (try? store.view(.now).list("academicCourses")) ?? []
      AcademicFormSheet(item: assignment, courses: courses)
    }
    .alert("复制为新本地课程", isPresented: $showDuplicateAlert) {
      TextField("名称后缀", text: $duplicateSuffix)
      Button("取消", role: .cancel) {}
      Button("复制") {
        var arg: JSON = ["seriesId": ownerSeries, "titleSuffix": duplicateSuffix]
        arg["sourceId"] = row["sourceId"] ?? NSNull()
        if store.edit("duplicateCourse", arg) {
          store.message = "已复制为新本地课程"
        }
      }
    }
  }

  private func tag(_ text: String, color: Color) -> some View {
    Text(text)
      .font(.caption2)
      .padding(.horizontal, 6)
      .padding(.vertical, 2)
      .background(color.opacity(0.16), in: Capsule())
      .foregroundStyle(color)
  }
}

struct CourseModal: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let item: CourseSheet

  @State var editing = false
  @State var title = ""
  @State var location = ""
  @State var clearLocation = false
  @State var teacher = ""
  @State var clearTeacher = false
  @State var note = ""
  @State var clearNote = false
  @State var timingMode = "custom" // "custom" | "linked"
  @State var start = 480
  @State var end = 525
  @State var periodStart = 1
  @State var periodEnd = 2
  @State var hasSourceProfile = false
  @State var date = Date.now
  @State var single = false
  @State var confirm = false
  @State var showDeleteImpact = false
  @State var deleteImpact: JSON?
  @State var deleteRemoveSlots = false
  @State var deleteUnbindAcademics = true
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
            if !new {
              Toggle("显式清空教室（不继承原始值）", isOn: $clearLocation).font(.caption)
            }
            if !clearLocation { TextField("教室", text: $location) }
            if !new {
              Toggle("显式清空教师", isOn: $clearTeacher).font(.caption)
            }
            if !clearTeacher { TextField("教师", text: $teacher) }
            if !new {
              Toggle("显式清空备注", isOn: $clearNote).font(.caption)
            }
            if !clearNote { TextField("备注", text: $note, axis: .vertical) }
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
            if !new && hasSourceProfile {
              Picker("时间方式", selection: $timingMode) {
                Text("自定义时间").tag("custom")
                Text("关联学期节次").tag("linked")
              }.pickerStyle(.segmented)
            }
            if !new && hasSourceProfile && timingMode == "linked" {
              Stepper("开始节次：第 \(periodStart) 节", value: $periodStart, in: 1...30)
              Stepper("结束节次：第 \(periodEnd) 节", value: $periodEnd, in: periodStart...30)
            } else {
              MinuteTimePicker(label: "开始时间", minutes: $start)
              MinuteTimePicker(label: "结束时间", minutes: $end)
            }
          }
          Section("课程颜色 · 全部周次") {
            CourseColorSwatchPicker(
              selectedRGB: $rgb,
              currentDisplayRGB: row["sharedRgb"] as? Int ?? palette[0],
              currentStatus: row["sharedRgb"] != nil ? "MANUAL" : "AUTO"
            )
          }
          if !new {
            Section("重置与删除") {
              Button("重置所选范围的覆盖（恢复原始继承）") { save(reset: true) }
              if row.str("sourceId").isEmpty {
                Button("删除整门课程…", role: .destructive) {
                  deleteRemoveSlots = false
                  deleteUnbindAcademics = true
                  do {
                    deleteImpact = try store.query(
                      "courseDeleteImpact", ["sourceId": NSNull(), "id": row.str("seriesId")])
                    showDeleteImpact = true
                  } catch {
                    store.message = error.localizedDescription
                  }
                }
              }
            }
          }
        }
        .navigationTitle(new ? "新增课程" : "编辑课程")
        .toolbar {
          Button("预览") { confirm = true }.disabled(
            title.trimmingCharacters(in: .whitespaces).isEmpty
              || (timingMode == "custom" && start >= end))
        }
        .confirmationDialog("保存课程", isPresented: $confirm) {
          Button("保存到本机") { save(reset: false) }
        } message: {
          let timeDesc =
            timingMode == "linked" && hasSourceProfile
            ? "第 \(periodStart)–\(periodEnd) 节" : "\(clock(start))–\(clock(end))"
          Text(
            "\(title) · \(single ? Week.key(date) : date.formatted(.dateTime.weekday(.wide))) · \(timeDesc) · \(clearLocation ? "（清空教室）" : location)"
          )
        }
        .sheet(isPresented: $showDeleteImpact) {
          CourseDeleteImpactSheet(
            title: row.str("title"),
            impact: deleteImpact ?? [:],
            removeSlots: $deleteRemoveSlots,
            unbindAcademics: $deleteUnbindAcademics
          ) {
            do {
              try store.tryEdit(
                "deleteCourseSafe",
                [
                  "id": row.str("seriesId"),
                  "removeSlots": deleteRemoveSlots,
                  "unbindAcademics": deleteUnbindAcademics,
                ],
                workspaceId: openWorkspaceId, expectedRevision: openRevision)
              showDeleteImpact = false
              dismiss()
            } catch SQLiteStoreError.staleRevision(let expected, let actual) {
              showDeleteImpact = false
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
      if let srcId = row["sourceId"] as? String, let v = try? store.view(.now) {
        let src = v.list("sources").first { $0.str("id") == srcId }
        let tk = src?.str("termKey") ?? ""
        hasSourceProfile = !tk.isEmpty && v.list("profiles").contains { $0.str("termKey") == tk }
      }
      if row["linked"] as? Bool == true && hasSourceProfile {
        timingMode = "linked"
      }
      let nums = row.str("periodLabel").components(separatedBy: CharacterSet.decimalDigits.inverted)
        .compactMap { Int($0) }
      if let firstNum = nums.first, let lastNum = nums.last, firstNum >= 1, lastNum >= firstNum {
        periodStart = firstNum
        periodEnd = min(30, lastNum)
      }
    }
    .editorError(store)
  }

  func save(reset: Bool) {
    let weekday = (Week.calendar.component(.weekday, from: date) + 5) % 7 + 1
    var a: JSON = ["reset": reset]
    if new {
      a = [
        "title": title, "location": location, "day": weekday, "startMinute": start,
        "endMinute": end,
      ]
      if !teacher.isEmpty { a["teacher"] = teacher }
      if !note.isEmpty { a["note"] = note }
    } else {
      for k in ["seriesId", "sourceId", "colorSeriesId"] { a[k] = row[k] }
      if single { a["anchorDate"] = row["anchorDate"] }
      if !reset {
        var patch: JSON = [:]
        if title != row.str("title") { patch["title"] = title }
        if clearLocation {
          patch["location"] = ""
        } else if location != row.str("location") {
          patch["location"] = location
        }
        if clearTeacher {
          patch["teacher"] = ""
        } else if teacher != row.str("teacher") {
          patch["teacher"] = teacher
        }
        if clearNote {
          patch["note"] = ""
        } else if note != row.str("note") {
          patch["note"] = note
        }
        if Week.key(date) != row.str("date") {
          if single { patch["date"] = Week.key(date) } else { patch["weekday"] = weekday }
        }
        if timingMode == "linked" && hasSourceProfile {
          patch["timingMode"] = "linked"
          patch["periodStart"] = periodStart
          patch["periodEnd"] = periodEnd
        } else if start != row.num("startMinute") || end != row.num("endMinute") {
          patch["timingMode"] = "custom"
          patch["startMinute"] = start
          patch["endMinute"] = end
        }
        a["patch"] = patch
      }
    }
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
