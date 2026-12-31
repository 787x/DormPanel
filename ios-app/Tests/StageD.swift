import Foundation

@main enum StageD {
  static func main() throws {
    let now = Date(timeIntervalSince1970: 1_800_000_000)
    let end = now.addingTimeInterval(3600)
    let a = UUID()
    let b = UUID()
    let lesson = Lesson(
      id: "来源/📚?#&", series: "一", title: "数学", room: "101", day: "2027-01-15",
      start: now, end: end, rgb: 0)
    let task = AgendaItem(id: "task", title: "复习", due: end, occurrence: 5)
    let books = [a, b].map {
      Snapshot(
        id: $0, name: "同名", revision: 1,
        lessons: [lesson], todos: [task], exams: [])
    }
    let agenda = Agenda(
      generated: now, expires: end, zone: TimeZone.current.identifier, locked: false, books: books)
    let queue = (-1...80).reversed().map {
      (now.addingTimeInterval(Double($0)), $0, lesson.destination(a))
    }
    let window = Agenda.reminderWindow(queue, now: now)
    precondition(window.map { $0.1 } == Array(1...60))
    precondition(
      Agenda.reminderText("隐私", locked: true, show: true)
        == Agenda.reminderText("其他", locked: false, show: false))
    precondition(Agenda.reminderText("详情", locked: false, show: true) == "详情")
    let bytes = try JSONEncoder().encode(agenda)
    let decoded = try JSONDecoder().decode(Agenda.self, from: bytes)
    precondition(Lesson.identity([nil, "x"]) != Lesson.identity(["", "x"]))
    precondition(Lesson.identity(["ab", "c"]) != Lesson.identity(["a", "bc"]))
    precondition(decoded.resolve("旧名称 · " + b.uuidString, at: now).0?.id == b)
    precondition(decoded.resolve(b.uuidString, at: now).0?.id == b)
    precondition(decoded.resolve("同名", at: now).0 == nil)
    precondition(decoded.resolve(UUID().uuidString, at: now).0 == nil)
    precondition(decoded.resolve(nil, at: end).0 == nil)
    precondition(decoded.resolve(nil, at: now.addingTimeInterval(-1)).0 == nil)
    var changed = agenda
    changed.version += 1
    precondition(changed.resolve(nil, at: now).0 == nil)
    for locked in [true, false] {
      let stale = Agenda(
        generated: now, expires: end, zone: locked ? agenda.zone : "old", locked: locked,
        books: books)
      precondition(stale.resolve(nil, at: now).0 == nil)
    }
    precondition((try? JSONDecoder().decode(Agenda.self, from: bytes.dropLast())) == nil)
    precondition(lesson.destination(a).url != lesson.destination(b).url)
    precondition(Destination.parse(lesson.destination(b).url) == lesson.destination(b))
    precondition(Destination.parse(URL(string: "https://open/invalid")!) == nil)
    precondition(Destination.parse(URL(string: "dormpanel://open/broken")!) == nil)
    precondition(Agenda.leads("10，0,-1,10 1441") == [0, 10])
    precondition(Agenda.leads("") == [10])
    precondition(task.canFinish(id: "task", occurrence: 5, completed: false, ended: false))
    precondition(!task.canFinish(id: "task", occurrence: 4, completed: false, ended: false))
    precondition(!task.canFinish(id: "task", occurrence: 5, completed: false, ended: true))
    precondition(!task.canFinish(id: "other", occurrence: 5, completed: false, ended: false))
    precondition(!task.canFinish(id: "task", occurrence: 5, completed: true, ended: false))
    let expiry = now.addingTimeInterval(172800)
    let dates = Agenda.timeline(Array(repeating: lesson, count: 10000), now: now, expiry: expiry)
    precondition(
      dates == Set(dates).sorted() && dates.first == now && dates.last == expiry
        && dates.contains(end))
    precondition(dates.contains(Calendar.current.startOfDay(for: now.addingTimeInterval(86400))))
    print("Stage D identity, routing, privacy, recurrence and timeline OK")
  }
}
