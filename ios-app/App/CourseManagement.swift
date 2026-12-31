import DormCore
import SwiftUI

/// Color conversion helpers for custom SwiftUI ColorPicker <-> 24-bit RGB Int.
func colorToRGB(_ color: Color) -> Int {
  let ui = UIColor(color)
  var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
  ui.getRed(&r, green: &g, blue: &b, alpha: &a)
  let ri = max(0, min(255, Int(round(r * 255))))
  let gi = max(0, min(255, Int(round(g * 255))))
  let bi = max(0, min(255, Int(round(b * 255))))
  return (ri << 16) | (gi << 8) | bi
}

func hexRGB(_ rgb: Int) -> String {
  String(format: "#%06X", rgb & 0xFFFFFF)
}

struct CourseColorSwatchPicker: View {
  @Binding var selectedRGB: Int? // nil = unchanged, -1 = reset auto, 0..0xFFFFFF = manual
  let currentDisplayRGB: Int
  let currentStatus: String
  @State private var customColor: Color = .blue

  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      HStack {
        Circle()
          .fill(courseTint(effectivePreviewRGB))
          .frame(width: 22, height: 22)
        Text(statusText)
          .font(.caption)
          .foregroundStyle(.secondary)
        Spacer()
        if selectedRGB != nil {
          Button("撤销改色") { selectedRGB = nil }
            .font(.caption)
        }
      }
      LazyVGrid(columns: [GridItem(.adaptive(minimum: 34))], spacing: 8) {
        ForEach(palette, id: \.self) { value in
          Button {
            selectedRGB = value
          } label: {
            Circle()
              .fill(courseTint(value))
              .frame(width: 30, height: 30)
              .overlay {
                if (selectedRGB ?? (currentStatus == "MANUAL" ? currentDisplayRGB : -99)) == value {
                  Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(.white, .black)
                }
              }
          }
          .buttonStyle(.plain)
        }
      }
      HStack {
        ColorPicker("自定义颜色", selection: $customColor, supportsOpacity: false)
          .onChange(of: customColor) { _, newColor in
            selectedRGB = colorToRGB(newColor)
          }
        Spacer()
        Button("恢复自动颜色") { selectedRGB = -1 }
          .buttonStyle(.bordered)
          .font(.caption)
      }
    }
    .onAppear {
      customColor = courseTint(currentDisplayRGB)
    }
  }

  private var effectivePreviewRGB: Int {
    if let s = selectedRGB {
      return s < 0 ? currentDisplayRGB : s
    }
    return currentDisplayRGB
  }

  private var statusText: String {
    if let s = selectedRGB {
      return s < 0 ? "将恢复自动颜色" : "将设为手动颜色 \(hexRGB(s))"
    }
    return currentStatus == "MANUAL" ? "当前：手动 \(hexRGB(currentDisplayRGB))" : "当前：自动 \(hexRGB(currentDisplayRGB))"
  }
}

/// Complete Course Management hub aligned with PR70 & PR71.
struct CourseManagementView: View {
  @EnvironmentObject var store: Store
  let data: JSON
  let date: Date

  @State private var search = ""
  @State private var sourceFilter = "all"
  @State private var modifiedFilter = "all"
  @State private var sortBy = "title"
  @State private var result: JSON = [:]
  @State private var selecting = false
  @State private var selectedKeys = Set<String>()
  @State private var showBatchSheet = false
  @State private var showNewCourse = false
  @State private var deleteSourceTarget: JSON?
  @State private var deleteSourceImpact: JSON?
  @State private var deleteSourceRemoveSlots = false
  @State private var deleteSourceUnbindAcademics = false
  @State private var duplicateTarget: JSON?
  @State private var duplicateSuffix = "（副本）"

  private var rows: [JSON] { result.list("rows") }
  private var sources: [JSON] { result.list("sources") }

  private var selectedRows: [JSON] {
    rows.filter { selectedKeys.contains($0.str("key")) }
  }

  func reload() {
    do {
      result = try store.query(
        "coursesList",
        [
          "search": search,
          "sourceFilter": sourceFilter,
          "modifiedFilter": modifiedFilter,
          "sort": sortBy,
        ])
    } catch {
      store.message = error.localizedDescription
    }
  }

  var body: some View {
    List {
      Section {
        HStack {
          Picker("来源", selection: $sourceFilter) {
            Text("全部来源").tag("all")
            Text("本地课程").tag("local")
            ForEach(sources.indices, id: \.self) { i in
              let s = sources[i]
              Text(s.str("displayName")).tag(s.str("id"))
            }
          }
          .labelsHidden()
          Picker("状态", selection: $modifiedFilter) {
            Text("全部状态").tag("all")
            Text("已修改").tag("modified")
            Text("未修改").tag("unmodified")
            Text("含共享时段").tag("hasSlots")
            Text("含替换规则").tag("suppressed")
            Text("自定义颜色").tag("customColor")
          }
          .labelsHidden()
          Picker("排序", selection: $sortBy) {
            Text("按名称").tag("title")
            Text("按来源").tag("source")
            Text("按时段数").tag("slots")
            Text("按修改状态").tag("modified")
          }
          .labelsHidden()
        }
        .pickerStyle(.menu)
        Text("共 \(result.num("filteredTotal")) / \(result.num("total")) 门逻辑课程")
          .font(.caption)
          .foregroundStyle(.secondary)
      }

      if selecting && !selectedKeys.isEmpty {
        Section("已选 \(selectedKeys.count) 门课程") {
          HStack {
            Button("批量改色 / 统一字段") { showBatchSheet = true }
              .buttonStyle(.borderedProminent)
            Spacer()
            Button("全选当前") {
              selectedKeys = Set(rows.map { $0.str("key") })
            }
            Button("清空选择") { selectedKeys.removeAll() }
          }
          .font(.caption)
        }
      }

      Section("逻辑课程") {
        if rows.isEmpty {
          ContentUnavailableView(
            "没有匹配的课程", systemImage: "books.vertical",
            description: Text("尝试调整筛选条件或新增课程"))
        }
        ForEach(rows.indices, id: \.self) { i in
          let row = rows[i]
          let key = row.str("key")
          let color = row["color"] as? JSON ?? [:]
          let rgb = color.num("rgb")
          if selecting {
            Button {
              if !selectedKeys.insert(key).inserted { selectedKeys.remove(key) }
            } label: {
              HStack(spacing: 10) {
                Image(systemName: selectedKeys.contains(key) ? "checkmark.circle.fill" : "circle")
                  .foregroundStyle(selectedKeys.contains(key) ? Color.accentColor : .secondary)
                courseRowContent(row, rgb: rgb, colorStatus: color.str("status"))
              }
            }
            .foregroundStyle(.primary)
          } else {
            NavigationLink {
              CourseManagementDetail(courseKey: key)
            } label: {
              courseRowContent(row, rgb: rgb, colorStatus: color.str("status"))
            }
            .swipeActions(edge: .trailing) {
              Button("复制") {
                duplicateTarget = row
                duplicateSuffix = "（副本）"
              }
              .tint(.blue)
            }
          }
        }
      }

      if !sources.isEmpty {
        Section("导入来源管理（\(sources.count)）") {
          ForEach(sources.indices, id: \.self) { i in
            let s = sources[i]
            VStack(alignment: .leading, spacing: 4) {
              HStack {
                Text(s.str("displayName")).font(.headline)
                Spacer()
                Text("\(s.num("occurrenceCount")) 条实例").font(.caption).foregroundStyle(.secondary)
              }
              HStack(spacing: 8) {
                if !s.str("filename").isEmpty { Text(s.str("filename")) }
                if !s.str("termKey").isEmpty { Text("学期 \(s.str("termKey"))") }
              }
              .font(.caption2)
              .foregroundStyle(.secondary)
            }
            .swipeActions {
              Button("删除来源", role: .destructive) {
                prepareDeleteSource(s)
              }
            }
          }
        }
      }
    }
    .navigationTitle("课程管理")
    .searchable(text: $search, prompt: "搜索课程、教室、教师、来源或备注")
    .toolbar {
      ToolbarItemGroup(placement: .topBarTrailing) {
        Button(selecting ? "完成" : "批量") {
          selecting.toggle()
          if !selecting { selectedKeys.removeAll() }
        }
        Button("新增", systemImage: "plus") { showNewCourse = true }
      }
    }
    .onAppear { reload() }
    .onChange(of: search) { reload() }
    .onChange(of: sourceFilter) { reload() }
    .onChange(of: modifiedFilter) { reload() }
    .onChange(of: sortBy) { reload() }
    .onChange(of: store.book.state) { reload() }
    .sheet(isPresented: $showNewCourse) {
      NavigationStack {
        CourseModal(item: CourseSheet(row: ["date": Week.key(date)], edit: true))
      }
    }
    .sheet(isPresented: $showBatchSheet) {
      BatchCourseEditSheet(courses: selectedRows) {
        selectedKeys.removeAll()
        selecting = false
        reload()
      }
    }
    .sheet(item: Binding(
      get: { deleteSourceTarget.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { deleteSourceTarget = nil; deleteSourceImpact = nil } }
    )) { target in
      SourceDeleteImpactSheet(
        source: target.value,
        impact: deleteSourceImpact ?? [:],
        removeSlots: $deleteSourceRemoveSlots,
        unbindAcademics: $deleteSourceUnbindAcademics
      ) {
        let ok = store.edit(
          "deleteSourceSafe",
          [
            "id": target.value.str("id"),
            "removeSlots": deleteSourceRemoveSlots,
            "unbindAcademics": deleteSourceUnbindAcademics,
          ])
        if ok {
          deleteSourceTarget = nil
          deleteSourceImpact = nil
          reload()
        }
      }
    }
    .alert(
      "复制为新本地课程",
      isPresented: Binding(
        get: { duplicateTarget != nil },
        set: { if !$0 { duplicateTarget = nil } })
    ) {
      TextField("名称后缀", text: $duplicateSuffix)
      Button("取消", role: .cancel) {}
      Button("复制") {
        if let row = duplicateTarget,
          let firstSeries = (row["series"] as? [String])?.first
        {
          var arg: JSON = ["seriesId": firstSeries, "titleSuffix": duplicateSuffix]
          arg["sourceId"] = row["sourceId"] ?? NSNull()
          if store.edit("duplicateCourse", arg) { reload() }
        }
      }
    } message: {
      Text("将创建一个拥有独立身份的新本地课程及其时段副本，原课程与原始来源不受影响。")
    }
    .editorError(store)
  }

  private func courseRowContent(_ row: JSON, rgb: Int, colorStatus: String) -> some View {
    HStack(spacing: 10) {
      RoundedRectangle(cornerRadius: 4)
        .fill(courseTint(rgb))
        .frame(width: 10, height: 38)
      VStack(alignment: .leading, spacing: 3) {
        HStack(spacing: 6) {
          Text(row.str("title")).font(.headline).lineLimit(1)
          if row["modified"] as? Bool == true {
            badge("已修改", color: .orange)
          }
          if row["hasReplacement"] as? Bool == true {
            badge("已替换", color: .purple)
          }
          if colorStatus == "MANUAL" {
            badge("手动色", color: .blue)
          }
        }
        HStack(spacing: 8) {
          Text(row.str("source"))
          if !row.str("daySummary").isEmpty { Text(row.str("daySummary")) }
          Text("\(row.num("slotCount")) 时段")
          if row.num("academicCount") > 0 {
            Text("\(row.num("academicCount")) 作业/考试").foregroundStyle(.blue)
          }
        }
        .font(.caption)
        .foregroundStyle(.secondary)
        .lineLimit(1)
        let extra = [row.str("location"), row.str("teacher")].filter { !$0.isEmpty }.joined(separator: " · ")
        if !extra.isEmpty {
          Text(extra).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
        }
      }
    }
  }

  private func badge(_ text: String, color: Color) -> some View {
    Text(text)
      .font(.caption2)
      .padding(.horizontal, 5)
      .padding(.vertical, 1)
      .background(color.opacity(0.16), in: Capsule())
      .foregroundStyle(color)
  }

  private func prepareDeleteSource(_ source: JSON) {
    deleteSourceRemoveSlots = false
    deleteSourceUnbindAcademics = false
    do {
      deleteSourceImpact = try store.query("sourceDeleteImpact", ["id": source.str("id")])
      deleteSourceTarget = source
    } catch {
      store.message = error.localizedDescription
    }
  }
}

struct IdentifiableJSON: Identifiable {
  let id = UUID()
  let value: JSON
}

struct SourceDeleteImpactSheet: View {
  @Environment(\.dismiss) var dismiss
  let source: JSON
  let impact: JSON
  @Binding var removeSlots: Bool
  @Binding var unbindAcademics: Bool
  let confirm: () -> Void

  private var slots: [JSON] { impact.list("slots") }
  private var academics: [JSON] { impact.list("linkedAcademics") }
  private var canSubmit: Bool {
    (slots.isEmpty || removeSlots) && (academics.isEmpty || unbindAcademics)
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("删除影响预览") {
          LabeledContent("导入来源", value: source.str("displayName"))
          LabeledContent("课程实例", value: "\(impact.num("occurrenceCount")) 条（\(impact.num("seriesCount")) 个系列）")
          LabeledContent("课程覆盖", value: "\(impact.num("overridesCount")) 条将被一并清除")
        }
        if !slots.isEmpty {
          Section("受影响的共享时段规则（\(slots.count) 条）") {
            ForEach(slots.indices, id: \.self) { i in
              Text(slots[i].str("title") + " · 周\(slots[i].num("weekday"))")
                .font(.caption)
            }
            Toggle("确认同时移除以上 \(slots.count) 条共享时段规则", isOn: $removeSlots)
              .tint(.red)
          }
        }
        if !academics.isEmpty {
          Section("关联的作业与考试（\(academics.count) 项）") {
            ForEach(academics.indices, id: \.self) { i in
              Text(academics[i].str("title")).font(.caption)
            }
            Toggle("确认解除关联并保留以上作业／考试（按协议置空课程关联）", isOn: $unbindAcademics)
              .tint(.orange)
          }
        }
      }
      .navigationTitle("删除导入来源")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("确认删除", role: .destructive) { confirm() }
            .disabled(!canSubmit)
        }
      }
    }
  }
}

struct BatchCourseEditSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let courses: [JSON]
  let onDone: () -> Void

  @State private var applyTeacher = false
  @State private var teacher = ""
  @State private var applyNote = false
  @State private var note = ""
  @State private var colorChoice: Int? = nil // nil=unchanged, -1=auto, >=0=rgb
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?
  @State private var confirmDeleteLocal = false
  @State private var unbindAcademics = true
  @State private var removeSlots = false

  private var localIds: [String] {
    courses.filter { $0["sourceId"] is NSNull || $0["sourceId"] == nil }
      .compactMap { ($0["series"] as? [String])?.first }
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("已选课程（\(courses.count) 门）") {
          ForEach(courses.indices, id: \.self) { i in
            Text(courses[i].str("title") + " · " + courses[i].str("source"))
              .font(.caption)
          }
        }
        Section("统一公共字段（仅勾选的字段生效）") {
          Toggle("统一修改教师", isOn: $applyTeacher)
          if applyTeacher {
            TextField("教师（可留空显式清空）", text: $teacher)
          }
          Toggle("统一修改备注", isOn: $applyNote)
          if applyNote {
            TextField("备注（可留空显式清空）", text: $note, axis: .vertical)
          }
        }
        Section("批量课程颜色") {
          CourseColorSwatchPicker(
            selectedRGB: $colorChoice,
            currentDisplayRGB: palette[0],
            currentStatus: "AUTO"
          )
        }
        if !localIds.isEmpty {
          Section("批量删除本地课程（\(localIds.count) 门）") {
            Toggle("如存在共享时段规则，一并移除", isOn: $removeSlots)
            Toggle("解除关联作业／考试并保留事项", isOn: $unbindAcademics)
            Button("删除选中的 \(localIds.count) 门本地课程", role: .destructive) {
              confirmDeleteLocal = true
            }
          }
        }
      }
      .navigationTitle("批量编辑课程")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("应用更改") { applyBatch() }
            .disabled(!applyTeacher && !applyNote && colorChoice == nil)
        }
      }
      .confirmationDialog("确认批量删除 \(localIds.count) 门本地课程？", isPresented: $confirmDeleteLocal) {
        Button("确认删除", role: .destructive) {
          do {
            try store.tryEdit(
              "deleteCourseSafe",
              ["ids": localIds, "removeSlots": removeSlots, "unbindAcademics": unbindAcademics],
              workspaceId: openWorkspaceId, expectedRevision: openRevision)
            onDone()
            dismiss()
          } catch {
            store.message = error.localizedDescription
          }
        }
      }
      .onAppear {
        openWorkspaceId = store.book.id
        openRevision = store.book.localRevision
      }
      .editorError(store)
    }
  }

  private func applyBatch() {
    var edits = [JSON]()
    for row in courses {
      guard let series = row["series"] as? [String], !series.isEmpty else { continue }
      var edit: JSON = [
        "target": ["sourceId": row["sourceId"] ?? NSNull(), "series": series] as JSON
      ]
      var common: JSON = [:]
      if applyTeacher { common["teacher"] = teacher }
      if applyNote { common["note"] = note }
      if !common.isEmpty { edit["common"] = common }
      if let c = colorChoice {
        edit["colors"] = [["seriesId": series[0], "rgb": c < 0 ? NSNull() : c] as JSON]
      }
      edits.append(edit)
    }
    do {
      try store.tryEdit(
        "batchCourseEdit", ["edits": edits],
        workspaceId: openWorkspaceId, expectedRevision: openRevision)
      onDone()
      dismiss()
    } catch {
      store.message = error.localizedDescription
    }
  }
}

/// Three-state text override field: Inherit (null) vs Explicit Empty ("") vs Custom Value.
enum FieldOverrideMode: String, CaseIterable, Identifiable {
  case inherit = "继承原始"
  case custom = "自定义"
  case explicitEmpty = "显式清空"
  var id: String { rawValue }
}

struct SeriesOverrideDraft: Identifiable {
  var id: String { seriesId }
  let seriesId: String
  var originalTitle: String
  var originalLocation: String
  var originalDay: Int
  var originalStart: Int
  var originalEnd: Int
  var originalPeriodLabel: String

  var titleMode: FieldOverrideMode = .inherit
  var titleText: String = ""
  var locationMode: FieldOverrideMode = .inherit
  var locationText: String = ""
  var teacherMode: FieldOverrideMode = .inherit
  var teacherText: String = ""
  var noteMode: FieldOverrideMode = .inherit
  var noteText: String = ""

  var overrideTiming: Bool = false
  var timingMode: String = "custom" // "custom" | "linked"
  var weekdayOverride: Int = 0 // 0 = inherit
  var startMinute: Int = 480
  var endMinute: Int = 570
  var periodStart: Int = 1
  var periodEnd: Int = 2
  var resetAll: Bool = false

  func toPatch() -> JSON? {
    if resetAll { return nil }
    var patch: JSON = [:]
    switch titleMode {
    case .inherit: patch["title"] = NSNull()
    case .custom: patch["title"] = titleText
    case .explicitEmpty: patch["title"] = NSNull() // title cannot be empty string per protocol
    }
    switch locationMode {
    case .inherit: patch["location"] = NSNull()
    case .custom: patch["location"] = locationText
    case .explicitEmpty: patch["location"] = ""
    }
    switch teacherMode {
    case .inherit: patch["teacher"] = NSNull()
    case .custom: patch["teacher"] = teacherText
    case .explicitEmpty: patch["teacher"] = ""
    }
    switch noteMode {
    case .inherit: patch["note"] = NSNull()
    case .custom: patch["note"] = noteText
    case .explicitEmpty: patch["note"] = ""
    }
    if weekdayOverride > 0 {
      patch["weekday"] = weekdayOverride
    } else {
      patch["weekday"] = NSNull()
    }
    if overrideTiming {
      patch["timingMode"] = timingMode
      if timingMode == "linked" {
        patch["periodStart"] = periodStart
        patch["periodEnd"] = periodEnd
        patch["startMinute"] = NSNull()
        patch["endMinute"] = NSNull()
      } else {
        patch["startMinute"] = startMinute
        patch["endMinute"] = endMinute
        patch["periodStart"] = NSNull()
        patch["periodEnd"] = NSNull()
      }
    } else {
      patch["timingMode"] = NSNull()
      patch["startMinute"] = NSNull()
      patch["endMinute"] = NSNull()
      patch["periodStart"] = NSNull()
      patch["periodEnd"] = NSNull()
    }
    return patch
  }
}

/// Unified logical course management detail & atomic editor (PR70/PR71 compliant).
struct CourseManagementDetail: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let courseKey: String

  @State private var detail: JSON = [:]
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?
  @State private var loadedBusinessHash = ""

  // Common fields opt-in
  @State private var unifyTitle = false
  @State private var commonTitle = ""
  @State private var unifyTeacher = false
  @State private var commonTeacher = ""
  @State private var unifyNote = false
  @State private var commonNote = ""

  // Per-series override drafts
  @State private var drafts = [SeriesOverrideDraft]()
  @State private var colorChoice: Int? = nil

  // Preview & diff confirmation
  @State private var previewResult: JSON?
  @State private var pendingEditPayload: JSON?
  @State private var showRemoveAllSlotsConfirm = false

  // Delete course impact
  @State private var showDeleteSheet = false
  @State private var deleteImpact: JSON?
  @State private var deleteRemoveSlots = false
  @State private var deleteUnbindAcademics = true

  // Quick academic creation
  @State private var showAddAcademic = false
  @State private var showSlotEditorForSeries: JSON?

  private var course: JSON { detail["course"] as? JSON ?? [:] }
  private var isLocal: Bool { course["sourceId"] is NSNull || course["sourceId"] == nil }
  private var slots: [JSON] { detail.list("slots") }
  private var originals: [JSON] { detail.list("originals") }
  private var singleOverrides: [JSON] { detail.list("singleOverrides") }
  private var linkedAcademics: [JSON] { detail.list("linkedAcademics") }
  private var hasProfile: Bool { detail["profile"] is JSON }

  func reload() {
    do {
      let res = try store.query("courseDetail", ["key": courseKey])
      detail = res
      loadedBusinessHash = res.str("businessHash")
      openWorkspaceId = store.book.id
      openRevision = store.book.localRevision
      colorChoice = nil
      unifyTitle = false
      unifyTeacher = false
      unifyNote = false
      commonTitle = (res["course"] as? JSON)?.str("title") ?? ""

      let overrides = res.list("overrides")
      let origs = res.list("originals")
      let baselines = res.list("baselines")
      drafts = baselines.map { b in
        let sid = b.str("seriesId")
        let orig = origs.first { $0.str("seriesId") == sid } ?? [:]
        let ov = overrides.first { $0.str("seriesId") == sid }
        var d = SeriesOverrideDraft(
          seriesId: sid,
          originalTitle: orig.str("title").isEmpty ? b.str("title") : orig.str("title"),
          originalLocation: orig.str("location"),
          originalDay: orig.num("day") > 0 ? orig.num("day") : b.num("day"),
          originalStart: orig.num("startMinute") > 0 ? orig.num("startMinute") : b.num("startMinute"),
          originalEnd: orig.num("endMinute") > 0 ? orig.num("endMinute") : b.num("endMinute"),
          originalPeriodLabel: orig.str("periodLabel")
        )
        d.startMinute = d.originalStart
        d.endMinute = max(d.originalStart + 15, d.originalEnd)
        if let ov {
          if let t = ov["title"] as? String {
            d.titleMode = .custom
            d.titleText = t
          }
          if let loc = ov["location"] as? String {
            d.locationMode = loc.isEmpty ? .explicitEmpty : .custom
            d.locationText = loc
          }
          if let tch = ov["teacher"] as? String {
            d.teacherMode = tch.isEmpty ? .explicitEmpty : .custom
            d.teacherText = tch
          }
          if let nt = ov["note"] as? String {
            d.noteMode = nt.isEmpty ? .explicitEmpty : .custom
            d.noteText = nt
          }
          if let wd = ov["weekday"] as? Int { d.weekdayOverride = wd }
          if let tm = ov["timingMode"] as? String {
            d.overrideTiming = true
            d.timingMode = tm
            if let sm = ov["startMinute"] as? Int { d.startMinute = sm }
            if let em = ov["endMinute"] as? Int { d.endMinute = em }
            if let ps = ov["periodStart"] as? Int { d.periodStart = ps }
            if let pe = ov["periodEnd"] as? Int { d.periodEnd = pe }
          }
        }
        return d
      }
    } catch {
      store.message = error.localizedDescription
    }
  }

  var body: some View {
    Form {
      if course.isEmpty {
        ProgressView("正在加载课程…")
      } else {
        Section("课程概览") {
          LabeledContent("当前名称", value: course.str("title"))
          LabeledContent("来源", value: course.str("source"))
          LabeledContent("逻辑系列", value: "\((course["series"] as? [String])?.count ?? 0) 个原系列 · \(slots.count) 条共享时段")
          if let src = detail["sourceDetail"] as? JSON {
            if !src.str("filename").isEmpty {
              LabeledContent("原始文件", value: src.str("filename"))
            }
            if !src.str("timezones").isEmpty {
              LabeledContent("来源时区", value: src.str("timezones"))
            }
            if !src.str("termKey").isEmpty {
              LabeledContent("来源学期", value: src.str("termKey"))
            }
          }
        }

        Section("原始来源数据（只读基线）") {
          ForEach(originals.indices, id: \.self) { i in
            let o = originals[i]
            VStack(alignment: .leading, spacing: 4) {
              Text(o.str("title")).font(.subheadline.bold())
              Text(
                "周\("一二三四五六日"[o.num("day") - 1])  \(clock(o.num("startMinute")))–\(clock(o.num("endMinute")))"
                  + (o.str("location").isEmpty ? "" : " · \(o.str("location"))")
                  + (o.str("periodLabel").isEmpty ? "" : " · \(o.str("periodLabel"))")
              )
              .font(.caption)
              .foregroundStyle(.secondary)
              if o.num("occurrenceCount") > 0 {
                Text("原始导入实例：\(o.num("occurrenceCount")) 次").font(.caption2).foregroundStyle(.secondary)
              }
              if !o.str("description").isEmpty {
                Text(o.str("description")).font(.caption2).foregroundStyle(.secondary).lineLimit(3)
              }
            }
          }
        }

        Section("公共字段（勾选后统一应用到全部系列与共享时段）") {
          Toggle("统一课程名称", isOn: $unifyTitle)
          if unifyTitle {
            TextField("新课程名称（不能为空）", text: $commonTitle)
          }
          Toggle("统一教师", isOn: $unifyTeacher)
          if unifyTeacher {
            TextField("统一教师（留空则显式清空）", text: $commonTeacher)
          }
          Toggle("统一备注", isOn: $unifyNote)
          if unifyNote {
            TextField("统一备注（留空则显式清空）", text: $commonNote, axis: .vertical)
          }
        }

        Section("各系列覆盖编辑（保留继承 null 与显式清空 \"\" 语义）") {
          ForEach($drafts) { $draft in
            DisclosureGroup(
              "\(draft.originalTitle) · 周\("一二三四五六日"[max(0, min(6, draft.originalDay - 1))]) \(clock(draft.originalStart))–\(clock(draft.originalEnd))"
            ) {
              Toggle("重置此系列的全部覆盖（恢复原始继承）", isOn: $draft.resetAll)
                .tint(.orange)
              if !draft.resetAll {
                fieldRow(label: "名称", mode: $draft.titleMode, text: $draft.titleText, allowExplicitEmpty: false, baseline: draft.originalTitle)
                fieldRow(label: "教室", mode: $draft.locationMode, text: $draft.locationText, allowExplicitEmpty: true, baseline: draft.originalLocation)
                fieldRow(label: "教师", mode: $draft.teacherMode, text: $draft.teacherText, allowExplicitEmpty: true, baseline: "")
                fieldRow(label: "备注", mode: $draft.noteMode, text: $draft.noteText, allowExplicitEmpty: true, baseline: "")

                Picker("星期覆盖", selection: $draft.weekdayOverride) {
                  Text("继承原始（周\("一二三四五六日"[max(0, min(6, draft.originalDay - 1))])）").tag(0)
                  ForEach(1...7, id: \.self) { w in
                    Text("改至周\("一二三四五六日"[w - 1])").tag(w)
                  }
                }

                Toggle("覆盖上课时间", isOn: $draft.overrideTiming)
                if draft.overrideTiming {
                  if hasProfile {
                    Picker("时间模式", selection: $draft.timingMode) {
                      Text("自定义时间").tag("custom")
                      Text("按学期节次").tag("linked")
                    }.pickerStyle(.segmented)
                  }
                  if draft.timingMode == "linked" && hasProfile {
                    Stepper("开始节次：第 \(draft.periodStart) 节", value: $draft.periodStart, in: 1...30)
                    Stepper("结束节次：第 \(draft.periodEnd) 节", value: $draft.periodEnd, in: draft.periodStart...30)
                  } else {
                    MinuteTimePicker(label: "开始时间", minutes: $draft.startMinute)
                    MinuteTimePicker(label: "结束时间", minutes: $draft.endMinute)
                  }
                }
              }
            }
          }
        }

        Section("共享颜色") {
          let colorObj = course["color"] as? JSON ?? [:]
          CourseColorSwatchPicker(
            selectedRGB: $colorChoice,
            currentDisplayRGB: colorObj.num("rgb"),
            currentStatus: colorObj.str("status")
          )
        }

        Section("多时段与单双周安排（\(slots.count) 条）") {
          ForEach(slots.indices, id: \.self) { i in
            let s = slots[i]
            let weeks = (s["weeks"] as? [Int]) ?? []
            VStack(alignment: .leading, spacing: 3) {
              HStack {
                Text(s.str("title")).font(.subheadline.bold())
                if s["enabled"] as? Bool == false {
                  Text("已停用").font(.caption2).foregroundStyle(.orange)
                }
                if !(s["replacesSeries"] is NSNull) && !s.str("replacesSeries").isEmpty {
                  Text("替换原系列").font(.caption2).foregroundStyle(.purple)
                }
              }
              Text(
                "周\("一二三四五六日"[max(0, min(6, s.num("weekday") - 1))]) \(clock(s.num("startMinute")))–\(clock(s.num("endMinute"))) · \(weeks.count) 周"
              )
              .font(.caption)
              .foregroundStyle(.secondary)
            }
          }
          if let firstSeries = (course["series"] as? [String])?.first {
            Button("编辑多时段、单双周与指定周", systemImage: "calendar.badge.clock") {
              var row: JSON = [
                "seriesId": firstSeries,
                "sourceId": course["sourceId"] ?? NSNull(),
                "title": course.str("title"),
                "date": Week.key(.now),
              ]
              if let o = originals.first {
                row["startMinute"] = o["startMinute"]
                row["endMinute"] = o["endMinute"]
                row["location"] = o["location"]
              }
              showSlotEditorForSeries = row
            }
          }
          if !slots.isEmpty {
            Button("移除此课程的全部共享时段规则（恢复原始基线）", role: .destructive) {
              showRemoveAllSlotsConfirm = true
            }
          }
        }

        if !singleOverrides.isEmpty {
          Section("仅本次单周例外（\(singleOverrides.count) 条）") {
            ForEach(singleOverrides.indices, id: \.self) { i in
              let ov = singleOverrides[i]
              HStack {
                VStack(alignment: .leading, spacing: 2) {
                  Text("原日期 \(ov.str("anchorDate"))" + (ov.str("date").isEmpty ? "" : " → \(ov.str("date"))"))
                    .font(.subheadline)
                  let details = [ov.str("title"), ov.str("location"), ov.str("teacher")].filter { !$0.isEmpty }.joined(separator: " · ")
                  if !details.isEmpty {
                    Text(details).font(.caption).foregroundStyle(.secondary)
                  }
                }
                Spacer()
                Button("重置", role: .destructive) {
                  var arg: JSON = [
                    "seriesId": ov.str("seriesId"),
                    "anchorDate": ov.str("anchorDate"),
                    "reset": true,
                  ]
                  arg["sourceId"] = ov["sourceId"] ?? NSNull()
                  if store.edit("course", arg) { reload() }
                }
                .font(.caption)
              }
            }
          }
        }

        Section("关联作业与考试（\(linkedAcademics.count) 项）") {
          ForEach(linkedAcademics.indices, id: \.self) { i in
            let item = linkedAcademics[i]
            HStack {
              Text(item.str("kind") == "EXAM" ? "考试" : "作业")
                .font(.caption2)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background((item.str("kind") == "EXAM" ? Color.red : Color.blue).opacity(0.15), in: Capsule())
              Text(item.str("title"))
              Spacer()
              if let due = item["due"] as? JSON {
                Text(due.str("date")).font(.caption).foregroundStyle(.secondary)
              }
            }
          }
          if let firstSeries = (course["series"] as? [String])?.first, !firstSeries.contains("\0") {
            Button("为此课程新增作业或考试", systemImage: "graduationcap") {
              showAddAcademic = true
            }
          }
        }

        Section("更多操作") {
          if let firstSeries = (course["series"] as? [String])?.first {
            Button("复制为独立本地课程", systemImage: "doc.on.doc") {
              var arg: JSON = ["seriesId": firstSeries, "titleSuffix": "（副本）"]
              arg["sourceId"] = course["sourceId"] ?? NSNull()
              if store.edit("duplicateCourse", arg) {
                store.message = "已复制为新本地课程"
              }
            }
          }
          if isLocal, let seriesId = (course["series"] as? [String])?.first {
            Button("删除整门本地课程…", systemImage: "trash", role: .destructive) {
              deleteRemoveSlots = false
              deleteUnbindAcademics = true
              do {
                deleteImpact = try store.query("courseDeleteImpact", ["sourceId": NSNull(), "id": seriesId])
                showDeleteSheet = true
              } catch {
                store.message = error.localizedDescription
              }
            }
          }
        }
      }
    }
    .navigationTitle(course.str("title").isEmpty ? "课程详情" : course.str("title"))
    .toolbar {
      ToolbarItem(placement: .confirmationAction) {
        Button("预览并保存") { runPreview() }
          .disabled(course.isEmpty)
      }
    }
    .onAppear { reload() }
    .onChange(of: store.book.state) { reload() }
    .sheet(item: Binding(
      get: { previewResult.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { previewResult = nil; pendingEditPayload = nil } }
    )) { preview in
      CourseEditPreviewSheet(preview: preview.value) {
        commitEdit()
      }
    }
    .sheet(item: Binding(
      get: { showSlotEditorForSeries.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { showSlotEditorForSeries = nil } }
    )) { item in
      NavigationStack {
        Slots(row: item.value)
          .toolbar { ToolbarItem(placement: .cancellationAction) { Button("完成") { showSlotEditorForSeries = nil } } }
      }
    }
    .sheet(isPresented: $showDeleteSheet) {
      if let seriesId = (course["series"] as? [String])?.first {
        CourseDeleteImpactSheet(
          title: course.str("title"),
          impact: deleteImpact ?? [:],
          removeSlots: $deleteRemoveSlots,
          unbindAcademics: $deleteUnbindAcademics
        ) {
          let ok = store.edit(
            "deleteCourseSafe",
            [
              "id": seriesId,
              "removeSlots": deleteRemoveSlots,
              "unbindAcademics": deleteUnbindAcademics,
            ],
            workspaceId: openWorkspaceId, expectedRevision: openRevision)
          if ok {
            showDeleteSheet = false
            dismiss()
          }
        }
      }
    }
    .sheet(isPresented: $showAddAcademic) {
      if let firstSeries = (course["series"] as? [String])?.first {
        AcademicFormSheet(
          item: [
            "course": ["sourceId": course["sourceId"] ?? NSNull(), "seriesId": firstSeries] as JSON,
            "title": course.str("title") + " · ",
          ],
          courses: (try? store.view(.now).list("academicCourses")) ?? []
        )
      }
    }
    .confirmationDialog("移除此课程的全部共享时段规则？", isPresented: $showRemoveAllSlotsConfirm) {
      Button("移除全部规则并恢复基线", role: .destructive) {
        removeAllSlotsAtomically()
      }
    } message: {
      Text("将原子移除全部 \(slots.count) 条共享时段规则，恢复原始课程基线。原课程身份与来源不受影响。")
    }
    .editorError(store)
  }

  @ViewBuilder
  private func fieldRow(
    label: String,
    mode: Binding<FieldOverrideMode>,
    text: Binding<String>,
    allowExplicitEmpty: Bool,
    baseline: String
  ) -> some View {
    VStack(alignment: .leading, spacing: 6) {
      Picker(label, selection: mode) {
        Text("继承原始").tag(FieldOverrideMode.inherit)
        Text("自定义").tag(FieldOverrideMode.custom)
        if allowExplicitEmpty {
          Text("显式清空").tag(FieldOverrideMode.explicitEmpty)
        }
      }
      .pickerStyle(.segmented)
      if mode.wrappedValue == .inherit {
        Text("当前继承：\(baseline.isEmpty ? "（无）" : baseline)")
          .font(.caption2)
          .foregroundStyle(.secondary)
      } else if mode.wrappedValue == .explicitEmpty {
        Text("将保存为空字符串 \"\"，隐藏原始基线值")
          .font(.caption2)
          .foregroundStyle(.orange)
      } else {
        TextField("输入\(label)", text: text)
      }
    }
  }

  private func buildEditPayload() -> JSON {
    let series = (course["series"] as? [String]) ?? []
    var overrides = [JSON]()
    for d in drafts {
      if d.resetAll {
        overrides.append(["seriesId": d.seriesId, "action": "reset"])
      } else if let patch = d.toPatch() {
        overrides.append(["seriesId": d.seriesId, "action": "upsert", "patch": patch])
      }
    }
    var common: JSON = [:]
    if unifyTitle { common["title"] = commonTitle }
    if unifyTeacher { common["teacher"] = commonTeacher }
    if unifyNote { common["note"] = commonNote }

    var colors = [JSON]()
    if let c = colorChoice, let firstSeries = series.first {
      colors.append(["seriesId": firstSeries, "rgb": c < 0 ? NSNull() : c])
    }
    return [
      "target": ["sourceId": course["sourceId"] ?? NSNull(), "series": series] as JSON,
      "overrides": overrides,
      "slots": [JSON](),
      "deleteIds": [String](),
      "common": common,
      "colors": colors,
    ]
  }

  private func runPreview() {
    let edit = buildEditPayload()
    do {
      let prev = try store.query("coursePreview", ["edit": edit])
      pendingEditPayload = edit
      previewResult = prev
    } catch {
      store.message = error.localizedDescription
    }
  }

  private func commitEdit() {
    guard let edit = pendingEditPayload else { return }
    do {
      try store.tryEdit(
        "courseSave",
        ["edit": edit, "expectedBusinessHash": loadedBusinessHash],
        workspaceId: openWorkspaceId, expectedRevision: openRevision)
      previewResult = nil
      pendingEditPayload = nil
      reload()
    } catch {
      store.message = error.localizedDescription
    }
  }

  private func removeAllSlotsAtomically() {
    let series = (course["series"] as? [String]) ?? []
    let deleteIds = slots.map { $0.str("id") }
    let edit: JSON = [
      "target": ["sourceId": course["sourceId"] ?? NSNull(), "series": series] as JSON,
      "deleteIds": deleteIds,
      "slots": [JSON](),
      "overrides": [JSON](),
      "common": [:] as JSON,
      "colors": [JSON](),
    ]
    if store.edit(
      "courseSave", ["edit": edit, "expectedBusinessHash": loadedBusinessHash],
      workspaceId: openWorkspaceId, expectedRevision: openRevision)
    {
      reload()
    }
  }
}

struct CourseEditPreviewSheet: View {
  @Environment(\.dismiss) var dismiss
  let preview: JSON
  let onConfirm: () -> Void

  var body: some View {
    NavigationStack {
      Form {
        Section("变更摘要") {
          LabeledContent("记录变化", value: "\(preview.num("changeCount")) 项")
          LabeledContent("投影课程变化", value: "\(preview.num("total")) 次")
          LabeledContent("保留的单周例外", value: "\(preview.num("exceptionCount")) 条")
          if preview["unboundedLocal"] as? Bool == true {
            Text(preview.str("warning")).font(.caption).foregroundStyle(.secondary)
          }
        }
        let restored = preview.list("restored")
        if !restored.isEmpty {
          Section("将恢复的原始系列") {
            ForEach(restored.indices, id: \.self) { i in
              Text(restored[i].str("title")).font(.caption)
            }
          }
        }
        let changes = preview.list("changes")
        if !changes.isEmpty {
          Section("规则变化明细") {
            ForEach(changes.indices, id: \.self) { i in
              let c = changes[i]
              LabeledContent(c.str("action"), value: c.str("kind"))
                .font(.caption)
            }
          }
        }
        let proj = preview.list("projection")
        if !proj.isEmpty {
          Section("最终投影变化（显示前 \(proj.count) / 共 \(preview.num("total")) 项）") {
            ForEach(proj.indices, id: \.self) { i in
              let p = proj[i]
              HStack {
                Text(p.str("action"))
                  .font(.caption2.bold())
                  .foregroundStyle(p.str("action") == "新增" ? .green : .red)
                VStack(alignment: .leading) {
                  Text(p.str("title")).font(.caption.bold())
                  Text("\(p.str("date"))  \(clock(p.num("startMinute")))–\(clock(p.num("endMinute")))  \(p.str("location"))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                }
              }
            }
          }
        }
      }
      .navigationTitle("保存前差异预览")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("返回修改") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("确认原子保存") { onConfirm() }
        }
      }
    }
  }
}

struct CourseDeleteImpactSheet: View {
  @Environment(\.dismiss) var dismiss
  let title: String
  let impact: JSON
  @Binding var removeSlots: Bool
  @Binding var unbindAcademics: Bool
  let confirm: () -> Void

  private var slots: [JSON] { impact.list("slots") }
  private var academics: [JSON] { impact.list("linkedAcademics") }
  private var canSubmit: Bool {
    (slots.isEmpty || removeSlots) && (academics.isEmpty || unbindAcademics)
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("删除课程影响") {
          LabeledContent("课程名称", value: title)
          LabeledContent("关联覆盖", value: "\(impact.num("overridesCount")) 条")
          LabeledContent("自定义颜色", value: impact["hasColor"] as? Bool == true ? "将同步移除" : "无")
        }
        if !slots.isEmpty {
          Section("存在 \(slots.count) 条共享时段规则（含停用）") {
            ForEach(slots.indices, id: \.self) { i in
              let s = slots[i]
              Text(s.str("title") + " · 周\(s.num("weekday"))" + (s["enabled"] as? Bool == false ? "（已停用）" : ""))
                .font(.caption)
            }
            Toggle("确认先移除以上共享时段规则，再删除父课程", isOn: $removeSlots)
              .tint(.red)
          }
        }
        if !academics.isEmpty {
          Section("关联了 \(academics.count) 项作业／考试") {
            ForEach(academics.indices, id: \.self) { i in
              Text(academics[i].str("title")).font(.caption)
            }
            Toggle("解除课程关联并保留以上作业／考试", isOn: $unbindAcademics)
              .tint(.orange)
          }
        }
      }
      .navigationTitle("删除影响确认")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("确认删除", role: .destructive) { confirm() }
            .disabled(!canSubmit)
        }
      }
    }
  }
}

/// Reusable native time picker backed by minutes-from-midnight (0..1439).
struct MinuteTimePicker: View {
  let label: String
  @Binding var minutes: Int

  var body: some View {
    DatePicker(
      label,
      selection: Binding(
        get: {
          Week.calendar.date(
            bySettingHour: max(0, min(23, minutes / 60)),
            minute: max(0, min(59, minutes % 60)),
            second: 0,
            of: Date.now) ?? Date.now
        },
        set: { d in
          minutes =
            Week.calendar.component(.hour, from: d) * 60
            + Week.calendar.component(.minute, from: d)
        }),
      displayedComponents: .hourAndMinute
    )
  }
}

private extension String {
  subscript(index: Int) -> Character {
    self[self.index(startIndex, offsetBy: max(0, min(count - 1, index)))]
  }
}
