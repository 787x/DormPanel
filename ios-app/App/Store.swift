import DormCore
import JavaScriptCore
import SwiftUI
import UIKit

typealias JSON = [String: Any]
struct Failure: LocalizedError {
  var errorDescription: String?
  init(_ text: String) { errorDescription = text }
}
func encode(_ obj: Any) throws -> String {
  String(
    decoding: try JSONSerialization.data(
      withJSONObject: obj, options: [.fragmentsAllowed, .sortedKeys]), as: UTF8.self)
}
func json(_ text: String) throws -> JSON {
  guard let obj = try JSONSerialization.jsonObject(with: Data(text.utf8)) as? JSON else {
    throw Failure("无效数据")
  }
  return obj
}
extension Dictionary where Key == String, Value == Any {
  func list(_ key: String) -> [JSON] { self[key] as? [JSON] ?? [] }
  func str(_ key: String) -> String { self[key] as? String ?? "" }
  func num(_ key: String) -> Int { self[key] as? Int ?? 0 }
}
final class Domain {
  private let js = JSContext()!
  private var startup: String?
  init() {
    let uuid: @convention(block) () -> String = { UUID().uuidString.lowercased() }
    let gb: @convention(block) (String) -> String? = { raw in
      guard let data = Data(base64Encoded: raw) else { return nil }
      return String(
        data: data,
        encoding: String.Encoding(
          rawValue: CFStringConvertEncodingToNSStringEncoding(
            CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))))
    }
    js.setObject(uuid, forKeyedSubscript: "nativeUUID" as NSString)
    js.setObject(gb, forKeyedSubscript: "nativeGB" as NSString)
    do {
      guard let url = Bundle.main.url(forResource: "Domain", withExtension: "js") else {
        throw Failure("缺少课程组件")
      }
      js.evaluateScript(try String(contentsOf: url, encoding: .utf8))
      startup = js.exception?.toString()
    } catch { startup = error.localizedDescription }
  }
  func call(_ op: String, _ state: String, _ arg: JSON = [:]) throws -> String {
    if let startup { throw Failure(startup) }
    let input = try encode(["op": op, "state": try json(state), "arg": arg] as JSON)
    js.exception = nil
    let result = js.objectForKeyedSubscript("runDomain")?.call(withArguments: [input])
    if let reason = js.exception?.toString() { throw Failure(reason) }
    guard let text = result?.toString(), text != "undefined" else { throw Failure("课程处理失败") }
    return text
  }
}
struct Book: Codable, Identifiable {
  var id = UUID()
  var name = "我的课表"
  var state = "{}"
  var mode = "本机"
  var server: Server?
  var dav: DAV?
  var days = 0
  var periods = false
  var term = ""
}
struct Library: Codable {
  var books = [Book()]
  var index = 0
}
@MainActor final class Store: ObservableObject {
  @Published private(set) var library = Library()
  @Published var status = "本机数据"
  // All windows commit on MainActor. Publish durable snapshots synchronously,
  // retaining each window's selection and serializing network operations.
  private static let windows = NSHashTable<Store>.weakObjects()
  @Published private var running = false
  var busy: Bool {
    get { running }
    set {
      if preview {
        running = newValue
        return
      }
      for window in Self.windows.allObjects { window.running = newValue }
    }
  }
  @Published var message: String?
  @Published var conflict: String?
  let domain = Domain()
  var book: Book { library.books[library.index] }
  @Published private(set) var ready = false
  var debounce: Task<Void, Never>?
  private let file = FileManager.default.urls(
    for: .applicationSupportDirectory, in: .userDomainMask)[0].appending(path: "DormPanel.json")
  let preview: Bool
  init(preview: Bool = false) {
    self.preview = preview
    if preview {
      ready = true
      select(nil, name: "示例课表", sample: true)
      return
    }
    running = Self.windows.allObjects.contains { $0.running }
    Self.windows.add(self)
    loadIfAvailable()
  }
  func restore(_ id: String) {
    if let index = library.books.firstIndex(where: { $0.id.uuidString == id }) {
      library.index = index
    }
  }
  func loadIfAvailable() {
    guard !ready, UIApplication.shared.isProtectedDataAvailable else { return }
    do {
      try FileManager.default.createDirectory(
        at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
      do {
        let loaded = try JSONDecoder().decode(Library.self, from: Data(contentsOf: file))
        guard loaded.books.indices.contains(loaded.index) else { throw Failure("索引损坏") }
        library = loaded
      } catch CocoaError.fileReadNoSuchFile {
        // Only a missing file permits starting a new library.
      }
      ready = true
    } catch {
      ready = false
      message = "本机数据无法读取，已阻止覆盖。" + error.localizedDescription
    }
  }
  func persist(_ next: Library) throws {
    if preview {
      library = next
      return
    }
    guard canSync(ready: ready, unlocked: UIApplication.shared.isProtectedDataAvailable) else {
      throw Failure("存储只读")
    }
    try JSONEncoder().encode(next).write(to: file, options: [.atomic, .completeFileProtection])
    for window in Self.windows.allObjects where window !== self && window.ready {
      var snapshot = next
      snapshot.index = next.books.firstIndex { $0.id == window.book.id } ?? next.index
      window.library = snapshot
    }
    library = next
  }
  func update(_ edit: (inout Book) -> Void) throws {
    var next = library
    edit(&next.books[library.index])
    try persist(next)
  }
  @discardableResult func attempt(_ action: () throws -> Void) -> Bool {
    do {
      try action()
      return true
    } catch {
      message = error.localizedDescription
      return false
    }
  }
  func change(_ edit: (inout Book) -> Void) { attempt { try update(edit) } }
  func select(_ index: Int?, name: String = "", sample: Bool = false) {
    guard !busy, conflict == nil else { return }
    var next = library
    if let index {
      next.index = index
    } else {
      next.index = next.books.count
      next.books.append(Book(name: name))
    }
    attempt {
      if sample && index == nil {
        var state = "{}"
        for (day, title) in [(1, "高等数学"), (3, "大学英语"), (6, "实验课")] {
          state = try domain.call(
            "course", state,
            [
              "title": title, "day": day,
              "location": "示例楼 201", "startMinute": 480 + day * 30, "endMinute": 570 + day * 30,
            ])
        }
        next.books[next.index].state = state
      }
      try persist(next)
      status = "本机数据"
      auto("foreground")
    }
  }
  func view(_ date: Date) throws -> JSON {
    try json(
      domain.call(
        "view", book.state,
        ["first": Week.key(Week.monday(date)), "zone": TimeZone.current.identifier]))
  }
  @discardableResult func edit(_ op: String, _ arg: JSON) -> Bool {
    attempt {
      guard book.dav?.pending == nil || book.mode != "WebDAV" else {
        throw Failure("请先恢复 WebDAV 发布回执")
      }
      let result = try domain.call(op, book.state, arg)
      try update { $0.state = result }
      status = "已保存到本机"
      auto("edit")
    }
  }
  func auto(_ key: String) {
    guard book.mode != "本机", UserDefaults.standard.object(forKey: key) as? Bool != false else {
      return
    }
    debounce?.cancel()
    debounce = Task {
      try? await Task.sleep(for: .seconds(1))
      if !Task.isCancelled && !busy { await sync() }
    }
  }
}
