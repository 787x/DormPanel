import SwiftUI
import UniformTypeIdentifiers

struct Welcome: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  @State private var importing = false
  @State private var file: URL?
  @State private var name = ""
  var body: some View {
    NavigationStack {
      Form {
        Section("独立使用") {
          TextField("新课表名称", text: $name)
          Button("新建本机课表") {
            store.select(nil, name: name)
            dismiss()
          }
          .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || store.busy)
          Button("将文件导入当前课表") { importing = true }
          Button("打开独立示例课表") {
            store.select(nil, name: "示例课表", sample: true)
            dismiss()
          }.disabled(store.busy)
        }
        Section("连接当前课表 · " + store.book.name) {
          NavigationLink("连接协同服务器") { Connections() }
          NavigationLink("加入 WebDAV") { Connections(type: 2) }
        }
      }
      .navigationTitle("开始使用")
      .toolbar { Button("完成") { dismiss() } }
      .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
        store.attempt { file = try result.get() }
      }
      .sheet(item: $file) { url in ImportReview(url: url) }
      .editorError(store)
    }
  }
}
