import DormCore
import SwiftUI

struct MemoView: View {
  @EnvironmentObject var store: Store
  let data: JSON

  @State private var search = ""
  @State private var filterConflictsOnly = false
  @State private var selectedMemoId: String?
  @State private var creatingNew = false
  @State private var isWideSplit = false
  @State private var deleteTarget: JSON?
  @State private var compareConflictPair: (copy: JSON, original: JSON?)?
  @SceneStorage("memoTop") private var memoTop: String?

  private var allMemos: [JSON] { data.list("memos") }
  private var conflictCount: Int {
    allMemos.filter { MemoConflictHelper.isConflictCopy(title: $0.str("title")) }.count
  }

  private var filteredMemos: [JSON] {
    allMemos.filter { m in
      if filterConflictsOnly && !MemoConflictHelper.isConflictCopy(title: m.str("title")) {
        return false
      }
      if search.isEmpty { return true }
      return m.str("title").localizedCaseInsensitiveContains(search)
        || m.str("body").localizedCaseInsensitiveContains(search)
    }
  }

  var body: some View {
    GeometryReader { g in
      let split = g.size.width >= 700
      Group {
        if split {
          HStack(spacing: 0) {
            memoList(split: true)
              .frame(width: min(340, g.size.width * 0.36))
            Divider()
            Group {
              if creatingNew {
                MemoEditorPane(
                  memo: nil,
                  isInline: true,
                  onClose: { creatingNew = false },
                  onSavedId: { id in
                    creatingNew = false
                    selectedMemoId = id
                  }
                )
              } else if let id = selectedMemoId,
                let memo = allMemos.first(where: { $0.str("id") == id })
              {
                MemoEditorPane(
                  memo: memo,
                  isInline: true,
                  onClose: { selectedMemoId = nil },
                  onSavedId: { _ in }
                )
                .id(id)
              } else {
                ContentUnavailableView(
                  "选择或新建备忘",
                  systemImage: "note.text",
                  description: Text("iPad 双栏编辑模式：在左侧选择备忘，或点击右上角新建"))
              }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
          }
        } else {
          memoList(split: false)
        }
      }
      .onAppear { isWideSplit = split }
      .onChange(of: split) { _, val in isWideSplit = val }
    }
    .navigationTitle("备忘")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button("新建备忘", systemImage: "square.and.pencil") {
          creatingNew = true
        }
      }
    }
    .sheet(isPresented: Binding(
      get: { creatingNew && !isWideSplit },
      set: { if !$0 { creatingNew = false } }
    )) {
      NavigationStack {
        MemoEditorPane(memo: nil, isInline: false, onClose: { creatingNew = false }, onSavedId: { _ in creatingNew = false })
      }
    }
    .confirmationDialog(
      "确认删除此备忘？",
      isPresented: Binding(get: { deleteTarget != nil }, set: { if !$0 { deleteTarget = nil } })
    ) {
      Button("永久删除", role: .destructive) {
        if let m = deleteTarget {
          let id = m.str("id")
          if store.edit("edit", ["edits": [["action": "deleteMemo", "id": id] as JSON]]) {
            if selectedMemoId == id { selectedMemoId = nil }
          }
        }
      }
    } message: {
      Text("删除「\(deleteTarget?.str("title") ?? "")」后无法撤销。")
    }
    .sheet(item: Binding(
      get: { compareConflictPair.map { IdentifiableConflictPair(copy: $0.copy, original: $0.original) } },
      set: { if $0 == nil { compareConflictPair = nil } }
    )) { pair in
      MemoConflictCopySheet(copy: pair.copy, original: pair.original) {
        compareConflictPair = nil
      }
    }
    .editorError(store)
  }

  @ViewBuilder
  private func memoList(split: Bool) -> some View {
    List {
      if conflictCount > 0 {
        Section {
          Toggle("仅查看冲突／离线副本（\(conflictCount)）", isOn: $filterConflictsOnly)
            .tint(.orange)
        }
      }
      if filteredMemos.isEmpty {
        ContentUnavailableView(
          search.isEmpty ? "暂无备忘" : "未找到匹配备忘",
          systemImage: "note.text",
          description: Text(search.isEmpty ? "点击右上角新建备忘，支持长文本与草稿保护" : "尝试其他标题或正文关键词"))
      }
      ForEach(filteredMemos.indices, id: \.self) { i in
        let m = filteredMemos[i]
        let id = m.str("id")
        let isCopy = MemoConflictHelper.isConflictCopy(title: m.str("title"))
        Group {
          if split {
            Button {
              creatingNew = false
              selectedMemoId = id
            } label: {
              memoRowContent(m, isCopy: isCopy, selected: selectedMemoId == id)
            }
            .foregroundStyle(.primary)
          } else {
            NavigationLink {
              MemoEditorPane(memo: m, isInline: false, onClose: {}, onSavedId: { _ in })
            } label: {
              memoRowContent(m, isCopy: isCopy, selected: false)
            }
          }
        }
        .id(id)
        .swipeActions(edge: .trailing) {
          Button("删除", role: .destructive) { deleteTarget = m }
          if isCopy {
            Button("对比原稿") {
              let base = MemoConflictHelper.baseTitle(from: m.str("title"))
              let orig = allMemos.first { $0.str("id") != id && $0.str("title") == base }
              compareConflictPair = (m, orig)
            }
            .tint(.orange)
          }
        }
      }
    }
    .searchable(text: $search, prompt: "搜索标题与正文")
    .scrollPosition(id: $memoTop, anchor: .top)
    .refreshable { await store.sync() }
  }

  private func memoRowContent(_ m: JSON, isCopy: Bool, selected: Bool) -> some View {
    VStack(alignment: .leading, spacing: 4) {
      HStack(spacing: 6) {
        Text(m.str("title")).font(.headline).lineLimit(1)
        if isCopy {
          Text("冲突副本")
            .font(.caption2)
            .padding(.horizontal, 5)
            .padding(.vertical, 1)
            .background(.orange.opacity(0.18), in: Capsule())
            .foregroundStyle(.orange)
        }
        Spacer()
        if selected {
          Image(systemName: "checkmark.circle.fill").foregroundStyle(.blue).font(.caption)
        }
      }
      let body = m.str("body")
      Text(body.isEmpty ? "空备忘" : snippet(body))
        .font(.subheadline)
        .foregroundStyle(.secondary)
        .lineLimit(2)
      Text("\(body.utf8.count) 字节")
        .font(.caption2)
        .foregroundStyle(.tertiary)
    }
    .padding(.vertical, 2)
  }

  private func snippet(_ body: String) -> String {
    guard !search.isEmpty, let range = body.range(of: search, options: .caseInsensitive) else {
      return body
    }
    let start = body.index(range.lowerBound, offsetBy: -24, limitedBy: body.startIndex) ?? body.startIndex
    let prefix = start > body.startIndex ? "…" : ""
    return prefix + String(body[start...])
  }
}

private struct IdentifiableConflictPair: Identifiable {
  let id = UUID()
  let copy: JSON
  let original: JSON?
}

/// Long-text Memo editor with draft protection, UTF-8 byte counters, system share,
/// delete confirmation, and live remote-change side-by-side comparison.
struct MemoEditorPane: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss

  let memo: JSON?
  let isInline: Bool
  let onClose: () -> Void
  let onSavedId: (String) -> Void

  @State private var title = ""
  @State private var bodyText = ""
  @State private var originalTitle = ""
  @State private var originalBody = ""
  @State private var openWorkspaceId: UUID?
  @State private var openRevision: Int?
  @State private var remoteChanged = false
  @State private var latestRemoteTitle = ""
  @State private var latestRemoteBody = ""
  @State private var showRemoteDiff = false
  @State private var showDiscardConfirm = false
  @State private var showDeleteConfirm = false
  @State private var savedBanner = false

  private var isNew: Bool { memo == nil }
  private var isDirty: Bool { title != originalTitle || bodyText != originalBody }
  private var titleBytes: Int { title.utf8.count }
  private var bodyBytes: Int { bodyText.utf8.count }
  private var exceedsLimits: Bool { titleBytes > 256 || bodyBytes > 32768 }
  private var shareText: String {
    bodyText.isEmpty ? title : "\(title)\n\n\(bodyText)"
  }

  var body: some View {
    VStack(spacing: 0) {
      if remoteChanged {
        HStack(spacing: 8) {
          Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
          Text("远端备忘已在编辑期间更新，你的输入已保留").font(.caption).bold()
          Spacer()
          Button("对照处理") { showRemoteDiff = true }
            .buttonStyle(.borderedProminent)
            .tint(.orange)
            .font(.caption)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(.orange.opacity(0.14))
      }

      Form {
        Section {
          TextField("备忘标题", text: $title)
            .font(.title3.bold())
          HStack {
            if isDirty {
              Label("草稿未保存", systemImage: "pencil.circle.fill")
                .font(.caption2).foregroundStyle(.orange)
            } else if savedBanner {
              Label("已保存", systemImage: "checkmark.circle.fill")
                .font(.caption2).foregroundStyle(.green)
            }
            Spacer()
            Text("标题 \(titleBytes)/256B · 正文 \(bodyBytes)/32768B")
              .font(.caption2.monospacedDigit())
              .foregroundStyle(exceedsLimits ? .red : .secondary)
          }
        }
        Section("正文") {
          TextEditor(text: $bodyText)
            .frame(minHeight: isInline ? 360 : 280)
            .font(.body)
        }
      }
    }
    .navigationTitle(isNew ? "新建备忘" : "编辑备忘")
    .navigationBarTitleDisplayMode(.inline)
    .navigationBarBackButtonHidden(isDirty && !isInline)
    .toolbar {
      if !isInline && isDirty {
        ToolbarItem(placement: .topBarLeading) {
          Button("返回") { showDiscardConfirm = true }
        }
      }
      ToolbarItemGroup(placement: .topBarTrailing) {
        if !title.isEmpty || !bodyText.isEmpty {
          ShareLink(item: shareText, subject: Text(title)) {
            Image(systemName: "square.and.arrow.up")
          }
        }
        if !isNew {
          Button("删除", systemImage: "trash", role: .destructive) { showDeleteConfirm = true }
        }
        Button("保存") { save(overwriteLatest: false) }
          .disabled(
            title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || exceedsLimits
              || (!isDirty && !isNew))
      }
    }
    .onAppear { loadInitial() }
    .onChange(of: store.book.localRevision) { checkRemoteChange() }
    .confirmationDialog("有未保存的备忘草稿", isPresented: $showDiscardConfirm) {
      Button("保存并离开") {
        if save(overwriteLatest: false) { dismiss() }
      }
      Button("放弃草稿", role: .destructive) { dismiss() }
      Button("继续编辑", role: .cancel) {}
    }
    .confirmationDialog("确认删除此备忘？", isPresented: $showDeleteConfirm) {
      Button("永久删除", role: .destructive) {
        if let id = memo?.str("id"),
          store.edit("edit", ["edits": [["action": "deleteMemo", "id": id] as JSON]])
        {
          onClose()
          if !isInline { dismiss() }
        }
      }
    } message: {
      Text("删除「\(originalTitle)」后无法撤销。")
    }
    .sheet(isPresented: $showRemoteDiff) {
      NavigationStack {
        let diff = MemoConflictHelper.diffSummary(local: bodyText, remote: latestRemoteBody)
        Form {
          Section("变更摘要") {
            Text(diff.preview).font(.caption)
          }
          Section("你的当前草稿（\(title)）") {
            Text(bodyText.isEmpty ? "（空）" : bodyText).font(.footnote)
          }
          Section("远端最新内容（\(latestRemoteTitle)）") {
            Text(latestRemoteBody.isEmpty ? "（空）" : latestRemoteBody).font(.footnote)
          }
          Section("选择处理方式") {
            Button("保留远端并把我的草稿另存为独立副本") {
              saveAsIndependentCopy()
            }
            Button("以我的草稿覆盖最新版本", role: .destructive) {
              save(overwriteLatest: true)
              showRemoteDiff = false
            }
            Button("放弃草稿并加载远端最新") {
              title = latestRemoteTitle
              bodyText = latestRemoteBody
              originalTitle = latestRemoteTitle
              originalBody = latestRemoteBody
              openRevision = store.book.localRevision
              remoteChanged = false
              showRemoteDiff = false
            }
          }
        }
        .navigationTitle("对照远端更新")
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("关闭") { showRemoteDiff = false } }
        }
      }
    }
    .editorError(store)
  }

  private func loadInitial() {
    guard openWorkspaceId == nil else { return }
    openWorkspaceId = store.book.id
    openRevision = store.book.localRevision
    title = memo?.str("title") ?? ""
    bodyText = memo?.str("body") ?? ""
    originalTitle = title
    originalBody = bodyText
    latestRemoteTitle = title
    latestRemoteBody = bodyText
  }

  private func checkRemoteChange() {
    guard let memoId = memo?.str("id"), !memoId.isEmpty else { return }
    guard openWorkspaceId == store.book.id else { return }
    guard let latest = (try? store.view(.now).list("memos"))?.first(where: { $0.str("id") == memoId })
    else { return }
    let rTitle = latest.str("title")
    let rBody = latest.str("body")
    if rTitle != originalTitle || rBody != originalBody {
      latestRemoteTitle = rTitle
      latestRemoteBody = rBody
      if isDirty {
        remoteChanged = true
      } else {
        title = rTitle
        bodyText = rBody
        originalTitle = rTitle
        originalBody = rBody
        openRevision = store.book.localRevision
      }
    }
  }

  @discardableResult
  private func save(overwriteLatest: Bool) -> Bool {
    let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmedTitle.isEmpty else { return false }
    let targetRev = overwriteLatest ? store.book.localRevision : openRevision
    var edits = [JSON]()
    if let id = memo?.str("id"), !id.isEmpty {
      if trimmedTitle != originalTitle {
        edits.append(["action": "renameMemo", "id": id, "title": trimmedTitle])
      }
      if bodyText != originalBody || overwriteLatest {
        edits.append(["action": "editMemo", "id": id, "title": trimmedTitle, "body": bodyText])
      }
      if edits.isEmpty { return true }
    } else {
      edits.append([
        "action": "create",
        "value": ["typeId": "memo.text", "title": trimmedTitle, "body": bodyText] as JSON,
      ])
    }
    do {
      let beforeIds = Set((try? store.view(.now).list("memos"))?.map { $0.str("id") } ?? [])
      try store.tryEdit(
        "edit", ["edits": edits], workspaceId: openWorkspaceId, expectedRevision: targetRev)
      originalTitle = trimmedTitle
      originalBody = bodyText
      title = trimmedTitle
      openRevision = store.book.localRevision
      remoteChanged = false
      savedBanner = true
      if isNew,
        let created = (try? store.view(.now).list("memos"))?.first(where: { !beforeIds.contains($0.str("id")) })
      {
        onSavedId(created.str("id"))
      }
      return true
    } catch SQLiteStoreError.staleRevision {
      checkRemoteChange()
      remoteChanged = true
      showRemoteDiff = true
      return false
    } catch {
      store.message = error.localizedDescription
      return false
    }
  }

  private func saveAsIndependentCopy() {
    let copyTitle = String((title + " (草稿副本)").prefix(80))
    if store.edit(
      "edit",
      [
        "edits": [
          [
            "action": "create",
            "value": ["typeId": "memo.text", "title": copyTitle, "body": bodyText] as JSON,
          ] as JSON
        ]
      ])
    {
      title = latestRemoteTitle
      bodyText = latestRemoteBody
      originalTitle = latestRemoteTitle
      originalBody = latestRemoteBody
      openRevision = store.book.localRevision
      remoteChanged = false
      showRemoteDiff = false
      store.message = "已将你的草稿另存为「\(copyTitle)」，并同步加载了远端最新版本。"
    }
  }
}

struct MemoConflictCopySheet: View {
  @EnvironmentObject var store: Store
  @Environment(\.dismiss) var dismiss
  let copy: JSON
  let original: JSON?
  let onResolved: () -> Void

  var body: some View {
    NavigationStack {
      Form {
        Section("冲突副本：\(copy.str("title"))") {
          Text(copy.str("body").isEmpty ? "（空）" : copy.str("body")).font(.footnote)
        }
        if let original {
          Section("对应原备忘：\(original.str("title"))") {
            Text(original.str("body").isEmpty ? "（空）" : original.str("body")).font(.footnote)
          }
          Section("快速处理") {
            Button("将副本内容追加合并到原备忘，并删除副本") {
              let merged = original.str("body") + "\n\n--- 合并自冲突副本 ---\n" + copy.str("body")
              if store.edit(
                "edit",
                [
                  "edits": [
                    ["action": "editMemo", "id": original.str("id"), "body": merged] as JSON,
                    ["action": "deleteMemo", "id": copy.str("id")] as JSON,
                  ]
                ])
              {
                onResolved()
                dismiss()
              }
            }
            Button("保留原备忘，删除此冲突副本", role: .destructive) {
              if store.edit("edit", ["edits": [["action": "deleteMemo", "id": copy.str("id")] as JSON]]) {
                onResolved()
                dismiss()
              }
            }
          }
        } else {
          Section {
            Button("删除此冲突副本", role: .destructive) {
              if store.edit("edit", ["edits": [["action": "deleteMemo", "id": copy.str("id")] as JSON]]) {
                onResolved()
                dismiss()
              }
            }
          }
        }
      }
      .navigationTitle("冲突副本对照")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
      }
      .editorError(store)
    }
  }
}
