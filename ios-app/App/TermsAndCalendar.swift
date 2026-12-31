import DormCore
import SwiftUI

struct TermPhaseDraft: Identifiable, Equatable {
  let id = UUID()
  var effectiveFrom: Date
  var periods: [GeneratedPeriod]
}

/// Complete Term & Multi-Phase Schedule Manager (create, duplicate, edit, delete, batch generate, overlap & impact preview).
struct TermsManagerView: View {
  @EnvironmentObject var store: Store
  let data: JSON
  let date: Date

  @State private var editingProfile: JSON?
  @State private var showCreateNew = false
  @State private var duplicateTarget: JSON?
  @State private var duplicateKey = ""
  @State private var duplicateWeek1 = Date.now
  @State private var deleteTarget: JSON?
  @State private var deletePreview: JSON?

  private var profiles: [JSON] {
    (try? store.view(date).list("profiles")) ?? data.list("profiles")
  }

  var body: some View {
    List {
      Section("当前默认学期") {
        if profiles.isEmpty {
          ContentUnavailableView(
            "暂无学期配置", systemImage: "calendar.badge.clock",
            description: Text("创建学期后可支持按节次压缩课间、自动显示教学周及湖北大学课表导入"))
        } else {
          ForEach(profiles.indices, id: \.self) { i in
            let p = profiles[i]
            let key = p.str("termKey")
            let isCurrent = store.book.term == key
            let phases = p.list("phases")
            Button {
              editingProfile = p
            } label: {
              VStack(alignment: .leading, spacing: 4) {
                HStack {
                  Text(key).font(.headline)
                  if isCurrent {
                    Text("当前默认")
                      .font(.caption2)
                      .padding(.horizontal, 6)
                      .padding(.vertical, 2)
                      .background(Color.accentColor.opacity(0.18), in: Capsule())
                      .foregroundStyle(Color.accentColor)
                  }
                  Spacer()
                  Text("\(phases.count) 个作息阶段").font(.caption).foregroundStyle(.secondary)
                }
                Text("第 1 周周一：\(p.str("week1Monday")) · 时区：\(p.str("timezone"))")
                  .font(.caption)
                  .foregroundStyle(.secondary)
                if let firstPhase = phases.first {
                  Text("节次：共 \(firstPhase.list("periods").count) 节（生效自 \(firstPhase.str("effectiveFrom"))）")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                }
              }
            }
            .foregroundStyle(.primary)
            .swipeActions(edge: .trailing) {
              Button("删除", role: .destructive) {
                prepareDelete(p)
              }
              Button("复制") {
                duplicateTarget = p
                duplicateKey = key + "-副本"
                duplicateWeek1 = Week.date(p.str("week1Monday")) ?? date
              }
              .tint(.blue)
            }
            .swipeActions(edge: .leading) {
              Button("设为当前") {
                store.change { $0.term = key }
              }
              .tint(.green)
            }
          }
        }
      }

      Section("快捷入口") {
        NavigationLink("停课、补课与日期调整") {
          AdjustmentsManagerView(data: data)
        }
        NavigationLink("日历事件管理（非课程日程）") {
          CalendarEventsView(data: data)
        }
      }
    }
    .navigationTitle("学期与作息")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button("新建学期", systemImage: "plus") { showCreateNew = true }
      }
    }
    .sheet(isPresented: $showCreateNew) {
      TermProfileEditorSheet(existing: nil, defaultDate: date)
    }
    .sheet(item: Binding(
      get: { editingProfile.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { editingProfile = nil } }
    )) { target in
      TermProfileEditorSheet(existing: target.value, defaultDate: date)
    }
    .sheet(item: Binding(
      get: { duplicateTarget.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { duplicateTarget = nil } }
    )) { target in
      NavigationStack {
        Form {
          Section("复制学期配置") {
            LabeledContent("来源学期", value: target.value.str("termKey"))
            TextField("新学期标识（如 2026-2027-1）", text: $duplicateKey)
            DatePicker("新第一周所在日期", selection: $duplicateWeek1, displayedComponents: .date)
            Text("所有作息阶段将按新旧第一周的天数差自动平移生效日期。")
              .font(.caption).foregroundStyle(.secondary)
          }
        }
        .navigationTitle("复制学期")
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("取消") { duplicateTarget = nil } }
          ToolbarItem(placement: .confirmationAction) {
            Button("复制并保存") {
              let ok = store.edit(
                "duplicateProfile",
                [
                  "fromTermKey": target.value.str("termKey"),
                  "newTermKey": duplicateKey.trimmingCharacters(in: .whitespacesAndNewlines),
                  "week1Monday": Week.key(Week.monday(duplicateWeek1)),
                  "timezone": target.value.str("timezone"),
                ])
              if ok { duplicateTarget = nil }
            }
            .disabled(duplicateKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
          }
        }
      }
    }
    .sheet(item: Binding(
      get: { deleteTarget.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { deleteTarget = nil; deletePreview = nil } }
    )) { target in
      NavigationStack {
        let p = deletePreview ?? [:]
        let sources = p.list("linkedSources")
        let errors = (p["errors"] as? [String]) ?? []
        Form {
          Section("删除学期影响") {
            LabeledContent("学期标识", value: target.value.str("termKey"))
            LabeledContent("关联导入来源", value: "\(sources.count) 个")
            LabeledContent("受影响投影课程", value: "\(p.num("affectedCount")) 次")
          }
          if !errors.isEmpty {
            Section("阻止删除原因") {
              ForEach(errors, id: \.self) { err in
                Text(err).font(.caption).foregroundStyle(.red)
              }
            }
          }
          if !sources.isEmpty {
            Section("关联来源") {
              ForEach(sources.indices, id: \.self) { i in
                Text(sources[i].str("displayName")).font(.caption)
              }
            }
          }
        }
        .navigationTitle("确认删除学期")
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("取消") { deleteTarget = nil } }
          ToolbarItem(placement: .confirmationAction) {
            Button("确认删除", role: .destructive) {
              if store.edit("profile", ["termKey": target.value.str("termKey"), "remove": true]) {
                if store.book.term == target.value.str("termKey") {
                  store.change { $0.term = "" }
                }
                deleteTarget = nil
              }
            }
            .disabled(!errors.isEmpty)
          }
        }
      }
    }
    .editorError(store)
  }

  private func prepareDelete(_ profile: JSON) {
    do {
      deletePreview = try store.query(
        "profilePreview", ["termKey": profile.str("termKey"), "remove": true])
      deleteTarget = profile
    } catch {
      store.message = error.localizedDescription
    }
  }
}

struct TermProfileEditorSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let existing: JSON?
  let defaultDate: Date

  @State private var termKey = ""
  @State private var week1Date = Date.now
  @State private var termWeeks = 18
  @State private var timezoneId = TimeZone.current.identifier
  @State private var showTimezonePicker = false
  @State private var phases = [TermPhaseDraft]()
  @State private var selectedPhaseId: UUID?
  @State private var setAsDefault = true

  // Batch generator state
  @State private var showBatchSheet = false
  @State private var batchStart = 480
  @State private var batchCount = 4
  @State private var batchDuration = 45
  @State private var batchShortBreak = 10
  @State private var batchLongEvery = 2
  @State private var batchLongBreak = 20
  @State private var batchAppend = false

  // Impact preview
  @State private var previewResult: JSON?
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?

  private var isEditingExisting: Bool { existing != nil }
  private var week1MondayDate: Date { Week.monday(week1Date) }
  private var termEndDate: Date { Week.add(week1MondayDate, termWeeks * 7 - 1) }

  private var selectedPhaseIndex: Int? {
    guard let id = selectedPhaseId else { return phases.isEmpty ? nil : 0 }
    return phases.firstIndex { $0.id == id }
  }

  private var allOverlapIssues: [String] {
    var issues = [String]()
    for ph in phases {
      let label = Week.key(ph.effectiveFrom)
      for err in PeriodBatchGenerator.findOverlaps(ph.periods) {
        issues.append("[\(label)] \(err)")
      }
    }
    return issues
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("学期基础信息") {
          TextField("学期标识（如 2025-2026-2）", text: $termKey)
            .disabled(isEditingExisting)
          DatePicker("第一教学周所在日期", selection: $week1Date, displayedComponents: .date)
          LabeledContent("第 1 周周一", value: Week.key(week1MondayDate))
          Stepper("参考教学周数：\(termWeeks) 周", value: $termWeeks, in: 1...52)
          LabeledContent(
            "参考起止范围",
            value: "\(Week.key(week1MondayDate)) 至 \(Week.key(termEndDate))")
          Button {
            showTimezonePicker = true
          } label: {
            LabeledContent("学期时区", value: timezoneId)
          }
          .foregroundStyle(.primary)
          Toggle("保存后设为当前课表默认学期", isOn: $setAsDefault)
        }

        Section("多阶段作息（如冬令时 / 夏令时，共 \(phases.count) 阶段）") {
          ForEach(phases.indices, id: \.self) { i in
            let ph = phases[i]
            let isSel = selectedPhaseIndex == i
            Button {
              selectedPhaseId = ph.id
            } label: {
              HStack {
                VStack(alignment: .leading, spacing: 2) {
                  Text("生效日期：\(Week.key(ph.effectiveFrom))").font(.subheadline.bold())
                  Text("共 \(ph.periods.count) 节")
                    .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if isSel { Image(systemName: "checkmark.circle.fill").foregroundStyle(.blue) }
              }
            }
            .foregroundStyle(.primary)
            .swipeActions {
              if phases.count > 1 {
                Button("删除阶段", role: .destructive) {
                  phases.remove(at: i)
                  selectedPhaseId = phases.first?.id
                }
              }
            }
          }
          Button("新增作息阶段（例如夏令时）", systemImage: "plus.circle") {
            let basePeriods = phases.last?.periods ?? PeriodBatchGenerator.generate(
              startMinute: 480, count: 8, durationMinutes: 45, shortBreakMinutes: 10)
            let nextDate = Week.add(phases.last?.effectiveFrom ?? week1MondayDate, 60)
            let newPhase = TermPhaseDraft(effectiveFrom: nextDate, periods: basePeriods)
            phases.append(newPhase)
            selectedPhaseId = newPhase.id
          }
        }

        if let idx = selectedPhaseIndex {
          Section("编辑阶段作息 · \(Week.key(phases[idx].effectiveFrom))") {
            DatePicker(
              "阶段生效日期",
              selection: $phases[idx].effectiveFrom,
              displayedComponents: .date)
            HStack {
              Button("批量生成节次", systemImage: "wand.and.stars") {
                batchStart = (phases[idx].periods.last?.endMinute ?? 470) + 10
                batchAppend = !phases[idx].periods.isEmpty
                showBatchSheet = true
              }
              Spacer()
              Button("追加一节", systemImage: "plus") {
                let lastEnd = phases[idx].periods.last?.endMinute ?? 470
                let nextNum = (phases[idx].periods.map(\.periodNumber).max() ?? 0) + 1
                if nextNum <= 30 && lastEnd + 55 <= 1439 {
                  phases[idx].periods.append(
                    GeneratedPeriod(
                      periodNumber: nextNum, startMinute: lastEnd + 10, endMinute: lastEnd + 55))
                }
              }
            }
            .buttonStyle(.borderless)
            .font(.caption)

            ForEach(phases[idx].periods.indices, id: \.self) { j in
              VStack(alignment: .leading, spacing: 6) {
                HStack {
                  Text("第 \(phases[idx].periods[j].periodNumber) 节").font(.subheadline.bold())
                  Spacer()
                  Text(
                    "\(phases[idx].periods[j].startString) – \(phases[idx].periods[j].endString)"
                  )
                  .font(.caption.monospacedDigit())
                  .foregroundStyle(.secondary)
                }
                MinuteTimePicker(label: "开始", minutes: $phases[idx].periods[j].startMinute)
                MinuteTimePicker(label: "结束", minutes: $phases[idx].periods[j].endMinute)
              }
              .swipeActions {
                if phases[idx].periods.count > 1 {
                  Button("删除", role: .destructive) {
                    phases[idx].periods.remove(at: j)
                    renumberPeriods(phaseIndex: idx)
                  }
                }
              }
            }
          }
        }

        if !allOverlapIssues.isEmpty {
          Section("节次重叠或无效警告") {
            ForEach(allOverlapIssues, id: \.self) { issue in
              Label(issue, systemImage: "exclamationmark.triangle.fill")
                .font(.caption)
                .foregroundStyle(.red)
            }
          }
        }
      }
      .navigationTitle(isEditingExisting ? "编辑学期作息" : "新建学期")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("预览并保存") { runPreview() }
            .disabled(
              termKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                || !allOverlapIssues.isEmpty || phases.isEmpty)
        }
      }
      .onAppear { loadInitial() }
      .sheet(isPresented: $showTimezonePicker) {
        IANATimezonePickerSheet(selected: $timezoneId)
      }
      .sheet(isPresented: $showBatchSheet) {
        NavigationStack {
          Form {
            Section("批量生成参数") {
              MinuteTimePicker(label: "首节开始时间", minutes: $batchStart)
              Stepper("生成节数：\(batchCount) 节", value: $batchCount, in: 1...16)
              Stepper("单节时长：\(batchDuration) 分钟", value: $batchDuration, in: 15...120, step: 5)
              Stepper("普通课间：\(batchShortBreak) 分钟", value: $batchShortBreak, in: 0...60, step: 5)
              Stepper("大课间间隔：每 \(batchLongEvery) 节", value: $batchLongEvery, in: 0...6)
              if batchLongEvery > 0 {
                Stepper("大课间时长：\(batchLongBreak) 分钟", value: $batchLongBreak, in: 5...90, step: 5)
              }
              Toggle("追加到现有节次后（关闭则替换当前阶段）", isOn: $batchAppend)
            }
            Section("快捷模板") {
              Button("上午 4 节（08:00 起，45分/10分/20分大课间）") {
                batchStart = 480; batchCount = 4; batchDuration = 45; batchShortBreak = 10; batchLongEvery = 2; batchLongBreak = 20; batchAppend = false
              }
              Button("追加下午 4 节（14:00 起）") {
                batchStart = 840; batchCount = 4; batchDuration = 45; batchShortBreak = 10; batchLongEvery = 2; batchLongBreak = 20; batchAppend = true
              }
              Button("追加晚间 3 节（19:00 起）") {
                batchStart = 1140; batchCount = 3; batchDuration = 45; batchShortBreak = 10; batchLongEvery = 0; batchAppend = true
              }
            }
          }
          .navigationTitle("批量生成节次")
          .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("取消") { showBatchSheet = false } }
            ToolbarItem(placement: .confirmationAction) {
              Button("生成") {
                if let idx = selectedPhaseIndex {
                  let startNum = batchAppend ? (phases[idx].periods.map(\.periodNumber).max() ?? 0) + 1 : 1
                  let generated = PeriodBatchGenerator.generate(
                    startMinute: batchStart,
                    count: batchCount,
                    durationMinutes: batchDuration,
                    shortBreakMinutes: batchShortBreak,
                    longBreakEvery: batchLongEvery,
                    longBreakMinutes: batchLongBreak,
                    startingNumber: startNum
                  )
                  if batchAppend {
                    phases[idx].periods.append(contentsOf: generated)
                  } else {
                    phases[idx].periods = generated
                  }
                }
                showBatchSheet = false
              }
            }
          }
        }
      }
      .sheet(item: Binding(
        get: { previewResult.map { IdentifiableJSON(value: $0) } },
        set: { if $0 == nil { previewResult = nil } }
      )) { preview in
        ProfileImpactPreviewSheet(preview: preview.value) {
          commitProfile()
        }
      }
      .editorError(store)
    }
  }

  private func renumberPeriods(phaseIndex: Int) {
    for i in phases[phaseIndex].periods.indices {
      phases[phaseIndex].periods[i].periodNumber = i + 1
    }
  }

  private func loadInitial() {
    guard phases.isEmpty else { return }
    openWorkspaceId = store.book.id
    openRevision = store.book.localRevision
    if let existing {
      termKey = existing.str("termKey")
      week1Date = Week.date(existing.str("week1Monday")) ?? defaultDate
      timezoneId = existing.str("timezone").isEmpty ? TimeZone.current.identifier : existing.str("timezone")
      phases = existing.list("phases").map { ph in
        let d = Week.date(ph.str("effectiveFrom")) ?? week1Date
        let ps = ph.list("periods").map { p in
          GeneratedPeriod(
            periodNumber: p.num("periodNumber"),
            startMinute: minute(p.str("start")),
            endMinute: minute(p.str("end")))
        }
        return TermPhaseDraft(effectiveFrom: d, periods: ps)
      }
    } else {
      let y = Week.calendar.component(.year, from: defaultDate)
      let m = Week.calendar.component(.month, from: defaultDate)
      termKey = m >= 8 ? "\(y)-\(y + 1)-1" : "\(y - 1)-\(y)-2"
      week1Date = Week.monday(defaultDate)
      timezoneId = TimeZone.current.identifier
      let morning = PeriodBatchGenerator.generate(
        startMinute: 480, count: 4, durationMinutes: 45, shortBreakMinutes: 10,
        longBreakEvery: 2, longBreakMinutes: 20, startingNumber: 1)
      let afternoon = PeriodBatchGenerator.generate(
        startMinute: 840, count: 4, durationMinutes: 45, shortBreakMinutes: 10,
        longBreakEvery: 2, longBreakMinutes: 20, startingNumber: 5)
      phases = [TermPhaseDraft(effectiveFrom: week1Date, periods: morning + afternoon)]
    }
    selectedPhaseId = phases.first?.id
  }

  private func buildPayload() -> JSON {
    let phaseJSONs: [JSON] = phases.sorted { $0.effectiveFrom < $1.effectiveFrom }.map { ph in
      [
        "effectiveFrom": Week.key(ph.effectiveFrom),
        "periods": ph.periods.sorted { $0.periodNumber < $1.periodNumber }.map { p -> JSON in
          [
            "periodNumber": p.periodNumber,
            "start": p.startString,
            "end": p.endString,
          ]
        },
      ]
    }
    return [
      "termKey": termKey.trimmingCharacters(in: .whitespacesAndNewlines),
      "timezone": timezoneId,
      "week1Monday": Week.key(week1MondayDate),
      "phases": phaseJSONs,
    ]
  }

  private func runPreview() {
    do {
      previewResult = try store.query("profilePreview", buildPayload())
    } catch {
      store.message = error.localizedDescription
    }
  }

  private func commitProfile() {
    let payload = buildPayload()
    do {
      try store.tryEdit(
        "profile", payload, workspaceId: openWorkspaceId, expectedRevision: openRevision)
      if setAsDefault {
        let key = payload.str("termKey")
        store.change { $0.term = key }
      }
      previewResult = nil
      dismiss()
    } catch {
      store.message = error.localizedDescription
    }
  }
}

struct ProfileImpactPreviewSheet: View {
  @Environment(\.dismiss) var dismiss
  let preview: JSON
  let onConfirm: () -> Void

  private var valid: Bool { preview["valid"] as? Bool == true }
  private var errors: [String] { preview["errors"] as? [String] ?? [] }
  private var overlaps: [String] { preview["overlaps"] as? [String] ?? [] }
  private var sample: [JSON] { preview.list("affectedSample") }

  var body: some View {
    NavigationStack {
      Form {
        Section("作息校验与影响预览") {
          LabeledContent("校验结果", value: valid ? "通过" : "存在错误")
          LabeledContent("关联导入来源", value: "\(preview.list("linkedSources").count) 个")
          LabeledContent("立即变动的投影课程", value: "\(preview.num("affectedCount")) 次")
          if preview.num("sourcePeriodMatchCount") > 0 {
            LabeledContent("匹配改动节次的原始导入实例", value: "\(preview.num("sourcePeriodMatchCount")) 条")
            Text("注：关联节次覆盖及共享时段会立即生效；原始导入实例如需重算时间可重新导入或开启按节次覆盖。")
              .font(.caption2).foregroundStyle(.secondary)
          }
        }
        if !overlaps.isEmpty || !errors.isEmpty {
          Section("问题列表") {
            ForEach(overlaps + errors, id: \.self) { msg in
              Text(msg).font(.caption).foregroundStyle(.red)
            }
          }
        }
        if !sample.isEmpty {
          Section("受影响课程示例（前 \(sample.count) 条）") {
            ForEach(sample.indices, id: \.self) { i in
              let item = sample[i]
              VStack(alignment: .leading, spacing: 2) {
                Text("\(item.str("title")) · \(item.str("date"))").font(.caption.bold())
                Text("\(item.str("beforeTime"))  →  \(item.str("afterTime"))")
                  .font(.caption2).foregroundStyle(.secondary)
              }
            }
          }
        }
      }
      .navigationTitle("作息影响预览")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("返回") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("确认保存") { onConfirm() }.disabled(!valid)
        }
      }
    }
  }
}

struct IANATimezonePickerSheet: View {
  @Environment(\.dismiss) var dismiss
  @Binding var selected: String
  @State private var search = ""

  private let commonZones = [
    "Asia/Shanghai", "Asia/Hong_Kong", "Asia/Taipei", "Asia/Tokyo", "Asia/Seoul",
    "Asia/Singapore", "UTC", "Europe/London", "Europe/Berlin",
    "America/Los_Angeles", "America/New_York", "Australia/Sydney",
  ]

  private var filteredZones: [String] {
    let all = TimeZone.knownTimeZoneIdentifiers
    if search.trimmingCharacters(in: .whitespaces).isEmpty {
      return all
    }
    return all.filter { $0.localizedCaseInsensitiveContains(search) }
  }

  var body: some View {
    NavigationStack {
      List {
        if search.isEmpty {
          Section("常用时区") {
            ForEach(commonZones, id: \.self) { z in
              zoneRow(z)
            }
          }
        }
        Section(search.isEmpty ? "全部 IANA 时区" : "搜索结果") {
          ForEach(filteredZones, id: \.self) { z in
            zoneRow(z)
          }
        }
      }
      .navigationTitle("选择 IANA 时区")
      .searchable(text: $search, prompt: "搜索如 Asia/Shanghai、America/New_York")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
      }
    }
  }

  private func zoneRow(_ id: String) -> some View {
    Button {
      selected = id
      dismiss()
    } label: {
      HStack {
        Text(id)
        Spacer()
        if let tz = TimeZone(identifier: id) {
          Text(ProductivityHelpers.utcOffsetString(for: .now, in: tz))
            .font(.caption.monospacedDigit())
            .foregroundStyle(.secondary)
        }
        if selected == id { Image(systemName: "checkmark").foregroundStyle(.blue) }
      }
    }
    .foregroundStyle(.primary)
  }
}

/// Day Adjustments (cancel / makeup weekday) with live before/after course preview.
struct AdjustmentsManagerView: View {
  @EnvironmentObject var store: Store
  let data: JSON
  @State private var date = Date.now
  @State private var day = 0
  @State private var label = ""
  @State private var preview: JSON?

  private var adjustments: [JSON] {
    (try? store.view(.now).list("adjustments")) ?? data.list("adjustments")
  }

  func refreshPreview() {
    preview = try? store.query(
      "adjustPreview",
      [
        "date": Week.key(date),
        "mode": day == 0 ? "none" : "weekday",
        "weekday": day,
        "label": label,
        "zone": TimeZone.current.identifier,
      ])
  }

  var body: some View {
    Form {
      Section("新增或更新日期调整") {
        DatePicker("调整日期", selection: $date, displayedComponents: .date)
        Picker("调整方式", selection: $day) {
          Text("全天停课").tag(0)
          ForEach(1...7, id: \.self) { n in
            Text("按周\(String(Array("一二三四五六日")[n - 1]))补课").tag(n)
          }
        }
        TextField("说明标签（可选，如国庆放假／调休补课）", text: $label)
        if let preview {
          let before = preview.list("before")
          let after = preview.list("after")
          VStack(alignment: .leading, spacing: 4) {
            Text("调整预览（\(preview.str("date"))）").font(.caption.bold())
            Text("原安排：\(before.isEmpty ? "无课程" : before.map { $0.str("title") }.joined(separator: "、"))")
              .font(.caption2).foregroundStyle(.secondary)
            Text("调整后：\(after.isEmpty ? "无课程" : after.map { $0.str("title") }.joined(separator: "、"))")
              .font(.caption2).foregroundStyle(.blue)
          }
        }
        Button("保存日期调整") {
          if store.edit(
            "adjust",
            [
              "date": Week.key(date),
              "mode": day == 0 ? "none" : "weekday",
              "weekday": day,
              "label": label,
            ])
          {
            label = ""
            refreshPreview()
          }
        }
      }

      Section("已配置的日期调整（\(adjustments.count)）") {
        if adjustments.isEmpty {
          Text("暂无停课或补课记录").foregroundStyle(.secondary)
        }
        ForEach(adjustments.indices, id: \.self) { i in
          let r = adjustments[i]
          VStack(alignment: .leading, spacing: 2) {
            HStack {
              Text(r.str("date")).font(.subheadline.bold())
              Spacer()
              Text(
                r.str("mode") == "none"
                  ? "全天停课"
                  : "按周\(String(Array("一二三四五六日")[max(0, min(6, r.num("weekday") - 1))]))补课"
              )
              .font(.caption)
              .foregroundStyle(r.str("mode") == "none" ? .red : .purple)
            }
            if !r.str("label").isEmpty {
              Text(r.str("label")).font(.caption2).foregroundStyle(.secondary)
            }
          }
          .swipeActions {
            Button("重置", role: .destructive) {
              store.edit("resetDay", ["date": r.str("date")])
            }
          }
        }
      }
    }
    .navigationTitle("停课与补课")
    .onAppear { refreshPreview() }
    .onChange(of: date) { refreshPreview() }
    .onChange(of: day) { refreshPreview() }
    .editorError(store)
  }
}

/// Non-course Calendar Events management (events table in DPV3/3 & DPV3/4, exported in ICS & PDF).
struct CalendarEventsView: View {
  @EnvironmentObject var store: Store
  let data: JSON

  @State private var editingEvent: JSON?
  @State private var showCreate = false
  @State private var deleteTarget: JSON?

  private var events: [JSON] {
    let raw = (try? store.view(.now).list("events")) ?? data.list("events")
    return raw.sorted { $0.num("start") < $1.num("start") }
  }

  var body: some View {
    List {
      if events.isEmpty {
        ContentUnavailableView(
          "暂无日历事件", systemImage: "calendar.badge.plus",
          description: Text("添加班会、讲座、活动等非课程日程，支持随课表同步及 ICS 导出"))
      }
      ForEach(events.indices, id: \.self) { i in
        let ev = events[i]
        let start = Date(timeIntervalSince1970: Double(ev.num("start")) / 1000)
        let end = Date(timeIntervalSince1970: Double(ev.num("end")) / 1000)
        Button {
          editingEvent = ev
        } label: {
          VStack(alignment: .leading, spacing: 4) {
            Text(ev.str("title")).font(.headline)
            Text(
              "\(start.formatted(date: .abbreviated, time: .shortened)) – \(end.formatted(date: Week.calendar.isDate(start, inSameDayAs: end) ? .omitted : .abbreviated, time: .shortened))"
            )
            .font(.caption)
            .foregroundStyle(.secondary)
            if !ev.str("note").isEmpty {
              Text(ev.str("note")).font(.caption2).foregroundStyle(.secondary).lineLimit(2)
            }
          }
        }
        .foregroundStyle(.primary)
        .swipeActions {
          Button("删除", role: .destructive) { deleteTarget = ev }
        }
      }
    }
    .navigationTitle("日历事件")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button("新增事件", systemImage: "plus") { showCreate = true }
      }
    }
    .sheet(isPresented: $showCreate) {
      CalendarEventEditorSheet(existing: nil)
    }
    .sheet(item: Binding(
      get: { editingEvent.map { IdentifiableJSON(value: $0) } },
      set: { if $0 == nil { editingEvent = nil } }
    )) { item in
      CalendarEventEditorSheet(existing: item.value)
    }
    .confirmationDialog(
      "删除日历事件？",
      isPresented: Binding(get: { deleteTarget != nil }, set: { if !$0 { deleteTarget = nil } })
    ) {
      Button("确认删除", role: .destructive) {
        if let ev = deleteTarget {
          store.edit("deleteEvent", ["id": ev.str("id")])
        }
      }
    } message: {
      Text(deleteTarget?.str("title") ?? "")
    }
    .editorError(store)
  }
}

struct CalendarEventEditorSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let existing: JSON?

  @State private var title = ""
  @State private var startDate = Date.now
  @State private var endDate = Date.now.addingTimeInterval(3600)
  @State private var note = ""
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?

  var body: some View {
    NavigationStack {
      Form {
        Section("事件信息") {
          TextField("事件标题", text: $title)
          DatePicker("开始时间", selection: $startDate)
          DatePicker("结束时间", selection: $endDate)
          if endDate <= startDate {
            Text("结束时间必须晚于开始时间").font(.caption).foregroundStyle(.red)
          }
          TextField("备注或地点（可选）", text: $note, axis: .vertical).lineLimit(3...8)
        }
      }
      .navigationTitle(existing == nil ? "新增日历事件" : "编辑日历事件")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("保存") {
            // Round to whole seconds so standard ICS export never hits sub-second rejection
            let startMs = Int(floor(startDate.timeIntervalSince1970)) * 1000
            let endMs = Int(floor(endDate.timeIntervalSince1970)) * 1000
            var arg: JSON = [
              "title": title.trimmingCharacters(in: .whitespacesAndNewlines),
              "start": startMs,
              "end": endMs,
              "note": note,
            ]
            if let id = existing?.str("id"), !id.isEmpty { arg["id"] = id }
            if store.edit(
              "upsertEvent", arg, workspaceId: openWorkspaceId, expectedRevision: openRevision)
            {
              dismiss()
            }
          }
          .disabled(
            title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || endDate <= startDate)
        }
      }
      .onAppear {
        openWorkspaceId = store.book.id
        openRevision = store.book.localRevision
        if let existing {
          title = existing.str("title")
          startDate = Date(timeIntervalSince1970: Double(existing.num("start")) / 1000)
          endDate = Date(timeIntervalSince1970: Double(existing.num("end")) / 1000)
          note = existing.str("note")
        } else {
          let rounded = Date(timeIntervalSince1970: ceil(Date.now.timeIntervalSince1970 / 300) * 300)
          startDate = rounded
          endDate = rounded.addingTimeInterval(3600)
        }
      }
      .editorError(store)
    }
  }
}
