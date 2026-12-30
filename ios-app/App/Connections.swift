import DormCore
import SwiftUI

struct Connections: View {
  @EnvironmentObject var store: Store
  @State var url = ""
  @State var user = ""
  @State var password = ""
  @State var code = ""
  @State var token = ""
  @State var space = ""
  @State var type = 0
  @State var spaces = [JSON]()
  @State var create = false
  @State var legacy = false
  @State var confirm = false
  @State var error = ""
  @AppStorage("launch") var launch = true
  @AppStorage("foreground") var foreground = true
  @AppStorage("edit") var edit = true
  @AppStorage("network") var network = true
  @AppStorage("background") var background = true
  @AppStorage("push") var push = true
  var blocked: Bool {
    store.preview || store.busy || store.book.server?.pending != nil || store.book.dav?.pending != nil
      || store.conflict != nil
  }
  var body: some View {
    Form {
      Section("当前方式 · " + store.book.mode) {
        Text(store.status).font(.footnote)
        if store.book.mode != "本机" {
          Button("立即同步") { Task { await store.sync() } }.disabled(store.busy)
        }
        if blocked && !store.busy { Text("请先恢复待确认的提交或处理冲突，再切换连接。") }
        Group {
          if let s = store.book.server { Button("协同服务器 · " + s.url) { switchMode("协同服务器") } }
          if let d = store.book.dav { Button("WebDAV · " + d.url) { switchMode("WebDAV") } }
          Button("仅本机 · 保留绑定") { switchMode("本机") }
        }.disabled(blocked)
      }
      if store.conflict != nil { ConflictReview() }
      if store.book.server?.pending != nil || store.book.dav?.pending != nil {
        RenewCredentials()
      }
      Section("添加或替换连接") {
        Picker("方式", selection: $type) {
          Text("配对码").tag(0)
          Text("账号登录").tag(1)
          Text("WebDAV").tag(2)
        }.pickerStyle(.segmented)
        TextField("https://服务器或 WebDAV 父目录", text: $url).keyboardType(.URL)
          .textInputAutocapitalization(.never).autocorrectionDisabled()
        if type == 0 {
          SecureField("六位配对码", text: $code)
        } else {
          TextField("用户名", text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
          SecureField("密码", text: $password)
        }
        if type == 2 {
          Toggle("在空目录创建共享", isOn: $create)
          Toggle("旧版 v3 课程目录（DPV3/3）", isOn: $legacy)
          Text(legacy ? "此目录只同步课程，颜色和效率数据保存在本机。" : "使用 dormpanel-sync-v3-shared 目录，同步课程、颜色及效率数据。")
            .font(.caption)
        }
        if !spaces.isEmpty {
          Picker("选择空间", selection: $space) {
            Text("请选择").tag("")
            ForEach(spaces.indices, id: \.self) { i in
              Text(spaces[i].str("name")).tag(spaces[i].str("id"))
            }
          }
        }
        if url.hasPrefix("http://") { Text("此地址使用明文 HTTP。仅在可信的加密内网使用。").foregroundStyle(.orange) }
        Button("连接并合并本机数据") { confirm = true }.disabled(url.isEmpty)
        if !error.isEmpty { Text(error).foregroundStyle(.red) }
      }.disabled(blocked)
        .onChange(of: url) {
          spaces = []
          token = ""
          space = ""
        }
        .onChange(of: type) {
          spaces = []
          token = ""
          space = ""
        }
        .onChange(of: user) {
          spaces = []
          token = ""
          space = ""
        }
      Section("自动同步") {
        Toggle("启动时", isOn: $launch)
        Toggle("回到前台", isOn: $foreground)
        Toggle("本机保存后", isOn: $edit)
        Toggle("网络恢复时", isOn: $network)
        Toggle("系统后台刷新", isOn: $background)
        Text("系统决定刷新时间。锁屏时跳过同步，解锁后可回到前台或点立即同步。").font(.caption)
        Toggle("协同服务器推送更新", isOn: $push)
      }
    }.navigationTitle("同步与连接")
      .confirmationDialog("将合并当前课表，并替换同类型的旧连接。", isPresented: $confirm) {
        Button("继续") { Task { await connect() } }
      }
  }
  func switchMode(_ mode: String) {
    if store.attempt({ try store.update { $0.mode = mode } }) {
      store.status = "已切换至" + mode
      Task { await store.sync() }
    }
  }
  @MainActor func connect() async {
    guard !blocked else { return }
    store.busy = true
    defer { store.busy = false }
    do {
      error = ""
      let endpoint = url
      let client = try HTTP(endpoint)
      if type == 2 {
        let secret = try Vault.save(Data((user + ":" + password).utf8).base64EncodedString())
        let dav = DAV(url: url, secret: secret, format: legacy ? 3 : 4, create: create)
        try store.update {
          $0.dav = dav
          $0.mode = "WebDAV"
        }
      } else {
        if token.isEmpty {
          var body: JSON = ["deviceName": "DormPanel iOS", "platform": "ios", "mode": "device"]
          if type == 0 {
            body["code"] = code
          } else {
            body["username"] = user
            body["password"] = password
          }
          let res = try await client.api(type == 0 ? "pair/exchange" : "auth/login", body)
          guard endpoint == url else { throw Failure("地址已更改，请重新连接") }
          token = res.str("deviceToken")
          spaces = res.list("spaces")
          if let paired = res["space"] as? JSON { spaces = [paired] }
          if spaces.count == 1 { space = spaces[0].str("id") }
        }
        guard !token.isEmpty, !spaces.isEmpty else {
          token = ""
          throw Failure("请先在服务端创建课表空间")
        }
        guard spaces.contains(where: { $0.str("id") == space }) else {
          throw Failure("请选择目标空间后再次连接")
        }
        let server = Server(url: url, space: space, secret: try Vault.save(token))
        try store.update {
          $0.server = server
          $0.mode = "协同服务器"
        }
      }
      password = ""
      token = ""
      space = ""
      spaces = []
      code = ""
      store.busy = false
      await store.sync()
    } catch { self.error = error.localizedDescription }
  }
}
struct ConflictReview: View {
  @EnvironmentObject var store: Store
  @State var choices = [String: String]()
  var body: some View {
    Section("关联记录冲突") {
      if let raw = store.conflict, let obj = try? json(raw), let args = obj["args"] as? JSON {
        let groups = obj.list("groups")
        ForEach(groups.indices, id: \.self) { i in
          let group = groups[i]
          let key = group.str("key")
          DisclosureGroup("第 \(i+1) 组 · " + key) {
            ForEach(["base", "local", "remote"], id: \.self) { side in
              Text(side == "base" ? "共同基线" : side == "local" ? "本机" : "远端").bold()
              Text((try? encode(group[side] ?? NSNull())) ?? "—").font(.caption).textSelection(
                .enabled)
            }
          }
          Picker("保留", selection: Binding(get: { choices[key] ?? "" }, set: { choices[key] = $0 }))
          {
            Text("未选").tag("")
            Text("本机").tag("local")
            Text("远端").tag("remote")
          }.pickerStyle(.segmented)
        }
        Button("按选择合并") { resolve(obj, args, choices) }.disabled(
          groups.contains { choices[$0.str("key")]?.isEmpty != false })
      }
      Button("取消并重新检查") { store.conflict = nil }
    }
  }
  func resolve(_ obj: JSON, _ args: JSON, _ choice: [String: String]) {
    guard obj.str("state") == store.book.state, obj.str("book") == store.book.id.uuidString else {
      store.conflict = nil
      store.message = "内容已变化，请重新同步"
      return
    }
    store.attempt {
      var a = args
      a["choice"] = choice
      let plan = try store.domain.call("dav", store.book.state, a)
      try store.update { $0.dav?.pending = plan }
      store.conflict = nil
      Task { await store.sync() }
    }
  }
}

private struct RenewCredentials: View {
  @EnvironmentObject var store: Store
  @State private var user = ""
  @State private var password = ""
  @State private var code = ""

  var body: some View {
    Section("更新当前连接凭据") {
      if let s = store.book.server, s.pending != nil {
        Text(s.url + " · " + s.space)
        SecureField("原空间的新配对码", text: $code)
        Button("重新配对并重试") { Task { await renew(pair: true) } }.disabled(code.isEmpty)
      } else if let d = store.book.dav {
        Text(d.url)
        Button("创建可编辑的本机副本") {
          guard !store.busy, store.book.dav?.pending != nil else { return }
          store.attempt {
            var lib = store.library
            let copy = Book(name: store.book.name + " · 本机副本", state: store.book.state)
            lib.index = lib.books.count
            lib.books.append(copy)
            try store.persist(lib)
            store.status = "本机副本，原课表保留待确认的提交"
          }
        }
        Text("回读长期失败时，可在副本继续编辑。原课表的候选和连接保留，副本不会自动同步。").font(.caption)
      }
      TextField("用户名", text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
      SecureField("密码", text: $password)
      Button("更新登录并重试") { Task { await renew(pair: false) } }.disabled(user.isEmpty)
      Text("保留待确认数据，仅更新原连接的凭据。").font(.caption)
    }.disabled(store.busy || store.conflict != nil)
  }

  @MainActor private func renew(pair: Bool) async {
    guard !store.busy, store.conflict == nil else { return }
    store.busy = true
    do {
      if var s = store.book.server, s.pending != nil {
        var body: JSON = ["deviceName": "DormPanel iOS", "platform": "ios", "mode": "device"]
        if pair { body["code"] = code }
        else {
          body["username"] = user
          body["password"] = password
        }
        let answer = try await HTTP(s.url).api(pair ? "pair/exchange" : "auth/login", body)
        let token = answer.str("deviceToken")
        let spaces = (answer["space"] as? JSON).map { [$0] } ?? answer.list("spaces")
        guard !token.isEmpty,
          try s.renew(spaces: spaces.map { $0.str("id") }, save: { try Vault.save(token) })
        else { throw Failure("凭据不属于当前空间") }
        try store.update { $0.server = s }
      } else if var d = store.book.dav, d.pending != nil, !pair {
        d.secret = try Vault.save(Data((user + ":" + password).utf8).base64EncodedString())
        try store.update { $0.dav = d }
      }
      password = ""
      code = ""
      store.busy = false
      await store.sync()
    } catch {
      store.busy = false
      store.message = error.localizedDescription
    }
  }
}
