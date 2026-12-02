package com.dormpanel.app.today

import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.schedule.*
import java.time.*

internal data class WorkItem(val title: String, val due: ProductivityDate?, val high: Boolean = false,
    val academicKind: AcademicKind? = null) {
    fun overdue(now: Instant, zone: ZoneId) = academicKind != AcademicKind.EXAM && due?.overdue(now, zone) == true
}
internal data class WorkWindow(val items: List<WorkItem>, val issue: String? = null, val deadlineSourceIssue: String? = null) {
    val deadlineIssue get() = issue ?: deadlineSourceIssue
}
internal data class ConditionEvaluation(val match: Match, val reason: String? = null)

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
    val haScope: String? = null,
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

    fun evaluate(condition: Condition): Match = explain(condition).match

    fun explain(condition: Condition): ConditionEvaluation = when (condition) {
        is Condition.Hours -> condition.window.contains(now.atZone(zone)).evaluation()
        is Condition.Course -> if (courseIssue != null) unknown(courseIssue) else upcomingCourses.any {
            now < it.end && now >= it.start.minusSeconds(condition.leadMinutes * 60L)
        }.evaluation()
        is Condition.Work -> {
            val work = if (condition.academic) academics else todoWindow(condition.todo)
            when {
                relevant(work, 0).isNotEmpty() -> true.evaluation()
                work.issue != null -> unknown(work.issue)
                else -> false.evaluation()
            }
        }
        is Condition.Deadline -> {
            val work = if (condition.kind == DeadlineKind.TODO) todoWindow(condition.todo) else academics
            val through = date.plusDays(condition.range.days)
            val kind = when (condition.kind) {
                DeadlineKind.TODO -> null
                DeadlineKind.HOMEWORK -> AcademicKind.HOMEWORK
                DeadlineKind.EXAM -> AcademicKind.EXAM
            }
            val issue = work.deadlineIssue
            if (issue != null) unknown(issue) else work.items.any { item ->
                val due = item.due
                item.academicKind == kind && due != null && due.onDate(zone) <= through &&
                    (kind != AcademicKind.EXAM || !due.overdue(now, zone))
            }.evaluation()
        }
        is Condition.Connection -> when (ha) {
            HaConnectionState.CONNECTING, HaConnectionState.SYNCING -> unknown("HA 正在连接或读取初始状态")
            else -> (condition.connected == (ha == HaConnectionState.CONNECTED)).evaluation()
        }
        is Condition.Entity -> when {
            ha != HaConnectionState.CONNECTED -> unknown("HA 尚未连接，无法读取实体")
            haScope != null && condition.scope != haScope -> unknown("规则绑定的 HA 服务器已变更")
            else -> entities[condition.scope to condition.id]?.let { (it == condition.on).evaluation() }
                ?: unknown("实体不存在或没有有效的开关状态")
        }
    }

    private fun todoWindow(source: String?) = todos[source] ?: WorkWindow(emptyList(), "所选待办来源不可用")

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

private fun Boolean.evaluation() = ConditionEvaluation(if (this) Match.YES else Match.NO)
private fun unknown(reason: String) = ConditionEvaluation(Match.UNKNOWN, reason)
