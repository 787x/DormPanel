package com.dormpanel.app.schedule

import android.content.Context
import com.dormpanel.app.calendar.CalendarExport
import com.dormpanel.app.calendar.CalendarSourceInfo
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudEvent
import com.dormpanel.app.icloud.CloudRange
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class CalendarSourceType { LOCAL, ICLOUD, FORMULA_1, ICS, WEBCAL }
internal data class CalendarIdentity(val type: CalendarSourceType, val sourceId: String, val uid: String,
    val recurrenceId: String? = null)

internal sealed class CalendarAgendaItem(val start: Instant, val end: Instant?) {
    abstract val identity: CalendarIdentity
    abstract val title: String
    abstract val source: String
    open val color: Int? = null
    open val firstDay: LocalDate? = null
    open val endDay: LocalDate? = null
    val allDay get() = firstDay != null
    open val writable = false
    open val timezoneId: String? = null
    open val location = ""
    open val description = ""
    open val note get() = location

    fun overlaps(day: LocalDate, zone: ZoneId): Boolean {
        val from = day.atStartOfDay(zone).toInstant()
        val until = day.plusDays(1).atStartOfDay(zone).toInstant()
        return overlaps(from, until)
    }

    fun overlaps(from: Instant, until: Instant): Boolean {
        val finish = end ?: start
        return start < until && (finish > from || finish == start && start >= from)
    }

    class Local(val event: CalendarEvent) : CalendarAgendaItem(Instant.ofEpochMilli(event.start), Instant.ofEpochMilli(event.end)) {
        override val title get() = event.title
        override val source = "本机"
        override val identity get() = CalendarIdentity(CalendarSourceType.LOCAL, "local", event.id)
        override val writable = true
        override val description get() = event.note
        override val note get() = description
    }

    class Cloud(val event: CloudCalendarEvent, zone: ZoneId) : CalendarAgendaItem(event.event.start(zone), event.event.end(zone)) {
        override val title get() = event.event.title.ifBlank { "无标题日程" }
        override val source get() = event.calendar.name
        override val color get() = event.calendar.color ?: 0xff8c72db.toInt()
        override val identity get() = CalendarIdentity(CalendarSourceType.ICLOUD, event.calendar.id, event.event.uid, event.event.recurrence)
        override val firstDay get() = event.event.firstDay
        override val endDay get() = event.event.endDay
        override val writable get() = event.ref != null && event.calendar.access == CalendarAccess.WRITABLE
        override val location get() = event.event.location
        override val description get() = event.event.description
    }

    class Formula1(val event: F1Event, zone: ZoneId) : CalendarAgendaItem(event.session.sortTime(zone), null) {
        override val title get() = event.title
        override val source = "F1"
        override val identity get() = CalendarIdentity(CalendarSourceType.FORMULA_1, "f1", event.id)
        override val color = 0xffba535b.toInt()
    }

    class Imported(val calendar: CalendarSourceInfo, val event: CloudEvent, zone: ZoneId) :
        CalendarAgendaItem(event.start(zone), event.end(zone)) {
        override val identity get() = CalendarIdentity(
            if (calendar.webcal == null) CalendarSourceType.ICS else CalendarSourceType.WEBCAL,
            calendar.id, event.uid, event.recurrence,
        )
        override val title get() = event.title.ifBlank { "无标题日程" }
        override val source get() = calendar.name
        override val color get() = calendar.color
        override val firstDay get() = event.firstDay
        override val endDay get() = event.endDay
        override val timezoneId get() = event.timezoneId
        override val location get() = event.location
        override val description get() = event.description
    }
}

private val cardDate = DateTimeFormatter.ofPattern("M/d")

internal fun CalendarAgendaItem.label(context: Context, day: LocalDate, zone: ZoneId, compact: Boolean = false): String {
    fun dateLabel(date: LocalDate) = if (compact) cardDate.format(date) else scheduleDate(date)
    if (this is CalendarAgendaItem.Formula1) {
        val first = event.session.day(zone)
        val time = event.session.start?.let { context.scheduleTime(it, zone) } ?: "时间待定"
        return (if (first == day) "" else "${dateLabel(first)} ") + time
    }
    val first = firstDay ?: start.atZone(zone).toLocalDate()
    if (allDay) {
        val last = checkNotNull(endDay).minusDays(1)
        val allDayLabel = context.scheduleText("全天", "All day")
        if (first == last) return if (first == day) allDayLabel else "${dateLabel(first)} · $allDayLabel"
        return "${dateLabel(first)}–${dateLabel(last)} · $allDayLabel"
    }
    val end = checkNotNull(end)
    val last = end.atZone(zone).toLocalDate()
    val startLabel = (if (first == day) "" else "${dateLabel(first)} ") + context.scheduleTime(start, zone)
    if ((compact && first == last) || end == start) return startLabel
    val endLabel = (if (last == day) "" else "${dateLabel(last)} ") + context.scheduleTime(end, zone)
    return "$startLabel – $endLabel"
}

internal fun withoutLocalExportCopies(
    local: List<CalendarEvent>, imported: List<CalendarAgendaItem.Imported>,
): List<CalendarAgendaItem.Imported> {
    if (local.isEmpty() || imported.none { it.event.originalIdentity != null }) return imported
    val byId = local.associateBy { it.id }
    return imported.filterNot { item ->
        val original = item.event.originalIdentity
        val event = byId[original?.uid]
        event != null && CalendarExport.matchesLocalCopy(item.event, event)
    }
}

internal fun calendarAgenda(
    source: ScheduleSource, cloud: CloudCalendarService?, date: LocalDate, f1: List<F1Event> = emptyList(),
    imported: List<CalendarAgendaItem.Imported> = emptyList(),
): List<CalendarAgendaItem> {
    val zone = source.clock.zone()
    return sortCalendarDay(
        ScheduleProjection.eventsOn(source.state, date, zone).map(CalendarAgendaItem::Local) +
            cloud?.eventsOn(date, zone).orEmpty().map { CalendarAgendaItem.Cloud(it, zone) } +
            f1.filter { it.session.day(zone) == date }.map { CalendarAgendaItem.Formula1(it, zone) } +
            withoutLocalExportCopies(source.state.events, imported.filter { it.overlaps(date, zone) })
    )
}

internal fun sortCalendarDay(items: List<CalendarAgendaItem>): List<CalendarAgendaItem> =
    items.sortedWith(compareByDescending<CalendarAgendaItem> { it.allDay }.thenBy { it.start })

internal fun recentCloudRange(clock: ScheduleClock, selection: Set<String>?) =
    CloudRange.between(clock.today(), clock.today().plusDays(13), clock.zone(), selection)

internal fun recentAgenda(
    source: ScheduleSource, cloud: CloudCalendarService?, selection: Set<String>?, limit: Int,
    f1: List<F1Event> = emptyList(), imported: List<CalendarAgendaItem.Imported> = emptyList(),
): List<CalendarAgendaItem> {
    val clock = source.clock
    val now = clock.instant()
    val zone = clock.zone()
    val until = clock.today().plusDays(14).atStartOfDay(zone).toInstant()
    val recent = recentCloudRange(clock, selection)
    val remote = recent.months.flatMap { window ->
        val from = maxOf(window.start, now)
        val end = minOf(window.end, until)
        cloud?.events(CloudRange(setOf(window), selection)).orEmpty().filter { it.event.overlaps(from, end, zone) }
    }.distinctBy { Triple(it.calendar.id, it.event.uid, it.event.recurrence) }
    val existing = ScheduleProjection.upcomingEvents(source.state, clock, limit).map(CalendarAgendaItem::Local) +
        remote.map { CalendarAgendaItem.Cloud(it, zone) } + withoutLocalExportCopies(source.state.events, imported.filter { it.overlaps(now, until) })
    return mergeUpcomingCalendar(existing, f1, now, until, zone, limit)
}

internal fun mergeUpcomingCalendar(
    existing: List<CalendarAgendaItem>, f1: List<F1Event>, now: Instant, until: Instant, zone: ZoneId, limit: Int,
): List<CalendarAgendaItem> {
    val upcoming = f1.map { CalendarAgendaItem.Formula1(it, zone) }.filter { it.start >= now }
    val nearby = upcoming.filter { it.start < until }
    val races = nearby.ifEmpty { listOfNotNull(upcoming.minByOrNull { it.start }) }
    return (existing + races).sortedBy { it.start }.take(limit)
}

internal fun markedCalendarDays(
    source: ScheduleSource, cloud: CloudCalendarService?, days: List<LocalDate>, f1: List<F1Event> = emptyList(),
    imported: List<CalendarAgendaItem.Imported> = emptyList(),
): Set<LocalDate> {
    val zone = source.clock.zone()
    val raceDays = f1.mapTo(HashSet()) { it.session.day(zone) }
    return days.groupBy(YearMonth::from).flatMap { (_, dates) ->
        val events = cloud?.events(CloudRange.between(dates.first(), dates.last(), zone)).orEmpty()
        dates.filter { day ->
            val from = day.atStartOfDay(zone).toInstant()
            val until = day.plusDays(1).atStartOfDay(zone).toInstant()
            day in raceDays || ScheduleProjection.eventsOn(source.state, day, zone).isNotEmpty() ||
                events.any { it.event.overlaps(from, until, zone) } || imported.any { it.overlaps(from, until) }
        }
    }.toSet()
}
