package com.dormpanel.app.lan

import android.content.Context
import android.os.SystemClock
import com.dormpanel.app.calendar.CalendarDisplaySettings
import com.dormpanel.app.calendar.sha256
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

    fun preview(id: String): JSONObject {
        val file = get(id)
        val payload = parsed(file)
        val current = payload.keys.associateWith { sections.getValue(it).capture() }
        return JSONObject().put("formatVersion", VERSION).put("version", version(file, current))
            .put("sections", JSONArray(payload.map { (key, values) ->
                val section = sections.getValue(key)
                val before = current.getValue(key)
                JSONObject().put("id", key).put("label", section.title).put("detail", section.description)
                    .put("changes", JSONArray(values.keys().asSequence().filter { values.opt(it)?.toString() != before.opt(it)?.toString() }.map {
                        JSONObject().put("key", it).put("before", before.opt(it)).put("after", values.opt(it))
                    }.toList()))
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
                "${section.title} · ${section.description}"
            } + "\n\n各分区独立保存，页面会显示实际结果。", onCancelled = { discard(id) }) { done ->
            discard(id)
            val outcomes = keys.map { key ->
                val section = sections.getValue(key)
                val problem = try {
                    if (section.capture().toString() != current.getValue(key).toString()) "设备设置已变化，未恢复"
                    else section.restore(payload.getValue(key))
                } catch (_: Exception) { "恢复过程中出现错误，请读取实际状态" }
                section.title to problem
            }
            done(outcomes.all { it.second == null }, outcomes.joinToString("；") {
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

internal fun standardBackupSections(context: Context, weather: WeatherServices): Map<String, ConfigBackupSection> {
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
    )
}
