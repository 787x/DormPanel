import DormCore
import SwiftUI

let palette = [
  0x0040ff, 0xbfff00, 0xff0040, 0x4000ff, 0xffbf00, 0x00ffff, 0xff4000, 0x59acff, 0x802d2d,
  0x2d806b, 0x806000, 0x00ff80, 0xff00ff, 0x00ff00, 0x008000, 0xbf43bf,
]
func courseTint(_ rgb: Int, _ dark: Bool? = nil) -> Color {
  func channel(_ shift: Int) -> Double {
    let c = Double(rgb >> shift & 255)
    guard let dark else { return c / 255 }
    return floor(dark ? c * 0.33 + 14 : c * 0.32 + 255 * 0.68) / 255
  }
  return Color(red: channel(16), green: channel(8), blue: channel(0))
}
func clock(_ minute: Int) -> String { String(format: "%02d:%02d", minute / 60, minute % 60) }
func minute(_ s: String) -> Int {
  let p = s.split(separator: ":").compactMap { Int($0) }
  return p.count >= 2 ? p[0] * 60 + p[1] : 0
}
struct CourseSheet: Identifiable {
  let id = UUID()
  var row: JSON
  var edit = false
}
struct Timetable: View {
  @EnvironmentObject var store: Store
  @Environment(\.colorScheme) var theme
  @AppStorage("threshold") var threshold = 900.0
  @AppStorage("panel") var panel = 305.0
  @AppStorage("gridSidebar") var gridSidebar = false
  @AppStorage("wideInfo") var wideInfo = true
  @AppStorage("compactInfo") var compactInfo = false
  @GestureState var scale = 1.0
  @SceneStorage("day") var day = false
  @SceneStorage("scrollMinute") var scrollMinute = -1
  var teacher: Bool { store.book.displayPrefs.teacher }
  var times: Bool { store.book.displayPrefs.times }
  var zoom: Double { store.book.displayPrefs.zoom }
  var startHour: Int { store.book.displayPrefs.startHour }
  var endHour: Int { store.book.displayPrefs.endHour }
  var countdown: Bool { store.book.displayPrefs.countdown }
  var fontSize: Double { store.book.displayPrefs.fontSize }
  var gap: Double { store.book.displayPrefs.gap }
  var radius: Double { store.book.displayPrefs.radius }
  var labels: Bool { store.book.displayPrefs.labels }
  @ScaledMetric var factor: Double = 1.0
  @Environment(\.colorSchemeContrast) var contrast
  @State var position = ScrollPosition(edge: .top)
  @State var overlaps = [JSON]()
  @State var onboarding = false
  @State var todayData: JSON = [:]
  @State var todayKey = ""
  @State var now = Date.now
  var pieces: [JSON] { data.list("segments") }
  func original(_ piece: JSON) -> JSON { rows[piece.num("index")] }
  func cancelled(_ d: Date, _ source: JSON) -> Bool {
    source.list("adjustments").contains {
      $0.str("date") == Week.key(d) && $0.str("mode") == "none"
    }
  }
  var today: JSON { Week.monday(now) == first ? data : todayData }
  func refreshToday() {
    todayKey = Week.key(now)
    if Week.monday(now) != first { todayData = (try? store.view(now)) ?? [:] }
  }
  var statusLine: some View {
    let list = today.list("rows")
    let intervals = list.map { r in
      DateInterval(
        start: Date(timeIntervalSince1970: Double(r.num("start")) / 1000),
        end: Date(timeIntervalSince1970: Double(r.num("end")) / 1000))
    }
    let status = CourseStatus(intervals, zone: .current, now: now, cancelled: cancelled(now, today))
    let names = (status.current.isEmpty ? status.next : status.current).map {
      list[$0].str("title")
    }
    return HStack {
      Text(status.phase.rawValue).bold()
      if !names.isEmpty {
        Text(names.joined(separator: "、")).lineLimit(1)
        Text("· \(max(1,Int(ceil(status.change.timeIntervalSince(now)/60)))) 分钟")
      }
    }.font(.caption).accessibilityElement(children: .combine)
  }
  @State var showDate = false
  @Binding var selection: CourseSheet?
  @State var detail: CourseSheet?
  let data: JSON
  @Binding var stamp: Double
  var date: Date { Date(timeIntervalSince1970: stamp) }
  var first: Date { Week.monday(date) }
  var rows: [JSON] { data.list("rows") }
  var profile: JSON? {
    let profiles = data.list("profiles")
    return profiles.filter { $0.str("week1Monday") <= Week.key(first) }.max {
      if $0.str("week1Monday") == $1.str("week1Monday") {
        return $1.str("termKey") == store.book.term && $0.str("termKey") != store.book.term
      }
      return $0.str("week1Monday") < $1.str("week1Monday")
    }
  }
  var title: String {
    guard let d = Week.date(profile?.str("week1Monday") ?? "") else {
      return first.formatted(.dateTime.year().month())
    }
    let week = (Week.calendar.dateComponents([.day], from: d, to: first).day ?? 0) / 7 + 1
    return week > 0 ? "第 \(week) 周" : first.formatted(.dateTime.month().day())
  }
  var days: Int {
    Week.count(
      mode: store.book.days,
      weekend: pieces.contains { $0.str("date") >= Week.key(Week.add(first, 5)) })
  }
  func periods(_ date: Date) -> [JSON] {
    profile?.list("phases").filter { $0.str("effectiveFrom") <= Week.key(date) }.max {
      $0.str("effectiveFrom") < $1.str("effectiveFrom")
    }?.list("periods") ?? []
  }
  func axis(_ dates: [Date]) -> DormCore.Axis {
    guard store.book.periods, let p = profile, p.str("timezone") == TimeZone.current.identifier
    else { return DormCore.Axis([]) }
    let all = dates.map { periods($0) }
    guard let base = all.first, !base.isEmpty else { return DormCore.Axis([]) }
    for rows in all {
      guard rows.count == base.count else { return DormCore.Axis([]) }
      for (a, b) in zip(rows, base) {
        if a.num("periodNumber") != b.num("periodNumber") || a.str("start") != b.str("start")
          || a.str("end") != b.str("end")
        {
          return DormCore.Axis([])
        }
      }
    }
    let ranges = base.compactMap { row -> Range<Int>? in
      let start = minute(row.str("start"))
      let end = minute(row.str("end"))
      return end > start ? start..<end : nil
    }
    return DormCore.Axis(ranges.count == base.count ? ranges : [])
  }
  private var layout: some View {
    GeometryReader { g in
      let width = Double(g.size.width)
      let info = GridLayout.showsPanel(
        width: width, height: Double(g.size.height),
        panel: panel, scale: max(1, factor), threshold: threshold, compact: compactInfo,
        wide: wideInfo)
      let sidebar = info && gridSidebar && width >= max(1200.0, threshold + 240.0)
      let gridWidth: Double = width - (info ? panel + 1 : 0) - (sidebar ? 221 : 0)
      HStack(spacing: 0) {
        if sidebar {
          weekSidebar.frame(width: 220)
          Divider()
        }
        VStack(spacing: 5) {
          controls
          if countdown { statusLine }
          if rows.isEmpty && store.book.state == "{}" {
            Button("开始使用 · 新建、导入或连接", action: { onboarding = true })
          }
          if day {
            agenda(date, info).simultaneousGesture(
              DragGesture(minimumDistance: 45).onEnded { v in
                if abs(v.translation.width) > max(70, abs(v.translation.height) * 2) {
                  shift(v.translation.width < 0 ? 1 : -1)
                }
              })
          } else {
            week(max(260.0, gridWidth), info)
          }
        }
        if info {
          Divider()
          VStack {
            if let selected = detail {
              CourseDetail(row: selected.row) {
                selection = CourseSheet(row: selected.row, edit: true)
              }
              Button("返回今日安排") { detail = nil }
            } else {
              Text("今日安排").font(.headline)
              agenda(now, true, sidebar: true)
            }
          }.frame(width: panel)
        }
      }
    }
  }
  private func updateClock() async {
    while !Task.isCancelled {
      let next = (floor(Date.now.timeIntervalSince1970 / 60) + 1) * 60
      do {
        try await Task.sleep(for: .seconds(max(0.1, next - Date.now.timeIntervalSince1970)))
      } catch { return }
      now = .now
      if Week.key(now) != todayKey { refreshToday() }
    }
  }
  private var schedule: some View {
    layout
      .task { await updateClock() }
      .onAppear {
        now = .now
        refreshToday()
      }
      .onChange(of: stamp) {
        refreshToday()
        detail = nil
      }
      .sheet(isPresented: $onboarding) { Welcome() }
      .confirmationDialog(
        "同一时段的课程",
        isPresented: Binding(get: { !overlaps.isEmpty }, set: { if !$0 { overlaps = [] } })
      ) {
        ForEach(overlaps.indices, id: \.self) { i in
          let r = overlaps[i]
          Button(r.str("title") + " · " + clock(r.num("startMinute"))) {
            selection = CourseSheet(row: r)
          }
        }
      }
  }
  var body: some View {
    schedule
      .navigationTitle(store.book.name).navigationBarTitleDisplayMode(.inline)
      .toolbar(content: makeToolbar)
      .sheet(isPresented: $showDate) {
        DatePicker(
          "跳转日期",
          selection: Binding(
            get: { date },
            set: {
              stamp = $0.timeIntervalSince1970
              showDate = false
            }), displayedComponents: .date
        )
        .datePickerStyle(.graphical).padding().presentationDetents([.medium, .large])
      }
      .onChange(of: store.book.state) {
        detail = nil
        refreshToday()
      }
  }
  @ToolbarContentBuilder
  private func makeToolbar() -> some ToolbarContent {
    ToolbarItem(placement: .principal) {
      Menu(store.book.name + " ▾") {
        ForEach(store.library.books.indices, id: \.self) { i in
          Button(store.library.books[i].name) { store.select(i) }
        }
        Button("新建或导入") { onboarding = true }
      }.disabled(store.busy)
    }
    ToolbarItem(placement: .topBarLeading) {
      Menu {
        Button(day ? "周视图" : "日视图") { day.toggle() }
        Picker(
          "显示天数",
          selection: Binding(get: { store.book.days }, set: { v in store.change { $0.days = v } })
        ) {
          Text("周末有课显示七天").tag(0)
          Text("五天").tag(5)
          Text("七天").tag(7)
        }
        Button(store.book.periods ? "按实际时间" : "按节次") { store.change { $0.periods.toggle() } }
        if !data.list("profiles").isEmpty {
          Menu("跳转学期") {
            ForEach(data.list("profiles").indices, id: \.self) { i in
              let term = data.list("profiles")[i]
              if let monday = Week.date(term.str("week1Monday")) {
                Button(term.str("termKey")) {
                  stamp = monday.timeIntervalSince1970
                }
              }
            }
          }
        }
        if let start = Week.date(profile?.str("week1Monday") ?? "") {
          Menu("选择教学周") {
            ForEach(1...30, id: \.self) { n in
              Button("第 \(n) 周") { stamp = Week.add(start, (n - 1) * 7).timeIntervalSince1970 }
            }
          }
        }
        Button("立即同步") { Task { await store.sync() } }
      } label: {
        Image(systemName: "calendar.day.timeline.left")
      }
    }
    ToolbarItemGroup(placement: .topBarTrailing) {
      Button("今天") {
        scrollMinute = -1
        stamp = Date.now.timeIntervalSince1970
        if days == 5 && Week.key(.now) >= Week.key(Week.add(Week.monday(.now), 5)) { day = true }
      }
      Button("新增", systemImage: "plus") {
        selection = CourseSheet(row: ["date": Week.key(date)], edit: true)
      }
    }
  }

  var weekSidebar: some View {
    List {
      Section("跳转日期") {
        DatePicker(
          "日期", selection: Binding(get: { date }, set: { stamp = $0.timeIntervalSince1970 }),
          displayedComponents: .date
        ).labelsHidden()
      }
      if let d = Week.date(profile?.str("week1Monday") ?? "") {
        Section("教学周") {
          ForEach(1...30, id: \.self) { n in
            let monday = Week.add(d, (n - 1) * 7)
            Button {
              stamp = monday.timeIntervalSince1970
            } label: {
              HStack {
                Text("第 \(n) 周")
                Spacer()
                Text(monday.formatted(.dateTime.month().day())).font(.caption)
                if first == monday { Image(systemName: "checkmark") }
              }
            }
          }
        }
      } else {
        Section("附近周次") {
          ForEach(-4...4, id: \.self) { n in
            let monday = Week.add(Week.monday(now), n * 7)
            Button(Week.key(monday)) { stamp = monday.timeIntervalSince1970 }
          }
        }
      }
    }.listStyle(.sidebar)
  }
  var controls: some View {
    HStack {
      Button("上一个", systemImage: "chevron.left") { shift(-1) }.labelStyle(.iconOnly).frame(
        width: 44, height: 44
      ).keyboardShortcut(.leftArrow, modifiers: .command)
      Spacer()
      Button {
        showDate = true
      } label: {
        VStack(spacing: 1) {
          Text(day ? date.formatted(.dateTime.weekday().month().day()) : title).font(.headline)
          Text(Week.key(first) + " – " + Week.key(Week.add(first, 6))).font(.caption2)
            .foregroundStyle(.secondary)
        }
      }
      Spacer()
      Button("下一个", systemImage: "chevron.right") { shift(1) }.labelStyle(.iconOnly).frame(
        width: 44, height: 44
      ).keyboardShortcut(.rightArrow, modifiers: .command)
    }.padding(.horizontal, 8)
  }
  func shift(_ n: Int) {
    stamp = Week.add(date, n * (day ? 1 : 7)).timeIntervalSince1970
    detail = nil
  }
  func agenda(_ d: Date, _ info: Bool, sidebar: Bool = false) -> some View {
    let source = sidebar ? today : data
    let all = source.list("rows")
    let items = source.list("segments").filter { $0.str("date") == Week.key(d) }.map {
      all[$0.num("index")]
    }
    let tasks = source.list("tasks").filter {
      ($0["due"] as? JSON)?.str("date") == Week.key(d) && $0["completed"] as? Bool != true
    }
    let dayStartMs = Week.calendar.startOfDay(for: d).timeIntervalSince1970 * 1000
    let dayEndMs = Week.add(Week.calendar.startOfDay(for: d), 1).timeIntervalSince1970 * 1000
    let dayEvents = source.list("events").filter {
      Double($0.num("start")) < dayEndMs && Double($0.num("end")) > dayStartMs
    }
    return List {
      if sidebar {
        if let next = items.first(where: {
          Double($0.num("start")) > now.timeIntervalSince1970 * 1000
        }) {
          Text("下一节 · " + clock(next.num("startMinute")) + " " + next.str("title")).bold()
        }
        Section("今日待办") {
          if tasks.isEmpty { Text("暂无待办").foregroundStyle(.secondary) }
          ForEach(tasks.indices, id: \.self) { i in Text(tasks[i].str("text")) }
        }
      }
      if !dayEvents.isEmpty {
        Section("日历事件") {
          ForEach(dayEvents.indices, id: \.self) { i in
            let ev = dayEvents[i]
            let s = Date(timeIntervalSince1970: Double(ev.num("start")) / 1000)
            let e = Date(timeIntervalSince1970: Double(ev.num("end")) / 1000)
            VStack(alignment: .leading, spacing: 2) {
              Text(ev.str("title")).font(.subheadline.bold())
              Text("\(s.formatted(date: .omitted, time: .shortened)) – \(e.formatted(date: .omitted, time: .shortened))")
                .font(.caption).foregroundStyle(.secondary)
              if !ev.str("note").isEmpty {
                Text(ev.str("note")).font(.caption2).foregroundStyle(.secondary).lineLimit(2)
              }
            }
          }
        }
      }
      if items.isEmpty && dayEvents.isEmpty {
        ContentUnavailableView(cancelled(d, source) ? "当天停课" : "当天没有课程", systemImage: "sun.max")
      }
      ForEach(items.indices, id: \.self) { i in
        let r = items[i]
        Button {
          if info { detail = CourseSheet(row: r) } else { selection = CourseSheet(row: r) }
        } label: {
          VStack(alignment: .leading) {
            Text(r.str("title")).font(.headline)
            Text(
              clock(r.num("startMinute")) + " – " + clock(r.num("endMinute")) + "  "
                + r.str("location")
            ).font(.subheadline)
            Text(r.str("teacher")).font(.caption).foregroundStyle(.secondary)
          }
        }
      }
    }.listStyle(.plain).refreshable { await store.sync() }
  }
  func week(_ width: Double, _ info: Bool) -> some View {
    let dates = (0..<days).map { Week.add(first, $0) }
    let axis = axis(dates)
    let start = min(
      startHour * 60, (pieces.map { $0.num("startMinute") }.min() ?? startHour * 60) / 60 * 60)
    let end = max(endHour * 60, pieces.map { $0.num("endMinute") }.max() ?? endHour * 60)
    let unit = max(0.6, min(3, zoom * scale))
    let y: (Int) -> Double = { (axis.y($0) - axis.y(start)) * unit }
    let w = max(44 * max(1, factor), (width - 38) / Double(days))
    return VStack(spacing: 0) {
      if store.book.periods && axis.periods.isEmpty {
        Text(fallbackReason + "，按实际时间显示").font(.caption2).foregroundStyle(.secondary)
      }
      ScrollView(.horizontal) {
        VStack(spacing: 0) {
          HStack(spacing: 0) {
            Text(first.formatted(.dateTime.month(.twoDigits))).font(.caption).frame(width: 36)
            ForEach(dates, id: \.self) { d in
              Button {
                stamp = d.timeIntervalSince1970
                day = true
              } label: {
                VStack(spacing: 2) {
                  Text(d.formatted(.dateTime.weekday(.abbreviated))).font(.caption2)
                  Text(cancelled(d, data) ? "停课" : d.formatted(.dateTime.day())).font(
                    .subheadline.bold())
                }.frame(width: w, height: 46)
                  .background(
                    Week.calendar.isDateInToday(d) ? Color.accentColor.opacity(0.16) : .clear,
                    in: RoundedRectangle(cornerRadius: 10))
              }
            }
          }
          ScrollView {
            ZStack(alignment: .topLeading) {
              ForEach(
                axis.periods.isEmpty
                  ? Array(stride(from: start, to: end, by: 60))
                  : axis.periods.map(\.lowerBound).filter { $0 >= start && $0 < end },
                id: \.self
              ) { m in
                HStack(spacing: 0) {
                  Text(axisLabel(m, axis)).multilineTextAlignment(.center).font(
                    .system(size: 10).monospacedDigit()
                  ).frame(width: 36)
                  Rectangle().fill(.secondary.opacity(0.18)).frame(height: 0.6)
                }.offset(y: y(m))
              }
              ForEach(dates.indices, id: \.self) { i in
                column(dates[i], w, y, info) { axis.minute(at: axis.y(start) + $0 / unit) }.frame(
                  width: w, height: y(end), alignment: .topLeading
                )
                .offset(x: 36 + Double(i) * w)
              }
              TimelineView(.everyMinute) { context in
                let c = Week.calendar.dateComponents([.hour, .minute], from: context.date)
                let m = (c.hour ?? 0) * 60 + (c.minute ?? 0)
                if let i = dates.firstIndex(where: { Week.calendar.isDateInToday($0) }), m >= start,
                  m <= end
                {
                  Capsule().fill(.red).frame(width: w, height: 2).offset(
                    x: 36 + Double(i) * w, y: y(m)
                  ).allowsHitTesting(false)
                }
              }
            }.frame(width: w * Double(days) + 36, height: y(end) + 25, alignment: .topLeading)
          }
          .scrollPosition($position)
          .onScrollGeometryChange(for: Int.self) { geometry in
            axis.minute(at: axis.y(start) + max(0, geometry.contentOffset.y) / unit)
          } action: { _, value in
            if position.isPositionedByUser { scrollMinute = value }
          }
          .onAppear { locate(start, end, y) }
          .onChange(of: stamp) { if scrollMinute < 0 { locate(start, end, y) } }
          .refreshable { await store.sync() }
        }
      }
      .simultaneousGesture(
        MagnifyGesture().updating($scale) { v, s, _ in s = v.magnification }.onEnded { value in
          store.updateDisplayPrefs { $0.zoom = max(0.6, min(3, $0.zoom * value.magnification)) }
        }
      )
      .simultaneousGesture(
        DragGesture(minimumDistance: 45).onEnded { v in
          if w * Double(days) + 36 <= width
            && abs(v.translation.width) > max(70, abs(v.translation.height) * 2)
          {
            shift(v.translation.width < 0 ? 1 : -1)
          }
        })
    }
  }
  func locate(_ start: Int, _ end: Int, _ y: (Int) -> Double) {
    let c = Week.calendar.dateComponents([.hour, .minute], from: .now)
    let minute = (c.hour ?? 0) * 60 + (c.minute ?? 0)
    let target =
      store.preview && scrollMinute < 0
      ? start
      : scrollMinute >= 0 ? scrollMinute : (Week.monday(.now) == first ? minute - 45 : start)
    position.scrollTo(y: y(max(start, min(end, target))))
  }
  var fallbackReason: String {
    guard let p = profile else { return "未设置学期" }
    if p.str("timezone") != TimeZone.current.identifier { return "时区不同" }
    return "作息缺失、节次重叠或各日不一致"
  }
  func axisLabel(_ minute: Int, _ axis: DormCore.Axis) -> String {
    guard let i = axis.periods.firstIndex(where: { $0.lowerBound == minute }) else {
      return clock(minute)
    }
    let number = periods(first)[i].num("periodNumber")
    return "第\(number)节\n" + clock(minute) + "\n" + clock(axis.periods[i].upperBound)
  }
  func column(
    _ date: Date, _ width: Double, _ y: @escaping (Int) -> Double, _ info: Bool,
    _ inverse: @escaping (Double) -> Int
  )
    -> some View
  {
    let items = pieces.filter { $0.str("date") == Week.key(date) }
    let slots = Slot.arrange(
      items.enumerated().map { index, r in
        let a = r.num("startMinute")
        let b = r.num("endMinute")
        return Slot(index, a, b > a ? b : 1440)
      })
    return ZStack(alignment: .topLeading) {
      Rectangle().fill(
        Week.calendar.isDateInToday(date) ? Color.accentColor.opacity(0.035) : Color.clear
      )
      .contentShape(Rectangle())
      .simultaneousGesture(
        LongPressGesture().sequenced(before: DragGesture(minimumDistance: 0)).onEnded { value in
          guard case .second(true, let drag?) = value else { return }
          let m = min(1438, inverse(drag.startLocation.y))
          selection = CourseSheet(
            row: ["date": Week.key(date), "startMinute": m, "endMinute": min(1439, m + 45)],
            edit: true)
        })
      ForEach(slots) { s in
        let r = original(items[s.id])
        let w = width / Double(s.lanes)
        let h = max(15, y(s.end) - y(s.start) - gap)
        Button {
          if s.lanes > 1 && w < 44 {
            overlaps = slots.filter { $0.start < s.end && $0.end > s.start }.map {
              original(items[$0.id])
            }
          } else if info {
            detail = CourseSheet(row: r)
          } else {
            selection = CourseSheet(row: r)
          }
        } label: {
          card(r, max(8, w - gap), h)
        }
        .buttonStyle(.plain)
        .contextMenu { Button("编辑课程") { selection = CourseSheet(row: r, edit: true) } }
        .offset(x: Double(s.lane) * w + gap / 2, y: y(s.start))
      }
    }
  }
  func card(_ r: JSON, _ w: Double, _ h: Double) -> some View {
    let rgb =
      r["sharedRgb"] as? Int
      ?? palette[r.num("paletteIndex")]
    return VStack(alignment: .leading, spacing: 2) {
      Text(courseMark(r) + r.str("title")).font(
        .system(size: factor * (fontSize + (w < 60 ? 0 : 2)), weight: .semibold)
      ).lineLimit(
        h > 76 ? 3 : 2)
      if h > 38 { Text(r.str("location")).lineLimit(2) }
      if labels && h > 110 && !r.str("periodLabel").isEmpty {
        Text(r.str("periodLabel")).lineLimit(1)
      }
      if h > 80 && teacher { Text(r.str("teacher")).lineLimit(1) }
      if h > 90 && w > 74 && times {
        Text(clock(r.num("startMinute")) + "–" + clock(r.num("endMinute"))).minimumScaleFactor(0.7)
          .lineLimit(1)
      }
    }.font(.system(size: fontSize * factor)).foregroundStyle(
      theme == .dark ? Color(white: 0.96) : Color(red: 0.11, green: 0.14, blue: 0.165)
    )
    .padding(3).frame(width: w, height: h, alignment: .topLeading)
    .background(courseTint(rgb, theme == .dark)).clipShape(RoundedRectangle(cornerRadius: radius))
    .overlay {
      if contrast == .increased { RoundedRectangle(cornerRadius: radius).stroke(.primary) }
    }
    .accessibilityLabel(
      courseMark(r) + r.str("title") + " " + r.str("location") + " " + clock(r.num("startMinute"))
        + " 至 " + clock(r.num("endMinute")))
  }
}
