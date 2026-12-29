package com.dormpanel.app.lan

import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.schedule.*
import org.json.JSONArray
import org.json.JSONObject

internal class CourseManagement(
    private val schedule: ScheduleSource,
    private val profiles: TermScheduleProfileStore,
    private val webDav: WebDavSyncController,
    private val shared: SharedScheduleController,
) : ManagementModule {
    private fun catalog() = profiles.snapshotCatalog().first.toSortedMap()

    private fun version(): String = JSONArray(listOf(
        shared.presentation.bindingId, shared.presentation.revision, shared.presentation.mode.name,
        schedule.state.sources.map { listOf(it.id, it.sha256) },
        catalog().map { (key, profile) -> listOf(key, TimetableImporter.profileFingerprint(profile)) },
    )).toString().toByteArray().sha256()

    override fun read(): JSONObject {
        val state = shared.presentation
        val sources = if (!schedule.ready || schedule.error) emptyList() else schedule.state.sources
        val serverBinding = if (shared.serverConfig.isActive()) shared.serverConfig.binding() else null
        val hasWebDav = schedule.syncStore?.isV3() == true || shared.settings.folder.isNotBlank()
        val serverSync = JSONObject()
            .put("active", serverBinding != null)
            .put("canConnect", SharedAction.SERVER_CONNECT in state.actions && !shared.busy)
            .put("canDisconnect", SharedAction.SERVER_DISCONNECT in state.actions && !shared.busy)
            .put("defaultUrl", ServerSyncConfig.DEFAULT_SERVER_URL)
            .put("hasWebDav", hasWebDav)
            .put("realtimeOnline", shared.serverRealtimeOnline)
        if (serverBinding != null) {
            serverSync.put("serverUrl", serverBinding.serverUrl)
                .put("spaceName", serverBinding.spaceName)
                .put("username", serverBinding.username)
                .put("revision", serverBinding.baseRevision)
        }
        return JSONObject().put("coursesPanel", true).put("version", version())
            .put("detail", state.summary()).put("canSync", shared.canSync).put("webDavConfigured", webDav.settings.account() != null)
            .put("serverSync", serverSync)
            .put("editable", schedule.editable && profiles.editable()).put("sources", JSONArray(sources.map {
                val binding = webDav.binding(it.id)
                JSONObject().put("id", it.id).put("title", it.displayName).put("managed", binding != null)
                    .put("syncing", webDav.isSyncing(it.id))
            })).put("profiles", JSONArray(catalog().values.map {
                JSONObject().put("term", it.termKey).put("zone", it.timezone)
                    .put("week", it.week1Monday.toString()).put("phases", TermProfileForm.phasesToText(it))
            }))
    }

    override fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation {
        portalRequire(version == version(), "课程或同步状态已变化，请重新读取")
        return when (key) {
            "serverConnect" -> {
                portalRequire(SharedAction.SERVER_CONNECT in shared.presentation.actions && !shared.busy, "当前状态暂不可连接协同服务器")
                val input = checkedInput { parseServerConnectInput(value) }.getOrThrow()
                val hasWebDav = schedule.syncStore?.isV3() == true || shared.settings.folder.isNotBlank()
                val detail = serverConnectSummary(input, hasWebDav)
                ReviewedPortalOperations.Operation("连接协同服务器", detail, unknownOnNull = true) { done ->
                    portalRequire(version == version() && SharedAction.SERVER_CONNECT in shared.presentation.actions && !shared.busy, "同步状态已变化，请重新读取")
                    if (input.code.isNotEmpty()) {
                        shared.connectServerByPairing(input.serverUrl, input.code, "DormPanel X08E", "x08e", input.uploadLocal) { ok, msg -> done(ok, msg) }
                    } else {
                        shared.connectServerByLogin(input.serverUrl, input.username, input.password, "DormPanel X08E", "x08e", input.newSpaceName, input.uploadLocal) { ok, msg -> done(ok, msg) }
                    }
                    null
                }
            }
            "serverDisconnect" -> {
                portalRequire(SharedAction.SERVER_DISCONNECT in shared.presentation.actions && !shared.busy, "当前未连接协同服务器")
                portalRequire(value.isEmpty(), "操作格式无效")
                val hasWebDav = schedule.syncStore?.isV3() == true || shared.settings.folder.isNotBlank()
                val binding = shared.serverConfig.binding()
                val title = if (hasWebDav) "切回 WebDAV 模式" else "断开协同服务器"
                val detail = "服务器：${binding?.serverUrl.orEmpty()}\n空间：${binding?.spaceName.orEmpty()}\n" +
                    if (hasWebDav) "将恢复原有 WebDAV 绑定，本机最新课表与共享记录全部保留。" else "本机课表与共享记录全部保留。"
                ReviewedPortalOperations.Operation(title, detail, unknownOnNull = true) { done ->
                    portalRequire(version == version() && SharedAction.SERVER_DISCONNECT in shared.presentation.actions && !shared.busy, "同步状态已变化，请重新读取")
                    shared.disconnectServer { ok, msg -> done(ok, msg) }
                    null
                }
            }
            "testImportAccount" -> {
                val account = webDav.settings.account() ?: throw SettingsEntryError("", "WebDAV 导入账号不可用")
                portalRequire(value.isEmpty(), "操作格式无效")
                ReviewedPortalOperations.Operation("测试 WebDAV 导入连接", "列出已配置的导入位置，核对账号和 TLS 信任。") { done ->
                    portalRequire(WebDavCredentials.sameConfiguration(account, webDav.settings.account()), "导入账号已变化")
                    webDav.test(account) { result ->
                        done(result.isSuccess, if (result.isSuccess) "已验证导入账号可以列出当前位置"
                            else "导入连接未通过，请检查地址、账号和 TLS 信任")
                    }
                    null
                }
            }
            "sharedSync" -> {
                portalRequire(value.isEmpty() && shared.canSync, "共享同步当前不可用")
                val expected = shared.confirmation(SharedAction.SYNC)
                ReviewedPortalOperations.Operation("手动同步共享课表", "按当前绑定执行现有同步流程。", unknownOnNull = true) { done ->
                    portalRequire(version == version() && shared.canSync && shared.confirmation(SharedAction.SYNC) == expected,
                        "共享数据集或访问位置已变化")
                    var id: Long? = null
                    lateinit var listener: (SharedSyncUpdate) -> Unit
                    listener = { update ->
                        if (update is SharedSyncUpdate.Started && id == null) id = update.id
                        if (update is SharedSyncUpdate.Finished && update.id == id) {
                            shared.removeSyncListener(listener)
                            val (state, message) = when (update.result) {
                                SharedSyncResult.SUCCEEDED -> true to "本轮服务器核对已完成"
                                SharedSyncResult.NEEDS_ACTION -> false to "需要在 X08E 检查冲突或恢复状态"
                                SharedSyncResult.CONTINUE -> false to "本轮尚未完成，已保留同步进度"
                                SharedSyncResult.FAILED -> false to "本轮同步失败，请查看诊断"
                                null -> null to "本轮状态待核对，请重新读取同步状态"
                            }
                            done(state, message)
                        }
                    }
                    shared.addSyncListener(listener)
                    if (!shared.sync()) {
                        shared.removeSyncListener(listener)
                        done(false, "设备未能启动本轮同步")
                    }
                    val cleanup: () -> Unit = { shared.removeSyncListener(listener) }
                    cleanup
                }
            }
            "syncImport", "deleteImport" -> {
                val row = schedule.state.sources.firstOrNull { it.id == value }
                    ?: throw SettingsEntryError("", "课程来源已不存在")
                val binding = webDav.binding(row.id)
                val isSync = key == "syncImport"
                portalRequire(if (isSync) binding != null && !webDav.isSyncing(row.id) else binding == null, "此来源不支持此操作")
                val title = if (isSync) "刷新导入来源" else "删除本机课程导入来源"
                ReviewedPortalOperations.Operation(title, row.displayName, unknownOnNull = true) { done ->
                    portalRequire(version == version() && schedule.editable && !schedule.error &&
                        webDav.binding(row.id) == binding && !webDav.isSyncing(row.id), "来源已变化或暂不可写")
                    if (isSync) webDav.sync(row.id) { result ->
                        done(result.isSuccess, if (result.isSuccess) {
                            if (result.getOrThrow()) "导入来源已更新" else "远端课表内容无变化"
                        } else "刷新未完成，请在设备上核对来源")
                    } else schedule.deleteImport(row.id) { result ->
                        done(if (result.exceptionOrNull() is ScheduleCommitUnconfirmed) null else result.isSuccess,
                            if (result.isSuccess) "课程导入来源已移除" else "移除未确认，请重新读取课程来源")
                    }
                    null
                }
            }
            "saveProfile" -> {
                val next = checkedInput {
                    val data = JSONObject(value)
                    data.requireKeys("term", "zone", "week", "phases")
                    val term = data.get("term") as String
                    val phases = data.get("phases") as String
                    portalRequire(term.length in 1..80 && phases.length in 1..6000, "学期配置超过限制")
                    TermProfileForm.parseProfileForm(term, data.get("zone") as String, data.get("week") as String, phases)
                        .also { profile -> profile.validate()?.let { throw SettingsEntryError("", "学期配置无效") } }
                }.getOrThrow()
                ReviewedPortalOperations.Operation("保存学期配置",
                    "${next.termKey} · 首周周一 ${next.week1Monday}\n已有导入课次保留至重新导入或刷新。") { done ->
                    portalRequire(version == version() && profiles.editable(), "学期配置已变化或暂不可写")
                    profiles.put(next)
                    schedule.refreshProfiles()
                    val saved = profiles.get(next.termKey) == next
                    done(saved, if (saved) "学期配置已保存" else "结果未能核对，请重新读取学期配置")
                    null
                }
            }
            else -> throw SettingsEntryError("", "课程操作无效")
        }
    }
}

internal data class ServerConnectInput(
    val serverUrl: String,
    val code: String,
    val username: String,
    val password: String,
    val newSpaceName: String?,
    val uploadLocal: Boolean,
)

internal fun parseServerConnectInput(value: String): ServerConnectInput {
    val data = JSONObject(value)
    val serverUrl = data.optString("serverUrl", "").trim()
    val code = data.optString("code", "").trim().uppercase()
    val username = data.optString("username", "").trim()
    val password = data.optString("password", "")
    val newSpaceName = data.optString("newSpaceName", "").trim().ifBlank { null }
    val uploadLocal = data.optBoolean("uploadLocal", true)
    portalRequire(serverUrl.length in 10..256 && (serverUrl.startsWith("http://") || serverUrl.startsWith("https://")), "服务器地址需以 http:// 或 https:// 开头")
    if (code.isNotEmpty()) {
        portalRequire(code.matches(Regex("[A-Z0-9]{6}")), "配对码需为 6 位字母或数字")
    } else {
        portalRequire(username.length in 1..64 && password.length in 6..128, "请填写 6 位配对码，或有效的用户名和密码")
    }
    portalRequire(newSpaceName == null || newSpaceName.length <= 64, "空间名称过长")
    return ServerConnectInput(serverUrl, code, username, password, newSpaceName, uploadLocal)
}

internal fun serverConnectSummary(input: ServerConnectInput, hasWebDav: Boolean): String {
    val modeDesc = if (input.code.isNotEmpty()) "6 位配对码直连" else "账号 ${input.username} 登录" + (input.newSpaceName?.let { "（新建空间：$it）" } ?: "")
    val mergeDesc = if (input.uploadLocal) "保留并自动合并本机现有课表与共享记录" else "拉取服务器课表覆盖本机视图"
    return "服务器：${input.serverUrl}\n方式：$modeDesc\n数据：$mergeDesc" +
        if (hasWebDav) "\n原 WebDAV 绑定将完整保留，随时可一键切回。" else ""
}
