package com.dormpanel.app.schedule

import com.dormpanel.app.calendar.CalendarDateInfo
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

internal enum class CalendarViewMode { MONTH, WEEK }

internal fun calendarDays(mode: CalendarViewMode, date: LocalDate, locale: Locale): List<LocalDate> =
    when (mode) {
        CalendarViewMode.MONTH -> ScheduleProjection.monthCells(YearMonth.from(date), locale)
        CalendarViewMode.WEEK -> {
            val first = ScheduleProjection.weekStart(date, locale)
            List(7) { first.plusDays(it.toLong()) }
        }
    }

internal fun moveCalendarDate(date: LocalDate, mode: CalendarViewMode, amount: Long): LocalDate =
    when (mode) {
        CalendarViewMode.MONTH -> date.plusMonths(amount)
        CalendarViewMode.WEEK -> date.plusWeeks(amount)
    }

internal sealed interface CalendarPageEntry {
    val title: String
    val start: Instant
    val end: Instant?

    data class Event(val item: CalendarAgendaItem) : CalendarPageEntry {
        override val title get() = item.title
        override val start get() = item.start
        override val end get() = item.end
    }

    data class Course(val item: ClassOccurrence) : CalendarPageEntry {
        override val title get() = item.entry.title
        override val start get() = item.start
        override val end get() = item.end
    }
}

// Date-level decoration belongs on CalendarPageDay independently of its agenda entries.
internal data class CalendarPageDay(val date: LocalDate, val entries: List<CalendarPageEntry>, val info: CalendarDateInfo? = null)

private data class CourseInstance(
    val sourceId: String?, val seriesId: String, val entryId: String, val anchorDate: LocalDate,
)

internal fun projectCalendarPage(
    days: List<LocalDate>, zone: ZoneId, state: ScheduleState,
    cloudByMonth: Map<YearMonth, List<CalendarAgendaItem.Cloud>>,
    races: List<CalendarAgendaItem.Formula1>, imports: List<CalendarAgendaItem.Imported>,
    overlay: Boolean,
    birthdays: List<CalendarAgendaItem.Birthday> = emptyList(), showBirthdays: Boolean = true,
    dateInfo: (LocalDate) -> CalendarDateInfo? = { null },
): List<CalendarPageDay> {
    val visibleBirthdays = if (showBirthdays) birthdays else emptyList()
    val events = state.events.map(CalendarAgendaItem::Local) + races +
        withoutLocalExportCopies(state.events, withoutBirthdayExportCopies(visibleBirthdays, imports))
    val birthdaysByDay = visibleBirthdays.groupBy { it.firstDay }
    val courses = if (overlay) days.chunked(7).flatMap { ScheduleProjection.week(state, it.first(), zone) }
        .distinctBy { CourseInstance(it.sourceId, it.seriesId, it.entry.id, it.anchorDate) }
        .map(CalendarPageEntry::Course) else emptyList()
    return days.map { date ->
        val from = date.atStartOfDay(zone).toInstant()
        val until = date.plusDays(1).atStartOfDay(zone).toInstant()
        val dayEvents = (events.asSequence() + cloudByMonth[YearMonth.from(date)].orEmpty().asSequence() +
            birthdaysByDay[date].orEmpty().asSequence())
            .filter {
                when {
                    it.firstDay != null -> date >= it.firstDay!! && date < it.endDay!!
                    !it.hasStartTime -> it.start.atZone(zone).toLocalDate() == date
                    else -> it.overlaps(from, until)
                }
            }
            .distinctBy { it.identity }
            .map(CalendarPageEntry::Event)
            .toList()
        val dayCourses = courses.filter { it.start < until && it.end > from }
        CalendarPageDay(date, (dayEvents + dayCourses).sortedWith(
            compareByDescending<CalendarPageEntry> { (it as? CalendarPageEntry.Event)?.item?.allDay == true }
                .thenBy { it.start },
        ), dateInfo(date))
    }
}

internal data class CalendarTimeSpan(val entry: CalendarPageEntry, val startMinute: Float, val endMinute: Float)

internal fun CalendarPageDay.timeSpan(entry: CalendarPageEntry, zone: ZoneId): CalendarTimeSpan? {
    val event = (entry as? CalendarPageEntry.Event)?.item
    if (event != null && (event.allDay || !event.hasStartTime)) return null
    val dayStart = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    val start = maxOf(entry.start, dayStart)
    val end = minOf(entry.end ?: start, dayEnd)
    fun minute(time: Instant) = if (time >= dayEnd) 1440f else time.atZone(zone).toLocalTime().toSecondOfDay() / 60f
    var first = minute(start)
    var last = minute(end)
    // A fall-back transition covers both occurrences of the repeated wall-clock interval.
    val change = zone.rules.nextTransition(start)
    if (change != null && change.isOverlap && change.instant <= end && change.instant < dayEnd) {
        if (change.instant < end) first = minOf(first, change.dateTimeAfter.toLocalTime().toSecondOfDay() / 60f)
        val before = change.dateTimeBefore
        last = maxOf(last, if (before.toLocalDate() > date) 1440f else before.toLocalTime().toSecondOfDay() / 60f)
    }
    return CalendarTimeSpan(entry, first, maxOf(first, last))
}

internal data class CalendarBlock(val span: CalendarTimeSpan, val top: Int, val bottom: Int)

internal fun calendarBlockGroups(spans: List<CalendarTimeSpan>, height: Int, touchHeight: Int): List<List<CalendarBlock>> {
    val groups = mutableListOf<MutableList<CalendarBlock>>()
    var groupEnd = -1
    spans.sortedBy { it.startMinute }.forEach { span ->
        val top = (span.startMinute * height / 1440).toInt().coerceAtMost(height - touchHeight)
        val bottom = maxOf(top + touchHeight, kotlin.math.ceil(span.endMinute * height / 1440).toInt())
        val block = CalendarBlock(span, top, bottom)
        if (top >= groupEnd) {
            groups.add(mutableListOf(block))
            groupEnd = bottom
        } else {
            groups.last().add(block)
            groupEnd = maxOf(groupEnd, bottom)
        }
    }
    return groups
}
