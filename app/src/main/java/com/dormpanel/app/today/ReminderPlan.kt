package com.dormpanel.app.today

import com.dormpanel.app.schedule.*
import java.time.*

internal enum class ReminderKind(val label: String) { COURSE("课程"), CALENDAR("日程") }

internal data class ReminderSettings(
    val enabled: Boolean = false,
    val courseLead: Int? = 15,
    val calendarLead: Int? = 15,
    val allDay: LocalTime? = null,
    val quiet: TimeWindow? = null,
) {
    init {
        require(courseLead in allowedLead || courseLead == null)
        require(calendarLead in allowedLead || calendarLead == null)
    }
    val calendarEnabled get() = calendarLead != null || allDay != null

    companion object { val allowedLead = listOf(5, 15, 30) }
}

internal data class ReminderCandidate(val key: List<String?>, val kind: ReminderKind, val title: String,
    val detail: String, val day: LocalDate, val start: Instant, val trigger: Instant, val allDay: Boolean = false,
    val legacyKey: List<String?>? = null) {
    val deliveryDeadline: Instant = minOf(start.plusSeconds(300), trigger.plusSeconds(600))
}

internal fun reminderCandidates(settings: ReminderSettings, state: ScheduleState?, agenda: List<CalendarAgendaItem>,
    now: Instant, zone: ZoneId, through: LocalDate): List<ReminderCandidate> {
    if (!settings.enabled) return emptyList()
    val today = now.atZone(zone).toLocalDate()
    val from = today.atStartOfDay(zone).toInstant()
    val until = through.plusDays(1).atStartOfDay(zone).toInstant()
    val courses = if (settings.courseLead != null && state != null) {
        val legacyWinners = hashSetOf<List<String?>>()
        generateSequence(today.minusDays((today.dayOfWeek.value - 1).toLong())) { it.plusWeeks(1) }
            .takeWhile { it <= through }.flatMap { ScheduleProjection.week(state, it, zone) }
            .filter { it.start >= from && it.start < until }.map { course ->
                val legacy = listOf("course", state.sync?.datasetId, course.sourceId, course.seriesId, course.anchorDate.toString())
                ReminderCandidate(legacy + course.entry.id, ReminderKind.COURSE, course.entry.title, course.entry.location,
                    course.start.atZone(zone).toLocalDate(), course.start, course.start.minusSeconds(settings.courseLead * 60L),
                    // Older receipts could suppress only the first projection with this key.
                    legacyKey = legacy.takeIf { legacyWinners.add(it) })
            }.toList()
    } else emptyList()

    val calendar = if (settings.calendarEnabled) agenda.mapNotNull { event ->
        val identity = event.identity
        val day = event.firstDay ?: event.start.atZone(zone).toLocalDate()
        if (day < today || day > through || !event.hasStartTime && !event.allDay) return@mapNotNull null
        val start = if (event.allDay) {
            val time = settings.allDay ?: return@mapNotNull null
            day.atTime(time).atZone(zone).toInstant()
        } else event.start
        val trigger = if (event.allDay) start else start.minusSeconds((settings.calendarLead ?: return@mapNotNull null) * 60L)
        ReminderCandidate(listOf("calendar", identity.type.name, identity.sourceId, identity.uid, identity.recurrenceId,
            if (event is CalendarAgendaItem.Birthday) day.toString() else null),
            ReminderKind.CALENDAR, event.title, event.source, day, start, trigger, event.allDay)
    } else emptyList()
    return (courses + calendar).distinctBy { it.key }.filter {
        it.deliveryDeadline >= now && settings.quiet?.contains(it.trigger.atZone(zone)) != true
    }.sortedBy { it.trigger }
}

internal data class ReminderPlan(val due: List<ReminderCandidate>, val next: Instant)

internal fun planReminders(candidates: List<ReminderCandidate>, wasDelivered: (ReminderCandidate) -> Boolean,
    now: Instant, zone: ZoneId, canDeliver: Boolean): ReminderPlan {
    val eligible = candidates.filter { it.deliveryDeadline >= now && !wasDelivered(it) }
    val due = if (canDeliver) eligible.filter { it.trigger <= now }.take(8) else emptyList()
    val midnight = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
    val next = eligible.firstOrNull { it !in due }?.trigger?.coerceAtLeast(now.plusSeconds(1))
    return ReminderPlan(due, minOf(midnight, next ?: midnight))
}
