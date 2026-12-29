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
  @AppStorage("wideInfo") var wideInfo = true
  @AppStorage("compactInfo") var compactInfo = false
  @AppStorage("teacher") var teacher = true
  @AppStorage("times") var times = true
  @AppStorage("zoom") var zoom = 1.25
  @GestureState var scale = 1.0
  @State var day = false
  @State var showDate = false
  @State var selection: CourseSheet?
  @State var detail: CourseSheet?
  let data: JSON
  @Binding var stamp: Double
  var date: Date { Date(timeIntervalSince1970: stamp) }
  var first: Date { Week.monday(date) }
  var rows: [JSON] { data.list("rows") }
  var profile: JSON? {
    let profiles = data.list("profiles")
    return profiles.first { $0.str("termKey") == store.book.term }
      ?? profiles.filter { $0.str("week1Monday") <= Week.key(first) }.max {
        $0.str("week1Monday") < $1.str("week1Monday")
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
      weekend: rows.contains { $0.str("date") >= Week.key(Week.add(first, 5)) })
  }
  func axis(_ dates: [Date]) -> DormCore.Axis {
    guard store.book.periods, let p = profile, p.str("timezone") == TimeZone.current.identifier
    else { return DormCore.Axis([]) }
    let all = dates.map { date in
      p.list("phases").filter { $0.str("effectiveFrom") <= Week.key(date) }.max {
        $0.str("effectiveFrom") < $1.str("effectiveFrom")
      }?.list("periods").compactMap { row -> Range<Int>? in
        let a = minute(row.str("start"))
        let b = minute(row.str("end"))
        return b > a ? a..<b : nil
      } ?? []
    }
    return DormCore.Axis(all.allSatisfy { $0 == all.first } ? all.first ?? [] : [])
  }
  var body: some View {
    GeometryReader { g in
      let info = g.size.width > 650 && (g.size.width >= threshold ? wideInfo : compactInfo)
      HStack(spacing: 0) {
        VStack(spacing: 5) {
          controls
          if day { agenda(date) } else { week(max(260, g.size.width - (info ? panel : 0)), info) }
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
              agenda(.now)
            }
          }.frame(width: panel)
        }
      }
    }
    .navigationTitle(store.book.name).navigationBarTitleDisplayMode(.inline)
    .toolbar {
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
          Button("立即同步") { Task { await store.sync() } }
        } label: {
          Image(systemName: "calendar.day.timeline.left")
        }
      }
      ToolbarItemGroup(placement: .topBarTrailing) {
        Button("今天") {
          stamp = Date.now.timeIntervalSince1970
          if days == 5 && Week.key(.now) >= Week.key(Week.add(Week.monday(.now), 5)) { day = true }
        }
        Button("新增", systemImage: "plus") {
          selection = CourseSheet(row: ["date": Week.key(date)], edit: true)
        }
      }
    }
    .sheet(item: $selection) { s in
      NavigationStack { CourseModal(item: s) }
    }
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
    .onChange(of: store.book.state) { detail = nil }
  }
  var controls: some View {
    HStack {
      Button("上一个", systemImage: "chevron.left") { shift(-1) }.labelStyle(.iconOnly).frame(
        width: 44, height: 44)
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
        width: 44, height: 44)
    }.padding(.horizontal, 8)
  }
  func shift(_ n: Int) {
    stamp = Week.add(date, n * (day ? 1 : 7)).timeIntervalSince1970
    detail = nil
  }
  func agenda(_ d: Date) -> some View {
    let items = (Week.monday(d) == first ? rows : (try? store.view(d).list("rows")) ?? []).filter {
      $0.str("date") == Week.key(d)
    }
    return List {
      if items.isEmpty { ContentUnavailableView("当天没有课程", systemImage: "sun.max") }
      ForEach(items.indices, id: \.self) { i in
        let r = items[i]
        Button {
          selection = CourseSheet(row: r)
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
    let start = min(480, (rows.map { $0.num("startMinute") }.min() ?? 480) / 60 * 60)
    let end = max(1320, rows.map { $0.num("endMinute") }.max() ?? 1320)
    let unit = max(0.6, min(3, zoom * scale))
    let y: (Int) -> Double = { (axis.y($0) - axis.y(start)) * unit }
    let w = max(44, (width - 38) / Double(days))
    return VStack(spacing: 0) {
      if store.book.periods && axis.periods.isEmpty {
        Text("本周作息不统一或未设置，按实际时间显示").font(.caption2).foregroundStyle(.secondary)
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
                  Text(d.formatted(.dateTime.day())).font(.subheadline.bold())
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
                  ? Array(stride(from: start, to: end, by: 60)) : axis.periods.map(\.lowerBound),
                id: \.self
              ) { m in
                HStack(spacing: 0) {
                  Text(clock(m)).font(.system(size: 10).monospacedDigit()).frame(width: 36)
                  Rectangle().fill(.secondary.opacity(0.18)).frame(height: 0.6)
                }.offset(y: y(m))
              }
              ForEach(dates.indices, id: \.self) { i in
                column(dates[i], w, y, info).frame(width: w, height: y(end), alignment: .topLeading)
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
          }.refreshable { await store.sync() }
        }
      }
      .simultaneousGesture(
        MagnifyGesture().updating($scale) { v, s, _ in s = v.magnification }.onEnded {
          zoom = max(0.6, min(3, zoom * $0.magnification))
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
  func column(_ date: Date, _ width: Double, _ y: @escaping (Int) -> Double, _ info: Bool)
    -> some View
  {
    let items = rows.filter { $0.str("date") == Week.key(date) }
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
      .contentShape(Rectangle()).onLongPressGesture {
        selection = CourseSheet(row: ["date": Week.key(date)], edit: true)
      }
      ForEach(slots) { s in
        let r = items[s.id]
        let w = width / Double(s.lanes)
        let h = max(15, y(s.end) - y(s.start) - 2)
        Button {
          if info { detail = CourseSheet(row: r) } else { selection = CourseSheet(row: r) }
        } label: {
          card(r, max(8, w - 2), h)
        }
        .buttonStyle(.plain)
        .contextMenu { Button("编辑课程") { selection = CourseSheet(row: r, edit: true) } }
        .offset(x: Double(s.lane) * w + 1, y: y(s.start))
      }
    }
  }
  func card(_ r: JSON, _ w: Double, _ h: Double) -> some View {
    let rgb =
      r["sharedRgb"] as? Int
      ?? palette[r.str("seriesId").utf8.reduce(0) { ($0 + Int($1)) % palette.count }]
    return VStack(alignment: .leading, spacing: 2) {
      Text(r.str("title")).font(.system(size: w < 60 ? 11 : 13, weight: .semibold)).lineLimit(
        h > 76 ? 3 : 2)
      if h > 38 { Text(r.str("location")).lineLimit(2) }
      if h > 80 && teacher { Text(r.str("teacher")).lineLimit(1) }
      if h > 90 && w > 74 && times {
        Text(clock(r.num("startMinute")) + "–" + clock(r.num("endMinute"))).minimumScaleFactor(0.7)
          .lineLimit(1)
      }
    }.font(.system(size: 11)).foregroundStyle(
      theme == .dark ? Color(white: 0.96) : Color(red: 0.11, green: 0.14, blue: 0.165)
    )
    .padding(3).frame(width: w, height: h, alignment: .topLeading)
    .background(courseTint(rgb, theme == .dark)).clipShape(RoundedRectangle(cornerRadius: 6))
  }
}
