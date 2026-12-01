package com.dormpanel.app.calendar

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dormpanel.app.icloud.CalDavFailure
import com.dormpanel.app.icloud.ExpansionBudget
import com.dormpanel.app.icloud.checkCalendarCapacity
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
class ImportedCalendars internal constructor(
    private val db: ImportedCalendarDatabase,
    context: Context? = null,
    private val webcalDb: WebcalDatabase? = context?.let { WebcalDatabase.open(it) },
    http: WebcalHttp = WebcalHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    connectedOverride: (() -> Boolean)? = null,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    networkScheduling: Boolean = true,
) {
    companion object {
        internal var overrideFactory: ((Context) -> ImportedCalendars)? = null
        internal fun cacheOnly(context: Context) =
            ImportedCalendars(ImportedCalendarDatabase.open(context), context.applicationContext, networkScheduling = false)
        fun create(context: Context) = overrideFactory?.invoke(context) ?: ImportedCalendars(ImportedCalendarDatabase.open(context), context.applicationContext)
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<() -> Unit>()
    private val windows = LinkedHashMap<Window, ImportedWindow>(8, 0.75f, true)
    private val pending = hashSetOf<Window>()
    private var generation = 0
    @Volatile private var closed = false
    internal val subscriptions = if (context != null && webcalDb != null && networkScheduling) WebcalSubscriptions(context, this, webcalDb, http, now, connectedOverride, elapsed) else null
    internal var pendingExport: PreparedExport? = null
    internal var pendingImportTarget: CalendarSourceInfo? = null
    // Only accessed on the serial worker.
    private var documents = emptyList<Document>()
    internal var webcalLoadError = false
        private set
    internal var sources: List<CalendarSourceInfo> = emptyList()
        private set
    internal var loadError: String? = null
        private set
    internal var loading = false
        private set

    private data class Document(val info: CalendarSourceInfo, val file: CalendarFile?)
    private data class Window(val first: LocalDate, val last: LocalDate, val zone: ZoneId)

    init { reload() }

    internal fun addListener(listener: () -> Unit) { listeners += listener }
    internal fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun changed() = listeners.toList().forEach { it() }

    private data class ReadSources(val sources: List<CalendarSourceInfo>, val webcalLoadError: Boolean)

    private fun readDocuments(): ReadSources {
        val previous = documents.associateBy { it.info.id }
        val zone = ZoneId.systemDefault()
        val files = db.calendars().sources().map { row ->
            val file = if (row.formatVersion == 1) previous[row.id]?.file?.takeIf { it.fingerprint == row.fingerprint } ?: runCatching {
                CalendarFile.read(row.payload, zone).also { check(it.fingerprint == row.fingerprint) }
            }.getOrNull() else null
            Document(CalendarSourceInfo(row.id, row.name, row.color, row.visible, row.filename,
                row.fingerprint, row.importedAt, file?.summary(zone)), file)
        }
        val subscriptions = runCatching { webcalDb?.subscriptions()?.sources().orEmpty() }
        val remote = subscriptions.getOrDefault(emptyList()).map { row ->
            val file = previous[row.id]?.file?.takeIf { it.fingerprint == row.digest } ?: runCatching {
                CalendarFile.read(row.payload, zone).also { check(it.fingerprint == row.digest) }
            }.getOrNull()
            val previousInfo = previous[row.id]?.info
            val publicName = previousInfo?.webcal?.publicName?.takeIf {
                previousInfo.name == row.name && previousInfo.webcal.revision == row.revision
            } ?: this.subscriptions?.publicName(row)
            val info = WebcalInfo(row.revision, row.automatic, row.minutes, row.https, row.checkedAt,
                row.successAt, row.updatedAt, row.cooldown, row.failures, row.error, publicName)
            Document(CalendarSourceInfo(row.id, row.name, row.color, row.visible, "", row.digest,
                row.updatedAt, file?.summary(zone), info), file)
        }
        documents = files + if (subscriptions.isSuccess) remote else documents.filter { it.info.webcal != null }
        return ReadSources(documents.map { it.info }, subscriptions.isFailure)
    }

    private fun publish(result: Result<ReadSources>) {
        result.onSuccess {
            // Status and validator updates don't change the projected agenda.
            if (sources.map { it.copy(webcal = null) } != it.sources.map { info -> info.copy(webcal = null) }) {
                generation++
                windows.clear()
                pending.clear()
            }
            sources = it.sources
            webcalLoadError = it.webcalLoadError
        }
        loadError = if (result.isFailure) "无法读取 ICS 来源，可在来源管理中重试。" else null
        changed()
        subscriptions?.schedule()
    }

    internal fun reload() {
        if (closed || loading) return
        loading = true
        changed()
        run(::readDocuments) {
            loading = false
            publish(it)
        }
    }

    internal fun subscriptionNotice(): WebcalCacheNotice? = webcalCacheNotice(sources, now())

    internal fun subscriptionExpiry(): Instant? {
        val wall = now()
        return sources.asSequence().filter { it.visible && it.summary != null }.mapNotNull { source ->
            source.webcal?.takeIf { it.automatic && it.error == null && it.successAt <= wall }
                ?.let { it.successAt + it.minutes * 60_000L }
                ?.takeIf { it > wall }
        }.minOrNull()?.let(Instant::ofEpochMilli)
    }

    internal fun save(file: CalendarFile, filename: String, target: CalendarSourceInfo?, reviewed: Boolean = false,
        done: (Result<Boolean>) -> Unit,
    ) = mutate({ db.calendars().save(file, filename, target, System.currentTimeMillis(), reviewed) }, done)

    internal fun checkImport(bytes: ByteArray, zone: ZoneId, target: CalendarSourceInfo?,
        done: (Result<Triple<CalendarFile, CalendarFileSummary, Boolean>>) -> Unit,
    ) = run({
        val file = CalendarFile.read(bytes, zone)
        Triple(file, file.summary(zone), db.calendars().checkImport(file, target))
    }, done)

    internal fun checkSource(source: CalendarSourceInfo, done: (Result<Unit>) -> Unit) =
        run({ db.calendars().requireCurrent(source); Unit }, done)

    internal fun configure(source: CalendarSourceInfo, name: String, color: Int, visible: Boolean, reviewed: Boolean = false,
        done: (Result<Int>) -> Unit,
    ) = mutate({
        val dao = db.calendars()
        checkChanged(if (reviewed) dao.configureReviewed(source, name, color, visible) else dao.configure(source.id, name, color, visible))
    }, done)

    internal fun delete(source: CalendarSourceInfo, reviewed: Boolean = false, done: (Result<Int>) -> Unit) =
        mutate({
            val dao = db.calendars()
            checkChanged(if (reviewed) dao.deleteReviewed(source) else dao.delete(source.id))
        }, done)

    private fun checkChanged(count: Int): Int = count.also { require(it == 1) { "该来源已被移除。" } }

    internal fun <T> mutate(action: () -> T, done: (Result<T>) -> Unit) {
        run({
            val value = action()
            value to runCatching(::readDocuments)
        }) { result ->
            result.onSuccess { publish(it.second) }
            done(result.map { it.first })
        }
    }

    internal fun window(first: LocalDate, last: LocalDate, zone: ZoneId, reuseCovering: Boolean = false): ImportedWindow? {
        if (closed || sources.none { it.visible }) return null
        val key = Window(first, last, zone)
        windows[key]?.let { return it }
        // A complete larger projection also contains every instance for a nested week.
        if (reuseCovering) windows.entries.firstOrNull { (cached, result) ->
            cached.zone == zone && cached.first <= first && cached.last >= last && result.unavailable.isEmpty()
        }?.let { return it.value }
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
        var retainedInstances = 0
        val projections = expandCalendarWindow(visible) { document, budget ->
            checkNotNull(document.file).projectEvents(window.first, window.last, window.zone, budget).also {
                checkCalendarCapacity(retainedInstances + it.size <= 4_800)
                retainedInstances += it.size
            }
        }
        visible.zip(projections).forEach { (document, projected) ->
            if (projected == null) {
                // A missing remote snapshot already has a dedicated subscription notice.
                if (document.info.webcal == null || document.file != null) unavailable += document.info.name
            } else projected.mapTo(events) { CalendarAgendaItem.Imported(document.info, it, window.zone) }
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
    ) = export(first, last, zone, selected, local, emptyList(), done = done)

    internal fun export(
        first: LocalDate, last: LocalDate, zone: ZoneId, selected: Set<String>,
        local: List<CalendarEvent>, birthdays: List<Birthday>,
        expectedSources: Map<String, CalendarSourceInfo>? = null, done: (Result<PreparedExport>) -> Unit,
    ) = run({
        checkRange(first, last)
        val from = first.atStartOfDay(zone).toInstant()
        val until = last.plusDays(1).atStartOfDay(zone).toInstant()
        val entries = sequence {
            if ("local" in selected) yieldAll(local.asSequence().filter {
                it.start < until.toEpochMilli() && it.end > from.toEpochMilli()
            }.map(ExportEvent::local))
            if (BIRTHDAY_SOURCE_ID in selected) yieldAll(birthdayWindow(birthdays, first, last).map(::birthdayExport))
            val budget = ExpansionBudget()
            (selected - "local" - BIRTHDAY_SOURCE_ID).forEach { id ->
                val document = documents.singleOrNull { it.info.id == id }
                val file = requireNotNull(document?.file) { "所选来源已移除或无法读取，请重新选择。" }
                if (expectedSources != null) {
                    val expected = expectedSources[id]
                    check(expected?.fingerprint == document.info.fingerprint && expected.name == document.info.name) {
                        "所选来源已变化，请读取设备状态并重新核对。"
                    }
                }
                yieldAll(file.events(first, last, zone, budget).asSequence().map { ExportEvent.from(id, it) })
            }
        }
        CalendarExport.build(entries, Instant.now())
    }, done)

    internal fun <T> run(action: () -> T, done: (Result<T>) -> Unit) {
        if (closed) return
        worker.execute {
            if (closed) return@execute
            val result = runCatching(action)
            main.post { if (!closed) done(result) }
        }
    }

    fun close() {
        closed = true
        subscriptions?.close()
        listeners.clear()
        worker.execute { webcalDb?.close(); db.close() }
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
