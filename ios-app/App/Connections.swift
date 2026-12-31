import DormCore
import SwiftUI

struct Connections: View {
  @EnvironmentObject var store: Store
  @State var url = ""
  @State var label = ""
  @State var user = ""
  @State var password = ""
  @State var code = ""
  @State var token = ""
  @State var space = ""
  @State var newSpaceName = ""
  @State var uploadLocalToNewSpace = true
  @State var creatingSpace = false
  @State var allowInsecureHTTP = false
  @State var type = 0
  @State var spaces = [JSON]()
  @State var create = false
  @State var legacy = false
  @State var confirm = false
  @State var switchPreviewTarget: SwitchTarget?
  @State var testing = false
  @State var testResult: ConnectionTestResult?
  @State var error = ""

  @AppStorage("launch") var launch = true
  @AppStorage("foreground") var foreground = true
  @AppStorage("edit") var edit = true
  @AppStorage("network") var network = true
  @AppStorage("background") var background = true
  @AppStorage("push") var push = true

  enum SwitchTarget: Identifiable {
    case local
    case server(Server)
    case dav(DAV)
    var id: String {
      switch self {
      case .local: return "local"
      case .server(let s): return "server-\(s.id)"
      case .dav(let d): return "dav-\(d.id)"
      }
    }
    var title: String {
      switch self {
      case .local: return "仅本机模式"
      case .server(let s): return "协同服务器 · \(s.label.isEmpty ? s.url : s.label)"
      case .dav(let d): return "WebDAV · \(d.label.isEmpty ? d.url : d.label)"
      }
    }
    var impact: String {
      switch self {
      case .local:
        return "切换到仅本机后将暂停自动同步；现有协同服务器和 WebDAV 的绑定、凭据和历史基线都会完整保留，随时可切回。"
      case .server:
        return "切换到此协同服务器后，后续修改仅向该服务器发布；旧连接的凭据和基线会保留，不会发生重复发布。"
      case .dav(let d):
        let scope = d.format == 4 ? "DPV3/4（课程、颜色与效率数据）" : "DPV3/3（仅课程）"
        return "切换到此 WebDAV（\(scope)）后，后续修改仅向该目录发布；其他连接的凭据和基线会完整保留。"
      }
    }
  }

  var blocked: Bool {
    store.preview || store.busy || store.book.server?.pending != nil
      || store.book.dav?.pending != nil || store.conflict != nil
  }

  private var isHTTPInput: Bool {
    EndpointPolicy.normalize(url).lowercased().hasPrefix("http://")
  }

  private var isPrivateHTTPInput: Bool {
    guard isHTTPInput, let u = URL(string: EndpointPolicy.normalize(url)), let host = u.host else {
      return false
    }
    return EndpointPolicy.isPrivateOrLocalHost(host)
  }

  private var phaseColor: Color {
    switch store.phase {
    case .idle: return .green
    case .offline, .pendingUpload, .partialBudget: return .orange
    case .syncing: return .blue
    case .pendingReceipt, .conflict, .error: return .red
    }
  }

  var body: some View {
    Form {
      // 1. Sync Center Status Overview
      Section("同步中心 · " + store.book.name) {
        HStack {
          Label(store.phase.rawValue, systemImage: store.isOnline ? "arrow.triangle.2.circlepath" : "wifi.slash")
            .foregroundStyle(phaseColor).bold()
          Spacer()
          Text(store.book.mode).font(.caption).padding(.horizontal, 8).padding(.vertical, 3)
            .background(.secondary.opacity(0.15), in: Capsule())
        }
        Text(store.status).font(.footnote)
        LabeledContent("本机版本", value: "local r\(store.book.localRevision)")
        LabeledContent("证据级别", value: store.evidence.rawValue)
        if store.book.mode == "协同服务器", let s = store.book.server {
          LabeledContent("服务器版本", value: "r\(s.revision) · \(store.wsConnected ? "实时已连" : "待机")")
        } else if store.book.mode == "WebDAV", let d = store.book.dav {
          LabeledContent("协议范围", value: d.format == 4 ? "DPV3/4 全量共享" : "DPV3/3 仅课程")
          if let diag = store.v3Diagnostics() {
            LabeledContent(
              "对象缓存 / 待检查",
              value: "\(diag.cachedObjects) 缓存 · \(diag.pendingScans) 目录 / \(diag.pendingTodos) 对象")
          }
        }
        if store.book.mode != "本机" {
          Button("立即同步") { Task { await store.sync() } }
            .disabled(store.busy || store.conflict != nil)
        }
        if let diag = store.lastDiagnostic {
          VStack(alignment: .leading, spacing: 3) {
            Text("诊断：\(diag.category)").font(.caption.bold()).foregroundStyle(.red)
            Text(diag.summary).font(.caption)
            Text(diag.suggestion).font(.caption2).foregroundStyle(.secondary)
          }
        }
        if store.book.server != nil {
          NavigationLink("服务器状态、历史版本与设备管理") { ServerManagementView() }
        }
        if store.book.dav != nil {
          NavigationLink("WebDAV 历史缓存与审计诊断") { WebDAVDiagnosticsView() }
        }
        NavigationLink("同步与发布日志（脱敏）") { SyncLogsView() }
      }

      // 2. Active Conflict or Pending Recovery
      if store.conflict != nil { ConflictReview() }
      if store.book.server?.pending != nil || store.book.dav?.pending != nil {
        RenewCredentials()
      }

      // 3. Saved Connections & Lossless Switching
      Section("已保存连接与切换") {
        if blocked && !store.busy {
          Text("存在待确认提交或未解决冲突，请先恢复或处理后再切换连接。").font(.caption).foregroundStyle(.orange)
        }
        ForEach(store.book.savedServers) { s in
          let active = store.book.mode == "协同服务器" && store.book.server?.id == s.id
          Button {
            if !active { switchPreviewTarget = .server(s) }
          } label: {
            HStack {
              VStack(alignment: .leading, spacing: 2) {
                Text(s.label.isEmpty ? "协同服务器 · \(s.spaceName.isEmpty ? s.space.prefix(8) : Substring(s.spaceName))" : s.label)
                  .foregroundStyle(.primary)
                Text("\(s.url) · r\(s.revision)").font(.caption2).foregroundStyle(.secondary)
              }
              Spacer()
              if active { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green) }
            }
          }.disabled(blocked)
            .swipeActions(edge: .trailing) {
              if !active && !blocked {
                Button("移除", role: .destructive) { removeSavedServer(s) }
              }
            }
        }
        ForEach(store.book.savedDavs) { d in
          let active = store.book.mode == "WebDAV" && store.book.dav?.id == d.id
          Button {
            if !active { switchPreviewTarget = .dav(d) }
          } label: {
            HStack {
              VStack(alignment: .leading, spacing: 2) {
                Text(d.label.isEmpty ? "WebDAV DPV3/\(d.format)" : d.label)
                  .foregroundStyle(.primary)
                Text(d.url).font(.caption2).foregroundStyle(.secondary)
              }
              Spacer()
              if active { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green) }
            }
          }.disabled(blocked)
            .swipeActions(edge: .trailing) {
              if !active && !blocked {
                Button("移除", role: .destructive) { removeSavedDav(d) }
              }
            }
        }
        Button {
          if store.book.mode != "本机" { switchPreviewTarget = .local }
        } label: {
          HStack {
            Text("仅本机 · 保留所有绑定与基线").foregroundStyle(.primary)
            Spacer()
            if store.book.mode == "本机" {
              Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            }
          }
        }.disabled(blocked)
      }

      // 4. Add New Connection (Server / WebDAV)
      Section("添加或连接新地址") {
        Picker("方式", selection: $type) {
          Text("配对码").tag(0)
          Text("账号登录").tag(1)
          Text("WebDAV").tag(2)
        }.pickerStyle(.segmented)

        TextField("备注名称（可选，如 宿舍服务器）", text: $label)
        TextField("https://服务器或 WebDAV 父目录", text: $url).keyboardType(.URL)
          .textInputAutocapitalization(.never).autocorrectionDisabled()

        if isHTTPInput {
          if isPrivateHTTPInput {
            Toggle("确认此地址位于可信内网，允许明文 HTTP", isOn: $allowInsecureHTTP)
              .tint(.orange)
            Text("明文 HTTP 仅限局域网或加密内网（如 Tailscale / 100.93.75.119）。非标准私网地址仍建议配置 HTTPS 反向代理。")
              .font(.caption).foregroundStyle(.orange)
          } else {
            Text("公网地址禁止使用明文 HTTP，请改用 https:// 以保护账号与课表数据。")
              .font(.caption).foregroundStyle(.red)
          }
        }

        if type != 2 {
          Button(testing ? "正在测试连接…" : "测试服务器连接") {
            Task { await testURL() }
          }.disabled(url.isEmpty || testing)
          if let r = testResult {
            VStack(alignment: .leading, spacing: 2) {
              Text(r.ok ? "服务器可达 · \(r.latencyMs) ms · 版本 \(r.serverVersion)" : "连接失败")
                .font(.caption.bold()).foregroundStyle(r.ok ? .green : .red)
              if let diag = r.diagnostic {
                Text("\(diag.category)：\(diag.summary)").font(.caption)
                Text(diag.suggestion).font(.caption2).foregroundStyle(.secondary)
              }
            }
          }
        }

        if type == 0 {
          SecureField("六位配对码", text: $code)
        } else {
          TextField("用户名", text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
          SecureField("密码", text: $password)
        }

        if type == 2 {
          Toggle("在空目录创建共享", isOn: $create)
          Toggle("旧版 v3 课程目录（DPV3/3）", isOn: $legacy)
          Text(legacy ? "DPV3/3 仅同步课程，颜色和效率数据保留在本机。" : "DPV3/4 使用独立共享目录，同步课程、颜色及效率数据。")
            .font(.caption).foregroundStyle(.secondary)
        }

        if !token.isEmpty && type == 1 {
          if !spaces.isEmpty {
            Picker("选择已有空间", selection: $space) {
              Text("请选择").tag("")
              ForEach(spaces.indices, id: \.self) { i in
                Text(spaces[i].str("name")).tag(spaces[i].str("id"))
              }
            }
          }
          DisclosureGroup("或直接创建新的服务器课表空间") {
            TextField("新空间名称（如 2026 春季课表）", text: $newSpaceName)
            Toggle("将当前本机课表作为初始数据", isOn: $uploadLocalToNewSpace)
            Button(creatingSpace ? "正在创建…" : "创建并选中该空间") {
              Task { await createServerSpace() }
            }.disabled(newSpaceName.trimmingCharacters(in: .whitespaces).isEmpty || creatingSpace)
          }
        }

        Button("连接并合并本机数据") { confirm = true }
          .disabled(url.isEmpty || (isHTTPInput && !isPrivateHTTPInput))
        if !error.isEmpty { Text(error).foregroundStyle(.red).font(.caption) }
      }.disabled(blocked)
        .onChange(of: url) {
          spaces = []
          token = ""
          space = ""
          testResult = nil
        }
        .onChange(of: type) {
          spaces = []
          token = ""
          space = ""
          testResult = nil
        }
        .onChange(of: user) {
          spaces = []
          token = ""
          space = ""
        }

      // 5. Auto-Sync Triggers
      Section("自动同步") {
        Toggle("启动时", isOn: $launch)
        Toggle("回到前台", isOn: $foreground)
        Toggle("本机保存后", isOn: $edit)
        Toggle("网络恢复时", isOn: $network)
        Toggle("系统后台刷新", isOn: $background)
        Text("系统决定后台刷新时机。锁屏时跳过同步，解锁后回到前台或点击立即同步。").font(.caption)
          .foregroundStyle(.secondary)
        Toggle("协同服务器实时推送", isOn: $push)
      }
    }
    .navigationTitle("同步与连接")
    .confirmationDialog("将保留并合并当前本机课表，连接到目标地址。", isPresented: $confirm) {
      Button("继续连接") { Task { await connect() } }
    }
    .confirmationDialog(
      switchPreviewTarget?.title ?? "切换连接",
      isPresented: Binding(
        get: { switchPreviewTarget != nil },
        set: { if !$0 { switchPreviewTarget = nil } }
      ),
      titleVisibility: .visible
    ) {
      if let target = switchPreviewTarget {
        Button("确认切换") { applySwitch(target) }
      }
    } message: {
      Text(switchPreviewTarget?.impact ?? "")
    }
  }

  private func removeSavedServer(_ s: Server) {
    let targetId = store.book.id
    store.attempt {
      _ = try store.updateWorkspace(id: targetId) { book in
        book.savedServers.removeAll { $0.id == s.id }
        if book.server?.id == s.id { book.server = book.savedServers.first }
      }
      Vault.delete(s.secret)
    }
  }

  private func removeSavedDav(_ d: DAV) {
    let targetId = store.book.id
    store.attempt {
      _ = try store.updateWorkspace(id: targetId) { book in
        book.savedDavs.removeAll { $0.id == d.id }
        if book.dav?.id == d.id { book.dav = book.savedDavs.first }
      }
      Vault.delete(d.secret)
    }
  }

  private func applySwitch(_ target: SwitchTarget) {
    let targetId = store.book.id
    store.attempt {
      _ = try store.updateWorkspace(id: targetId) { book in
        switch target {
        case .local:
          book.mode = "本机"
        case .server(let s):
          book.server = s
          book.mode = "协同服务器"
        case .dav(let d):
          book.dav = d
          book.mode = "WebDAV"
        }
      }
      store.status = "已切换至" + target.title
      store.refreshSyncIndicators()
      if case .local = target { return }
      Task { await store.sync() }
    }
  }

  @MainActor private func testURL() async {
    testing = true
    error = ""
    testResult = await HTTP.testServerConnection(
      url, allowInsecureHTTP: allowInsecureHTTP)
    testing = false
  }

  @MainActor private func createServerSpace() async {
    guard !token.isEmpty else { return }
    creatingSpace = true
    error = ""
    defer { creatingSpace = false }
    do {
      let client = try HTTP(url, "Bearer " + token, allowInsecureHTTP: allowInsecureHTTP)
      let initial: JSON? =
        uploadLocalToNewSpace
        ? try json(await store.domain.run("validate", store.book.state))
        : nil
      let res = try await client.createSpace(
        name: newSpaceName.trimmingCharacters(in: .whitespacesAndNewlines),
        initialState: initial)
      if let sp = res["space"] as? JSON {
        spaces.append(sp)
        space = sp.str("id")
        newSpaceName = ""
      }
    } catch {
      self.error = error.localizedDescription
    }
  }

  @MainActor func connect() async {
    guard !blocked else { return }
    let targetWorkspaceId = store.book.id
    store.busy = true
    defer { store.busy = false }
    do {
      error = ""
      let endpoint = EndpointPolicy.normalize(url)
      let client = try HTTP(endpoint, "", allowInsecureHTTP: allowInsecureHTTP)
      let allowHTTP = !client.endpoint.isHTTPS
      if type == 2 {
        let secret = try Vault.save(Data((user + ":" + password).utf8).base64EncodedString())
        let dav = DAV(
          url: endpoint, secret: secret, format: legacy ? 3 : 4, create: create,
          label: label.trimmingCharacters(in: .whitespacesAndNewlines),
          allowInsecureHTTP: allowHTTP)
        _ = try store.updateWorkspace(id: targetWorkspaceId) {
          $0.dav = dav
          $0.mode = "WebDAV"
        }
      } else {
        if token.isEmpty {
          var body: JSON = [
            "deviceName": UIDevice.current.name, "platform": "ios", "mode": "device",
          ]
          if type == 0 {
            body["code"] = code.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
          } else {
            body["username"] = user.trimmingCharacters(in: .whitespacesAndNewlines)
            body["password"] = password
          }
          let res = try await client.api(type == 0 ? "pair/exchange" : "auth/login", body)
          guard endpoint == EndpointPolicy.normalize(url) else { throw Failure("地址已更改，请重新连接") }
          token = res.str("deviceToken")
          spaces = res.list("spaces")
          if let paired = res["space"] as? JSON { spaces = [paired] }
          if spaces.count == 1 { space = spaces[0].str("id") }
        }
        guard !token.isEmpty else { throw Failure("服务端未返回设备令牌") }
        if spaces.isEmpty {
          throw Failure("当前账号暂无课表空间，请在下方展开「直接创建新的服务器课表空间」")
        }
        guard let targetSpace = spaces.first(where: { $0.str("id") == space }) else {
          throw Failure("请选择目标课表空间（或新建空间）后再次点击连接")
        }
        let server = Server(
          url: endpoint,
          space: space,
          secret: try Vault.save(token),
          label: label.trimmingCharacters(in: .whitespacesAndNewlines),
          spaceName: targetSpace.str("name"),
          allowInsecureHTTP: allowHTTP,
          username: type == 1 ? user.trimmingCharacters(in: .whitespacesAndNewlines) : nil
        )
        _ = try store.updateWorkspace(id: targetWorkspaceId) {
          $0.server = server
          $0.mode = "协同服务器"
        }
      }
      password = ""
      token = ""
      space = ""
      spaces = []
      code = ""
      label = ""
      store.busy = false
      await store.sync()
    } catch { self.error = error.localizedDescription }
  }
}

struct ConflictReview: View {
  @EnvironmentObject var store: Store
  @State var choices = [String: String]()

  var body: some View {
    Section("关联记录冲突 · 请逐组确认") {
      if let raw = store.conflict, let obj = try? json(raw) {
        let groups = obj.list("groups")
        let isReceiptReplay = obj.str("kind") == "dav-receipt-replay"
        if isReceiptReplay {
          Text("远端发布已确认，但上传期间你进行了新编辑且与远端状态存在重叠。请选择每组保留本机新编辑还是远端版本。")
            .font(.caption).foregroundStyle(.orange)
        }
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
        Button("按选择合并") { resolve(obj, choices) }.disabled(
          groups.contains { choices[$0.str("key")]?.isEmpty != false })
      }
      Button("取消并重新检查") {
        if let db = store.sqlite {
          try? db.clearActiveConflicts(workspaceId: store.book.id.uuidString)
        }
        store.conflict = nil
        store.refreshSyncIndicators()
      }
    }
  }

  func resolve(_ obj: JSON, _ choice: [String: String]) {
    let targetId = store.book.id
    let targetRev = store.book.localRevision
    guard obj.str("book") == targetId.uuidString,
      obj.num("revision") == targetRev,
      obj.str("state") == store.book.state
    else {
      if let db = store.sqlite {
        try? db.clearActiveConflicts(workspaceId: targetId.uuidString)
      }
      store.conflict = nil
      store.message = "课表内容或版本在决策期间已变化，已阻止陈旧决策，请重新同步检查"
      return
    }
    store.attempt {
      if obj.str("kind") == "dav-receipt-replay" {
        let base = obj["base"] as? JSON ?? [:]
        let remote = obj["remote"] as? JSON ?? [:]
        let format = store.book.dav?.format ?? 4
        let replayRes = try json(
          store.domain.call(
            "davReplay", store.book.state,
            [
              "capturedLocal": base,
              "publishedState": remote,
              "format": format,
              "choice": choice,
            ]))
        guard var resolvedState = replayRes["state"] as? JSON else {
          throw Failure("冲突解决结果无效")
        }
        if format == 3 {
          resolvedState["sharedRecords"] = try json(store.book.state)["sharedRecords"] ?? []
        }
        let validated = try store.domain.call("validate", encode(resolvedState))
        _ = try store.updateWorkspace(
          id: targetId, expectedRevision: targetRev, bumpRevision: true
        ) { $0.state = validated }
      } else if var args = obj["args"] as? JSON {
        args["choice"] = choice
        let plan = try store.domain.call("davPlan", store.book.state, args)
        let planObj = try json(plan)
        if planObj.str("status") == "CONFLICT" {
          throw Failure("仍存在未确认的新冲突项，请重新同步检查")
        }
        _ = try store.updateWorkspace(
          id: targetId, expectedRevision: targetRev, bumpRevision: false
        ) {
          $0.dav?.pending = plan
          $0.dav?.pendingCapture = DAVCapture(
            capturedLocal: $0.state, capturedRevision: $0.localRevision)
        }
      }
      if let db = store.sqlite {
        try? db.clearActiveConflicts(workspaceId: targetId.uuidString)
      }
      store.conflict = nil
      store.refreshSyncIndicators()
      Task { await store.sync() }
    }
  }
}

private struct RenewCredentials: View {
  @EnvironmentObject var store: Store
  @State private var user = ""
  @State private var password = ""
  @State private var code = ""
  @State private var confirmQuarantine = false

  var body: some View {
    Section("更新当前连接凭据（保留待确认提交）") {
      if let s = store.book.server, s.pending != nil {
        Text(s.url + " · " + (s.spaceName.isEmpty ? s.space : s.spaceName))
        SecureField("原空间的新配对码", text: $code)
        Button("重新配对并重试") { Task { await renew(pair: true) } }.disabled(code.isEmpty)
      } else if let d = store.book.dav {
        Text(d.url)
        Button("创建独立的本机副本") {
          guard !store.busy, store.book.dav?.pending != nil else { return }
          store.attempt {
            var lib = store.library
            let copy = Book(name: store.book.name + " · 本机副本", state: store.book.state)
            lib.index = lib.books.count
            lib.books.append(copy)
            try store.persist(lib)
            store.status = "本机副本已创建，原课表继续保留待确认的提交"
          }
        }
        Button("隔离无法回读的旧候选并重新检查", role: .destructive) {
          confirmQuarantine = true
        }
        Text("回读长期失败时，可创建独立本机副本或隔离旧候选。隔离会保留所有历史尝试路径防止重复 PUT，并完整保留本机课表。")
          .font(.caption).foregroundStyle(.secondary)
      }
      TextField("用户名", text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
      SecureField("密码", text: $password)
      Button("更新登录并重试") { Task { await renew(pair: false) } }.disabled(user.isEmpty)
      Text("保留原连接、候选字节和基线，仅更新认证凭据。").font(.caption).foregroundStyle(.secondary)
    }.disabled(store.busy || store.conflict != nil)
      .confirmationDialog("隔离当前未确认的 WebDAV 候选？", isPresented: $confirmQuarantine) {
        Button("确认隔离并重新同步", role: .destructive) {
          let targetId = store.book.id
          store.attempt {
            _ = try store.updateWorkspace(id: targetId) { $0.dav?.quarantinePending() }
            store.logSync(
              workspaceId: targetId, mode: "WebDAV", phase: "quarantine-pending",
              detail: "用户手动隔离未确认候选（保留历史尝试路径防重传）")
            store.refreshSyncIndicators()
          }
          Task { await store.sync() }
        }
      } message: {
        Text("本机课表修改会完整保留；已尝试过的不可变路径会继续锁定防重传，随后重新扫描远端并生成新路径提交。")
      }
  }

  @MainActor private func renew(pair: Bool) async {
    guard !store.busy, store.conflict == nil else { return }
    let targetId = store.book.id
    store.busy = true
    do {
      if var s = store.book.server, s.pending != nil {
        var body: JSON = [
          "deviceName": UIDevice.current.name, "platform": "ios", "mode": "device",
        ]
        if pair {
          body["code"] = code.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        } else {
          body["username"] = user.trimmingCharacters(in: .whitespacesAndNewlines)
          body["password"] = password
        }
        let answer = try await HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
          .api(pair ? "pair/exchange" : "auth/login", body)
        let token = answer.str("deviceToken")
        let spaces = (answer["space"] as? JSON).map { [$0] } ?? answer.list("spaces")
        guard !token.isEmpty,
          try s.renew(spaces: spaces.map { $0.str("id") }, save: { try Vault.save(token) })
        else { throw Failure("凭据不属于当前空间") }
        _ = try store.updateWorkspace(id: targetId) { $0.server = s }
      } else if var d = store.book.dav, d.pending != nil, !pair {
        d.secret = try Vault.save(Data((user + ":" + password).utf8).base64EncodedString())
        _ = try store.updateWorkspace(id: targetId) { $0.dav = d }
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
