package com.dormpanel.app.lan

import com.dormpanel.app.airplay.AirPlayController
import com.dormpanel.app.airplay.label
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.device.DeviceControlController
import com.dormpanel.app.diagnostics.DiagnosticSnapshot
import com.dormpanel.app.diagnostics.Health
import com.dormpanel.app.startup.StartupPolicy
import org.json.JSONArray
import org.json.JSONObject

internal fun DiagnosticSnapshot.portalJson() = JSONObject()
    .put("capturedAt", capturedAt)
    .put("counts", JSONArray(Health.entries.map { health ->
        JSONObject().put("label", health.title).put("count", rows.count { it.health == health })
    }))
    .put("modules", JSONArray(modules.map { section ->
        JSONObject().put("id", section.module.name).put("label", section.module.title)
            .put("health", section.health.title).put("rows", JSONArray(section.rows.map {
                JSONObject().put("title", it.title).put("health", it.health.title)
                    .put("detail", it.detail).put("updated", it.updated)
            }))
    }))

internal fun portalRequire(condition: Boolean, message: String) {
    if (!condition) throw SettingsEntryError("", message)
}

internal data class ManagementField(
    val key: String,
    val label: String,
    val value: String,
    val type: String = "text",
    val options: Map<String, String> = emptyMap(),
    val min: Int = 0,
    val max: Int = 100,
    val enabled: Boolean = true,
    val apply: (String) -> Pair<Boolean?, String>,
) {
    fun json() = JSONObject().put("key", key).put("label", label).put("value", value)
        .put("type", type).put("enabled", enabled).put("min", min).put("max", max)
        .put("options", JSONArray(options.map { (key, label) ->
            JSONObject().put("value", key).put("label", label)
        }))

    fun validate(next: String) {
        portalRequire(enabled && when (type) {
            "checkbox" -> next == "true" || next == "false"
            "select" -> next in options
            "number" -> next.toIntOrNull()?.let { it in min..max } == true
            "time" -> next.isEmpty() || next.matches(Regex("([01][0-9]|2[0-3]):[0-5][0-9]"))
            else -> next.length in min..max && next.none(Char::isISOControl)
        }, "${label}的值无效，或设备当前无法修改此项")
    }
}

internal class ManagementPortal(private val modules: Map<String, ManagementModule>) {
    fun backupSections(): Map<String, ConfigBackupSection> = buildMap {
        (modules["device"] as? DeviceManagement)?.let { put("device", it.backupSection()) }
        (modules["reminders"] as? ReminderManagement)?.let { put("reminders", it.backupSection()) }
    }
    fun read(values: Map<String, String>, done: (Result<JSONObject>) -> Unit) {
        portalRequire(values.keys == setOf("_action", "module", "target") ||
            values.keys == setOf("_action", "module"), "请求格式无效")
        val module = modules[values["module"]] ?: throw SettingsEntryError("", "管理分区无效")
        val target = values["target"].orEmpty()
        if (module is SourcedManagementModule) module.read(target, done)
        else {
            portalRequire(target.isEmpty(), "设置分区不支持指定来源")
            done(runCatching(module::read))
        }
    }

    fun request(values: Map<String, String>, operations: ReviewedPortalOperations): JSONObject {
        val action = values.getValue("_action")
        val id = values["_operation"]
        if (action == "management_status") {
            portalRequire(values.keys == setOf("_action", "_operation") && validId(id), "请求格式无效")
            return JSONObject().put("receipt", operations.receipt(checkNotNull(id)))
        }
        val module = modules[values["module"]] ?: throw SettingsEntryError("", "管理分区无效")
        val fields = setOf("_action", "module", "_operation", "_revision", "version", "key", "value")
        portalRequire(values.keys == (if (module is SourcedManagementModule) fields + "target" else fields) &&
            validId(id), "操作格式无效")
        val fingerprint = JSONObject(values.toSortedMap()).toString().toByteArray().sha256()
        val operationId = checkNotNull(id)
        val version = values.getValue("version")
        val key = values.getValue("key")
        val value = values.getValue("value")
        if (module is SourcedManagementModule) {
            operations.submitChecked(operationId, fingerprint, values["_revision"]) {
                { done -> module.prepare(values.getValue("target"), version, key, value, done) }
            }
        } else operations.submit(operationId, fingerprint, values["_revision"]) {
            module.prepare(version, key, value)
        }
        return JSONObject().put("receipt", operations.receipt(operationId))
    }

    private fun validId(id: String?) = id?.matches(Regex("[a-f0-9]{32}")) == true
}

internal interface ManagementModule {
    fun read(): JSONObject
    fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation
}

internal interface SourcedManagementModule : ManagementModule {
    fun read(target: String, done: (Result<JSONObject>) -> Unit)
    fun prepare(target: String, version: String, key: String, value: String,
        done: (Result<ReviewedPortalOperations.Operation>) -> Unit)
    override fun read(): JSONObject = error("A source must be selected")
    override fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation =
        error("A source must be selected")
}

internal abstract class ManagementSettings : ManagementModule {
    abstract fun fields(): List<ManagementField>
    open fun detail() = ""
    open fun versionContext() = ""

    private fun version(fields: List<ManagementField>) =
        (JSONArray(fields.map { it.json() }).toString() + versionContext()).toByteArray().sha256()

    override fun read(): JSONObject {
        val fields = fields()
        return JSONObject().put("version", version(fields)).put("fields", JSONArray(fields.map { it.json() }))
            .put("detail", detail())
    }

    override fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation {
        fun checkedField(): ManagementField {
            val fields = fields()
            portalRequire(version == version(fields), "设备设置已变化，请先读取设备上的当前值")
            return (fields.firstOrNull { it.key == key }
                ?: throw SettingsEntryError("", "设置项无效")).also { it.validate(value) }
        }
        val field = checkedField()
        fun describe(raw: String) = field.options[raw] ?: when (field.type) {
            "checkbox" -> if (raw == "true") "开启" else "关闭"
            else -> raw.ifEmpty { "关闭" }
        }
        return ReviewedPortalOperations.Operation(field.label,
            "${describe(field.value)} → ${describe(value)}") { done ->
            val (saved, message) = checkedField().apply(value)
            done(saved, message)
            null
        }
    }
}

internal class DeviceManagement(
    private val context: android.content.Context,
    private val device: DeviceControlController,
    private val appearance: AppearanceController,
    private val startup: StartupPolicy,
    private val airPlay: AirPlayController,
) : ManagementSettings() {
    fun backupSection(): ConfigBackupSection {
        val keys = arrayOf("brightness", "follow", "awake", "theme", "opacity", "startup",
            "airplayEnabled", "airplayName", "airplayBoot")
        fun settings() = fields().associateBy { it.key }
        return ConfigBackupSection("外观与设备偏好",
            "调整应用亮度、主题、常亮、开机自启和 AirPlay 接收行为。", {
                val fields = settings()
                JSONObject(keys.associateWith { fields.getValue(it).value })
            }, { data ->
                data.requireKeys(*keys)
                val current = settings()
                for (key in keys) current.getValue(key).validate(data.get(key) as String)
                portalRequire(AirPlayController.validName(data.getString("airplayName")) != null, "AirPlay 名称无效")
            }, { data ->
                val failures = keys.mapNotNull { key ->
                    val field = settings().getValue(key)
                    val next = data.getString(key)
                    if (field.value == next) null
                    else if (runCatching { field.apply(next).first }.getOrNull() == true) null
                    else field.label
                }
                failures.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "部分设置未恢复：")
            })
    }
    override fun detail(): String =
        "系统亮度${if (device.state.system.canWrite) "可修改" else "需在 X08E 上授权"} · AirPlay 当前状态 ${airPlay.state.phase.label(context)}"

    override fun fields(): List<ManagementField> {
        device.refreshAudio()
        device.refreshSystemBrightness()
        val control = device.state
        val look = appearance.state
        val receiver = airPlay.settings
        fun applyAirPlay(name: String, enabled: Boolean, boot: Boolean): Pair<Boolean, String> {
            portalRequire(AirPlayController.validName(name) != null, "AirPlay 名称无效")
            return if (airPlay.configure(name, enabled, boot)) true to "偏好已保存，请查看接收服务状态"
            else false to "AirPlay 设置未能保存"
        }
        return listOf(
            ManagementField("brightness", "DormPanel 亮度 (%)", control.brightness.toString(), "number", min = 1) {
                observed(device.saveDisplayPreferences(brightness = it.toInt()), "亮度偏好已保存")
            },
            ManagementField("follow", "跟随系统亮度", control.useSystemBrightness.toString(), "checkbox") {
                observed(device.saveDisplayPreferences(follow = it.toBooleanStrict()), "亮度偏好已保存")
            },
            ManagementField("systemAuto", "系统自动亮度", control.system.automatic.toString(), "checkbox",
                enabled = control.system.canWrite) {
                observed(device.setSystemAutomatic(it.toBooleanStrict(), remote = true), "系统亮度模式已更新")
            },
            ManagementField("systemBrightness", "系统亮度 (%)", control.system.percent.toString(), "number",
                min = 1, enabled = control.system.canWrite && !control.system.automatic) {
                observed(device.setSystemBrightness(it.toInt(), remote = true), "系统亮度已更新")
            },
            ManagementField("volume", "媒体音量 (%)", control.mediaPercent.toString(), "number",
                min = if (control.muteAvailable) 0 else 1) {
                observed(device.setMediaPercent(it.toInt(), remote = true), "设备媒体音量已更新")
            },
            ManagementField("awake", "应用内常亮", control.keepAwake.toString(), "checkbox") {
                observed(device.saveDisplayPreferences(awake = it.toBooleanStrict()), "常亮偏好已保存")
            },
            ManagementField("theme", "应用主题", look.themeMode.name, "select", mapOf("LIGHT" to "浅色", "DARK" to "深色")) {
                observed(appearance.updateVerified(look.copy(themeMode = ThemeMode.valueOf(it))), "主题偏好已保存")
            },
            ManagementField("opacity", "卡片不透明度 (%)", (look.cardSurfaceOpacity * 100).toInt().toString(), "number") {
                val opacity = it.toInt() / 100f
                observed(appearance.updateVerified(look.copy(cardSurfaceOpacity = opacity)), "卡片外观偏好已保存")
            },
            ManagementField("startup", "开机自启 DormPanel", startup.startAfterBoot.toString(), "checkbox") {
                observed(startup.setStartAfterBoot(it.toBooleanStrict(), remote = true), "开机自启偏好已保存")
            },
            ManagementField("airplayEnabled", "AirPlay 接收", receiver.enabled.toString(), "checkbox") {
                applyAirPlay(receiver.name, it.toBooleanStrict(), receiver.autoStart)
            },
            ManagementField("airplayName", "AirPlay 名称", receiver.name, min = 1, max = 64) {
                applyAirPlay(it, receiver.enabled, receiver.autoStart)
            },
            ManagementField("airplayBoot", "AirPlay 自动启动", receiver.autoStart.toString(), "checkbox") {
                applyAirPlay(receiver.name, receiver.enabled, it.toBooleanStrict())
            },
        )
    }

    private fun observed(applied: Boolean, message: String) =
        if (applied) true to message else false to "设备未接受修改或状态未能核对"
}
