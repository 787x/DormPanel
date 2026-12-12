package com.dormpanel.app.lan

import android.content.Context
import android.os.SystemClock
import com.dormpanel.app.calendar.CalendarDisplaySettings
import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.f1.*
import com.dormpanel.app.weather.WeatherRefreshMode
import com.dormpanel.app.weather.WeatherServices
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal data class ConfigBackupSection(
    val title: String,
    val description: String,
    val capture: () -> JSONObject,
    val validate: (JSONObject) -> Unit,
    val restore: (JSONObject) -> String?,
)

internal class ConfigBackupPortal(private val sections: Map<String, ConfigBackupSection>) : SettingsEntryFiles {
    private data class Staged(val id: String, val bytes: ByteArray, val deadline: Long)
    private var staged: Staged? = null
    private var download: SettingsEntryDownload? = null
    private var closed = false

    @Synchronized override fun upload(id: String, bytes: ByteArray): Boolean {
        if (closed || bytes.size !in 1..MAX_BYTES || staged?.id == id) return false
        staged = Staged(id, bytes, SystemClock.elapsedRealtime() + 300_000L)
        return true
    }

    @Synchronized override fun download(id: String): SettingsEntryDownload? =
        if (closed) null else download?.takeIf { it.id == id }?.also { download = null }

    @Synchronized fun close() {
        closed = true
        staged = null
        download = null
    }

    fun export(id: String) = ReviewedPortalOperations.Operation("下载非敏感配置备份",
        "备份 ${sections.values.joinToString("、") { it.title }}。AirPlay 名称等偏好可能包含个人信息。请核对接收手机。") { done ->
        val data = JSONObject().put("format", FORMAT).put("version", VERSION)
            .put("sections", JSONObject(sections.mapValues { it.value.capture() })).toString().toByteArray()
        portalRequire(data.size <= MAX_BYTES, "配置备份超出大小限制")
        synchronized(this) {
            if (!closed) download = SettingsEntryDownload(id, "dormpanel-settings-v1.json", data)
        }
        done(true, "已授权手机下载非敏感配置备份")
        null
    }

    @Synchronized private fun get(id: String): Staged {
        val file = staged
        portalRequire(!closed && file?.id == id && file.deadline > SystemClock.elapsedRealtime(), "备份上传已失效")
        return checkNotNull(file)
    }

    private fun parsed(file: Staged): Map<String, JSONObject> {
        return checkedInput {
            val text = file.bytes.toString(Charsets.UTF_8)
            portalRequire(text.toByteArray(Charsets.UTF_8).contentEquals(file.bytes), "备份编码无效")
            val tokener = JSONTokener(text)
            val data = tokener.nextValue() as JSONObject
            data.requireKeys("format", "version", "sections")
            portalRequire(tokener.nextClean() == '\u0000' && data.get("format") == FORMAT && data.get("version") == VERSION,
                "配置备份格式或版本不兼容")
            val payload = data.getJSONObject("sections")
            portalRequire(payload.length() in 1..sections.size && payload.keys().asSequence().all { it in sections },
                "备份包含未知或无支持的分区")
            payload.keys().asSequence().associateWith { key ->
                payload.getJSONObject(key).also(sections.getValue(key).validate)
            }
        }.getOrThrow()
    }

    private fun version(file: Staged, current: Map<String, JSONObject>) =
        (file.bytes.sha256() + JSONObject(current).toString()).toByteArray().sha256()

    private data class Difference(val key: String, val label: String, val before: String, val after: String) {
        fun json() = JSONObject().put("key", key).put("label", label).put("before", before).put("after", after)
        fun summary() = "$label：$before → $after"
    }

    private fun differences(before: JSONObject, after: JSONObject): List<Difference> =
        after.keys().asSequence().sorted().map {
            Difference(it, backupLabels.getValue(it), backupValue(it, before.get(it)), backupValue(it, after.get(it)))
        }.filter { it.before != it.after }.toList()

    fun preview(id: String): JSONObject {
        val file = get(id)
        val payload = parsed(file)
        val current = payload.keys.associateWith { sections.getValue(it).capture() }
        return JSONObject().put("formatVersion", VERSION).put("version", version(file, current))
            .put("sections", JSONArray(payload.map { (key, values) ->
                val section = sections.getValue(key)
                val before = current.getValue(key)
                JSONObject().put("id", key).put("label", section.title).put("detail", section.description)
                    .put("changes", JSONArray(differences(before, values).map { it.json() }))
            }))
    }

    fun restore(id: String, expected: String, selection: String): ReviewedPortalOperations.Operation {
        val file = get(id)
        val payload = parsed(file)
        val keys = selection.split(',')
        portalRequire(keys.isNotEmpty() && keys.distinct().size == keys.size && keys.all { it in payload }, "请选择有效的恢复分区")
        val current = payload.keys.associateWith { sections.getValue(it).capture() }
        portalRequire(version(file, current) == expected, "设备偏好已变化，请重新预览")
        return ReviewedPortalOperations.Operation("恢复非敏感配置",
            keys.joinToString("\n\n") { key ->
                val section = sections.getValue(key)
                val changes = differences(current.getValue(key), payload.getValue(key))
                section.title + "\n" + section.description + "\n" +
                    changes.joinToString("\n") { it.summary() }.ifEmpty { "此分区无变化" }
            } + "\n\n各分区独立保存，页面会显示实际结果。", onCancelled = { discard(id) }) { done ->
            portalRequire(get(id) === file, "待恢复备份已更换，请重新上传和预览")
            val latest = payload.keys.associateWith { sections.getValue(it).capture() }
            portalRequire(version(file, latest) == expected, "设备偏好已变化，请重新预览和确认")
            discard(id)
            val outcomes = keys.map { key ->
                val section = sections.getValue(key)
                val problem = try {
                    if (section.capture().toString() != current.getValue(key).toString()) "设备设置已变化，未恢复"
                    else if (differences(current.getValue(key), payload.getValue(key)).isEmpty()) "无变化"
                    else section.restore(payload.getValue(key))
                } catch (_: Exception) { "恢复过程中出现错误，请读取实际状态" }
                section.title to problem
            }
            done(outcomes.all { it.second == null || it.second == "无变化" }, outcomes.joinToString("；") {
                "${it.first} · ${it.second ?: "已恢复"}"
            })
            null
        }
    }

    @Synchronized fun discard(id: String) { if (staged?.id == id) staged = null }

    companion object {
        const val MAX_BYTES = 24 * 1024
        private const val FORMAT = "dormpanel-preferences"
        private const val VERSION = 1
    }
}

internal fun standardBackupSections(
    context: Context, weather: WeatherServices, f1: F1CalendarService? = null,
): Map<String, ConfigBackupSection> {
    val display = CalendarDisplaySettings(context)
    val options = CalendarDisplaySettings.Option.entries
    val keys = arrayOf("week", "courses", *options.map { it.key }.toTypedArray())
    fun readCalendar(value: JSONObject): CalendarDisplaySettings.Display {
        value.requireKeys(*keys)
        return CalendarDisplaySettings.Display(value.get("week") as Boolean, value.get("courses") as Boolean,
            options.filterTo(linkedSetOf()) { value.get(it.key) as Boolean })
    }
    fun readWeather(value: JSONObject): WeatherRefreshMode {
        value.requireKeys("mode")
        return WeatherRefreshMode.valueOf(value.get("mode") as String)
    }
    return mapOf(
        "calendar" to ConfigBackupSection("日历显示", "应用周视图、课程叠加与节假日显示偏好。", {
            val value = display.display()
            JSONObject().put("week", value.week).put("courses", value.courses)
                .apply { options.forEach { put(it.key, it in value.options) } }
        }, { readCalendar(it) }, { if (display.save(readCalendar(it))) null else "保存失败" }),
        "weather" to ConfigBackupSection("天气刷新", "应用和风天气刷新策略。", {
            JSONObject().put("mode", weather.refreshPolicy.mode.name)
        }, { readWeather(it) }, {
            val mode = readWeather(it)
            weather.setRefreshPolicy(weather.refreshPolicy.copy(mode = mode))
            if (weather.refreshPolicy.mode == mode) null else "保存后状态不匹配"
        }),
    ) + if (f1 == null) emptyMap() else mapOf("f1" to f1Backup(f1))
}

private fun f1Backup(service: F1CalendarService): ConfigBackupSection {
    fun capture() = JSONObject().put("f1Display",
        JSONObject(encodeF1Settings(service.settings)).apply {
            remove("center")
            remove("reminders")
        })
        .put("f1Center", service.settings.center.json(includeRevealed = false))
        .put("f1Reminders", service.settings.reminders.json())

    fun parse(value: JSONObject): F1Settings {
        value.requireKeys("f1Display", "f1Center", "f1Reminders")
        val display = value.getJSONObject("f1Display")
        display.requireKeys("enabled", "types", "rounds")
        require(display.get("enabled") is Boolean)
        val center = value.getJSONObject("f1Center")
        val prefs = decodeF1Preferences(center)
        require(prefs.target != F1Target.FIXED && center.similarF1(prefs.json(includeRevealed = false)))
        val reminders = value.getJSONObject("f1Reminders")
        val options = decodeF1Reminders(reminders)
        require(reminders.similarF1(options.json()))
        val settings = decodeF1Settings(display.toString())
        require(settings.selections.size <= 80 && settings.selections.all { (season, ids) ->
            season in 1950..2200 && ids.size <= 100 && ids.all { it.matches(Regex("[a-z0-9-]{1,140}")) }
        })
        require(display.getJSONArray("types").length() == settings.types.size)
        return settings.copy(center = prefs.copy(revealed = service.settings.center.revealed,
            protectFrom = service.settings.center.protectFrom), reminders = options)
    }

    return ConfigBackupSection("F1 中心与日历", "恢复关注、显示筛选、刷新、防剧透和赛事提醒偏好。", ::capture,
        { parse(it) }, { if (service.repository.updateSettings(parse(it))) null else "保存失败" })
}

private fun JSONObject.similarF1(other: JSONObject): Boolean =
    keys().asSequence().toSet() == other.keys().asSequence().toSet() &&
        keys().asSequence().all { get(it).toString() == other.get(it).toString() }

private val backupLabels = mapOf(
    "brightness" to "应用亮度", "follow" to "跟随系统亮度", "awake" to "常亮", "startup" to "开机自启",
    "theme" to "主题", "opacity" to "卡片不透明度", "airplayEnabled" to "AirPlay 接收",
    "airplayName" to "AirPlay 名称", "airplayBoot" to "AirPlay 自动启动", "enabled" to "提醒总开关",
    "course" to "课程提前提醒", "calendar" to "日程提前提醒", "allDay" to "全天提醒",
    "quietStart" to "静默开始", "quietEnd" to "静默结束", "todo" to "待办提醒",
    "homework" to "作业提醒", "exam" to "考试提醒", "visual" to "应用内视觉提示",
    "sound" to "提示音", "tone" to "音效", "volume" to "音量", "blackoutSound" to "黑屏提示音",
    "f1Display" to "日历显示和分站", "f1Center" to "中心与关注", "f1Reminders" to "赛事提醒",
    "mixMedia" to "媒体播放时允许提示音", "week" to "周视图", "courses" to "课程叠加", "mode" to "天气刷新策略",
) + CalendarDisplaySettings.Option.entries.associate { it.key to it.label }

private fun backupValue(key: String, value: Any): String {
    fun minutes(value: Int) = when (value) { -1 -> "关闭"; 0 -> "准时"; else -> "$value 分钟" }
    return when (key) {
        "mode" -> WeatherRefreshMode.valueOf(value.toString()).title
        "theme" -> if (value == "LIGHT") "浅色" else "深色"
        "tone" -> com.dormpanel.app.today.ReminderTone.valueOf(value.toString()).label
        "volume" -> com.dormpanel.app.today.ReminderVolume.valueOf(value.toString()).label
        "brightness", "opacity" -> "$value%"
        "course", "calendar" -> minutes(value as Int)
        "todo", "homework", "exam" -> (value as JSONObject).let {
            val enabled = if (it.getBoolean("enabled")) "开启" else "关闭"
            "$enabled · 首次 ${minutes(it.getInt("lead"))} · 第二阶段 ${minutes(it.getInt("second"))} · 仅日期 ${it.getString("dateAt")}"
        }
        "airplayName" -> value.toString()
        else -> when (value.toString()) { "true" -> "开启"; "false", "" -> "关闭"; else -> value.toString() }
    }
}
