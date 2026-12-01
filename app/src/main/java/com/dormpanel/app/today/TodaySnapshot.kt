package com.dormpanel.app.today

import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.schedule.*
import java.time.*

internal data class WorkItem(val title: String, val due: ProductivityDate?, val high: Boolean = false,
    val academicKind: AcademicKind? = null) {
    fun overdue(now: Instant, zone: ZoneId) = academicKind != AcademicKind.EXAM && due?.overdue(now, zone) == true
}
internal data class WorkWindow(val items: List<WorkItem>, val issue: String? = null)

internal data class TodaySnapshot(
    val now: Instant,
    val zone: ZoneId,
    val courses: List<ClassOccurrence>,
    val upcomingCourses: List<ClassOccurrence>,
    val courseIssue: String?,
    val adjustment: DayAdjustment?,
    val agenda: AgendaWindow,
    val todos: Map<String, WorkWindow>,
    val academics: WorkWindow,
    val ha: HaConnectionState,
    val entities: Map<Pair<String, String>, Boolean?>,
    val weather: TodayWeather? = null,
) {
    val date: LocalDate get() = now.atZone(zone).toLocalDate()
    val currentCourse get() = courses.firstOrNull { it.start <= now && now < it.end }
    val nextCourse get() = upcomingCourses.firstOrNull { it.start > now }

    fun relevant(work: WorkWindow, daysAhead: Long) = work.items.filter {
        it.high || it.due?.let { due ->
            val day = due.onDate(zone)
            day <= date.plusDays(daysAhead) && (it.academicKind != AcademicKind.EXAM || day >= date)
        } == true
    }.sortedWith(compareByDescending<WorkItem> { it.overdue(now, zone) }
        .thenBy { it.due?.overdueBoundary(zone) ?: Instant.MAX }.thenByDescending { it.high })

    fun evaluate(condition: Condition): Match = when (condition) {
        is Condition.Hours -> condition.window.contains(now.atZone(zone)).match()
        is Condition.Course -> if (courseIssue != null) Match.UNKNOWN else upcomingCourses.any {
            now < it.end && now >= it.start.minusSeconds(condition.leadMinutes * 60L)
        }.match()
        is Condition.Work -> {
            val work = if (condition.academic) academics else todos[condition.todo] ?: WorkWindow(emptyList(), "请选择待办来源")
            when {
                relevant(work, 0).isNotEmpty() -> Match.YES
                work.issue != null -> Match.UNKNOWN
                else -> Match.NO
            }
        }
        is Condition.Connection -> when (ha) {
            HaConnectionState.CONNECTING, HaConnectionState.SYNCING -> Match.UNKNOWN
            else -> (condition.connected == (ha == HaConnectionState.CONNECTED)).match()
        }
        is Condition.Entity -> entities[condition.scope to condition.id]?.let { (it == condition.on).match() } ?: Match.UNKNOWN
    }

    fun nextBoundary(conditions: List<Condition>): Instant = sequence {
        yield(date.plusDays(1).atStartOfDay(zone).toInstant())
        zone.rules.nextTransition(now)?.instant?.let { yield(it) }
        for (course in upcomingCourses) {
            yield(course.start)
            yield(course.end)
        }
        for (item in agenda.items) {
            yield(item.start)
            item.end?.let { yield(it) }
        }
        for (work in todos.values + academics) for (item in work.items)
            item.due?.let { yield(it.overdueBoundary(zone)) }
        for (condition in conditions) when (condition) {
            is Condition.Hours -> yieldAll(condition.window.boundaries(now, zone))
            is Condition.Course -> for (course in upcomingCourses) yield(course.start.minusSeconds(condition.leadMinutes * 60L))
            else -> Unit
        }
    }.filter { it > now }.minOrNull() ?: date.plusDays(2).atStartOfDay(zone).toInstant()
}

private fun Boolean.match() = if (this) Match.YES else Match.NO
