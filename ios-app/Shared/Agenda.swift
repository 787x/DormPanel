import Foundation

struct Destination: Codable, Hashable {
  enum Kind: String, Codable { case grid, lesson, academic, todo }
  let book: UUID
  let kind: Kind
  var key = ""
  var day = ""
  var url: URL {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    let token = (try! encoder.encode(self)).base64EncodedString()
      .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "+", with: "-")
    return URL(string: "dormpanel://open/" + token)!
  }
  static func parse(_ url: URL) -> Self? {
    guard url.scheme == "dormpanel", url.host == "open", url.path.count <= 8192,
      let bytes = Data(
        base64Encoded: url.lastPathComponent.replacingOccurrences(of: "_", with: "/")
          .replacingOccurrences(of: "-", with: "+"))
    else { return nil }
    guard let target = try? JSONDecoder().decode(Self.self, from: bytes),
      target.day.isEmpty
        || target.day.range(of: #"^[0-9]{4}-[0-9]{2}-[0-9]{2}$"#, options: .regularExpression)
          != nil
    else { return nil }
    return target
  }
}
struct Lesson: Codable, Hashable, Identifiable {
  var id, series, title, room, day: String
  var start, end: Date
  var rgb: Int
  static func identity(_ parts: [String?]) -> String {
    parts.map { part in part.map { "\($0.utf8.count):" + $0 } ?? "-" }.joined()
  }
  func destination(_ book: UUID) -> Destination {
    Destination(book: book, kind: .lesson, key: id, day: day)
  }
}
struct AgendaItem: Codable, Identifiable, Hashable {
  let id, title: String
  let due: Date?
  let occurrence: Int
  func canFinish(id: String, occurrence: Int, completed: Bool, ended: Bool) -> Bool {
    self.id == id && self.occurrence == occurrence && !completed && !ended
  }
}
struct Snapshot: Codable, Identifiable {
  let id: UUID
  let name: String
  let revision: Int
  let lessons: [Lesson]
  let todos, exams: [AgendaItem]
  var cancelledDays = Set<String>()
}
struct Agenda: Codable {
  var version = 2
  let generated: Date
  let expires: Date
  let zone: String
  let locked: Bool
  let books: [Snapshot]
  func resolve(_ selection: String?, at date: Date) -> (Snapshot?, String) {
    guard !locked else { return (nil, "内容已隐藏") }
    guard version == 2, zone == TimeZone.current.identifier, generated <= date, date < expires
    else { return (nil, "已过期，请打开应用") }
    if let selection {
      let id = selection.components(separatedBy: " · ").last
      guard let match = books.first(where: { $0.id.uuidString == id }) else {
        return (nil, "空间已删除或需重新选择")
      }
      return (match, "")
    }
    return (books.first, "打开应用刷新")
  }
  static func reminderWindow<T>(_ queue: [(Date, T, Destination)], now: Date) -> [(
    Date, T, Destination
  )] {
    Array(queue.filter { $0.0 > now }.sorted { $0.0 < $1.0 }.prefix(60))
  }
  static func reminderText(_ detail: String, locked: Bool, show: Bool) -> String {
    !locked && show ? detail : "有新的安排，请打开应用查看"
  }
  static func leads(_ raw: String) -> [Int] {
    let values = raw.split(whereSeparator: { ",， ".contains($0) }).compactMap { Int($0) }
    let valid = Set(values.filter { (0...1440).contains($0) })
    return valid.isEmpty ? [10] : valid.sorted()
  }
  static func timeline(_ lessons: [Lesson], now: Date, expiry: Date) -> [Date] {
    let midnight = Calendar.current.date(
      byAdding: .day, value: 1, to: Calendar.current.startOfDay(for: now))!
    let changes = lessons.flatMap { [$0.start, $0.end] } + [midnight]
    return [now] + Set(changes.filter { now < $0 && $0 < expiry }).sorted().prefix(40)
      + (expiry > now ? [expiry] : [])
  }
}
