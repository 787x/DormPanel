package com.dormpanel.app.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

enum class TodoPriority(val label: String) { NORMAL("普通"), LOW("低"), HIGH("高") }
enum class TodoRepeat(val label: String) { NONE("不重复"), DAILY("每天"), WEEKLY("每周"), MONTHLY("每月"), YEARLY("每年") }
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

    fun instant() = LocalDate.parse(date).atTime(LocalTime.parse(requireNotNull(time)))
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

data class TodoRecurrence(val interval: Int = 1, val weekdays: Int = 0, val monthEnd: Boolean = false,
    val until: String? = null, val count: Int? = null, val zone: String? = null) {
    init {
        require(interval in 1..365 && weekdays in 0..127) { "重复间隔或星期无效" }
        require(count == null || count in 1..3_652_059) { "重复次数无效" }
        require(until == null || count == null) { "请选择一种结束条件" }
        until?.let { ProductivityDate(it) }
        require(zone == null || zone.length <= 64 && (zone == "UTC" || '/' in zone) &&
            zone in ZoneId.getAvailableZoneIds()) { "请输入 IANA 时区，例如 Asia/Shanghai" }
    }
}

data class TodoPlan(val anchor: ProductivityDate? = null, val priority: TodoPriority = TodoPriority.NORMAL,
    val repeat: TodoRepeat = TodoRepeat.NONE, val occurrence: Int = 0,
    val rule: TodoRecurrence = TodoRecurrence(), val ended: Boolean = false, val skippedFinal: Boolean = false, val occurrenceBase: Long = 0) {
    init {
        require(occurrenceBase in 0..9_007_199_254_740_991L - occurrence) { "期次标识超限" }
        require(occurrence in 0..3_652_058) { "重复期次无效" }
        require(if (repeat == TodoRepeat.NONE) occurrence == 0 && rule == TodoRecurrence() && !ended else anchor != null) {
            "重复任务需要截止日期"
        }
        require(rule.weekdays == 0 || repeat == TodoRepeat.WEEKLY)
        require(!rule.monthEnd || repeat == TodoRepeat.MONTHLY)
        require(rule.zone == null || anchor?.time != null)
        require(anchor == null || dueAt(occurrence) != null) { "当前期次超出重复范围" }
        require(!skippedFinal || ended)
        require(!ended || dueAt(occurrence + 1) == null) { "尚有后续期次" }
    }

    val activeRepeat get() = repeat != TodoRepeat.NONE && !ended
    val occurrenceIdentity get() = occurrenceBase + occurrence
    val schemaVersion get() = if (repeat == TodoRepeat.YEARLY || rule != TodoRecurrence() || ended || occurrenceBase != 0L) 2 else 1

    private fun dueAt(index: Int): ProductivityDate? {
        val start = anchor ?: return null
        if (index > 3_652_058 || rule.count?.let { index >= it } == true) return null
        val date = LocalDate.parse(start.date)
        val step = index.toLong() * rule.interval
        val nominal = when (repeat) {
            TodoRepeat.NONE -> date
            TodoRepeat.DAILY -> date.plusDays(step)
            TodoRepeat.WEEKLY -> {
                if (rule.weekdays == 0) date.plusWeeks(step) else {
                    val days = (1..7).filter { rule.weekdays and (1 shl (it - 1)) != 0 }
                    val first = days.filter { it >= date.dayOfWeek.value }
                    val monday = date.minusDays(date.dayOfWeek.value - 1L)
                    if (index < first.size) monday.plusDays(first[index] - 1L) else {
                        val rest = index - first.size
                        monday.plusWeeks((1L + rest / days.size) * rule.interval)
                            .plusDays(days[rest % days.size] - 1L)
                    }
                }
            }
            TodoRepeat.MONTHLY -> date.plusMonths(step).let { if (rule.monthEnd) it.withDayOfMonth(it.lengthOfMonth()) else it }
            TodoRepeat.YEARLY -> date.plusYears(step)
        }
        if (nominal.year !in 1..9999 || rule.until?.let { nominal.toString() > it } == true) return null
        val zone = rule.zone ?: return start.copy(date = nominal.toString())
        // atZone shifts gaps forward by their length and selects the earlier instant in overlaps.
        val resolved = nominal.atTime(LocalTime.parse(requireNotNull(start.time))).atZone(ZoneId.of(zone))
        return ProductivityDate(resolved.toLocalDate().toString(), resolved.toLocalTime().toString(),
            if (resolved.offset == ZoneOffset.UTC) "+00:00" else resolved.offset.id)
    }

    fun due(): ProductivityDate? = dueAt(occurrence)
    fun nextDue(): ProductivityDate? = if (activeRepeat) dueAt(occurrence + 1) else null

    fun advance(skip: Boolean = false): TodoPlan {
        require(activeRepeat) { "任务已无待处理期次" }
        return if (nextDue() == null) copy(ended = true, skippedFinal = skip) else copy(occurrence = occurrence + 1)
    }

    fun stopped() = TodoPlan(due(), priority, occurrenceBase = occurrenceIdentity)

    fun edited(proposed: TodoPlan) =
        if (anchor == proposed.anchor && repeat == proposed.repeat && rule == proposed.rule)
            proposed.copy(occurrence = occurrence, ended = ended, skippedFinal = skippedFinal, occurrenceBase = occurrenceBase)
        else proposed.copy(occurrence = 0, ended = false, skippedFinal = false, occurrenceBase =
            if (repeat == TodoRepeat.NONE) occurrenceIdentity else occurrenceIdentity + 1)

    fun label(completed: Boolean, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
        dateLabel: (ProductivityDate) -> String = ProductivityDate::toString) =
        listOfNotNull(due()?.let { dateLabel(it) + if (!completed && !ended && it.overdue(now, zone)) " · 逾期" else "" },
            priority.takeUnless { it == TodoPriority.NORMAL }?.let { "${it.label}优先级" },
            repeat.takeUnless { it == TodoRepeat.NONE }?.label,
            if (ended) if (skippedFinal) "已跳过最后一期" else "重复已结束" else null,
            nextDue()?.let { "下期 ${dateLabel(it)}" }).joinToString(" · ")
}

data class AcademicCourse(val sourceId: String?, val seriesId: String) {
    val parentKey get() = sourceId?.let { "source:$it" } ?: "class:$seriesId"
}

data class AcademicCourseChoice(val course: AcademicCourse, val title: String, val context: String = "")

fun ScheduleState.academicCourses(): List<AcademicCourseChoice> {
    fun choice(course: AcademicCourse, title: String, context: String): AcademicCourseChoice {
        val edit = editsByKey[ClassOverride.key(course.sourceId, course.seriesId, null)]
        return AcademicCourseChoice(course, edit?.title?.takeIf(String::isNotBlank) ?: title, context)
    }
    val series = mutableMapOf<AcademicCourse, ImportedClassOccurrence>()
    for (row in imported) {
        val course = AcademicCourse(row.sourceId, row.seriesId)
        val current = series[course]
        if (current == null || row.id < current.id) series[course] = row
    }
    return (entries.map { choice(AcademicCourse(null, it.id), it.title, "手动课程") } +
        series.map { (course, row) ->
            val source = sources.firstOrNull { it.id == course.sourceId }
            choice(course, row.title, listOfNotNull(source?.displayName, source?.resolvedTermKey())
                .joinToString(" · ").ifBlank { "导入课程" })
        })
        .sortedWith(compareBy<AcademicCourseChoice> { it.title }.thenBy { it.course.sourceId }.thenBy { it.course.seriesId })
}
