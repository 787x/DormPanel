package com.dormpanel.app.schedule

import android.content.Context
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudRange
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal sealed class CalendarAgendaItem(val start: Instant, val end: Instant?) {
    abstract val title: String
    abstract val source: String
    open val color: Int? = null
    open val allDay = false
    open val note = ""

    class Local(val event: CalendarEvent) : CalendarAgendaItem(Instant.ofEpochMilli(event.start), Instant.ofEpochMilli(event.end)) {
        override val title get() = event.title
        override val source = "本机"
        override val note get() = event.note
    }

    class Cloud(val event: CloudCalendarEvent, zone: ZoneId) : CalendarAgendaItem(event.event.start(zone), event.event.end(zone)) {
        override val title get() = event.event.title.ifBlank { "无标题日程" }
        override val source get() = event.calendar.name
        override val color get() = event.calendar.color ?: 0xff8c72db.toInt()
        override val allDay get() = event.event.firstDay != null
        override val note get() = event.event.location
    }

    class Formula1(val event: F1Event, zone: ZoneId) : CalendarAgendaItem(event.session.sortTime(zone), null) {
        override val title get() = event.title
        override val source = "F1"
        override val color = 0xffba535b.toInt()
    }

    fun label(context: Context, day: LocalDate, zone: ZoneId, compact: Boolean = false): String {
        fun dateLabel(date: LocalDate) = if (compact) cardDate.format(date) else scheduleDate(date)
        if (this is Formula1) {
            val first = event.session.day(zone)
            val time = event.session.start?.let { context.scheduleTime(it, zone) } ?: "时间待定"
            return (if (first == day) "" else "${dateLabel(first)} ") + time
        }
        val cloud = (this as? Cloud)?.event?.event
        val first = cloud?.firstDay ?: start.atZone(zone).toLocalDate()
        if (cloud?.firstDay != null) {
            val last = checkNotNull(cloud.endDay).minusDays(1)
            val allDayLabel = context.scheduleText("全天", "All day")
            if (first == last) return if (first == day) allDayLabel else "${dateLabel(first)} · $allDayLabel"
            return "${dateLabel(first)}–${dateLabel(last)} · $allDayLabel"
        }
        val end = checkNotNull(end)
        val last = end.atZone(zone).toLocalDate()
        val startLabel = (if (first == day) "" else "${dateLabel(first)} ") + context.scheduleTime(start)
        if ((compact && first == last) || end == start) return startLabel
        val endLabel = (if (last == day) "" else "${dateLabel(last)} ") + context.scheduleTime(end)
        return "$startLabel – $endLabel"
    }

    companion object {
        private val cardDate = DateTimeFormatter.ofPattern("M/d")
    }
}

internal fun calendarAgenda(source: ScheduleSource, cloud: CloudCalendarService?, date: LocalDate, f1: List<F1Event> = emptyList()): List<CalendarAgendaItem> {
    val zone = source.clock.zone()
    return sortCalendarDay(
        ScheduleProjection.eventsOn(source.state, date, zone).map(CalendarAgendaItem::Local) +
            cloud?.eventsOn(date, zone).orEmpty().map { CalendarAgendaItem.Cloud(it, zone) } +
            f1.filter { it.session.day(zone) == date }.map { CalendarAgendaItem.Formula1(it, zone) }
    )
}

internal fun sortCalendarDay(items: List<CalendarAgendaItem>): List<CalendarAgendaItem> =
    items.sortedWith(compareByDescending<CalendarAgendaItem> { it.allDay }.thenBy { it.start })

internal fun recentCloudRange(clock: ScheduleClock, selection: Set<String>?) =
    CloudRange.between(clock.today(), clock.today().plusDays(13), clock.zone(), selection)

internal fun recentAgenda(
    source: ScheduleSource, cloud: CloudCalendarService?, selection: Set<String>?, limit: Int,
    f1: List<F1Event> = emptyList(),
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
        remote.map { CalendarAgendaItem.Cloud(it, zone) }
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
): Set<LocalDate> {
    val zone = source.clock.zone()
    val raceDays = f1.mapTo(HashSet()) { it.session.day(zone) }
    return days.groupBy(YearMonth::from).flatMap { (_, dates) ->
        val events = cloud?.events(CloudRange.between(dates.first(), dates.last(), zone)).orEmpty()
        dates.filter { day ->
            val from = day.atStartOfDay(zone).toInstant()
            val until = day.plusDays(1).atStartOfDay(zone).toInstant()
            day in raceDays || ScheduleProjection.eventsOn(source.state, day, zone).isNotEmpty() ||
                events.any { it.event.overlaps(from, until, zone) }
        }
    }.toSet()
}
