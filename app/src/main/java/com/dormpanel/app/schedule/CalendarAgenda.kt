package com.dormpanel.app.schedule

import android.content.Context
import com.dormpanel.app.calendar.BirthdayOccurrence
import com.dormpanel.app.calendar.CalendarExport
import com.dormpanel.app.calendar.birthdayExport
import com.dormpanel.app.calendar.CalendarSourceInfo
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudEvent
import com.dormpanel.app.icloud.CloudRange
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class CalendarSourceType { LOCAL, ICLOUD, FORMULA_1, ICS, WEBCAL, BIRTHDAY }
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
    open val hasStartTime = true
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

    class Formula1(val event: F1Event, zone: ZoneId, val independentLead: Int? = null) :
        CalendarAgendaItem(event.session.sortTime(zone), null) {
        override val title get() = event.title
        override val source = "F1"
        override val hasStartTime get() = event.session.start != null
        override val identity get() = CalendarIdentity(CalendarSourceType.FORMULA_1, "f1", event.id)
        override val color = 0xffba535b.toInt()
    }

    class Birthday(val occurrence: BirthdayOccurrence, zone: ZoneId) :
        CalendarAgendaItem(occurrence.date.atStartOfDay(zone).toInstant(),
            occurrence.date.plusDays(1).atStartOfDay(zone).toInstant()) {
        override val identity = CalendarIdentity(CalendarSourceType.BIRTHDAY, "birthdays", occurrence.uid)
        override val title get() = occurrence.title
        override val source = "生日"
        override val firstDay get() = occurrence.date
        override val endDay get() = firstDay.plusDays(1)
        override val description get() = occurrence.note
        override val note get() = description
        override val writable = true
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

internal fun withoutBirthdayExportCopies(
    birthdays: List<CalendarAgendaItem.Birthday>, imported: List<CalendarAgendaItem.Imported>,
): List<CalendarAgendaItem.Imported> {
    if (birthdays.isEmpty()) return imported
    val byUid = birthdays.associateBy { it.occurrence.uid }
    return imported.filterNot { item ->
        val birthday = byUid[item.event.originalIdentity?.uid]
        item.calendar.webcal == null && birthday != null &&
            CalendarExport.matchesBirthdayCopy(item.event, birthdayExport(birthday.occurrence))
    }
}

internal fun recentCloudRange(clock: ScheduleClock, selection: Set<String>?) =
    CloudRange.between(clock.today(), clock.today().plusDays(13), clock.zone(), selection)

internal fun recentAgenda(
    source: ScheduleSource, cloud: CloudCalendarService?, selection: Set<String>?, limit: Int,
    f1: List<F1Event> = emptyList(), imported: List<CalendarAgendaItem.Imported> = emptyList(),
    birthdays: List<CalendarAgendaItem.Birthday> = emptyList(), showBirthdays: Boolean = true,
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
    val visibleBirthdays = if (showBirthdays) birthdays.filter { it.overlaps(now, until) } else emptyList()
    val existing = ScheduleProjection.upcomingEvents(source.state, clock, limit).map(CalendarAgendaItem::Local) +
        remote.map { CalendarAgendaItem.Cloud(it, zone) } +
        withoutLocalExportCopies(source.state.events, withoutBirthdayExportCopies(visibleBirthdays, imported).filter { it.overlaps(now, until) }) +
        visibleBirthdays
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
