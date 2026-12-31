import DormCore
import LocalAuthentication
import SwiftUI
import UniformTypeIdentifiers

struct SettingsPage: View {
  @EnvironmentObject var store: Store
  let data: JSON, date: Date

  // Device-level window layout preferences
  @AppStorage("nav") var nav = 0
  @AppStorage("wideNav") var wideNav = 0
  @AppStorage("threshold") var threshold = 900.0
  @AppStorage("panel") var panel = 305.0
  @AppStorage("gridSidebar") var gridSidebar = false
  @AppStorage("wideInfo") var wideInfo = true
  @AppStorage("compactInfo") var compactInfo = false
  @AppStorage("lock") var lock = false

  @State private var importing = false
  @State private var file: URL?
  @State private var showICSExport = false
  @State private var showVisualExport = false

  private func prefBinding<T>(_ keyPath: WritableKeyPath<WorkspaceDisplayPrefs, T>) -> Binding<T> {
    Binding(
      get: { store.book.displayPrefs[keyPath: keyPath] },
      set: { val in store.updateDisplayPrefs { $0[keyPath: keyPath] = val } }
    )
  }

  var body: some View {
    Form {
      Section("课表空间") {
        Picker("当前课表", selection: Binding(get: { store.library.index }, set: { store.select($0) }))
        {
          ForEach(store.library.books.indices, id: \.self) { i in
            Text(store.library.books[i].name).tag(i)
          }
        }.disabled(store.busy)
        NavigationLink("管理全部课表空间（\(store.library.books.count)）", value: "课表空间管理")
        NavigationLink("同步与连接", value: "同步与连接")
        Text(store.status).font(.footnote).foregroundStyle(.secondary)
      }

      Section("课程与日程管理") {
        NavigationLink("课程管理（分组、批量、颜色、来源）", value: "课程管理")
        NavigationLink("学期与多阶段作息", value: "学期与作息")
        NavigationLink("停课与补课", value: "停课与补课")
        NavigationLink("日历事件（非课程日程）", value: "日历事件")
      }

      Section("文件交换与备份") {
        Button("导入课表（ICS / CSV / XLS）或备份（.dpbk）", systemImage: "square.and.arrow.down") {
          importing = true
        }
        Button("导出 ICS 日历（按日期范围）", systemImage: "calendar.badge.clock") {
          showICSExport = true
        }
        Button("导出课表图片 / 多页 PDF", systemImage: "doc.richtext") {
          showVisualExport = true
        }
        NavigationLink("完整备份与恢复（支持密码加密与多空间）", value: "备份与恢复")
      }

      Section("当前空间显示偏好 · \(store.book.name)") {
        Toggle("今日课程倒计时", isOn: prefBinding(\.countdown))
        Stepper(
          "开始 · \(store.book.displayPrefs.startHour) 时",
          value: prefBinding(\.startHour),
          in: 0...(max(0, store.book.displayPrefs.endHour - 1)))
        Stepper(
          "结束 · \(store.book.displayPrefs.endHour) 时",
          value: prefBinding(\.endHour),
          in: (min(23, store.book.displayPrefs.startHour + 1))...24)
        Stepper("字号 · \(Int(store.book.displayPrefs.fontSize))", value: prefBinding(\.fontSize), in: 9...20)
        Stepper("间距 · \(Int(store.book.displayPrefs.gap))", value: prefBinding(\.gap), in: 0...6)
        Stepper("圆角 · \(Int(store.book.displayPrefs.radius))", value: prefBinding(\.radius), in: 0...16)
        Text("纵向缩放 · \(Int(store.book.displayPrefs.zoom * 100))%")
        Slider(value: prefBinding(\.zoom), in: 0.6...3)
        Toggle("显示节次", isOn: prefBinding(\.labels))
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
        Toggle("显示教师", isOn: prefBinding(\.teacher))
        Toggle("显示时间", isOn: prefBinding(\.times))
      }

      Section("窗口与导航布局（本机）") {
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
          store.updateDisplayPrefs { $0 = .defaults }
        }
      }

      Section("系统服务") {
        NavigationLink("通知与实时活动", value: "通知与实时活动").disabled(store.preview)
        NavigationLink("本周课程写入系统日历") { CalendarTransfer(rows: data.list("rows")) }.disabled(store.preview)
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
    }
    .navigationTitle("我的")
    .navigationDestination(for: String.self) { route in
      switch route {
      case "课表空间管理": WorkspacesManagerView()
      case "同步与连接": Connections()
      case "课程管理": CourseManagementView(data: data, date: date)
      case "学期与作息": TermsManagerView(data: data, date: date)
      case "停课与补课": AdjustmentsManagerView(data: data)
      case "日历事件": CalendarEventsView(data: data)
      case "备份与恢复": BackupAndRestoreView()
      case "通知与实时活动": ReminderSettings()
      default: EmptyView()
      }
    }
    .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
      switch result {
      case .success(let url): file = url
      case .failure(let e): store.message = e.localizedDescription
      }
    }
    .sheet(item: $file) { url in ImportReview(url: url) }
    .sheet(isPresented: $showICSExport) { ICSExportSheet(initialDate: date) }
    .sheet(isPresented: $showVisualExport) { VisualExportSheet(initialDate: date) }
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
