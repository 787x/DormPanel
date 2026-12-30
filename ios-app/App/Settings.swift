import DormCore
import LocalAuthentication
import SwiftUI
import UniformTypeIdentifiers

struct SettingsPage: View {
  @EnvironmentObject var store: Store
  let data: JSON, date: Date
  @AppStorage("nav") var nav = 0
  @AppStorage("wideNav") var wideNav = 0
  @AppStorage("startHour") var startHour = 8
  @AppStorage("endHour") var endHour = 22
  @AppStorage("countdown") var countdown = true
  @AppStorage("fontSize") var fontSize = 11.0
  @AppStorage("gap") var gap = 2.0
  @AppStorage("radius") var radius = 6.0
  @AppStorage("zoom") var zoom = 1.25
  @AppStorage("labels") var labels = true
  @AppStorage("threshold") var threshold = 900.0
  @AppStorage("panel") var panel = 305.0
  @AppStorage("gridSidebar") var gridSidebar = false
  @AppStorage("wideInfo") var wideInfo = true
  @AppStorage("compactInfo") var compactInfo = false
  @AppStorage("teacher") var teacher = true
  @AppStorage("times") var times = true
  @AppStorage("lock") var lock = false
  @State var name = ""
  @State var adding = false
  @State var importing = false
  @State var file: URL?
  @State var output: URL?
  @State var selected: CourseSheet?
  var body: some View {
    Form {
      Section("课表空间") {
        Picker("当前课表", selection: Binding(get: { store.library.index }, set: { store.select($0) }))
        {
          ForEach(store.library.books.indices, id: \.self) { i in
            Text(store.library.books[i].name).tag(i)
          }
        }.disabled(store.busy)
        Button("新建独立课表", systemImage: "plus") { adding = true }.disabled(store.busy)
        NavigationLink("同步与连接", value: "同步与连接")
        Text(store.status).font(.footnote).foregroundStyle(.secondary)
      }
      Section("课程管理") {
        NavigationLink("本地课程与导入来源", value: "本地课程与导入来源")
        NavigationLink("学期与作息", value: "学期与作息")
        NavigationLink("停课与补课", value: "停课与补课")
        Button("从文件导入 ICS、CSV、XLS 或备份", systemImage: "square.and.arrow.down") { importing = true }
        Menu("导出与备份", systemImage: "square.and.arrow.up") {
          ForEach(["ics", "png", "pdf", "dormpanel"], id: \.self) { ext in
            Button(ext == "dormpanel" ? "当前课表备份（不含凭据）" : "当前周 " + ext.uppercased()) { export(ext) }
          }
        }
      }
      Section("显示") {
        Picker("紧凑窗口导航", selection: $nav) {
          Text("按窗口自动切换").tag(0)
          Text("系统原生").tag(1)
          Text("固定底栏").tag(2)
          Text("分栏导航").tag(3)
        }
        Picker("宽窗口导航", selection: $wideNav) {
          Text("自动").tag(0)
          Text("系统原生").tag(1)
          Text("固定底栏").tag(2)
          Text("分栏导航").tag(3)
        }
        Toggle("今日课程倒计时", isOn: $countdown)
        Stepper("开始 · \(startHour) 时", value: $startHour, in: 0...(endHour - 1))
        Stepper("结束 · \(endHour) 时", value: $endHour, in: (startHour + 1)...24)
        Stepper("字号 · \(Int(fontSize))", value: $fontSize, in: 9...20)
        Stepper("间距 · \(Int(gap))", value: $gap, in: 0...6)
        Stepper("圆角 · \(Int(radius))", value: $radius, in: 0...16)
        Text("纵向缩放 · \(Int(zoom*100))%")
        Slider(value: $zoom, in: 0.6...3)
        Toggle("显示节次", isOn: $labels)
        Picker(
          "每周天数",
          selection: Binding(get: { store.book.days }, set: { n in store.change { $0.days = n } })
        ) {
          Text("周末有课自动展开").tag(0)
          Text("五天").tag(5)
          Text("七天").tag(7)
        }
        Toggle(
          "按节次压缩课间",
          isOn: Binding(get: { store.book.periods }, set: { v in store.change { $0.periods = v } }))
        Toggle("显示教师", isOn: $teacher)
        Toggle("显示时间", isOn: $times)
        Picker(
          "宽窗口课表布局",
          selection: Binding(
            get: { wideInfo ? (gridSidebar ? 2 : 1) : 0 },
            set: { layout in
              wideInfo = layout != 0
              gridSidebar = layout == 2
            })
        ) {
          Text("完整课表").tag(0)
          Text("课表与信息栏").tag(1)
          Text("周次、课表与详情").tag(2)
        }
        Toggle("中等窗口右侧信息栏", isOn: $compactInfo)
        Text("宽窗口起点 · \(Int(threshold)) pt")
        Slider(value: $threshold, in: 700...1400, step: 10)
        Text("信息栏宽度 · \(Int(panel)) pt")
        Slider(value: $panel, in: 240...380, step: 5)
        Button("恢复显示默认值") {
          nav = 0
          wideNav = 0
          threshold = 900
          panel = 305
          gridSidebar = false
          wideInfo = true
          compactInfo = false
          zoom = 1.25
          gap = 2
          radius = 6
          fontSize = 11
          startHour = 8
          endHour = 22
          countdown = true
          labels = true
          teacher = true
          times = true
        }
      }
      Section("系统服务") {
        NavigationLink("通知与实时活动", value: "通知与实时活动")
        Toggle(
          "设备解锁验证",
          isOn: Binding(
            get: { lock },
            set: { value in
              Task {
                if (try? await LAContext().evaluatePolicy(
                  .deviceOwnerAuthentication, localizedReason: "更改课表应用锁")) == true
                {
                  lock = value
                  AppleServices.refresh(store)
                }
              }
            }))
        Text("启用应用锁时清除小组件和搜索快照。导出文件可能包含私人信息，请妥善保存。").font(.caption)
      }
    }.navigationTitle("我的")
      .navigationDestination(for: String.self) { route in
        switch route {
        case "同步与连接": Connections()
        case "本地课程与导入来源": CourseList(data: data, date: date)
        case "学期与作息": Terms(data: data, date: date)
        case "停课与补课": Adjustments(data: data)
        case "通知与实时活动": ReminderSettings()
        default: EmptyView()
        }
      }
      .alert("新建课表", isPresented: $adding) {
        TextField("课表名称", text: $name)
        Button("取消", role: .cancel) {}
        Button("新建") {
          if !name.isEmpty {
            store.select(nil, name: name)
            name = ""
          }
        }
      }
      .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
        switch result {
        case .success(let url): file = url
        case .failure(let e): store.message = e.localizedDescription
        }
      }
      .sheet(item: $file) { url in ImportReview(url: url) }
      .sheet(item: $output) { url in ShareSheet(url: url) }
  }
  @MainActor func export(_ ext: String) {
    store.attempt {
      let dir = URL.temporaryDirectory.appending(path: UUID().uuidString)
      try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
      let url = dir.appending(path: "DormPanel." + ext)
      let start = Week.monday(date)
      let bytes: Data
      switch ext {
      case "ics":
        let text = try store.domain.call(
          "ics", store.book.state,
          [
            "start": Week.key(start), "end": Week.key(Week.add(start, 6)),
            "zone": TimeZone.current.identifier, "includeEvents": true,
          ])
        bytes = Data(try JSONDecoder().decode(String.self, from: Data(text.utf8)).utf8)
      case "dormpanel":
        bytes = try JSONSerialization.data(
          withJSONObject: [
            "version": 1, "name": store.book.name,
            "state": try json(store.domain.call("validate", store.book.state)),
          ] as JSON)
      default:
        let size = CGSize(width: 1190, height: 1684)
        let renderer = UIGraphicsImageRenderer(size: size)
        let rows = data.list("rows")
        let img = renderer.image { ctx in
          UIColor.white.setFill()
          ctx.fill(CGRect(origin: .zero, size: size))
          func label(
            _ text: String, _ x: Double, _ y: Double, _ w: Double, _ h: Double, _ font: Double
          ) {
            (text as NSString).draw(
              in: CGRect(x: x, y: y, width: w, height: h),
              withAttributes: [
                .font: UIFont.systemFont(ofSize: font, weight: .medium),
                .foregroundColor: UIColor.black,
              ])
          }
          label(store.book.name + "   " + Week.key(start), 36, 24, 1100, 60, 34)
          for i in 0..<7 {
            let key = Week.key(Week.add(start, i))
            let x = 70 + Double(i) * 158
            label(String(key.suffix(5)), x, 96, 150, 38, 22)
            let items = rows.filter { $0.str("date") == key }
            for s in Slot.arrange(
              items.enumerated().map {
                Slot($0.offset, $0.element.num("startMinute"), $0.element.num("endMinute"))
              })
            {
              let r = items[s.id]
              let width = 156.0 / Double(s.lanes)
              let left = x + width * Double(s.lane)
              let h = Double(max(16, s.end - s.start))
              let top = 160 + Double(s.start)
              UIColor(courseTint(r["sharedRgb"] as? Int ?? palette[0], false)).setFill()
              ctx.fill(CGRect(x: left, y: top, width: width - 2, height: h - 1))
              label(
                r.str("title") + "\n" + r.str("location") + " " + clock(s.start), left + 3, top + 2,
                width - 6, h - 3, 15)
            }
          }
          for m in stride(from: 0, to: 1440, by: 60) {
            label(clock(m), 10, 160 + Double(m), 58, 20, 15)
          }
        }
        if ext == "pdf" {
          bytes = UIGraphicsPDFRenderer(bounds: CGRect(origin: .zero, size: size)).pdfData { ctx in
            ctx.beginPage()
            img.draw(at: .zero)
          }
        } else {
          guard let png = img.pngData() else { throw Failure("无法生成图片") }
          bytes = png
        }
      }
      try bytes.write(to: url, options: .completeFileProtection)
      output = url
    }
  }
}
struct ShareSheet: UIViewControllerRepresentable {
  let url: URL
  func makeUIViewController(context: Context) -> UIActivityViewController {
    let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
    vc.completionWithItemsHandler = { _, _, _, _ in try? FileManager.default.removeItem(at: url) }
    return vc
  }
  func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}
struct ImportReview: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let url: URL
  @State var args: JSON = [:]
  @State var backup: Book?
  @State var info = "正在检查文件…"
  @State var target = ""
  @State var version = ""
  @State var sources = [JSON]()
  var body: some View {
    NavigationStack {
      Form {
        Text(url.lastPathComponent)
        Text(info)
        if !args.isEmpty {
          Picker("导入方式", selection: $target) {
            Text("新增来源").tag("")
            ForEach(sources.indices, id: \.self) { i in
              Text("替换 " + sources[i].str("displayName")).tag(sources[i].str("id"))
            }
          }
        }
        Button("确认导入") {
          store.attempt {
            guard version == store.book.state else { throw Failure("课表已更新，请重新预览") }
            if let backup {
              var lib = store.library
              lib.index = lib.books.count
              lib.books.append(backup)
              try store.persist(lib)
              dismiss()
            } else {
              if !target.isEmpty { args["target"] = target }
              if store.edit("import", args) { dismiss() }
            }
          }
        }.disabled((args.isEmpty && backup == nil) || store.busy)
      }.navigationTitle("导入预览").toolbar { Button("取消") { dismiss() } }.editorError(store)
        .task {
          let access = url.startAccessingSecurityScopedResource()
          defer { if access { url.stopAccessingSecurityScopedResource() } }
          do {
            version = store.book.state
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            guard let bytes = try handle.read(upToCount: 32 * 1024 * 1024 + 1),
              bytes.count <= 32 * 1024 * 1024
            else { throw Failure("文件为空或过大") }
            if url.pathExtension == "dormpanel" {
              let object = try json(String(decoding: bytes, as: UTF8.self))
              guard object.num("version") == 1, let state = object["state"] as? JSON,
                state["entries"] != nil
              else { throw Failure("备份格式无效") }
              backup = Book(
                name: object.str("name") + " · 恢复",
                state: try store.domain.call("validate", encode(state)))
              info = "恢复到独立的新课表，保留现有课表"
            } else {
              let input: JSON = [
                "bytes": bytes.base64EncodedString(), "name": url.lastPathComponent,
              ]
              let count = try store.domain.call("preview", version, input)
              info = "共 \(count) 条课程，将导入「\(store.book.name)」"
              sources = try json(version).list("sources")
              args = input
            }
          } catch { info = error.localizedDescription }
        }
    }
  }
}
struct CourseList: View {
  @EnvironmentObject var store: Store
  let data: JSON, date: Date
  @State var selected: CourseSheet?
  @State var source = ""
  var body: some View {
    List {
      Section("本地课程") {
        ForEach(data.list("entries").indices, id: \.self) { i in
          let e = data.list("entries")[i]
          Button(e.str("title")) {
            var r = data.list("rows").first { $0.str("seriesId") == e.str("id") } ?? e
            r["seriesId"] = e["id"]
            if r["date"] == nil {
              r["date"] = Week.key(Week.add(Week.monday(date), e.num("day") - 1))
              r["anchorDate"] = r["date"]
            }
            selected = CourseSheet(row: r, edit: true)
          }
        }
      }
      Section("导入来源") {
        ForEach(data.list("sources").indices, id: \.self) { i in
          let r = data.list("sources")[i]
          LabeledContent(r.str("displayName"), value: String(r.num("occurrenceCount")))
            .swipeActions { Button("删除", role: .destructive) { source = r.str("id") } }
        }
      }
    }.navigationTitle("课程管理")
      .confirmationDialog(
        "删除该来源的所有课程？",
        isPresented: Binding(get: { !source.isEmpty }, set: { if !$0 { source = "" } })
      ) { Button("删除", role: .destructive) { store.edit("deleteSource", ["id": source]) } }
      .sheet(item: $selected) { item in NavigationStack { CourseModal(item: item) } }
  }
}
struct Terms: View {
  @EnvironmentObject var store: Store
  let data: JSON, date: Date
  @State var name = ""
  @State var first = Date.now
  @State var effective = Date.now
  @State var periods =
    "08:00-08:45\n08:55-09:40\n10:00-10:45\n10:55-11:40\n14:00-14:45\n14:55-15:40\n16:00-16:45\n16:55-17:40"
  var body: some View {
    Form {
      Section("选择已有学期") {
        ForEach(data.list("profiles").indices, id: \.self) { i in
          let p = data.list("profiles")[i]
          ForEach(p.list("phases").indices, id: \.self) { j in
            let ph = p.list("phases")[j]
            Button(p.str("termKey") + " · " + ph.str("effectiveFrom")) {
              name = p.str("termKey")
              first = Week.date(p.str("week1Monday")) ?? date
              effective = Week.date(ph.str("effectiveFrom")) ?? first
              periods = ph.list("periods").map { $0.str("start") + "-" + $0.str("end") }.joined(
                separator: "\n")
            }
          }
        }
      }
      Section("新增或更新") {
        TextField("学期标识", text: $name)
        DatePicker("第一周所在日期", selection: $first, displayedComponents: .date)
        DatePicker("作息生效日期", selection: $effective, displayedComponents: .date)
        Text("每行一个节次，按先后顺序填写").font(.caption)
        TextEditor(text: $periods).font(.body.monospaced()).frame(minHeight: 200)
        Button("保存并使用") {
          let key = Week.key(Week.monday(first))
          let p = data.list("profiles").first { $0.str("termKey") == name }
          let start = p == nil ? key : Week.key(effective)
          var phases = p?.list("phases").filter { $0.str("effectiveFrom") != start } ?? []
          let rows = periods.split(separator: "\n").enumerated().map { i, v -> JSON in
            let pair = v.split(separator: "-")
            return [
              "periodNumber": i + 1, "start": String(pair.first ?? ""),
              "end": String(pair.last ?? ""),
            ]
          }
          phases.append(["effectiveFrom": start, "periods": rows])
          if store.edit(
            "profile",
            [
              "termKey": name, "week1Monday": key, "phases": phases,
              "timezone": p?.str("timezone") ?? TimeZone.current.identifier,
            ])
          {
            store.change { $0.term = name }
          }
        }.disabled(name.isEmpty)
      }
    }.navigationTitle("学期与作息").onAppear {
      first = date
      effective = Week.monday(date)
    }
  }
}
struct Adjustments: View {
  @EnvironmentObject var store: Store
  let data: JSON
  @State var date = Date.now
  @State var day = 0
  var body: some View {
    Form {
      DatePicker("调整日期", selection: $date, displayedComponents: .date)
      Picker("安排", selection: $day) {
        Text("停课").tag(0)
        ForEach(1...7, id: \.self) { n in Text("按周" + String(Array("一二三四五六日")[n - 1]) + "补课").tag(n)
        }
      }
      Button("保存") {
        store.edit(
          "adjust", ["date": Week.key(date), "mode": day == 0 ? "none" : "weekday", "weekday": day])
      }
      ForEach(data.list("adjustments").indices, id: \.self) { i in
        let r = data.list("adjustments")[i]
        LabeledContent(
          r.str("date"), value: r.str("mode") == "none" ? "停课" : "按星期 \(r.num("weekday"))"
        )
        .swipeActions {
          Button("重置", role: .destructive) { store.edit("resetDay", ["date": r.str("date")]) }
        }
      }
    }.navigationTitle("停课与补课")
  }
}
