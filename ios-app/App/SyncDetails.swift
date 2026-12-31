import DormCore
import SwiftUI
import UIKit

struct ServerManagementView: View {
  @EnvironmentObject var store: Store
  @Environment(\.openURL) private var openURL
  @State private var testResult: ConnectionTestResult?
  @State private var testing = false

  // Revisions
  @State private var revisions = [JSON]()
  @State private var loadingRevisions = false
  @State private var revisionError = ""

  // On-demand admin session (memory-only; password is never persisted)
  @State private var adminSession: ServerAdminSession?
  @State private var authUser = ""
  @State private var authPassword = ""
  @State private var authenticating = false
  @State private var adminError = ""

  // Admin actions
  @State private var devices = [JSON]()
  @State private var pairingCode = ""
  @State private var pairingExpires = ""
  @State private var newSpaceName = ""
  @State private var revokeTargetId = ""
  @State private var confirmDisconnect = false

  private var server: Server? { store.book.server }

  var body: some View {
    Form {
      if let s = server {
        Section("服务器状态") {
          LabeledContent("地址", value: s.url)
          LabeledContent("传输安全", value: s.url.lowercased().hasPrefix("https://") ? "HTTPS 加密" : "内网 HTTP（已确认）")
          LabeledContent("空间", value: s.spaceName.isEmpty ? s.space : "\(s.spaceName) (\(s.space.prefix(8)))")
          LabeledContent("已确认版本", value: "r\(s.revision)")
          LabeledContent("实时通道", value: store.wsConnected ? "WebSocket 已连接" : "重连或待机中")
          LabeledContent("同步阶段", value: store.phase.rawValue)
          LabeledContent("证据级别", value: store.evidence.rawValue)
          if let last = s.lastSyncAt {
            LabeledContent("最近同步", value: last.formatted(date: .abbreviated, time: .shortened))
          }
          if let err = s.lastError, !err.isEmpty {
            Text("最近错误：\(err)").font(.caption).foregroundStyle(.red)
          }
          Button(testing ? "正在测试连接…" : "测试服务器连接与诊断") {
            Task { await runConnectionTest(s) }
          }.disabled(testing)
          if let r = testResult {
            VStack(alignment: .leading, spacing: 4) {
              Text(r.ok ? "连接正常 · 延迟 \(r.latencyMs) ms · 版本 \(r.serverVersion)" : "连接异常（\(r.latencyMs) ms）")
                .font(.caption.bold())
                .foregroundStyle(r.ok ? .green : .red)
              if let diag = r.diagnostic {
                Text("\(diag.category)：\(diag.summary)").font(.caption)
                Text(diag.suggestion).font(.caption2).foregroundStyle(.secondary)
              }
            }
          }
        }

        Section("历史版本与恢复") {
          Button(loadingRevisions ? "正在加载历史版本…" : "刷新服务器历史版本") {
            Task { await loadRevisions(s) }
          }.disabled(loadingRevisions)
          if !revisionError.isEmpty {
            Text(revisionError).font(.caption).foregroundStyle(.red)
          }
          ForEach(revisions.indices, id: \.self) { i in
            let rev = revisions[i]
            let num = rev.num("revision")
            NavigationLink {
              RevisionCompareView(server: s, revision: num, summary: rev.str("summary"))
            } label: {
              VStack(alignment: .leading, spacing: 2) {
                HStack {
                  Text("版本 r\(num)").bold()
                  Spacer()
                  if num == s.revision {
                    Text("当前").font(.caption2).foregroundStyle(.green)
                  }
                }
                if !rev.str("summary").isEmpty {
                  Text(rev.str("summary")).font(.caption).foregroundStyle(.secondary)
                }
                if !rev.str("mergeNote").isEmpty {
                  Text(rev.str("mergeNote")).font(.caption2).foregroundStyle(.orange)
                }
              }
            }
          }
        }

        Section("配对码、空间重命名与已绑定设备") {
          if let session = adminSession {
            Text("已通过账号「\(session.username)」临时授权管理会话（退出页面自动失效）。")
              .font(.caption).foregroundStyle(.green)

            Button("生成 6 位配对码") {
              Task { await generatePairing(s, session: session) }
            }
            if !pairingCode.isEmpty {
              HStack {
                Text(pairingCode).font(.title2.monospaced().bold())
                Spacer()
                Button("复制") { UIPasteboard.general.string = pairingCode }
              }
              if !pairingExpires.isEmpty {
                Text("有效期至：\(pairingExpires)").font(.caption2).foregroundStyle(.secondary)
              }
            }

            HStack {
              TextField("新空间名称", text: $newSpaceName)
              Button("重命名") {
                Task { await renameSpace(s, session: session) }
              }.disabled(newSpaceName.trimmingCharacters(in: .whitespaces).isEmpty)
            }

            Button("刷新已绑定设备（\(devices.count)）") {
              Task { await loadDevices(s, session: session) }
            }
            ForEach(devices.indices, id: \.self) { i in
              let dev = devices[i]
              HStack {
                VStack(alignment: .leading, spacing: 2) {
                  Text(dev.str("name").isEmpty ? "未命名设备" : dev.str("name")).font(.subheadline)
                  Text("\(dev.str("platform")) · ID \(dev.str("id").prefix(8))")
                    .font(.caption2).foregroundStyle(.secondary)
                }
                Spacer()
                Button("撤销", role: .destructive) {
                  revokeTargetId = dev.str("id")
                }.buttonStyle(.bordered)
              }
            }
          } else {
            Text("设备令牌仅授权同步与历史恢复。查看设备列表、撤销设备、生成配对码或重命名空间需要账号会话认证，不会保存密码。")
              .font(.caption).foregroundStyle(.secondary)
            TextField("账号用户名", text: $authUser)
              .textInputAutocapitalization(.never).autocorrectionDisabled()
            SecureField("账号密码", text: $authPassword)
            Button(authenticating ? "正在验证…" : "验证账号以管理设备与配对码") {
              Task { await authenticateAdmin(s) }
            }.disabled(authUser.isEmpty || authPassword.isEmpty || authenticating)
            if let webURL = URL(string: s.url) {
              Button("在浏览器打开服务器 Web 管理端") { openURL(webURL) }
            }
          }
          if !adminError.isEmpty {
            Text(adminError).font(.caption).foregroundStyle(.red)
          }
        }

        Section("连接操作") {
          Button("安全退出并断开当前服务器连接", role: .destructive) {
            confirmDisconnect = true
          }.disabled(store.busy || s.pending != nil)
          if s.pending != nil {
            Text("存在待确认的提交，请先恢复凭据或确认同步结果后再断开。").font(.caption)
          }
        }
      } else {
        Text("当前工作区未绑定协同服务器。")
      }
    }
    .navigationTitle("服务器状态与管理")
    .task {
      if let s = server {
        authUser = s.username ?? ""
        newSpaceName = s.spaceName
        await loadRevisions(s)
      }
    }
    .confirmationDialog("撤销该设备的访问令牌？", isPresented: Binding(
      get: { !revokeTargetId.isEmpty },
      set: { if !$0 { revokeTargetId = "" } }
    )) {
      Button("撤销设备", role: .destructive) {
        if let s = server, let session = adminSession {
          let target = revokeTargetId
          revokeTargetId = ""
          Task { await revokeDevice(s, id: target, session: session) }
        }
      }
    }
    .confirmationDialog("断开当前协同服务器连接？本机课表数据将完整保留。", isPresented: $confirmDisconnect) {
      Button("仅断开连接（保留本机数据）", role: .destructive) {
        disconnectServer()
      }
    }
  }

  @MainActor private func runConnectionTest(_ s: Server) async {
    testing = true
    testResult = await HTTP.testServerConnection(s.url, allowInsecureHTTP: s.allowInsecureHTTP)
    testing = false
  }

  @MainActor private func loadRevisions(_ s: Server) async {
    loadingRevisions = true
    revisionError = ""
    defer { loadingRevisions = false }
    do {
      let client = try HTTP(
        s.url, "Bearer " + Vault.read(s.secret), allowInsecureHTTP: s.allowInsecureHTTP)
      revisions = try await client.listRevisions(spaceId: s.space, limit: 50)
    } catch {
      revisionError = error.localizedDescription
    }
  }

  @MainActor private func authenticateAdmin(_ s: Server) async {
    authenticating = true
    adminError = ""
    defer { authenticating = false }
    do {
      let client = try HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
      let session = try await client.sessionLogin(username: authUser, password: authPassword)
      authPassword = ""
      adminSession = session
      devices = try await client.listDevices(session: session)
    } catch {
      adminError = error.localizedDescription
    }
  }

  @MainActor private func loadDevices(_ s: Server, session: ServerAdminSession) async {
    adminError = ""
    do {
      let client = try HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
      devices = try await client.listDevices(session: session)
    } catch {
      adminError = error.localizedDescription
    }
  }

  @MainActor private func revokeDevice(_ s: Server, id: String, session: ServerAdminSession) async {
    adminError = ""
    do {
      let client = try HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
      try await client.revokeDevice(id: id, session: session)
      devices = try await client.listDevices(session: session)
    } catch {
      adminError = error.localizedDescription
    }
  }

  @MainActor private func generatePairing(_ s: Server, session: ServerAdminSession) async {
    adminError = ""
    do {
      let client = try HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
      let res = try await client.generatePairingCode(spaceId: s.space, session: session)
      pairingCode = res.str("code")
      if let ts = res["expiresAt"] as? Double {
        pairingExpires = Date(timeIntervalSince1970: ts / 1000).formatted(
          date: .omitted, time: .shortened)
      }
    } catch {
      adminError = error.localizedDescription
    }
  }

  @MainActor private func renameSpace(_ s: Server, session: ServerAdminSession) async {
    adminError = ""
    let trimmed = newSpaceName.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    let targetId = store.book.id
    do {
      let client = try HTTP(s.url, "", allowInsecureHTTP: s.allowInsecureHTTP)
      _ = try await client.renameSpace(spaceId: s.space, name: trimmed, session: session)
      _ = try store.updateWorkspace(id: targetId) { $0.server?.spaceName = trimmed }
      store.message = "空间已重命名为「\(trimmed)」"
    } catch {
      adminError = error.localizedDescription
    }
  }

  private func disconnectServer() {
    guard let s = server else { return }
    let targetId = store.book.id
    store.attempt {
      _ = try store.updateWorkspace(id: targetId) {
        $0.savedServers.removeAll { $0.id == s.id }
        $0.server = $0.savedServers.first
        if $0.mode == "协同服务器" {
          $0.mode = "本机"
        }
      }
      // Delete Keychain credential only AFTER durable DB commit succeeds.
      Vault.delete(s.secret)
      store.status = "已安全断开协同服务器，本机数据保留"
    }
  }
}

struct RevisionCompareView: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) private var dismiss
  let server: Server
  let revision: Int
  let summary: String

  @State private var detail: JSON?
  @State private var loading = true
  @State private var error = ""
  @State private var confirmRevert = false
  @State private var reverting = false

  var body: some View {
    Form {
      Section("版本信息") {
        LabeledContent("目标版本", value: "r\(revision)")
        if !summary.isEmpty { LabeledContent("提交摘要", value: summary) }
        if let d = detail {
          if !d.str("mergeNote").isEmpty { LabeledContent("合并说明", value: d.str("mergeNote")) }
          LabeledContent("内容哈希", value: String(d.str("businessHash").prefix(16)))
        }
      }
      Section("与当前版本的差异") {
        if loading {
          ProgressView("正在加载版本差异…")
        } else if !error.isEmpty {
          Text(error).foregroundStyle(.red)
        } else if let diff = detail?["diffAgainstCurrent"] as? JSON {
          let text = (try? encode(diff)) ?? "{}"
          Text(text).font(.caption.monospaced()).textSelection(.enabled)
        } else {
          Text("与当前版本内容一致或无差异详情").foregroundStyle(.secondary)
        }
      }
      Section {
        Button(reverting ? "正在恢复…" : "恢复服务器空间到版本 r\(revision)", role: .destructive) {
          confirmRevert = true
        }.disabled(loading || reverting || store.busy)
        Text("恢复会在服务端生成一条新版本记录，保留所有历史快照，可随时再次回退。").font(.caption)
          .foregroundStyle(.secondary)
      }
    }
    .navigationTitle("版本 r\(revision) 比较")
    .task { await loadDetail() }
    .confirmationDialog("确认将服务器空间恢复到 r\(revision)？", isPresented: $confirmRevert) {
      Button("确认恢复", role: .destructive) { Task { await revert() } }
    }
  }

  @MainActor private func loadDetail() async {
    loading = true
    error = ""
    defer { loading = false }
    do {
      let client = try HTTP(
        server.url, "Bearer " + Vault.read(server.secret),
        allowInsecureHTTP: server.allowInsecureHTTP)
      detail = try await client.getRevisionDetail(spaceId: server.space, revision: revision)
    } catch {
      self.error = error.localizedDescription
    }
  }

  @MainActor private func revert() async {
    reverting = true
    error = ""
    defer { reverting = false }
    do {
      let client = try HTTP(
        server.url, "Bearer " + Vault.read(server.secret),
        allowInsecureHTTP: server.allowInsecureHTTP)
      _ = try await client.revertSpace(spaceId: server.space, revision: revision)
      await store.sync()
      store.message = "已恢复到版本 r\(revision) 并同步到本机"
      dismiss()
    } catch {
      self.error = error.localizedDescription
    }
  }
}

struct WebDAVDiagnosticsView: View {
  @EnvironmentObject var store: Store

  var body: some View {
    Form {
      if let d = store.book.dav {
        Section("WebDAV v3 连接信息") {
          LabeledContent("地址", value: d.url)
          LabeledContent("协议格式", value: d.format == 4 ? "DPV3/4（全量共享）" : "DPV3/3（仅课程）")
          LabeledContent("Writer ID", value: String(d.writer.prefix(12)))
          if let ds = d.datasetId { LabeledContent("Dataset ID", value: String(ds.prefix(12))) }
          if let ep = d.activeEpoch { LabeledContent("活跃分代", value: String(ep.prefix(12))) }
          if let base = d.baseline { LabeledContent("本机基线", value: String(base.prefix(16))) }
          LabeledContent("证据级别", value: store.evidence.rawValue)
          LabeledContent("其他设备状态", value: SyncEvidenceLevel.otherDevicesUnknown.rawValue)
          if let last = d.lastSyncAt {
            LabeledContent("最近检查", value: last.formatted(date: .abbreviated, time: .shortened))
          }
        }

        if let diag = store.v3Diagnostics() {
          Section("持久化对象缓存与增量索引") {
            LabeledContent("已缓存不可变对象", value: "\(diag.cachedObjects) 个")
            LabeledContent(
              "缓存占用空间",
              value: ByteCountFormatter.string(fromByteCount: diag.cachedBytes, countStyle: .file))
            LabeledContent("已验证历史节点", value: "\(diag.verifiedNodes) 个")
            LabeledContent("活跃前沿分支数", value: "\(diag.frontierCount)")
            LabeledContent("已发现分代数", value: "\(diag.epochCount)")
            LabeledContent("待扫描目录", value: "\(diag.pendingScans)")
            LabeledContent("待验证对象", value: "\(diag.pendingTodos)")
            LabeledContent("历史异常项", value: "\(diag.observedErrors)")
            LabeledContent("初始目录发现", value: diag.initialComplete ? "已完成" : "分轮推进中")
            LabeledContent("旧历史回读审计", value: d.oldHistoryAuditComplete ? "已完成" : "尚未完成")
          }
        }

        Section("历史维护操作") {
          Button("继续推进历史检查与同步") { Task { await store.sync() } }
            .disabled(store.busy)
          Button("执行一轮旧历史完整性审计（抽检 16 个对象）") {
            Task { await store.auditV3History() }
          }.disabled(store.busy)
          Text("每轮同步受 512 请求 / 64 MiB / 90 秒预算保护，达到上限自动保存进度并在下轮或重启后继续。旧分代对象绝不会被自动删除。")
            .font(.caption).foregroundStyle(.secondary)
        }
      } else {
        Text("当前工作区未绑定 WebDAV。")
      }
    }.navigationTitle("WebDAV 历史与诊断")
  }
}

struct SyncLogsView: View {
  @EnvironmentObject var store: Store
  @State private var logs = [PublishLogEntry]()
  @State private var copied = false

  var body: some View {
    List {
      Section {
        Button(copied ? "已复制脱敏诊断摘要" : "复制脱敏诊断报告") {
          let lines = logs.prefix(30).map { entry in
            "[\(entry.createdAt.ISO8601Format())] \(entry.mode) \(entry.phase) \(entry.targetPath ?? "-") \(entry.hash?.prefix(12) ?? "-") \(entry.detail)"
          }
          let header =
            "DormPanel iOS Sync Diagnostics\nMode: \(store.book.mode)\nPhase: \(store.phase.rawValue)\nEvidence: \(store.evidence.rawValue)\nLocalRev: \(store.book.localRevision)\nOnline: \(store.isOnline)\n"
          UIPasteboard.general.string = header + lines.joined(separator: "\n")
          copied = true
        }
        Text("日志不包含密码、设备令牌或课程正文内容。").font(.caption).foregroundStyle(.secondary)
      }
      Section("最近记录（\(logs.count)）") {
        if logs.isEmpty {
          Text("暂无同步记录").foregroundStyle(.secondary)
        }
        ForEach(logs) { item in
          VStack(alignment: .leading, spacing: 3) {
            HStack {
              Text("\(item.mode) · \(item.phase)").font(.caption.bold())
              Spacer()
              Text(item.createdAt.formatted(date: .omitted, time: .standard))
                .font(.caption2).foregroundStyle(.secondary)
            }
            Text(item.detail).font(.caption)
            if let p = item.targetPath {
              Text(p).font(.caption2.monospaced()).foregroundStyle(.secondary)
            }
          }
        }
      }
    }
    .navigationTitle("同步与发布日志")
    .onAppear { logs = store.recentLogs(limit: 50) }
  }
}
