package com.dormpanel.app.lan

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import com.dormpanel.app.calendar.BIRTHDAY_SOURCE_ID
import com.dormpanel.app.calendar.BirthdayStore
import com.dormpanel.app.calendar.CalendarSourceInfo
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.calendar.MAX_ICS_BYTES
import com.dormpanel.app.calendar.calendarMessage
import com.dormpanel.app.calendar.checkRange
import com.dormpanel.app.calendar.label
import com.dormpanel.app.calendar.redactWebcalLink
import com.dormpanel.app.schedule.ScheduleSource
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal typealias CheckCalendarFile = ((Result<ReviewedPortalOperations.Operation>) -> Unit) -> Unit

internal class CalendarFilePortal(
    context: Context,
    private val calendars: ImportedCalendars,
    private val local: ScheduleSource?,
    date: LocalDate,
    private val main: Handler,
) : SettingsEntryFiles {
    private val birthdays = BirthdayStore(context)
    private val month = YearMonth.from(date)
    private val localReady get() = local?.let { it.ready && !it.error } == true
    private val zone get() = local?.clock?.zone() ?: ZoneId.systemDefault()
    private val sources get() = calendars.sources.filter { it.webcal == null }
    private var upload: Upload? = null
    private var approved: SettingsEntryDownload? = null
    private var closed = false
    private val discardUpload = Runnable {
        synchronized(this) {
            if (upload?.let { SystemClock.elapsedRealtime() >= it.expires } == true) upload = null
        }
    }

    private data class Upload(val id: String, val bytes: ByteArray, val expires: Long)

    @Synchronized override fun upload(id: String, bytes: ByteArray): Boolean {
        if (closed) return false
        val current = upload
        if (current?.id == id && !current.bytes.contentEquals(bytes)) return false
        upload = Upload(id, bytes, SystemClock.elapsedRealtime() + UPLOAD_LIFETIME)
        main.removeCallbacks(discardUpload)
        main.postDelayed(discardUpload, UPLOAD_LIFETIME)
        return true
    }

    @Synchronized private fun takeUpload(id: String): ByteArray {
        val current = upload
        requireField(current?.id == id && SystemClock.elapsedRealtime() < current.expires,
            "ics_file", "上传文件已失效，请重新上传")
        upload = null
        main.removeCallbacks(discardUpload)
        return checkNotNull(current).bytes
    }

    @Synchronized override fun download(id: String) = approved?.takeIf { it.id == id }

    @Synchronized fun close() {
        closed = true
        upload = null
        approved = null
        main.removeCallbacks(discardUpload)
    }

    private fun listing() = JSONObject().put("ids", JSONArray(sources.map { it.id }.sorted())).stamped()

    private fun details(source: CalendarSourceInfo) = JSONObject().put("id", source.id).put("name", source.name)
        .put("filename", source.filename).put("color", source.color).put("visible", source.visible)
        .put("importedAt", source.importedAt).put("fingerprint", source.fingerprint).stamped()

    private fun exportOptions(hasBirthdays: Boolean) = buildMap {
        if (localReady) put("local", "本机日程")
        if (hasBirthdays) put(BIRTHDAY_SOURCE_ID, "本机生日")
        calendars.sources.filter { it.summary != null }.forEach {
            val name = it.webcal?.let { info -> info.publicName ?: it.name.redactWebcalLink() } ?: it.name
            put(it.id, "$name · ${if (it.webcal == null) "ICS 文件" else "网络订阅"}")
        }
    }

    private fun exportVersion(options: Map<String, String>) = JSONObject()
        .put("options", JSONObject(options))
        .put("files", JSONObject(calendars.sources.filter { it.id in options }.associate { it.id to it.fingerprint }))
        .stamped()

    fun state(): JSONObject {
        val birth = birthdays.load()
        val options = exportOptions(birth.records.isNotEmpty())
        return listing().put("loading", calendars.loading).put("error", calendars.loadError.orEmpty())
            .put("sources", JSONArray(sources.map {
                details(it).put("summary", it.summary?.label().orEmpty()).apply { remove("fingerprint") }
            }))
            .put("maxBytes", MAX_ICS_BYTES)
            .put("first", month.atDay(1).toString()).put("last", month.atEndOfMonth().toString())
            .put("exportVersion", exportVersion(options).getString("version"))
            .put("exportOptions", JSONArray(options.map { (id, name) -> JSONObject().put("id", id).put("name", name) }))
            .put("exportWarning", birth.warning.orEmpty())
            .put("download", synchronized(this) {
                approved?.let { JSONObject().put("id", it.id).put("filename", it.filename) } ?: JSONObject.NULL
            })
    }

    fun prepare(values: Map<String, String>, id: String): CheckCalendarFile {
        val form = CalendarPortalForm(values)
        val kind = values.getValue("kind")
        if (kind == "ics_export") return prepareExport(form, id)
        requireField(!calendars.loading && calendars.loadError == null, "", "ICS 来源暂不可用，请读取设备状态")
        val sourceId = form.text("ics_id", 128)
        val target = sources.firstOrNull { it.id == sourceId }
        if (kind == "ics_import" && sourceId.isEmpty()) form.version(listing())
        else {
            requireField(target != null, "", "ICS 来源已变化，请读取设备状态并重新核对")
            form.version(details(checkNotNull(target)))
        }
        return when (kind) {
            "ics_import" -> {
                form.fields("ics_id", "ics_file", "upload_id")
                val filename = form.text("ics_file", 180).trim()
                requireField(filename.isNotEmpty() && filename.none { it == '/' || it == '\\' },
                    "ics_file", "文件名无效")
                val bytes = takeUpload(form.text("upload_id", 32))
                prepareImport(bytes, filename, target)
            }
            "ics_delete", "ics_configure" -> prepareChange(form, kind, checkNotNull(target))
            else -> throw SettingsEntryError("", "ICS 操作无效")
        }
    }

    fun reloadIfFailed() {
        if (calendars.loadError != null) calendars.reload()
    }

    private fun prepareImport(bytes: ByteArray, filename: String, target: CalendarSourceInfo?): CheckCalendarFile = { checked ->
        calendars.checkImport(bytes, zone, target) { result ->
            checked(result.map { (file, summary, changes) ->
                val impact = when {
                    !changes -> "相同文件已保存，确认后将再次核对，来源不会重复创建。"
                    target == null -> "新建可见的只读 ICS 文件来源。"
                    else -> "替换「${target.name}」的日程（原文件 ${target.filename}）。保留来源身份、名称、颜色和可见性。"
                }
                ReviewedPortalOperations.Operation("导入 ICS 文件",
                    "$filename\n${file.calendar.name ?: "未命名日历"}\n${summary.label()}\n\n$impact") { done ->
                    calendars.save(file, filename, target, reviewed = true) {
                        complete(it, done) { saved -> if (saved) "ICS 来源已保存" else "相同文件已保存" }
                    }
                    null
                }
            }.portalResult())
        }
    }

    private fun prepareChange(form: CalendarPortalForm, kind: String, target: CalendarSourceInfo): CheckCalendarFile {
        val operation = if (kind == "ics_delete") {
            form.fields("ics_id")
            ReviewedPortalOperations.Operation("删除 ICS 文件来源",
                "删除「${target.name}」（${target.filename}）及此来源的全部日程。") { done ->
                calendars.delete(target, reviewed = true) { complete(it, done) { "ICS 来源已删除" } }
                null
            }
        } else {
            form.fields("ics_id", "ics_name", "ics_color", "ics_visible")
            val name = form.text("ics_name", 120).trim()
            requireField(name.isNotEmpty(), "ics_name", "请输入来源名称")
            val hex = form.text("ics_color", 7)
            requireField(hex.matches(Regex("#[0-9a-fA-F]{6}")), "ics_color", "请选择有效颜色")
            val color = 0xff000000.toInt() or hex.drop(1).toInt(16)
            val visible = form.flag("ics_visible")
            ReviewedPortalOperations.Operation("保存 ICS 来源设置",
                "${target.name} · ${target.filename}\n新名称 · $name\n颜色 · $hex\n${if (visible) "显示" else "隐藏"}") { done ->
                calendars.configure(target, name, color, visible, reviewed = true) {
                    complete(it, done) { "ICS 来源设置已保存" }
                }
                null
            }
        }
        return { checked -> calendars.checkSource(target) { checked(it.map { operation }.portalResult()) } }
    }

    private fun prepareExport(form: CalendarPortalForm, id: String): CheckCalendarFile {
        form.fields("ics_first", "ics_last", "ics_selected")
        val birth = birthdays.load().records
        val options = exportOptions(birth.isNotEmpty())
        form.version(exportVersion(options))
        val selected = form.set("ics_selected", options.keys)
        requireField(selected.isNotEmpty(), "ics_selected", "请至少选择一个来源")
        val first = parseDate(form, "ics_first")
        val last = parseDate(form, "ics_last")
        try { checkRange(first, last) } catch (e: IllegalArgumentException) {
            throw SettingsEntryError("ics_last", e.calendarMessage())
        }
        val localEvents = if ("local" in selected) checkNotNull(local).state.events else emptyList()
        val expected = calendars.sources.filter { it.id in selected }.associateBy { it.id }
        val names = selected.joinToString("、") { options.getValue(it) }
        return { checked ->
            calendars.export(first, last, zone, selected, localEvents, birth, expected) { result ->
                checked(result.map { file ->
                    ReviewedPortalOperations.Operation("确认向手机导出 ICS",
                        "$first 至 $last（含）\n${file.count} 个日程 · ${file.bytes.size} 字节\n$names\n\n" +
                            "确认后，当前扫码会话可下载含所选私人日程的文件。请核对手机和日期范围。") { done ->
                        synchronized(this) { approved = SettingsEntryDownload(id, "DormPanel-$first-$last.ics", file.bytes) }
                        done(true, "ICS 已确认，可在手机下载")
                        null
                    }
                }.portalResult())
            }
        }
    }

    private fun parseDate(form: CalendarPortalForm, field: String): LocalDate {
        val text = form.text(field, 10)
        return runCatching { LocalDate.parse(text) }.getOrElse { throw SettingsEntryError(field, "请输入有效日期") }
    }

    private fun <T> Result<T>.portalResult() = recoverCatching { throw SettingsEntryError("", it.calendarMessage()) }

    private fun <T> complete(result: Result<T>, done: (Boolean?, String) -> Unit, success: (T) -> String) =
        result.fold({ done(true, success(it)) }, { done(false, it.calendarMessage()) })

    private companion object { const val UPLOAD_LIFETIME = 60_000L }
}
