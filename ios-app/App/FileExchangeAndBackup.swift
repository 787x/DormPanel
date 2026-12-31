import DormCore
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// MARK: - Enhanced File Import Review (Schedule ICS/CSV/XLS & Encrypted/Plain Backup)

struct ImportReview: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let url: URL

  @State private var loading = true
  @State private var errorText: String?

  // Schedule import state
  @State private var fileBytesBase64 = ""
  @State private var preview: JSON?
  @State private var displayName = ""
  @State private var targetSourceId = ""
  @State private var unbindOrphanedAcademics = false
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?

  // Backup restore state
  @State private var backupRawData: Data?
  @State private var backupInspection: BackupInspection?

  private var selectedReplaceImpact: JSON? {
    guard !targetSourceId.isEmpty,
      let impacts = preview?["replaceImpacts"] as? JSON
    else { return nil }
    return impacts[targetSourceId] as? JSON
  }

  private var replaceBlockedBySlots: Bool {
    !(selectedReplaceImpact?.list("affectedSlots").isEmpty ?? true)
  }

  private var replaceHasAffectedAcademics: Bool {
    !(selectedReplaceImpact?.list("affectedAcademics").isEmpty ?? true)
  }

  var body: some View {
    if let raw = backupRawData, let inspection = backupInspection {
      BackupRestoreSheet(data: raw, filename: url.lastPathComponent, inspection: inspection)
    } else {
      NavigationStack {
        Form {
          Section("文件") {
            LabeledContent("文件名", value: url.lastPathComponent)
            if loading {
              HStack {
                ProgressView()
                Text("正在校验文件内容与冲突…").font(.caption)
              }
            } else if let errorText {
              Label(errorText, systemImage: "exclamationmark.triangle.fill")
                .foregroundStyle(.red)
                .font(.footnote)
            }
          }

          if let preview {
            Section("解析结果 · 导入至「\(store.book.name)」") {
              LabeledContent("课程系列", value: "\(preview.num("seriesCount")) 门")
              LabeledContent("课程实例", value: "\(preview.num("occurrenceCount")) 次")
              if !preview.str("calendarName").isEmpty {
                LabeledContent("日历名称", value: preview.str("calendarName"))
              }
              if !preview.str("termKey").isEmpty {
                LabeledContent("识别学期", value: preview.str("termKey"))
              }
              let tzs = (preview["timezones"] as? [String]) ?? []
              if !tzs.isEmpty {
                LabeledContent("来源时区", value: tzs.joined(separator: ", "))
              }
              if let dup = preview["duplicateSource"] as? JSON {
                Label(
                  "检测到完全相同的已导入来源「\(dup.str("displayName"))」（SHA-256 一致），避免重复导入。",
                  systemImage: "exclamationmark.circle.fill"
                )
                .font(.caption)
                .foregroundStyle(.orange)
              }
            }

            let warnings = (preview["warnings"] as? [String]) ?? []
            if !warnings.isEmpty {
              Section("解析提示（\(warnings.count)）") {
                ForEach(warnings.prefix(10), id: \.self) { w in
                  Text(w).font(.caption).foregroundStyle(.secondary)
                }
              }
            }

            Section("导入方式") {
              TextField("来源显示名称", text: $displayName)
              let sources = preview.list("sources")
              Picker("目标", selection: $targetSourceId) {
                Text("作为新来源导入").tag("")
                ForEach(sources.indices, id: \.self) { i in
                  Text("替换已有来源：\(sources[i].str("displayName"))").tag(sources[i].str("id"))
                }
              }
            }

            if let impact = selectedReplaceImpact {
              Section("替换差异与覆盖影响") {
                if impact["identical"] as? Bool == true {
                  Text("文件内容与所选来源完全一致，替换不会产生变化。").font(.caption).foregroundStyle(.secondary)
                } else {
                  LabeledContent(
                    "实例变化",
                    value: "\(impact.num("oldOccurrenceCount")) → \(impact.num("newOccurrenceCount"))")
                  LabeledContent(
                    "系列变化",
                    value: "新增 \(impact.num("addedSeriesCount")) · 移除 \(impact.num("removedSeriesCount")) · 保留 \(impact.num("keptSeriesCount"))")
                }

                let invOverrides = impact.list("invalidatedOverrides")
                if !invOverrides.isEmpty {
                  VStack(alignment: .leading, spacing: 4) {
                    Text("以下 \(invOverrides.count) 条课程覆盖在替换后将不再匹配（原记录保留，不生效）：")
                      .font(.caption.bold()).foregroundStyle(.orange)
                    ForEach(invOverrides.prefix(10).indices, id: \.self) { i in
                      Text("• \(invOverrides[i].str("title"))").font(.caption2)
                    }
                  }
                }

                let slots = impact.list("affectedSlots")
                if !slots.isEmpty {
                  VStack(alignment: .leading, spacing: 4) {
                    Label(
                      "存在 \(slots.count) 条共享时段规则引用了将被移除的系列，已阻止替换。请先前往「课程管理」移除受影响规则后再重试。",
                      systemImage: "xmark.octagon.fill"
                    )
                    .font(.caption).foregroundStyle(.red)
                    ForEach(slots.prefix(10).indices, id: \.self) { i in
                      Text("• \(slots[i].str("title"))").font(.caption2)
                    }
                  }
                }

                let acs = impact.list("affectedAcademics")
                if !acs.isEmpty {
                  VStack(alignment: .leading, spacing: 4) {
                    Text("有 \(acs.count) 项作业／考试关联了将被移除的课程系列：")
                      .font(.caption.bold()).foregroundStyle(.orange)
                    ForEach(acs.prefix(10).indices, id: \.self) { i in
                      Text("• \(acs[i].str("title"))").font(.caption2)
                    }
                    Toggle("解除这些作业／考试的课程关联并保留事项", isOn: $unbindOrphanedAcademics)
                      .tint(.orange)
                  }
                }
              }
            }

            let sample = preview.list("seriesSample")
            if !sample.isEmpty {
              Section("课程预览（前 \(sample.count) / 共 \(preview.num("seriesCount")) 门）") {
                ForEach(sample.indices, id: \.self) { i in
                  LabeledContent(sample[i].str("title"), value: "\(sample[i].num("count")) 次")
                    .font(.caption)
                }
              }
            }

            Section {
              Button("确认导入（失败将整体回滚）") { commitImport() }
                .disabled(
                  store.busy
                    || displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    || replaceBlockedBySlots
                    || (replaceHasAffectedAcademics && !unbindOrphanedAcademics))
            }
          }
        }
        .navigationTitle("导入预览")
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        }
        .task { await loadFile() }
        .editorError(store)
      }
    }
  }

  private func loadFile() async {
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    do {
      openWorkspaceId = store.book.id
      openRevision = store.book.localRevision
      let handle = try FileHandle(forReadingFrom: url)
      defer { try? handle.close() }
      guard let bytes = try handle.read(upToCount: 64 * 1024 * 1024 + 1),
        !bytes.isEmpty, bytes.count <= 64 * 1024 * 1024
      else { throw Failure("文件为空或超过 64 MiB") }

      let ext = url.pathExtension.lowercased()
      if ext == "dpbk" || ext == "dormpanel" {
        let insp = try BackupArchive.inspect(bytes)
        backupRawData = bytes
        backupInspection = insp
        loading = false
        return
      }
      if let insp = try? BackupArchive.inspect(bytes) {
        backupRawData = bytes
        backupInspection = insp
        loading = false
        return
      }

      guard bytes.count <= 1024 * 1024 else {
        throw Failure("ICS / CSV / XLS 课表导入文件不得超过 1 MiB（如需恢复备份请选择 .dpbk 文件）")
      }
      let b64 = bytes.base64EncodedString()
      let res = try await store.queryAsync(
        "importPreview", ["bytes": b64, "name": url.lastPathComponent], workspaceId: openWorkspaceId)
      fileBytesBase64 = b64
      preview = res
      displayName =
        res.str("calendarName").isEmpty
        ? url.deletingPathExtension().lastPathComponent
        : res.str("calendarName")
      loading = false
    } catch {
      errorText = error.localizedDescription
      loading = false
    }
  }

  private func commitImport() {
    var arg: JSON = [
      "bytes": fileBytesBase64,
      "name": url.lastPathComponent,
      "displayName": displayName.trimmingCharacters(in: .whitespacesAndNewlines),
      "unbindOrphanedAcademics": unbindOrphanedAcademics,
    ]
    if !targetSourceId.isEmpty { arg["target"] = targetSourceId }
    do {
      try store.tryEdit(
        "import", arg, workspaceId: openWorkspaceId, expectedRevision: openRevision)
      dismiss()
    } catch {
      store.message = error.localizedDescription
    }
  }
}

// MARK: - ICS Export Sheet (Aligned with docs/ics-export.md snapshot-lock semantics)

struct ICSExportSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let initialDate: Date

  @State private var startDate = Date.now
  @State private var endDate = Date.now
  @State private var timezoneId = TimeZone.current.identifier
  @State private var includeEvents = true
  @State private var showTimezonePicker = false

  @State private var generating = false
  @State private var previewData: JSON?
  @State private var previewEpoch = 0
  @State private var shareURL: URL?

  private var daySpan: Int {
    (Week.calendar.dateComponents([.day], from: Week.calendar.startOfDay(for: startDate), to: Week.calendar.startOfDay(for: endDate)).day ?? 0) + 1
  }

  var body: some View {
    NavigationStack {
      Form {
        Section {
          Label(
            "ICS 导出仅用于外部日历交换，不保留分组、颜色、覆盖规则或同步历史；完整备份请使用「备份与恢复」。",
            systemImage: "info.circle"
          )
          .font(.caption)
          .foregroundStyle(.secondary)
        }

        Section("导出范围（1–366 天）") {
          HStack {
            Button("本周") {
              let m = Week.monday(initialDate)
              startDate = m
              endDate = Week.add(m, 6)
            }
            Spacer()
            Button("本月") {
              let comps = Week.calendar.dateComponents([.year, .month], from: initialDate)
              if let first = Week.calendar.date(from: comps),
                let range = Week.calendar.range(of: .day, in: .month, for: first)
              {
                startDate = first
                endDate = Week.add(first, range.count - 1)
              }
            }
            Spacer()
            Button("当前学期（18周）") {
              if let view = try? store.view(initialDate),
                let prof = view.list("profiles").first(where: { $0.str("termKey") == store.book.term })
                  ?? view.list("profiles").first,
                let m = Week.date(prof.str("week1Monday"))
              {
                startDate = m
                endDate = Week.add(m, 18 * 7 - 1)
              } else {
                let m = Week.monday(initialDate)
                startDate = m
                endDate = Week.add(m, 18 * 7 - 1)
              }
            }
          }
          .buttonStyle(.borderless)
          .font(.caption)
          .disabled(generating)

          DatePicker("开始日期", selection: $startDate, displayedComponents: .date)
            .disabled(generating)
          DatePicker("结束日期", selection: $endDate, in: startDate..., displayedComponents: .date)
            .disabled(generating)
          LabeledContent("共 \(max(0, daySpan)) 天", value: daySpan > 366 ? "超过 366 天限制" : "有效")
            .foregroundStyle(daySpan > 366 ? .red : .secondary)

          Button {
            showTimezonePicker = true
          } label: {
            LabeledContent("导出时区", value: timezoneId)
          }
          .foregroundStyle(.primary)
          .disabled(generating)

          Toggle("包含非课程日历事件", isOn: $includeEvents)
            .disabled(generating)
        }

        Section("预览快照") {
          Button(generating ? "正在生成预览…" : "生成 ICS 预览") {
            generatePreview()
          }
          .disabled(generating || daySpan < 1 || daySpan > 366)

          if let p = previewData {
            LabeledContent("课程事件", value: "\(p.num("courseCount")) 条")
            LabeledContent("日历事件", value: "\(p.num("eventCount")) 条")
            LabeledContent(
              "文件大小",
              value: ByteCountFormatter.string(fromByteCount: Int64(p.num("byteLength")), countStyle: .file))
            LabeledContent("导出文件名", value: "DormPanel-\(p.str("start"))-\(p.str("end")).ics")
            Button("导出并分享此预览文件", systemImage: "square.and.arrow.up") {
              exportPreviewSnapshot(p)
            }
            .buttonStyle(.borderedProminent)
          }
        }
      }
      .navigationTitle("导出 ICS 日历")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
      }
      .onAppear {
        let m = Week.monday(initialDate)
        startDate = m
        endDate = Week.add(m, 6)
      }
      .onChange(of: startDate) { invalidatePreview() }
      .onChange(of: endDate) { invalidatePreview() }
      .onChange(of: timezoneId) { invalidatePreview() }
      .onChange(of: includeEvents) { invalidatePreview() }
      .sheet(isPresented: $showTimezonePicker) {
        IANATimezonePickerSheet(selected: $timezoneId)
      }
      .sheet(item: $shareURL) { url in ShareSheet(url: url) }
      .editorError(store)
    }
  }

  private func invalidatePreview() {
    previewEpoch += 1
    previewData = nil
  }

  private func generatePreview() {
    guard !generating else { return }
    generating = true
    previewEpoch += 1
    let capturedEpoch = previewEpoch
    let arg: JSON = [
      "start": Week.key(startDate),
      "end": Week.key(endDate),
      "zone": timezoneId,
      "includeEvents": includeEvents,
    ]
    Task {
      do {
        let res = try await store.queryAsync("icsPreview", arg)
        if capturedEpoch == previewEpoch {
          previewData = res
        }
      } catch {
        if capturedEpoch == previewEpoch {
          store.message = error.localizedDescription
        }
      }
      generating = false
    }
  }

  private func exportPreviewSnapshot(_ p: JSON) {
    store.attempt {
      let dir = URL.temporaryDirectory.appending(path: UUID().uuidString)
      try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
      let name = "DormPanel-\(p.str("start"))-\(p.str("end")).ics"
      let url = dir.appending(path: name)
      let bytes = Data(p.str("ics").utf8)
      try bytes.write(to: url, options: .completeFileProtection)
      shareURL = url
    }
  }
}

// MARK: - Customizable PNG / Multi-Page PDF Export Sheet

struct VisualExportSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let initialDate: Date

  @State private var format = "pdf" // "pdf" | "png"
  @State private var startDate = Date.now
  @State private var weekCount = 1
  @State private var style = ScheduleExportStyle()
  @State private var rendering = false
  @State private var shareURL: URL?

  private var endDate: Date {
    Week.add(Week.monday(startDate), weekCount * 7 - 1)
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("导出格式与范围") {
          Picker("格式", selection: $format) {
            Text("PDF（支持多周分页）").tag("pdf")
            Text("PNG 图片（单周）").tag("png")
          }
          .pickerStyle(.segmented)
          DatePicker("起始周所在日期", selection: $startDate, displayedComponents: .date)
          if format == "pdf" {
            Stepper("导出周数：\(weekCount) 周", value: $weekCount, in: 1...20)
          }
          LabeledContent("覆盖日期", value: "\(Week.key(Week.monday(startDate))) 至 \(Week.key(endDate))")
        }

        Section("样式自定义") {
          Picker("主题配色", selection: $style.theme) {
            ForEach(ExportTheme.allCases) { t in Text(t.rawValue).tag(t) }
          }
          Picker("画幅比例", selection: $style.paperSize) {
            ForEach(ExportPaperSize.allCases) { s in Text(s.rawValue).tag(s) }
          }
          Picker("显示天数", selection: $style.daysMode) {
            Text("周末有课自动 7 天").tag(0)
            Text("五天").tag(5)
            Text("七天").tag(7)
          }
          Stepper("开始时段：\(style.startHour):00", value: $style.startHour, in: 0...(style.endHour - 1))
          Stepper("结束时段：\(style.endHour):00", value: $style.endHour, in: (style.startHour + 1)...24)
          VStack(alignment: .leading) {
            Text("字体比例：\(Int(style.fontScale * 100))%").font(.caption)
            Slider(value: $style.fontScale, in: 0.8...1.4, step: 0.1)
          }
          Toggle("显示教室", isOn: $style.showLocation)
          Toggle("显示教师", isOn: $style.showTeacher)
          Toggle("显示节次", isOn: $style.showPeriodLabel)
          Toggle("显示具体时间", isOn: $style.showTime)
          Toggle("底部附带本周日历事件", isOn: $style.showEvents)
        }

        Section {
          Button(rendering ? "正在渲染…" : "生成并分享 \(format.uppercased())") {
            renderAndExport()
          }
          .buttonStyle(.borderedProminent)
          .disabled(rendering)
        }
      }
      .navigationTitle("导出课表图片 / PDF")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
      }
      .onAppear {
        startDate = Week.monday(initialDate)
        style.daysMode = store.book.days
        style.startHour = store.book.displayPrefs.startHour
        style.endHour = store.book.displayPrefs.endHour
      }
      .onChange(of: format) { _, newFmt in
        if newFmt == "png" { weekCount = 1 }
      }
      .sheet(item: $shareURL) { url in ShareSheet(url: url) }
      .editorError(store)
    }
  }

  private func renderAndExport() {
    rendering = true
    let startStr = Week.key(Week.monday(startDate))
    let endStr = Week.key(endDate)
    let bookName = store.book.name
    let chosenStyle = style
    let chosenFormat = format
    Task {
      do {
        let rangeData = try await store.queryAsync(
          "projectRange",
          ["start": startStr, "end": endStr, "zone": TimeZone.current.identifier])
        let bytes = try ScheduleExportRenderer.render(
          bookName: bookName,
          rangeData: rangeData,
          style: chosenStyle,
          asPDF: chosenFormat == "pdf"
        )
        let dir = URL.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let filename = "DormPanel-\(startStr)-\(endStr).\(chosenFormat)"
        let url = dir.appending(path: filename)
        try bytes.write(to: url, options: .completeFileProtection)
        shareURL = url
      } catch {
        store.message = error.localizedDescription
      }
      rendering = false
    }
  }
}

/// High-clarity PNG & multi-page PDF renderer supporting custom themes, cross-day segments,
/// multi-week pagination, wrapped long text, and calendar events.
enum ScheduleExportRenderer {
  @MainActor
  static func render(
    bookName: String,
    rangeData: JSON,
    style: ScheduleExportStyle,
    asPDF: Bool
  ) throws -> Data {
    let weeks = rangeData.list("weeks")
    guard !weeks.isEmpty else { throw Failure("所选范围没有可导出的周次") }
    let allEvents = rangeData.list("events")
    let px = style.paperSize.pixelSize
    let size = CGSize(width: px.width, height: px.height)

    let weekSegInputs: [[ExportSegmentInput]] = weeks.map { w in
      let rows = w.list("rows")
      return w.list("segments").enumerated().map { idx, seg in
        let row = rows[seg.num("index")]
        let isCont = seg.num("startMinute") == 0 && row.num("startMinute") > 0
        return ExportSegmentInput(
          id: idx,
          dateKey: seg.str("date"),
          startMinute: seg.num("startMinute"),
          endMinute: seg.num("endMinute"),
          isOvernightContinuation: isCont)
      }
    }

    let pages = ExportLayoutCalculator.planPages(
      weekCount: asPDF ? weeks.count : 1,
      weekSegments: weekSegInputs,
      style: style,
      maxMinutesPerPage: asPDF ? 1080 : 1440
    )

    func drawPage(_ spec: ExportPageSpec, in cgCtx: CGContext) {
      let w = weeks[spec.weekIndex]
      let firstKey = w.str("first")
      guard let firstDate = Week.date(firstKey) else { return }
      let rows = w.list("rows")
      let segs = w.list("segments")
      let adjs = w.list("adjustments")

      let isDark = style.theme == .dark
      let isBW = style.theme == .printBW
      let bgColor: UIColor = isDark ? UIColor(white: 0.11, alpha: 1) : .white
      let fgColor: UIColor = isDark ? UIColor(white: 0.94, alpha: 1) : UIColor(white: 0.10, alpha: 1)
      let subColor: UIColor = isDark ? UIColor(white: 0.65, alpha: 1) : UIColor(white: 0.42, alpha: 1)
      let gridLine: UIColor = isDark ? UIColor(white: 0.25, alpha: 1) : UIColor(white: 0.85, alpha: 1)

      bgColor.setFill()
      cgCtx.fill(CGRect(origin: .zero, size: size))

      let margin: CGFloat = 36
      let headerH: CGFloat = 78
      let dayHeaderH: CGFloat = 46
      let footerH: CGFloat = style.showEvents ? 84 : 28
      let axisW: CGFloat = 68

      let gridLeft = margin + axisW
      let gridTop = margin + headerH + dayHeaderH
      let gridWidth = size.width - gridLeft - margin
      let gridHeight = size.height - gridTop - footerH - margin

      func drawText(
        _ text: String, rect: CGRect, fontSize: CGFloat, weight: UIFont.Weight = .regular,
        color: UIColor = fgColor, align: NSTextAlignment = .left
      ) {
        let p = NSMutableParagraphStyle()
        p.lineBreakMode = .byWordWrapping
        p.alignment = align
        let attrs: [NSAttributedString.Key: Any] = [
          .font: UIFont.systemFont(ofSize: fontSize * style.fontScale, weight: weight),
          .foregroundColor: color,
          .paragraphStyle: p,
        ]
        (text as NSString).draw(
          with: rect,
          options: [.usesLineFragmentOrigin, .truncatesLastVisibleLine],
          attributes: attrs,
          context: nil)
      }

      // Header
      let weekEndKey = Week.key(Week.add(firstDate, spec.daysCount - 1))
      let pageTag = pages.count > 1 ? "  (\(spec.pageIndex + 1)/\(pages.count))" : ""
      drawText(
        "\(bookName)  ·  \(firstKey) – \(weekEndKey)\(pageTag)",
        rect: CGRect(x: margin, y: margin, width: size.width - margin * 2, height: 42),
        fontSize: 28, weight: .bold)
      drawText(
        "时区：\(rangeData.str("zone"))  ·  时段：\(clock(spec.startMinute))–\(clock(spec.endMinute))",
        rect: CGRect(x: margin, y: margin + 42, width: size.width - margin * 2, height: 24),
        fontSize: 14, color: subColor)

      let dates = (0..<spec.daysCount).map { Week.add(firstDate, $0) }
      let colW = gridWidth / CGFloat(max(1, spec.daysCount))
      let totalMinutes = CGFloat(max(60, spec.endMinute - spec.startMinute))
      let yForMinute: (Int) -> CGFloat = { m in
        let clamped = max(spec.startMinute, min(spec.endMinute, m))
        return gridTop + CGFloat(clamped - spec.startMinute) / totalMinutes * gridHeight
      }

      // Day headers + column separators
      let weekdayNames = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"]
      for (i, d) in dates.enumerated() {
        let key = Week.key(d)
        let x = gridLeft + CGFloat(i) * colW
        let isCancelled = adjs.contains { $0.str("date") == key && $0.str("mode") == "none" }
        let title = "\(weekdayNames[i]) \(String(key.suffix(5)))\(isCancelled ? " 停课" : "")"
        drawText(
          title,
          rect: CGRect(x: x + 4, y: margin + headerH + 8, width: colW - 8, height: dayHeaderH - 8),
          fontSize: 16, weight: .semibold, color: isCancelled ? .systemRed : fgColor, align: .center)
        gridLine.setStroke()
        cgCtx.setLineWidth(1)
        cgCtx.move(to: CGPoint(x: x, y: gridTop))
        cgCtx.addLine(to: CGPoint(x: x, y: gridTop + gridHeight))
        cgCtx.strokePath()
      }

      // Horizontal hour grid lines
      let startHour = spec.startMinute / 60
      let endHour = (spec.endMinute + 59) / 60
      for h in startHour...endHour {
        let m = min(spec.endMinute, h * 60)
        let y = yForMinute(m)
        gridLine.setStroke()
        cgCtx.setLineWidth(0.8)
        cgCtx.move(to: CGPoint(x: gridLeft, y: y))
        cgCtx.addLine(to: CGPoint(x: gridLeft + gridWidth, y: y))
        cgCtx.strokePath()
        if m < spec.endMinute {
          drawText(
            clock(m),
            rect: CGRect(x: margin, y: y - 8, width: axisW - 8, height: 20),
            fontSize: 13, color: subColor, align: .right)
        }
      }

      // Course cards per day (handling cross-day segments, overlaps, and long wrapped text)
      for (i, d) in dates.enumerated() {
        let key = Week.key(d)
        let daySegs = segs.filter { s in
          s.str("date") == key
            && s.num("endMinute") > spec.startMinute
            && s.num("startMinute") < spec.endMinute
        }
        let arranged = Slot.arrange(
          daySegs.enumerated().map { idx, s in
            let a = max(spec.startMinute, s.num("startMinute"))
            let rawB = s.num("endMinute") > s.num("startMinute") ? s.num("endMinute") : 1440
            let b = min(spec.endMinute, rawB)
            return Slot(idx, a, max(a + 15, b))
          })
        let colLeft = gridLeft + CGFloat(i) * colW
        for slot in arranged {
          let seg = daySegs[slot.id]
          let row = rows[seg.num("index")]
          let laneW = colW / CGFloat(max(1, slot.lanes))
          let cardRect = CGRect(
            x: colLeft + CGFloat(slot.lane) * laneW + 2,
            y: yForMinute(slot.start) + 1,
            width: max(20, laneW - 4),
            height: max(22, yForMinute(slot.end) - yForMinute(slot.start) - 2)
          )
          let rgb = row["sharedRgb"] as? Int ?? palette[row.num("paletteIndex") % palette.count]
          let cardPath = UIBezierPath(roundedRect: cardRect, cornerRadius: 8)
          if isBW {
            UIColor(white: 0.96, alpha: 1).setFill()
            cardPath.fill()
            UIColor.black.setStroke()
            cardPath.lineWidth = 1.2
            cardPath.stroke()
          } else {
            UIColor(courseTint(rgb, isDark)).setFill()
            cardPath.fill()
          }

          let isCont = seg.num("startMinute") == 0 && row.num("startMinute") > 0
          let isCrossNext = seg.num("endMinute") == 1440 && row.num("endMinute") < row.num("startMinute")
          var lines = [String]()
          let prefix = (isCont ? "[续] " : "") + courseMark(row)
          lines.append(prefix + row.str("title") + (isCrossNext ? " (跨日)" : ""))
          if style.showLocation && !row.str("location").isEmpty {
            lines.append(row.str("location"))
          }
          if style.showTeacher && !row.str("teacher").isEmpty {
            lines.append(row.str("teacher"))
          }
          if style.showPeriodLabel && !row.str("periodLabel").isEmpty {
            lines.append(row.str("periodLabel"))
          }
          if style.showTime {
            lines.append("\(clock(seg.num("startMinute")))–\(clock(seg.num("endMinute")))")
          }
          let textColor: UIColor = isBW ? .black : (isDark ? UIColor(white: 0.96, alpha: 1) : UIColor(red: 0.11, green: 0.14, blue: 0.165, alpha: 1))
          drawText(
            lines.joined(separator: "\n"),
            rect: cardRect.insetBy(dx: 5, dy: 4),
            fontSize: cardRect.width < 95 ? 11 : 13,
            weight: .medium,
            color: textColor)
        }
      }

      // Footer calendar events for this week
      if style.showEvents {
        let weekStartMs = firstDate.timeIntervalSince1970 * 1000
        let weekEndMs = Week.add(firstDate, spec.daysCount).timeIntervalSince1970 * 1000
        let weekEvents = allEvents.filter {
          Double($0.num("start")) < weekEndMs && Double($0.num("end")) > weekStartMs
        }
        let footerText: String
        if weekEvents.isEmpty {
          footerText = "本周无非课程日历事件"
        } else {
          footerText = "本周日历事件：" + weekEvents.prefix(4).map { ev in
            let dt = Date(timeIntervalSince1970: Double(ev.num("start")) / 1000)
            return "\(ev.str("title"))（\(dt.formatted(date: .numeric, time: .shortened))）"
          }.joined(separator: "  |  ")
        }
        drawText(
          footerText,
          rect: CGRect(x: margin, y: size.height - margin - footerH + 10, width: size.width - margin * 2, height: footerH - 12),
          fontSize: 13, color: subColor)
      }
    }

    if asPDF {
      return UIGraphicsPDFRenderer(bounds: CGRect(origin: .zero, size: size)).pdfData { ctx in
        for spec in pages {
          ctx.beginPage()
          drawPage(spec, in: ctx.cgContext)
        }
      }
    } else {
      let img = UIGraphicsImageRenderer(size: size).image { ctx in
        if let first = pages.first {
          drawPage(first, in: ctx.cgContext)
        }
      }
      guard let png = img.pngData() else { throw Failure("无法生成 PNG 图片") }
      return png
    }
  }
}

// MARK: - Workspace Manager (Create, Rename, Duplicate, Delete with Impact, Default Launch, Recents)

struct WorkspacesManagerView: View {
  @EnvironmentObject var store: Store

  @State private var showCreate = false
  @State private var newName = ""
  @State private var renameTarget: Book?
  @State private var renameText = ""
  @State private var duplicateTarget: Book?
  @State private var duplicateName = ""
  @State private var deleteTarget: Book?
  @State private var deleteImpact: WorkspaceDeletionImpact?

  private var sortedByRecent: [Book] {
    store.library.books.sorted { $0.lastOpenedAt > $1.lastOpenedAt }
  }

  var body: some View {
    List {
      Section("全部课表空间（按最近使用排序 · 共 \(store.library.books.count) 个）") {
        ForEach(sortedByRecent) { book in
          let isCurrent = book.id == store.book.id
          VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
              Text(book.name).font(.headline)
              if isCurrent { badge("当前使用", color: .blue) }
              if book.isDefaultLaunch { badge("默认启动", color: .green) }
              Spacer()
              Text(book.mode)
                .font(.caption2)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(.secondary.opacity(0.14), in: Capsule())
            }
            HStack(spacing: 10) {
              Text("本机 r\(book.localRevision)")
              if !book.term.isEmpty { Text("学期 \(book.term)") }
              Text("最近打开 \(book.lastOpenedAt.formatted(date: .abbreviated, time: .shortened))")
            }
            .font(.caption2)
            .foregroundStyle(.secondary)
            HStack(spacing: 14) {
              if !isCurrent {
                Button("切换") {
                  if let idx = store.library.books.firstIndex(where: { $0.id == book.id }) {
                    store.select(idx)
                  }
                }
                .disabled(store.busy || store.conflict != nil)
              }
              if !book.isDefaultLaunch {
                Button("设为默认启动") {
                  store.attempt { try store.setDefaultWorkspace(id: book.id) }
                }
              }
              Button("重命名") {
                renameTarget = book
                renameText = book.name
              }
              Button("复制") {
                duplicateTarget = book
                duplicateName = book.name + " · 副本"
              }
            }
            .buttonStyle(.borderless)
            .font(.caption)
          }
          .padding(.vertical, 4)
          .swipeActions(edge: .trailing) {
            if store.library.books.count > 1 {
              Button("删除", role: .destructive) {
                prepareDelete(book)
              }
            }
          }
        }
      }

      Section {
        Text("每个课表空间独立保存学期、显示偏好与同步连接。复制会创建全新独立本机空间（不克隆凭据、writer 或待确认提交）。删除仅移除本机数据，绝不删除远端共享目录。")
          .font(.caption)
          .foregroundStyle(.secondary)
      }
    }
    .navigationTitle("课表空间管理")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button("新建空间", systemImage: "plus") {
          newName = ""
          showCreate = true
        }
        .disabled(store.busy)
      }
    }
    .alert("新建独立课表空间", isPresented: $showCreate) {
      TextField("课表名称", text: $newName)
      Button("取消", role: .cancel) {}
      Button("新建") {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { store.select(nil, name: trimmed) }
      }
    }
    .alert(
      "重命名课表空间",
      isPresented: Binding(get: { renameTarget != nil }, set: { if !$0 { renameTarget = nil } })
    ) {
      TextField("新名称", text: $renameText)
      Button("取消", role: .cancel) {}
      Button("保存") {
        if let b = renameTarget {
          store.attempt { try store.renameWorkspace(id: b.id, name: renameText) }
        }
      }
    }
    .alert(
      "复制为新独立本机空间",
      isPresented: Binding(get: { duplicateTarget != nil }, set: { if !$0 { duplicateTarget = nil } })
    ) {
      TextField("新空间名称", text: $duplicateName)
      Button("取消", role: .cancel) {}
      Button("复制") {
        if let b = duplicateTarget {
          store.attempt { _ = try store.duplicateWorkspace(id: b.id, name: duplicateName) }
        }
      }
    } message: {
      Text("将复制全部课程与效率数据以及显示偏好到独立本机空间，不会复制同步连接或凭据。")
    }
    .sheet(item: $deleteTarget) { target in
      WorkspaceDeleteImpactSheet(
        book: target,
        impact: deleteImpact
      ) {
        if store.attempt({ try store.deleteWorkspace(id: target.id) }) {
          deleteTarget = nil
          deleteImpact = nil
        }
      }
    }
    .editorError(store)
  }

  private func badge(_ text: String, color: Color) -> some View {
    Text(text)
      .font(.caption2)
      .padding(.horizontal, 6)
      .padding(.vertical, 2)
      .background(color.opacity(0.16), in: Capsule())
      .foregroundStyle(color)
  }

  private func prepareDelete(_ book: Book) {
    do {
      deleteImpact = try store.workspaceDeletionImpact(id: book.id)
      deleteTarget = book
    } catch {
      store.message = error.localizedDescription
    }
  }
}

struct WorkspaceDeleteImpactSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let book: Book
  let impact: WorkspaceDeletionImpact?
  let onConfirm: () -> Void

  @State private var confirmUnsynced = false

  private var summary: JSON? {
    try? store.query("view", ["first": Week.key(Week.monday(.now)), "zone": TimeZone.current.identifier], workspaceId: book.id)
  }

  private var needsExtraAck: Bool {
    guard let impact else { return false }
    return impact.hasUnsyncedLocalChanges || impact.hasPendingReceipt || impact.hasActiveConflict
  }

  var body: some View {
    NavigationStack {
      Form {
        Section("删除影响清单") {
          LabeledContent("空间名称", value: book.name)
          LabeledContent("当前模式", value: book.mode)
          if let s = summary {
            LabeledContent("本地课程 / 导入来源", value: "\(s.list("entries").count) 门 / \(s.list("sources").count) 个")
            LabeledContent("待办 / 备忘 / 作业考试", value: "\(s.list("tasks").count) / \(s.list("memos").count) / \(s.list("academics").count)")
          }
          if let impact {
            LabeledContent("未同步本地修改", value: impact.hasUnsyncedLocalChanges ? "有（删除后本机副本丢失）" : "无")
              .foregroundStyle(impact.hasUnsyncedLocalChanges ? .red : .primary)
            LabeledContent("待确认上传回执", value: impact.hasPendingReceipt ? "有" : "无")
              .foregroundStyle(impact.hasPendingReceipt ? .orange : .primary)
            LabeledContent("未解决冲突", value: impact.hasActiveConflict ? "有" : "无")
              .foregroundStyle(impact.hasActiveConflict ? .red : .primary)
            LabeledContent("已保存连接绑定", value: "\(impact.savedConnectionCount) 个（仅移除本机记录）")
          }
        }
        Section("安全承诺") {
          Label(
            "删除本机课表空间绝不会删除远端 WebDAV 共享目录或协同服务器空间，其他设备的数据保持不变。",
            systemImage: "shield.checkmark.fill"
          )
          .font(.caption)
          .foregroundStyle(.green)
          if needsExtraAck {
            Toggle("我已了解存在未同步或待处理数据，仍确认删除此本机空间", isOn: $confirmUnsynced)
              .tint(.red)
          }
        }
      }
      .navigationTitle("删除课表空间")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          Button("确认删除", role: .destructive) { onConfirm() }
            .disabled(needsExtraAck && !confirmUnsynced)
        }
      }
    }
  }
}

// MARK: - Encrypted / Multi-Workspace Backup & Restore

struct BackupAndRestoreView: View {
  @EnvironmentObject var store: Store

  @State private var selectedIds = Set<UUID>()
  @State private var useEncryption = true
  @State private var password = ""
  @State private var confirmPassword = ""
  @State private var creating = false
  @State private var outputURL: URL?
  @State private var importingBackup = false
  @State private var restorePayload: (data: Data, name: String, inspection: BackupInspection)?

  private var passwordMismatch: Bool {
    useEncryption && !confirmPassword.isEmpty && password != confirmPassword
  }

  private var canCreate: Bool {
    guard !selectedIds.isEmpty, !creating else { return false }
    if useEncryption {
      return password.utf8.count >= BackupArchive.minPasswordLength && password == confirmPassword
    }
    return true
  }

  var body: some View {
    Form {
      Section {
        Label(
          "完整备份（.dpbk）保留所有课程、覆盖、多时段、学期、待办、备忘、作业考试及显示偏好；与 ICS 日历交换不同。备份绝不包含钥匙串凭据、设备令牌、Writer 身份或待发布候选。",
          systemImage: "lock.shield"
        )
        .font(.caption)
        .foregroundStyle(.secondary)
      }

      Section("选择要备份的课表空间（已选 \(selectedIds.count)/\(store.library.books.count)）") {
        HStack {
          Button("仅当前空间") { selectedIds = [store.book.id] }
          Spacer()
          Button("全选全部空间") { selectedIds = Set(store.library.books.map(\.id)) }
        }
        .buttonStyle(.borderless)
        .font(.caption)

        ForEach(store.library.books) { book in
          Button {
            if !selectedIds.insert(book.id).inserted { selectedIds.remove(book.id) }
          } label: {
            HStack {
              Image(systemName: selectedIds.contains(book.id) ? "checkmark.circle.fill" : "circle")
                .foregroundStyle(selectedIds.contains(book.id) ? Color.accentColor : .secondary)
              VStack(alignment: .leading) {
                Text(book.name).font(.subheadline.bold())
                Text("\(book.mode) · local r\(book.localRevision)").font(.caption2).foregroundStyle(.secondary)
              }
            }
          }
          .foregroundStyle(.primary)
        }
      }

      Section("备份安全选项") {
        Toggle("使用密码加密（AES-256-GCM + PBKDF2）", isOn: $useEncryption)
        if useEncryption {
          SecureField("设置备份密码（至少 6 位，建议 12 位以上）", text: $password)
          SecureField("再次输入确认密码", text: $confirmPassword)
          if passwordMismatch {
            Text("两次输入的密码不一致").font(.caption).foregroundStyle(.red)
          }
          Text("请妥善保管密码：采用系统级加密且无后门，忘记密码无法解密恢复。")
            .font(.caption2).foregroundStyle(.secondary)
        }
        Button(creating ? "正在加密打包…" : "创建并导出备份文件（.dpbk）") {
          createBackup()
        }
        .buttonStyle(.borderedProminent)
        .disabled(!canCreate)
      }

      Section("从备份文件恢复") {
        Button("选择 .dpbk 或旧版 .dormpanel 备份文件…", systemImage: "arrow.counterclockwise.circle") {
          importingBackup = true
        }
        Text("恢复前将验证校验和与数据结构，并恢复到独立的新本机空间，绝不覆盖现有课表；如需同步，恢复后请手动重新绑定连接。")
          .font(.caption2).foregroundStyle(.secondary)
      }
    }
    .navigationTitle("备份与恢复")
    .onAppear {
      if selectedIds.isEmpty { selectedIds = [store.book.id] }
    }
    .sheet(item: $outputURL) { url in ShareSheet(url: url) }
    .fileImporter(isPresented: $importingBackup, allowedContentTypes: [.data]) { result in
      switch result {
      case .success(let url):
        openBackupFile(url)
      case .failure(let e):
        store.message = e.localizedDescription
      }
    }
    .sheet(item: Binding(
      get: { restorePayload.map { IdentifiableBackup(data: $0.data, name: $0.name, inspection: $0.inspection) } },
      set: { if $0 == nil { restorePayload = nil } }
    )) { item in
      BackupRestoreSheet(data: item.data, filename: item.name, inspection: item.inspection)
    }
    .editorError(store)
  }

  private func createBackup() {
    creating = true
    let chosenBooks = store.library.books.filter { selectedIds.contains($0.id) }
    let pw = useEncryption ? password : nil
    Task {
      do {
        // Validate every selected workspace state canonically before packing
        var validatedBooks = [Book]()
        for var b in chosenBooks {
          b.state = try await store.domain.run("validate", b.state)
          validatedBooks.append(b)
        }
        let archiveData = try await Task.detached(priority: .userInitiated) {
          try BackupArchive.create(books: validatedBooks, password: pw)
        }.value
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyyMMdd-HHmm"
        let dir = URL.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appending(path: "DormPanel-Backup-\(formatter.string(from: Date())).dpbk")
        try archiveData.write(to: url, options: .completeFileProtection)
        password = ""
        confirmPassword = ""
        outputURL = url
      } catch {
        store.message = error.localizedDescription
      }
      creating = false
    }
  }

  private func openBackupFile(_ url: URL) {
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    store.attempt {
      let handle = try FileHandle(forReadingFrom: url)
      defer { try? handle.close() }
      guard let bytes = try handle.read(upToCount: BackupArchive.maxArchiveBytes + 1),
        !bytes.isEmpty, bytes.count <= BackupArchive.maxArchiveBytes
      else { throw BackupArchiveError.archiveTooLarge }
      let insp = try BackupArchive.inspect(bytes)
      restorePayload = (bytes, url.lastPathComponent, insp)
    }
  }
}

private struct IdentifiableBackup: Identifiable {
  let id = UUID()
  let data: Data
  let name: String
  let inspection: BackupInspection
}

struct BackupRestoreSheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let data: Data
  let filename: String
  let inspection: BackupInspection

  @State private var password = ""
  @State private var unlocking = false
  @State private var errorMessage: String?
  @State private var payload: BackupPayload?
  @State private var validatedStates = [Int: String]()
  @State private var summaries = [Int: String]()
  @State private var selectedIndices = Set<Int>()

  var body: some View {
    NavigationStack {
      Form {
        Section("备份文件信息") {
          LabeledContent("文件名", value: filename)
          LabeledContent(
            "格式",
            value: inspection.kind == .v2Encrypted
              ? "v2 加密备份（AES-256-GCM）"
              : inspection.kind == .v2Plain ? "v2 校验备份" : "v1 旧版备份")
          LabeledContent("包含空间数", value: "\(inspection.workspaceCount) 个")
          if let dt = inspection.createdAt {
            LabeledContent("备份时间", value: dt.formatted(date: .abbreviated, time: .shortened))
          }
        }

        if let errorMessage {
          Section("校验结果") {
            Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
              .font(.caption)
              .foregroundStyle(.red)
          }
        }

        if payload == nil {
          if inspection.kind == .v2Encrypted {
            Section("解密备份") {
              SecureField("请输入备份密码", text: $password)
              Button(unlocking ? "正在解密并校验…" : "解密并预览") {
                unlockAndValidate()
              }
              .buttonStyle(.borderedProminent)
              .disabled(password.isEmpty || unlocking)
            }
          } else if unlocking {
            HStack {
              ProgressView()
              Text("正在校验摘要与课表数据结构…").font(.caption)
            }
          }
        } else if let payload {
          Section("选择要恢复的课表空间（均恢复为独立新本机空间）") {
            ForEach(payload.workspaces) { entry in
              Button {
                if !selectedIndices.insert(entry.index).inserted {
                  selectedIndices.remove(entry.index)
                }
              } label: {
                HStack(alignment: .top, spacing: 10) {
                  Image(systemName: selectedIndices.contains(entry.index) ? "checkmark.circle.fill" : "circle")
                    .foregroundStyle(selectedIndices.contains(entry.index) ? Color.accentColor : .secondary)
                  VStack(alignment: .leading, spacing: 3) {
                    Text(entry.name).font(.headline)
                    if let s = summaries[entry.index] {
                      Text(s).font(.caption).foregroundStyle(.secondary)
                    }
                    if entry.originalModeHint != "本机" {
                      Text("原同步模式：\(entry.originalModeHint)（凭据未包含，恢复后需重新绑定）")
                        .font(.caption2).foregroundStyle(.orange)
                    }
                  }
                }
              }
              .foregroundStyle(.primary)
            }
          }

          Section {
            Label(
              "安全保障：跨设备恢复不会克隆旧 writer、设备令牌或待发布候选，现有本机课表不受影响。",
              systemImage: "checkmark.shield.fill"
            )
            .font(.caption)
            .foregroundStyle(.green)

            Button("恢复选中的 \(selectedIndices.count) 个空间") {
              performRestore(payload)
            }
            .buttonStyle(.borderedProminent)
            .disabled(selectedIndices.isEmpty)
          }
        }
      }
      .navigationTitle("恢复备份预览")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
      }
      .onAppear {
        if inspection.kind != .v2Encrypted && payload == nil {
          unlockAndValidate()
        }
      }
      .editorError(store)
    }
  }

  private func unlockAndValidate() {
    unlocking = true
    errorMessage = nil
    let raw = data
    let pw = inspection.kind == .v2Encrypted ? password : nil
    Task {
      do {
        let opened = try await Task.detached(priority: .userInitiated) {
          try BackupArchive.open(raw, password: pw)
        }.value
        var validated = [Int: String]()
        var infoMap = [Int: String]()
        for entry in opened.workspaces {
          let canonicalState = try await store.domain.run("validate", entry.stateJson)
          validated[entry.index] = canonicalState
          if let viewRaw = try? await store.domain.run(
            "view", canonicalState,
            ["first": Week.key(Week.monday(.now)), "zone": TimeZone.current.identifier]),
            let v = try? json(viewRaw)
          {
            infoMap[entry.index] =
              "\(v.list("entries").count) 门本地课 · \(v.list("sources").count) 个来源 · \(v.list("tasks").count) 待办 · \(v.list("memos").count) 备忘 · \(v.list("academics").count) 作业/考试"
          }
        }
        validatedStates = validated
        summaries = infoMap
        selectedIndices = Set(opened.workspaces.map(\.index))
        payload = opened
      } catch {
        errorMessage = error.localizedDescription
      }
      unlocking = false
    }
  }

  private func performRestore(_ payload: BackupPayload) {
    let books = BackupArchive.makeRestoredBooks(
      from: payload,
      selectedIndices: selectedIndices,
      validatedStates: validatedStates
    )
    if store.attempt({ try store.importRestoredWorkspaces(books) }) {
      store.message = "已将 \(books.count) 个空间恢复为独立本机课表。如需云端同步，请前往「同步与连接」重新绑定。"
      dismiss()
    }
  }
}
