package com.dormpanel.app.today

import com.dormpanel.app.schedule.*
import java.time.*

internal enum class ReminderKind(val label: String) { COURSE("课程"), CALENDAR("日程"), TODO("待办"), HOMEWORK("作业"), EXAM("考试") }

internal data class DeadlineReminder(val enabled: Boolean = false, val lead: Int, val second: Int? = null,
    val dateAt: LocalTime = LocalTime.of(9, 0)) {
    init {
        require(lead in allowed && (second == null || second in allowed && second != lead)) { "提醒阶段需要不同的时间" }
    }
    companion object { val allowed = listOf(0, 5, 15, 30, 60, 1440) }
}

internal data class ReminderSettings(
    val enabled: Boolean = false,
    val courseLead: Int? = 15,
    val calendarLead: Int? = 15,
    val allDay: LocalTime? = null,
    val quiet: TimeWindow? = null,
    val todo: DeadlineReminder = DeadlineReminder(lead = 15),
    val homework: DeadlineReminder = DeadlineReminder(lead = 1440),
    val exam: DeadlineReminder = DeadlineReminder(lead = 1440, second = 60),
    val todoSources: Set<String> = emptySet(),
) {
    init {
        require(courseLead in allowedLead || courseLead == null)
        require(calendarLead in allowedLead || calendarLead == null)
    }
    val productivityEnabled get() = todo.enabled || homework.enabled || exam.enabled
    val calendarEnabled get() = calendarLead != null || allDay != null

    companion object { val allowedLead = listOf(5, 15, 30) }
}

internal data class ReminderCandidate(val key: List<String?>, val kind: ReminderKind, val title: String,
    val detail: String, val day: LocalDate, val start: Instant, val trigger: Instant, val allDay: Boolean = false,
    val legacyKey: List<String?>? = null, val target: String? = null,
    val deliveryDeadline: Instant = minOf(start.plusSeconds(300), trigger.plusSeconds(600)))

internal data class DeadlineItem(val source: String, val id: String, val kind: ReminderKind,
    val title: String, val due: ProductivityDate, val occurrence: Long = 0)

internal fun deadlineCandidates(settings: ReminderSettings, items: List<DeadlineItem>, now: Instant,
    zone: ZoneId, through: LocalDate, skipped: (DeadlineItem, String) -> Unit = { _, _ -> }): List<ReminderCandidate> {
    if (!settings.enabled) return emptyList()
    return items.flatMap { item ->
        val option = when (item.kind) {
            ReminderKind.TODO -> settings.todo.takeIf { item.source in settings.todoSources }
            ReminderKind.HOMEWORK -> settings.homework
            ReminderKind.EXAM -> settings.exam
            else -> null
        }?.takeIf { it.enabled } ?: return@flatMap emptyList()
        val day = item.due.onDate(zone)
        if (day > through) return@flatMap emptyList()
        val dateOnly = item.due.time == null
        val start = if (dateOnly) day.atTime(option.dateAt).atZone(zone).toInstant() else item.due.instant()
        val deadlineKey = if (dateOnly) item.due.date else start.toString()
        listOfNotNull(option.lead, option.second).sortedDescending().mapNotNull { lead ->
            val expires = when {
                dateOnly -> day.plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1)
                lead == 0 -> start.plusSeconds(60)
                else -> start
            }
            val original = when {
                lead == 1440 -> start.atZone(zone).minusDays(1).toInstant()
                dateOnly -> start
                else -> start.minusSeconds(lead * 60L)
            }
            val quiet = settings.quiet
            val trigger = if (quiet?.contains(original.atZone(zone)) == true)
                quiet.boundaries(original, zone).sorted().firstOrNull { !quiet.contains(it.atZone(zone)) } else original
            if (trigger == null || trigger > expires) {
                if (original <= now && now <= expires.plusSeconds(600)) skipped(item, "静默结束时已过有效期")
                return@mapNotNull null
            }
            val deadline = minOf(expires, trigger.plusSeconds(600))
            if (deadline < now) {
                if (now <= deadline.plusSeconds(600)) skipped(item, "触发窗口已过")
                return@mapNotNull null
            }
            ReminderCandidate(listOf("deadline-v2", item.kind.name, item.source, item.id, item.occurrence.toString(),
                deadlineKey, lead.toString()),
                item.kind, item.title, "", day, start, trigger, dateOnly, target = item.source, deliveryDeadline = deadline)
        }.distinctBy { it.trigger }
    }.sortedBy { it.trigger }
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

    val calendar = agenda.mapNotNull { event ->
        val identity = event.identity
        val day = event.firstDay ?: event.start.atZone(zone).toLocalDate()
        if (day < today || day > through || !event.hasStartTime && !event.allDay) return@mapNotNull null
        val start = if (event.allDay) {
            val time = settings.allDay ?: return@mapNotNull null
            day.atTime(time).atZone(zone).toInstant()
        } else event.start
        val lead = (event as? CalendarAgendaItem.Formula1)?.independentLead ?: settings.calendarLead
        val trigger = if (event.allDay) start else start.minusSeconds((lead ?: return@mapNotNull null) * 60L)
        ReminderCandidate(listOf("calendar", identity.type.name, identity.sourceId, identity.uid, identity.recurrenceId,
            if (event is CalendarAgendaItem.Birthday) day.toString() else null),
            ReminderKind.CALENDAR, event.title, event.source, day, start, trigger, event.allDay)
    }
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
