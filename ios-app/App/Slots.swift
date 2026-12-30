import DormCore
import SwiftUI

struct Slots: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let row: JSON
  @State var existing = [JSON]()
  @State var id = ""
  @State var start = ""
  @State var end = ""
  @State var title = ""
  @State var room = ""
  @State var teacher = ""
  @State var note = ""
  @State var version = ""
  @State var replace = true
  @State var day = 1
  @State var first = Date.now
  @State var weeks = Set(1...16)
  @State var count = 16
  var owner: String {
    row.str("ownerSeries").isEmpty ? row.str("seriesId") : row.str("ownerSeries")
  }
  var body: some View {
    Form {
      Section("时段") {
        ForEach(existing.indices, id: \.self) { i in
          let v = existing[i]
          Button(v.str("title") + " · 周\(v.num("weekday")) · " + clock(v.num("startMinute"))) {
            load(v)
          }
          .swipeActions {
            Button("删除", role: .destructive) { commit(["id": v.str("id"), "remove": true]) }
          }
        }
        Button("追加独立时段") {
          load(row)
          id = ""
          replace = false
        }
      }
      Section("课程安排") {
        Toggle("替换原始课程周次", isOn: $replace)
        TextField("名称", text: $title)
        TextField("教室", text: $room)
        TextField("教师", text: $teacher)
        TextField("备注", text: $note)
        Picker("上课日", selection: $day) {
          ForEach(1...7, id: \.self) { i in Text("周" + String(Array("一二三四五六日")[i - 1])).tag(i) }
        }
        TextField("开始 HH:mm", text: $start)
        TextField("结束 HH:mm", text: $end)
        DatePicker("第一周所在日期", selection: $first, displayedComponents: .date)
        Stepper("共 \(count) 周", value: $count, in: 1...104)
        HStack {
          Button("全选") { weeks = Set(1...count) }
          Spacer()
          Button("单周") { weeks = Set((1...count).filter { $0 % 2 == 1 }) }
          Spacer()
          Button("双周") { weeks = Set((1...count).filter { $0 % 2 == 0 }) }
          Spacer()
          Button("清空") { weeks = [] }
        }.buttonStyle(.borderless)
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 40))]) {
          ForEach(1...count, id: \.self) { n in
            Button(String(n)) { if !weeks.insert(n).inserted { weeks.remove(n) } }
              .buttonStyle(.borderedProminent).tint(
                weeks.contains(n) ? Color.accentColor : Color.gray)
          }
        }
        Button("保存此时段") {
          guard
            [start, end].allSatisfy({
              $0.range(of: "^([01][0-9]|2[0-3]):[0-5][0-9]$", options: .regularExpression) != nil
            }), minute(end) > minute(start)
          else {
            store.message = "请检查时段"
            return
          }
          var args: JSON = [
            "id": id, "ownerSeries": owner, "week1": Week.key(Week.monday(first)),
            "weeks": weeks.sorted(), "weekday": day, "replace": replace, "title": title,
            "location": room, "teacher": teacher, "note": note, "startMinute": minute(start),
            "endMinute": minute(end),
          ]
          if let original = existing.first(where: { $0.str("id") == id }),
            original.num("startMinute") != minute(start) || original.num("endMinute") != minute(end)
          {
            args["periodStart"] = 0
            args["periodEnd"] = 0
          }
          args["sourceId"] = row["sourceId"]
          commit(args)
        }.disabled(weeks.isEmpty || (weeks.max() ?? 0) > count)
      }
    }.navigationTitle("周次与多时段").onAppear { refresh() }.editorError(store)
  }
  func refresh(created: Bool = false) {
    let previous = Set(existing.map { $0.str("id") })
    version = store.book.state
    let data = try? store.view(.now)
    existing =
      data?.list("slots").filter {
        $0.str("ownerSeries") == owner && $0.str("sourceId") == row.str("sourceId")
      } ?? []
    first =
      Week.date(
        data?.list("profiles").first { $0.str("termKey") == store.book.term }?.str("week1Monday")
          ?? "") ?? Week.date(row.str("date")) ?? .now
    let target = id.isEmpty ? row.str("id") : id
    if created, let added = existing.first(where: { !previous.contains($0.str("id")) }) {
      load(added)
    } else if let selected = existing.first(where: { $0.str("id") == target }) {
      load(selected)
    } else if !row.str("ownerSeries").isEmpty {
      guard let original = existing.first(where: { $0.str("id") == row.str("id") }) else {
        store.message = "时段已变化，请重新打开"
        dismiss()
        return
      }
      load(original)
    } else {
      load(existing.first ?? row)
    }
  }
  func load(_ v: JSON) {
    id = v["weeks"] == nil ? "" : v.str("id")
    replace = id.isEmpty || v.str("replacesSeries") == owner
    room = v.str("location")
    title = v.str("title")
    teacher = v.str("teacher")
    note = v.str("note")
    start = clock(v.num("startMinute"))
    end = clock(v.num("endMinute"))
    first = Week.date(v.str("week1")) ?? first
    weeks = Set(v["weeks"] as? [Int] ?? Array(1...16))
    count = max(16, weeks.max() ?? 16)
    day =
      v["weekday"] as? Int
      ?? ((Week.calendar.component(.weekday, from: Week.date(row.str("date")) ?? .now) + 5) % 7 + 1)
  }
  func commit(_ args: JSON) {
    guard store.book.state == version else {
      store.message = "内容已变化，请重新打开"
      return
    }
    guard store.edit("slot", args) else { return }
    if args["remove"] as? Bool == true && args.str("id") == row.str("id") {
      dismiss()
    } else {
      refresh(created: args.str("id").isEmpty)
    }
  }
}
