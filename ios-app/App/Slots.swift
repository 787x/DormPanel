import DormCore
import SwiftUI

struct Slots: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let row: JSON

  @State var existing = [JSON]()
  @State var id = ""
  @State var startMin = 480
  @State var endMin = 570
  @State var allowOvernight = false
  @State var usePeriods = false
  @State var periodStart = 1
  @State var periodEnd = 2
  @State var enabled = true
  @State var title = ""
  @State var room = ""
  @State var teacher = ""
  @State var note = ""
  @State var openWorkspaceId: UUID?
  @State var openRevision: Int?
  @State var replace = true
  @State var confirmFiniteLocalReplace = false
  @State var day = 1
  @State var first = Date.now
  @State var weeks = Set<Int>()
  @State var rangeStart = 1
  @State var rangeEnd = 16
  @State var count = 20
  @State var hasSourceProfile = false

  var owner: String {
    row.str("ownerSeries").isEmpty ? row.str("seriesId") : row.str("ownerSeries")
  }
  var isLocal: Bool { row["sourceId"] is NSNull || row["sourceId"] == nil }
  var needsFiniteReplaceConfirm: Bool { isLocal && replace && id.isEmpty }

  var body: some View {
    Form {
      Section("已有共享时段（\(existing.count)）") {
        ForEach(existing.indices, id: \.self) { i in
          let v = existing[i]
          let w = (v["weeks"] as? [Int]) ?? []
          Button {
            load(v)
          } label: {
            HStack {
              VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                  Text(v.str("title")).font(.subheadline.bold())
                  if v["enabled"] as? Bool == false {
                    Text("已停用").font(.caption2).foregroundStyle(.orange)
                  }
                  if !(v["replacesSeries"] is NSNull) && !v.str("replacesSeries").isEmpty {
                    Text("替换原系列").font(.caption2).foregroundStyle(.purple)
                  }
                }
                Text(
                  "周\(weekdayChar(v.num("weekday"))) \(clock(v.num("startMinute")))–\(clock(v.num("endMinute"))) · \(w.count) 周"
                )
                .font(.caption)
                .foregroundStyle(.secondary)
              }
              Spacer()
              if id == v.str("id") { Image(systemName: "checkmark").foregroundStyle(.blue) }
            }
          }
          .foregroundStyle(.primary)
          .swipeActions {
            Button("删除", role: .destructive) { commit(["id": v.str("id"), "remove": true]) }
            Button("复制") {
              load(v)
              id = ""
              replace = false
              title = v.str("title")
            }
            .tint(.blue)
          }
        }
        Button("追加独立时段", systemImage: "plus.circle") {
          load(row, isNewSlot: true)
          id = ""
          replace = false
        }
      }

      Section("时段信息") {
        Toggle("启用此时段", isOn: $enabled)
        Toggle("替换原始课程周次", isOn: $replace)
        if needsFiniteReplaceConfirm {
          Toggle("确认：将无限重复本地课程改为有限周后，范围外不再上课", isOn: $confirmFiniteLocalReplace)
            .tint(.orange)
            .font(.caption)
        }
        TextField("课程名称", text: $title)
        TextField("教室", text: $room)
        TextField("教师", text: $teacher)
        TextField("备注", text: $note, axis: .vertical)
      }

      Section("时间与节次") {
        Picker("上课日", selection: $day) {
          ForEach(1...7, id: \.self) { i in Text("周\(weekdayChar(i))").tag(i) }
        }
        if hasSourceProfile {
          Picker("时间模式", selection: $usePeriods) {
            Text("自定义时间").tag(false)
            Text("关联学期节次").tag(true)
          }
          .pickerStyle(.segmented)
        }
        if usePeriods && hasSourceProfile {
          Stepper("开始节次：第 \(periodStart) 节", value: $periodStart, in: 1...30)
          Stepper("结束节次：第 \(periodEnd) 节", value: $periodEnd, in: periodStart...30)
        } else {
          MinuteTimePicker(label: "开始时间", minutes: $startMin)
          MinuteTimePicker(label: "结束时间", minutes: $endMin)
          Toggle("跨午夜（次日结束）", isOn: $allowOvernight)
          if endMin == startMin {
            Text("开始与结束时间不能相同").font(.caption).foregroundStyle(.red)
          } else if endMin < startMin && !allowOvernight {
            Text("结束时间早于开始时间，如需跨午夜请开启上方开关").font(.caption).foregroundStyle(.orange)
          }
        }
      }

      Section("生效周次（已选 \(weeks.count) 周）") {
        DatePicker("第 1 周所在日期", selection: $first, displayedComponents: .date)
        Stepper("周次上限：共 \(count) 周", value: $count, in: 1...104)
        HStack {
          Stepper("范围 \(rangeStart)", value: $rangeStart, in: 1...count)
          Stepper("至 \(rangeEnd)", value: $rangeEnd, in: rangeStart...count)
        }
        .font(.caption)
        HStack {
          Button("应用范围") { weeks = Set(rangeStart...rangeEnd) }
          Spacer()
          Button("单周") { weeks = Set((rangeStart...rangeEnd).filter { $0 % 2 == 1 }) }
          Spacer()
          Button("双周") { weeks = Set((rangeStart...rangeEnd).filter { $0 % 2 == 0 }) }
          Spacer()
          Button("清空") { weeks = [] }
        }
        .buttonStyle(.borderless)
        .font(.caption)

        LazyVGrid(columns: [GridItem(.adaptive(minimum: 38))], spacing: 6) {
          ForEach(1...count, id: \.self) { n in
            Button(String(n)) {
              if !weeks.insert(n).inserted { weeks.remove(n) }
            }
            .buttonStyle(.borderedProminent)
            .tint(weeks.contains(n) ? Color.accentColor : Color.gray.opacity(0.45))
            .font(.caption)
          }
        }
      }

      Section {
        Button("保存此时段") { saveSlot() }
          .disabled(!canSave)
      }
    }
    .navigationTitle("周次与多时段")
    .onAppear { refresh() }
    .editorError(store)
  }

  private var canSave: Bool {
    guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
    guard !weeks.isEmpty, (weeks.max() ?? 0) <= count else { return false }
    if needsFiniteReplaceConfirm && !confirmFiniteLocalReplace { return false }
    if !usePeriods {
      if startMin == endMin { return false }
      if endMin < startMin && !allowOvernight { return false }
    }
    return true
  }

  private func weekdayChar(_ i: Int) -> String {
    let chars = Array("一二三四五六日")
    return String(chars[max(0, min(6, i - 1))])
  }

  func refresh(created: Bool = false) {
    let previous = Set(existing.map { $0.str("id") })
    openWorkspaceId = store.book.id
    openRevision = store.book.localRevision
    let data = try? store.view(.now)
    existing =
      data?.list("slots").filter {
        $0.str("ownerSeries") == owner && $0.str("sourceId") == row.str("sourceId")
      } ?? []
    let sources = data?.list("sources") ?? []
    let profiles = data?.list("profiles") ?? []
    if let srcId = row["sourceId"] as? String,
      let src = sources.first(where: { $0.str("id") == srcId })
    {
      let tk = src.str("termKey")
      hasSourceProfile = !tk.isEmpty && profiles.contains(where: { $0.str("termKey") == tk })
      if let p = profiles.first(where: { $0.str("termKey") == tk }),
        let monday = Week.date(p.str("week1Monday"))
      {
        first = monday
      }
    } else {
      hasSourceProfile = false
      first =
        Week.date(
          profiles.first { $0.str("termKey") == store.book.term }?.str("week1Monday") ?? "")
        ?? Week.date(row.str("date")) ?? .now
    }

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
    } else if let firstExisting = existing.first {
      load(firstExisting)
    } else {
      load(row, isNewSlot: true)
    }
  }

  func load(_ v: JSON, isNewSlot: Bool = false) {
    id = v["weeks"] == nil ? "" : v.str("id")
    replace = id.isEmpty ? !existing.contains(where: { !($0["replacesSeries"] is NSNull) }) : v.str("replacesSeries") == owner
    confirmFiniteLocalReplace = false
    enabled = (v["enabled"] as? Bool) ?? true
    room = v.str("location")
    title = v.str("title")
    teacher = v.str("teacher")
    note = v.str("note")
    startMin = v["startMinute"] as? Int ?? 480
    endMin = v["endMinute"] as? Int ?? 570
    allowOvernight = endMin < startMin
    let ps = v.num("periodStart")
    let pe = v.num("periodEnd")
    usePeriods = hasSourceProfile && ps > 0 && pe >= ps
    if usePeriods {
      periodStart = ps
      periodEnd = pe
    }
    first = Week.date(v.str("week1")) ?? first
    if let existingWeeks = v["weeks"] as? [Int] {
      weeks = Set(existingWeeks)
      count = max(20, existingWeeks.max() ?? 20)
      rangeStart = existingWeeks.min() ?? 1
      rangeEnd = existingWeeks.max() ?? 16
    } else if isNewSlot && isLocal {
      // PR70: New local slots start with empty week set; user explicitly picks range.
      weeks = []
      count = 20
      rangeStart = 1
      rangeEnd = 16
    } else {
      weeks = Set(1...16)
      count = 20
      rangeStart = 1
      rangeEnd = 16
    }
    day =
      v["weekday"] as? Int
      ?? ((Week.calendar.component(.weekday, from: Week.date(row.str("date")) ?? .now) + 5) % 7 + 1)
  }

  func saveSlot() {
    var args: JSON = [
      "id": id,
      "ownerSeries": owner,
      "week1": Week.key(Week.monday(first)),
      "weeks": weeks.sorted(),
      "weekday": day,
      "replace": replace,
      "enabled": enabled,
      "title": title.trimmingCharacters(in: .whitespacesAndNewlines),
      "location": room,
      "teacher": teacher,
      "note": note,
      "startMinute": startMin,
      "endMinute": endMin,
      "periodStart": usePeriods ? periodStart : 0,
      "periodEnd": usePeriods ? periodEnd : 0,
    ]
    args["sourceId"] = row["sourceId"] ?? NSNull()
    commit(args)
  }

  func commit(_ args: JSON) {
    do {
      try store.tryEdit(
        "slot", args, workspaceId: openWorkspaceId, expectedRevision: openRevision)
      if args["remove"] as? Bool == true && args.str("id") == row.str("id") {
        dismiss()
      } else {
        refresh(created: args.str("id").isEmpty)
      }
    } catch {
      store.message = error.localizedDescription
    }
  }
}
