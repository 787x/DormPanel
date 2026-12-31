import BackgroundTasks
import DormCore
import LocalAuthentication
import Network
import SwiftUI

@main struct DormPanelApp: App {

  var body: some Scene {
    WindowGroup {
      #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-DormPanelDemo") {
          InteractivePreview()
        } else {
          SceneRoot()
        }
      #else
        SceneRoot()
      #endif
    }
    .backgroundTask(.appRefresh("com.dormpanel.timetable.refresh")) {
      await Store().backgroundRefresh()
    }
  }
}
struct SceneRoot: View {
  @StateObject private var store = Store()
  @State private var restored = false
  @SceneStorage("workspace") private var workspace = ""
  var body: some View {
    Group {
      if restored || !store.ready { Root().environmentObject(store) } else { ProgressView("打开课表") }
    }
    .onChange(of: store.ready, initial: true) {
      if store.ready {
        store.restore(workspace)
        restored = true
        workspace = store.book.id.uuidString
      }
    }
    .onChange(of: store.book.id) { workspace = store.book.id.uuidString }
  }
}

enum Page: Int, CaseIterable, Identifiable {
  case grid, todo, memo, academic, settings
  var id: Int { rawValue }
  var title: String { ["课表", "待办", "备忘", "作业考试", "我的"][id] }
  var icon: String {
    ["calendar", "checklist", "note.text", "graduationcap", "person.crop.circle"][id]
  }
}
struct Root: View {
  @EnvironmentObject var store: Store
  @Environment(\.scenePhase) var phase
  @SceneStorage("page") var page = 0
  @SceneStorage("date") var stamp = Date.now.timeIntervalSince1970
  @AppStorage("lock") var lock = false
  @AppStorage("nav") var nav = 0
  @AppStorage("wideNav") var wideNav = 0
  @AppStorage("threshold") var threshold = 900.0
  @State var unlocked = false
  @State var snapshot: JSON = [:]
  @State var monitor = NWPathMonitor()
  @State var file: URL?
  @State var course: CourseSheet?
  @State var record: RecordSheet?
  @SceneStorage("settingsRoute") var route = ""
  var settingsPath: Binding<[String]> {
    Binding(get: { route.isEmpty ? [] : [route] }, set: { route = $0.last ?? "" })
  }
  var date: Date { Date(timeIntervalSince1970: stamp) }
  func reload() {
    do { snapshot = try store.view(date) } catch {
      snapshot = [:]
      store.message = error.localizedDescription
    }
  }
  func authenticate() {
    Task {
      unlocked =
        (try? await LAContext().evaluatePolicy(
          .deviceOwnerAuthentication, localizedReason: "打开 DormPanel")) == true
    }
  }
  var body: some View {
    Group {
      if !store.ready {
        Button("解锁设备后重新读取课表") { store.loadIfAvailable() }
      } else if lock && !unlocked {
        Button("解锁 DormPanel", systemImage: "lock", action: authenticate)
      } else {
        GeometryReader { g in
          let wide = g.size.width >= threshold
          let mode = wide ? wideNav : nav
          let system = mode == 1 || (mode == 0 && wide)
          let split = mode == 3 && g.size.width >= 600
          Group {
            if split {
              NavigationSplitView {
                List(store.library.books) { book in
                  Button {
                    if let index = store.library.books.firstIndex(where: { $0.id == book.id }) {
                      store.select(index)
                    }
                  } label: {
                    Label(
                      book.name,
                      systemImage: store.book.id == book.id ? "checkmark.circle.fill" : "calendar")
                  }
                }.navigationTitle("课表空间").disabled(store.busy)
              } detail: {
                tabs(wide, hidden: false).tabViewStyle(.tabBarOnly)
              }
            } else if system {
              tabs(wide, hidden: false).tabViewStyle(.sidebarAdaptable)
            } else {
              tabs(wide, hidden: true).tabViewStyle(.tabBarOnly)
            }
          }
          .safeAreaInset(edge: .bottom, spacing: 0) {
            if !system && !split {
              HStack(spacing: 0) {
                ForEach(Page.allCases) { p in
                  Button {
                    page = p.id
                  } label: {
                    VStack(spacing: 3) {
                      Image(systemName: p.icon).font(.title3)
                      Text(p.title).font(.caption2).lineLimit(1).minimumScaleFactor(0.7)
                    }
                    .frame(maxWidth: .infinity, minHeight: 50)
                    .foregroundStyle(page == p.id ? Color.accentColor : Color.secondary)
                  }.accessibilityAddTraits(page == p.id ? .isSelected : [])
                }
              }.background(.regularMaterial)
            }
          }
        }
        .sheet(item: $course) { item in
          NavigationStack { CourseModal(item: item) }
        }
        .sheet(item: $record) { item in
          RecordForm(row: item.row, page: item.page, list: item.list, count: item.count)
        }
        .sheet(item: $file) { url in ImportReview(url: url) }
        .onOpenURL { file = $0 }
        .alert(
          "DormPanel",
          isPresented: Binding(
            get: { store.message != nil }, set: { if !$0 { store.message = nil } })
        ) {
          Button("好") {}
        } message: {
          Text(store.message ?? "")
        }
      }
    }
    .onAppear {
      reload()
      if lock { authenticate() }
      store.auto("launch")
      monitor.pathUpdateHandler = { path in
        let satisfied = path.status == .satisfied
        Task { @MainActor in store.setOnline(satisfied) }
      }
      monitor.start(queue: DispatchQueue(label: "DormNetwork"))
    }
    .onDisappear { monitor.cancel() }
    .onReceive(NotificationCenter.default.publisher(for: .init("CalendarResult"))) { note in
      store.message = note.object as? String
    }
    .task(id: store.book.state + store.book.id.uuidString) {
      try? await Task.sleep(for: .milliseconds(400))
      if !Task.isCancelled && store.ready && !store.preview { AppleServices.refresh(store) }
    }
    .task(id: "\(phase)-\(store.book.id)-\(store.book.mode)-\(store.book.server?.secret ?? "")") {
      if phase == .active { await store.listen() }
    }
    .onChange(of: phase) { _, p in
      if p == .background {
        unlocked = false
        store.scheduleRefresh()
      }
      if p == .active {
        store.loadIfAvailable()
        store.auto("foreground")
        reload()
      }
    }
    .onReceive(
      NotificationCenter.default.publisher(
        for: UIApplication.protectedDataDidBecomeAvailableNotification)
    ) { _ in
      store.loadIfAvailable()
    }
    .onChange(of: store.book.id) {
      route = ""
      reload()
    }
    .onChange(of: stamp) { reload() }
    .onReceive(store.$library.dropFirst()) { _ in Task { @MainActor in reload() } }
  }
  func tabs(_ wide: Bool, hidden: Bool) -> some View {
    TabView(selection: $page) {
      ForEach(Page.allCases) { p in
        Tab(p.title, systemImage: p.icon, value: p.id) {
          content(p, wide).toolbar(hidden ? .hidden : .visible, for: .tabBar)
        }
      }
    }
  }
  @ViewBuilder func content(_ p: Page, _ wide: Bool) -> some View {
    NavigationStack(path: p == .settings ? settingsPath : .constant([String]())) {
      switch p {
      case .grid: Timetable(selection: $course, data: snapshot, stamp: $stamp)
      case .settings: SettingsPage(data: snapshot, date: date)
      default: Records(page: p, data: snapshot, sheet: $record)
      }
    }.id("\(store.book.id)-\(p.id)")
  }
}
extension URL: @retroactive Identifiable { public var id: String { absoluteString } }

extension Store {
  func scheduleRefresh() {
    let id = "com.dormpanel.timetable.refresh"
    BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: id)
    guard !ready || book.mode != "本机",
      UserDefaults.standard.object(forKey: "background") as? Bool != false
    else { return }
    let r = BGAppRefreshTaskRequest(identifier: id)
    r.earliestBeginDate = Date(timeIntervalSinceNow: 1800)
    try? BGTaskScheduler.shared.submit(r)
  }
  func backgroundRefresh() async {
    guard UserDefaults.standard.object(forKey: "background") as? Bool != false else { return }
    scheduleRefresh()
    guard UIApplication.shared.isProtectedDataAvailable else { return }
    await sync()
  }
}

#if DEBUG
  private struct InteractivePreview: View {
    @StateObject private var store = Store(preview: true)
    var body: some View {
      Root().environmentObject(store).defaultAppStorage(
        UserDefaults(suiteName: "DormPanelPreview")!)
    }
  }

  #Preview("课表 · 浅色") {
    InteractivePreview().preferredColorScheme(.light)
  }

  #Preview("课表 · 深色") {
    InteractivePreview().preferredColorScheme(.dark)
  }
#endif
