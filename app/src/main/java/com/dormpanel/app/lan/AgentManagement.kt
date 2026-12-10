package com.dormpanel.app.lan

import com.dormpanel.agent.core.AgentEndpoint
import com.dormpanel.app.agent.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class AgentManagement(private val controller: AgentController) : ManagementModule {
    private data class Setting(val field: ManagementField, val change: (String, AgentSettings) -> AgentSettings)

    private fun choices(config: AgentSettings): List<Setting> = buildList {
        fun flag(key: String, label: String, value: Boolean, apply: (AgentSettings, Boolean) -> AgentSettings) {
            add(Setting(ManagementField(key, label, value.toString(), "checkbox", enabled = config.ready, apply = { null to "" }),
                { raw, old -> apply(old, raw.toBooleanStrict()) }))
        }
        fun menu(key: String, label: String, value: String, options: Map<String, String>, apply: (AgentSettings, String) -> AgentSettings) {
            add(Setting(ManagementField(key, label, value, "select", options, enabled = config.ready, apply = { null to "" }),
                { raw, old -> apply(old, raw) }))
        }
        flag("enabled", "AI 监控", config.enabled) { state, value -> state.copy(enabled = value) }
        menu("island", "灵动岛", config.island.name, IslandMode.entries.associate { it.name to it.label }) { state, value ->
            state.copy(island = IslandMode.valueOf(value))
        }
        flag("left", "灵动岛靠左", config.leftIsland) { state, value -> state.copy(leftIsland = value) }
        flag("popup", "顶部提醒", config.popup) { state, value -> state.copy(popup = value) }
        flag("edge", "边缘提示", config.edge) { state, value -> state.copy(edge = value) }
        flag("sound", "提示音", config.sound) { state, value -> state.copy(sound = value) }
        val tones = com.dormpanel.app.today.ReminderTone.entries
        val volumes = com.dormpanel.app.today.ReminderVolume.entries
        menu("tone", "音效", config.tone.toString(), tones.associate { it.ordinal.toString() to it.label }) { state, value ->
            state.copy(tone = value.toInt())
        }
        menu("volume", "音量", config.volume.toString(), volumes.associate { it.ordinal.toString() to it.label }) { state, value ->
            state.copy(volume = value.toInt())
        }
        flag("blackout", "黑屏发声", config.blackoutSound) { state, value -> state.copy(blackoutSound = value) }
        flag("notification", "系统通知", config.notification) { state, value -> state.copy(notification = value) }
        flag("merge", "合并普通结束提示", config.mergeCompletions) { state, value -> state.copy(mergeCompletions = value) }
        val hours = (0..23).associate { it.toString() to "$it:00" }
        menu("quietStart", "勿扰开始", config.quietStart.toString(), hours) { state, value -> state.copy(quietStart = value.toInt()) }
        menu("quietEnd", "勿扰结束（起止相同为关闭）", config.quietEnd.toString(), hours) { state, value -> state.copy(quietEnd = value.toInt()) }
        agentKinds.forEach { kind ->
            flag("kind_$kind", alertTitle(kind), kind in config.kinds) { state, value ->
                state.copy(kinds = if (value) state.kinds + kind else state.kinds - kind)
            }
        }
        val providers = (controller.source.hosts.value.values.flatMap { it.snapshot?.providers?.keys.orEmpty() } +
            config.mutedProviders).distinct().sorted()
        providers.forEach { provider ->
            flag("provider_$provider", "屏蔽 $provider 提醒", provider in config.mutedProviders) { state, enabled ->
                state.copy(mutedProviders = if (enabled) state.mutedProviders + provider else state.mutedProviders - provider)
            }
        }
    }

    override fun read(): JSONObject {
        val config = controller.settings.value
        val hosts = controller.source.hosts.value
        return JSONObject().put("version", config.revision.toString())
            .put("detail", "请在 X08E 本机核对可信主机并输入短期配对码。此网页通过局域网 HTTP 提交公开连接材料。")
            .put("fields", JSONArray(choices(config).map { it.field.json() }))
            .put("hosts", JSONArray(config.hosts.map { row ->
                val host = hosts[row.endpoint.endpointId]
                JSONObject().put("id", row.endpoint.hostId).put("name", row.name).put("enabled", row.enabled)
                    .put("url", row.endpoint.url).put("sha256", row.endpoint.sha256).put("paired", "observe" in row.scopes)
                    .put("muted", row.muted)
                    .put("status", if (!row.enabled) "已停用" else if (!config.enabled) "全局已关闭" else host?.connection?.title() ?: "未配对")
                    .put("coverageGaps", host?.snapshot?.alertCoverageGaps ?: 0)
            }))
    }

    override fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation {
        val before = controller.settings.value
        portalRequire(before.ready && version == before.revision.toString(), "AI 配置已变化，请重新读取")
        val field = choices(before).firstOrNull { it.field.key == key }
        if (field != null) {
            field.field.validate(value)
            val label = field.field.options[value] ?: if (value == "true") "开启" else "关闭"
            return operation(field.field.label, label) {
                controller.configure(before.revision) { field.change(value, it) }
                "AI 设置已保存"
            }
        }
        return try {
            val data = JSONObject(value)
            val oldId = data.optString("id")
            val old = before.hosts.find { it.endpoint.hostId == oldId }
            when (key) {
                "host" -> {
                    requireKeys(data, "id", "name", "url", "hostId", "sha256")
                    val name = data.getString("name")
                    val address = data.getString("url")
                    val source = data.getString("hostId")
                    val pin = data.getString("sha256")
                    val endpoint = AgentEndpoint(old?.endpoint?.endpointId ?: UUID.randomUUID().toString(), address, pin, source)
                    require(oldId.isEmpty() || old?.endpoint?.hostId == source)
                    require(name.length <= 48 && name.none(Char::isISOControl))
                    operation("核对 AI 主机公开材料", "${endpoint.url}\n主机 ${endpoint.hostId}\nSHA-256 ${endpoint.sha256}\n${name.takeIf(String::isNotBlank).orEmpty()}") {
                        controller.saveHost(old?.endpoint?.hostId, name, address, pin, source, "", before.revision)
                        if (old == null || "observe" !in old.scopes) "公开配置已保存，请在 X08E 本机输入配对码"
                        else "可信连接配置已保存"
                    }
                }
                "disable", "enable", "mute", "unmute", "reconnect", "test", "unbind" -> {
                    requireKeys(data, "id")
                    val host = requireNotNull(old)
                    val name = host.name.ifBlank { host.endpoint.hostId }
                    when (key) {
                        "unbind" -> operation("解除 AI 主机的本机绑定", "$name\n清理本机凭据和缓存。请在 Bridge 使用 clients、revoke 撤销授权。") {
                            controller.removeHost(host.endpoint.hostId, before.revision)
                            "本机绑定已解除"
                        }
                        "test", "reconnect" -> {
                            require(before.enabled && host.enabled && "observe" in host.scopes)
                            operation(if (key == "test") "测试已绑定 AI 主机" else "重新连接 AI 主机", name) {
                                check(controller.settings.value.revision == before.revision)
                                if (key == "test") {
                                    controller.test(host)
                                    "TLS 和主机身份已核验"
                                } else {
                                    controller.reconnect(host)
                                    "已发起重连，请查看同步状态"
                                }
                            }
                        }
                        "mute", "unmute" -> operation(if (key == "mute") "静音 AI 主机" else "恢复 AI 主机提醒", name) {
                            controller.configure(before.revision) { config ->
                                config.copy(hosts = config.hosts.map { if (it == host) it.copy(muted = key == "mute") else it })
                            }
                            "主机提醒设置已保存"
                        }
                        else -> operation(if (key == "enable") "启用 AI 主机" else "停用 AI 主机", name) {
                            controller.configure(before.revision) { config ->
                                config.copy(hosts = config.hosts.map { if (it == host) it.copy(enabled = key == "enable") else it })
                            }
                            "主机设置已保存"
                        }
                    }
                }
                else -> error("Invalid option")
            }
        } catch (_: Exception) {
            throw SettingsEntryError("", "AI 主机操作或公开连接材料无效")
        }
    }

    private fun requireKeys(data: JSONObject, vararg names: String) {
        require(data.keys().asSequence().toSet() == names.toSet())
        names.forEach { require(data.get(it) is String) }
    }

    private fun operation(title: String, impact: String, action: suspend () -> String) =
        ReviewedPortalOperations.Operation(title, impact) { done ->
            val job = CoroutineScope(Dispatchers.Main).launch {
                try { done(true, action()) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    done(false, "配置已变化或操作失败，请在 X08E 查看连接状态")
                }
            }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        }
}
