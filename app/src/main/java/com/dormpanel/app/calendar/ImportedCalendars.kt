package com.dormpanel.app.calendar

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dormpanel.app.icloud.CalDavFailure
import com.dormpanel.app.icloud.ExpansionBudget
import com.dormpanel.app.icloud.MAX_EXPANSION_DATE_CHECKS
import com.dormpanel.app.schedule.CalendarAgendaItem
import com.dormpanel.app.schedule.CalendarEvent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

internal data class CalendarFileSummary(
    val uniqueEvents: Int,
    val components: Int,
    val series: Int,
    val allDay: Int,
    val dates: Pair<LocalDate, LocalDate>?,
    val warnings: Set<String>,
)

internal fun CalendarFile.summary(zone: ZoneId): CalendarFileSummary =
    CalendarFileSummary(calendar.uniqueEvents, calendar.components, calendar.recurring, calendar.allDay, calendar.dates(zone), calendar.warnings)

internal data class ImportedWindow(val events: List<CalendarAgendaItem.Imported>, val unavailable: List<String>)

/** Owns durable file sources and a small, date-bounded projection cache shared by page and cards. */
class ImportedCalendars internal constructor(private val db: ImportedCalendarDatabase) {
    companion object {
        internal var overrideFactory: ((Context) -> ImportedCalendars)? = null
        fun create(context: Context) = overrideFactory?.invoke(context) ?: ImportedCalendars(ImportedCalendarDatabase.open(context))
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<() -> Unit>()
    private val windows = LinkedHashMap<Window, ImportedWindow>(8, 0.75f, true)
    private val pending = hashSetOf<Window>()
    private var generation = 0
    private var closed = false
    internal var pendingExport: PreparedExport? = null
    internal var pendingImportTarget: CalendarSourceInfo? = null
    // Only accessed on the serial worker.
    private var documents = emptyList<Document>()
    internal var sources: List<CalendarSourceInfo> = emptyList()
        private set
    internal var loadError: String? = null
        private set
    internal var loading = true
        private set

    private data class Document(val info: CalendarSourceInfo, val file: CalendarFile?)
    private data class Window(val first: LocalDate, val last: LocalDate, val zone: ZoneId)

    init { reload() }

    internal fun addListener(listener: () -> Unit) { listeners += listener }
    internal fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun changed() = listeners.toList().forEach { it() }

    private fun readDocuments(): List<CalendarSourceInfo> {
        val previous = documents.associateBy { it.info.fingerprint }
        val zone = ZoneId.systemDefault()
        documents = db.calendars().sources().map { row ->
            val file = if (row.formatVersion == 1) previous[row.fingerprint]?.file ?: runCatching {
                CalendarFile.read(row.payload, zone).also { check(it.fingerprint == row.fingerprint) }
            }.getOrNull() else null
            Document(CalendarSourceInfo(row.id, row.name, row.color, row.visible, row.filename,
                row.fingerprint, row.importedAt, file?.summary(zone)), file)
        }
        return documents.map { it.info }
    }

    private fun publish(result: Result<List<CalendarSourceInfo>>) {
        result.onSuccess {
            generation++
            windows.clear()
            pending.clear()
            sources = it
        }
        loading = false
        loadError = if (result.isFailure) "无法读取 ICS 来源，可在来源管理中重试。" else null
        changed()
    }

    internal fun reload() = run(::readDocuments, ::publish)

    internal fun save(file: CalendarFile, filename: String, target: CalendarSourceInfo?, done: (Result<Boolean>) -> Unit) =
        mutate({ db.calendars().save(file, filename, target, System.currentTimeMillis()) }, done)

    internal fun configure(source: CalendarSourceInfo, name: String, color: Int, visible: Boolean, done: (Result<Int>) -> Unit) =
        mutate({ checkChanged(db.calendars().configure(source.id, name, color, visible)) }, done)

    internal fun delete(source: CalendarSourceInfo, done: (Result<Int>) -> Unit) =
        mutate({ checkChanged(db.calendars().delete(source.id)) }, done)

    private fun checkChanged(count: Int): Int = count.also { require(it == 1) { "该来源已被移除。" } }

    private fun <T> mutate(action: () -> T, done: (Result<T>) -> Unit) {
        run({
            val value = action()
            value to runCatching(::readDocuments)
        }) { result ->
            result.onSuccess { publish(it.second) }
            done(result.map { it.first })
        }
    }

    internal fun window(first: LocalDate, last: LocalDate, zone: ZoneId): ImportedWindow? {
        if (closed || loading || sources.none { it.visible }) return null
        val key = Window(first, last, zone)
        windows[key]?.let { return it }
        if (pending.size < 4 && pending.add(key)) {
            val version = generation
            run({ project(key) }) { result ->
                if (version == generation) {
                    pending.remove(key)
                    windows[key] = result.getOrElse { ImportedWindow(emptyList(), listOf("ICS 来源")) }
                    if (windows.size > 6) windows.remove(windows.keys.first())
                    changed()
                }
            }
        }
        return null
    }

    private fun project(window: Window): ImportedWindow {
        val events = mutableListOf<CalendarAgendaItem.Imported>()
        val unavailable = mutableListOf<String>()
        val visible = documents.filter { it.info.visible }
        // Reserve a fixed share for each usable source. Even a failed scan stays
        // within its share, and other sources retain their full allocation.
        val dateChecks = MAX_EXPANSION_DATE_CHECKS / visible.count { it.file != null }.coerceAtLeast(1)
        visible.forEach { document ->
            val projected = runCatching {
                val file = checkNotNull(document.file)
                file.events(window.first, window.last, window.zone, ExpansionBudget(maxDateChecks = dateChecks))
            }.getOrNull()
            if (projected == null || events.size + projected.size > 4_800) unavailable += document.info.name
            else projected.mapTo(events) { CalendarAgendaItem.Imported(document.info, it, window.zone) }
        }
        return ImportedWindow(events, unavailable)
    }

    internal fun inspect(source: CalendarSourceInfo, first: LocalDate, last: LocalDate, zone: ZoneId,
        done: (Result<List<CalendarAgendaItem.Imported>>) -> Unit,
    ) = run({
        val document = documents.singleOrNull { it.info.id == source.id }
        val file = requireNotNull(document?.file) { "所选来源已移除或无法读取。" }
        file.events(first, last, zone).map { CalendarAgendaItem.Imported(document.info, it, zone) }
    }, done)

    internal fun export(
        first: LocalDate, last: LocalDate, zone: ZoneId, selected: Set<String>,
        local: List<CalendarEvent>, done: (Result<PreparedExport>) -> Unit,
    ) = run({
        checkRange(first, last)
        val from = first.atStartOfDay(zone).toInstant()
        val until = last.plusDays(1).atStartOfDay(zone).toInstant()
        val entries = mutableListOf<ExportEvent>()
        if ("local" in selected) local.asSequence().filter {
            it.start < until.toEpochMilli() && it.end > from.toEpochMilli()
        }.map(ExportEvent::local).take(1201).toCollection(entries)
        val budget = ExpansionBudget()
        (selected - "local").forEach { id ->
            val document = documents.singleOrNull { it.info.id == id }
            val file = requireNotNull(document?.file) { "所选来源已移除或无法读取，请重新选择。" }
            file.events(first, last, zone, budget).mapTo(entries) { ExportEvent.from(id, it) }
            require(entries.size <= 1200) { "导出超过 1200 个实例，请缩短日期范围或减少来源。" }
        }
        CalendarExport.build(entries, Instant.now())
    }, done)

    internal fun <T> run(action: () -> T, done: (Result<T>) -> Unit) {
        if (closed) return
        worker.execute {
            val result = runCatching(action)
            main.post { if (!closed) done(result) }
        }
    }

    fun close() {
        closed = true
        listeners.clear()
        worker.execute(db::close)
        worker.shutdown()
    }
}

internal fun Throwable.calendarMessage(): String = when (this) {
    is CalDavFailure -> if (problem == com.dormpanel.app.icloud.CalDavProblem.CAPACITY)
        "ICS 超出容量或重复计算预算。" else "ICS 格式有误，或包含不支持的日程规则或时区。"
    is java.time.DateTimeException -> "日期、时间或时区无效。"
    is IllegalArgumentException, is IllegalStateException -> message ?: "无法处理此 ICS 文件。"
    else -> "无法读取或保存日历，请检查文件和存储。"
}
