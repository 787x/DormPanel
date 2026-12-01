package com.dormpanel.app.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

enum class TodoPriority(val label: String) { NORMAL("普通"), LOW("低"), HIGH("高") }
enum class TodoRepeat(val label: String) { NONE("不重复"), DAILY("每天"), WEEKLY("每周"), MONTHLY("每月") }
enum class AcademicKind(val label: String) { HOMEWORK("作业"), EXAM("考试") }

/** Civil date or minute at a fixed UTC offset. An offset is explicit and never changes with device zone or DST. */
data class ProductivityDate(val date: String, val time: String? = null, val offset: String? = null) {
    init {
        require(DATE.matches(date) && !date.startsWith("0000") && LocalDate.parse(date).toString() == date) { "日期格式为 YYYY-MM-DD" }
        require((time == null) == (offset == null)) { "具体时间需要 UTC 偏移" }
        if (time != null && offset != null) {
            require(TIME.matches(time) && LocalTime.parse(time).toString() == time) { "时间格式为 HH:mm" }
            require(OFFSET.matches(offset) && offset != "-00:00") { "UTC 偏移格式为 +08:00 或 -05:00" }
            ZoneOffset.of(offset)
        }
    }

    private fun instant() = LocalDate.parse(date).atTime(LocalTime.parse(requireNotNull(time)))
        .toInstant(ZoneOffset.of(requireNotNull(offset)))

    fun onDate(zone: ZoneId): LocalDate = if (time == null) LocalDate.parse(date) else instant().atZone(zone).toLocalDate()
    fun overdue(now: Instant, zone: ZoneId): Boolean =
        if (time == null) onDate(zone) < now.atZone(zone).toLocalDate() else instant() < now

    /** First overdue instant at wall-clock millisecond precision. */
    fun overdueBoundary(zone: ZoneId): Instant = if (time == null)
        LocalDate.parse(date).plusDays(1).atStartOfDay(zone).toInstant() else instant().plusMillis(1)

    override fun toString() = if (time == null) date else "$date $time UTC$offset"

    companion object {
        private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        private val TIME = Regex("[0-9]{2}:[0-9]{2}")
        private val OFFSET = Regex("[+-][0-9]{2}:[0-9]{2}")
    }
}

data class TodoPlan(val anchor: ProductivityDate? = null, val priority: TodoPriority = TodoPriority.NORMAL,
    val repeat: TodoRepeat = TodoRepeat.NONE, val occurrence: Int = 0) {
    init {
        require(occurrence in 0..3_652_058 && (repeat != TodoRepeat.NONE || occurrence == 0)) { "重复期次无效" }
        require(repeat == TodoRepeat.NONE || anchor != null) { "重复任务需要截止日期" }
        due()
    }

    fun due(): ProductivityDate? = anchor?.let {
        val date = LocalDate.parse(it.date)
        val next = when (repeat) {
            TodoRepeat.NONE -> date
            TodoRepeat.DAILY -> date.plusDays(occurrence.toLong())
            TodoRepeat.WEEKLY -> date.plusWeeks(occurrence.toLong())
            TodoRepeat.MONTHLY -> date.plusMonths(occurrence.toLong())
        }
        it.copy(date = next.toString())
    }

    fun advance() = copy(occurrence = occurrence + 1)

    fun edited(proposed: TodoPlan) = if (anchor == proposed.anchor && repeat == proposed.repeat)
        proposed.copy(occurrence = occurrence) else proposed.copy(occurrence = 0)

    fun label(completed: Boolean, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
        dateLabel: (ProductivityDate) -> String = ProductivityDate::toString) =
        listOfNotNull(due()?.let { dateLabel(it) + if (!completed && it.overdue(now, zone)) " · 逾期" else "" },
            priority.takeUnless { it == TodoPriority.NORMAL }?.let { "${it.label}优先级" },
            repeat.takeUnless { it == TodoRepeat.NONE }?.label).joinToString(" · ")
}

data class AcademicCourse(val sourceId: String?, val seriesId: String) {
    val parentKey get() = sourceId?.let { "source:$it" } ?: "class:$seriesId"
}

data class AcademicCourseChoice(val course: AcademicCourse, val title: String)

fun ScheduleState.academicCourses(): List<AcademicCourseChoice> {
    fun choice(course: AcademicCourse, title: String): AcademicCourseChoice {
        val edit = editsByKey[ClassOverride.key(course.sourceId, course.seriesId, null)]
        return AcademicCourseChoice(course, edit?.title?.takeIf(String::isNotBlank) ?: title)
    }
    val series = mutableMapOf<AcademicCourse, ImportedClassOccurrence>()
    for (row in imported) {
        val course = AcademicCourse(row.sourceId, row.seriesId)
        val current = series[course]
        if (current == null || row.id < current.id) series[course] = row
    }
    return (entries.map { choice(AcademicCourse(null, it.id), it.title) } +
        series.map { (course, row) -> choice(course, row.title) })
        .sortedWith(compareBy<AcademicCourseChoice> { it.title }.thenBy { it.course.sourceId }.thenBy { it.course.seriesId })
}
