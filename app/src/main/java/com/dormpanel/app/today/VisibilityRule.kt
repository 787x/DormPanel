package com.dormpanel.app.today

import org.json.JSONArray
import org.json.JSONObject
import java.time.*

internal enum class Match(val label: String) { YES("成立"), NO("不成立"), UNKNOWN("无法判断 · 保持显示") }

internal enum class DeadlineKind(val label: String) { TODO("待办"), HOMEWORK("作业"), EXAM("考试") }

internal enum class DeadlineRange(val days: Long, val label: String) {
    TODAY(0, "今天"), DAY(1, "未来 1 天"), THREE(3, "未来 3 天"), WEEK(7, "未来 7 天");

    fun labelFor(kind: DeadlineKind): String {
        val range = if (this == TODAY) "今天截止" else label
        return if (kind == DeadlineKind.EXAM) range else "$range（含逾期）"
    }

    fun explanation(kind: DeadlineKind): String {
        val dates = when (this) {
            TODAY -> "包含今天"
            DAY -> "包含今天至明天"
            else -> "包含今天至第 $days 天"
        }
        return if (kind == DeadlineKind.EXAM)
            "$dates。有具体时刻的考试超过设定时刻后不再满足条件，仅日期的考试保留至当天结束。"
        else "${dates}截止的事项，以及仍未完成的逾期事项。"
    }
}

internal data class TimeWindow(val days: Set<DayOfWeek>, val start: LocalTime, val end: LocalTime) {
    init { require(days.isNotEmpty() && start != end) { "请选择星期，开始与结束时间必须不同" } }

    fun contains(time: ZonedDateTime): Boolean {
        val local = time.toLocalTime()
        return if (end > start) time.dayOfWeek in days && local >= start && local < end
        else local >= start && time.dayOfWeek in days ||
            local < end && time.dayOfWeek.minus(1) in days
    }

    // Both offsets matter in a repeated hour. In a gap the zone transition itself is a boundary.
    fun boundaries(now: Instant, zone: ZoneId): Sequence<Instant> = sequence {
        val date = now.atZone(zone).toLocalDate()
        for (offset in -1L..7L) {
            val day = date.plusDays(offset)
            if (day.dayOfWeek !in days) continue
            for (edge in listOf(day.atTime(start), day.plusDays(if (end < start) 1 else 0).atTime(end))) {
                val offsets = zone.rules.getValidOffsets(edge)
                if (offsets.isEmpty()) zone.rules.getTransition(edge)?.instant?.let { yield(it) }
                else for (validOffset in offsets) yield(edge.toInstant(validOffset))
            }
        }
        zone.rules.nextTransition(now)?.instant?.let { yield(it) }
    }.filter { it > now }
}

internal sealed interface Condition {
    data class Hours(val window: TimeWindow) : Condition
    data class Course(val leadMinutes: Int) : Condition { init { require(leadMinutes in 0..120) } }
    data class Work(val academic: Boolean, val todo: String? = null) : Condition {
        init { require(academic == (todo == null)) { "请选择待办来源" }; todo?.let(::checkedTodoSource) }
    }
    data class Deadline(val kind: DeadlineKind, val range: DeadlineRange, val todo: String? = null) : Condition {
        init { require((kind == DeadlineKind.TODO) == (todo != null)) { "请选择待办来源" }; todo?.let(::checkedTodoSource) }
    }
    data class Connection(val connected: Boolean) : Condition
    data class Entity(val scope: String, val id: String, val on: Boolean) : Condition {
        init {
            require(Regex("[a-zA-Z0-9_.:-]{1,200}").matches(scope)) { "请先连接 Home Assistant" }
            require(supports(id)) { "请输入有效的开关、灯、风扇、输入布尔值或二值传感器实体 ID" }
        }
        companion object {
            private val entityId = Regex("(switch|light|input_boolean|binary_sensor|fan)\\.[a-z0-9_]{1,100}")
            fun supports(value: String) = entityId.matches(value)
        }
    }
}

internal data class VisibilityRule(val all: Boolean, val conditions: List<Condition>) {
    init { require(conditions.size in 1..3) { "可以添加 1 至 3 个条件" } }

    fun result(evaluate: (Condition) -> Match): Match {
        val results = conditions.map(evaluate)
        return when {
            all && Match.NO in results -> Match.NO
            !all && Match.YES in results -> Match.YES
            Match.UNKNOWN in results -> Match.UNKNOWN
            all -> Match.YES
            else -> Match.NO
        }
    }

    fun encode(): JSONObject = JSONObject().put("v", 1).put("all", all).put("conditions", JSONArray(conditions.map {
        when (it) {
            is Condition.Hours -> JSONObject().put("type", "hours")
                .put("days", JSONArray(it.window.days.map(DayOfWeek::getValue).sorted()))
                .put("start", it.window.start.toString()).put("end", it.window.end.toString())
            is Condition.Course -> JSONObject().put("type", "course").put("lead", it.leadMinutes)
            is Condition.Work -> JSONObject().put("type", "work").put("academic", it.academic).apply { it.todo?.let { source -> put("todo", source) } }
            is Condition.Deadline -> JSONObject().put("type", "deadline").put("kind", it.kind.name)
                .put("days", it.range.days.toInt()).apply { it.todo?.let { source -> put("todo", source) } }
            is Condition.Connection -> JSONObject().put("type", "ha").put("connected", it.connected)
            is Condition.Entity -> JSONObject().put("type", "entity").put("scope", it.scope).put("id", it.id).put("on", it.on)
        }
    }))

    companion object {
        fun decode(json: JSONObject): VisibilityRule {
            require(json.keys().asSequence().toSet() == setOf("v", "all", "conditions") && json.opt("v") == 1)
            val conditions = json.getJSONArray("conditions")
            require(conditions.length() in 1..3)
            return VisibilityRule(json.get("all") as Boolean, (0 until conditions.length()).map { index ->
                val entry = conditions.getJSONObject(index)
                fun exact(vararg keys: String) = require(entry.keys().asSequence().toSet() == setOf("type", *keys))
                fun time(key: String): LocalTime = parsePanelTime(entry.get(key) as String)
                when (entry.get("type")) {
                    "hours" -> {
                        exact("days", "start", "end")
                        val array = entry.getJSONArray("days")
                        require(array.length() in 1..7)
                        val days = (0 until array.length()).map { DayOfWeek.of(array.get(it) as Int) }.toSet()
                        require(days.size == array.length())
                        Condition.Hours(TimeWindow(days, time("start"), time("end")))
                    }
                    "course" -> { exact("lead"); Condition.Course(entry.get("lead") as Int) }
                    "work" -> {
                        if (entry.has("todo")) exact("academic", "todo") else exact("academic")
                        Condition.Work(entry.get("academic") as Boolean, entry.opt("todo") as? String)
                    }
                    "deadline" -> {
                        val kind = DeadlineKind.valueOf(entry.get("kind") as String)
                        if (kind == DeadlineKind.TODO) exact("kind", "days", "todo") else exact("kind", "days")
                        val days = entry.get("days") as Int
                        Condition.Deadline(kind, DeadlineRange.entries.single { it.days == days.toLong() },
                            if (kind == DeadlineKind.TODO) entry.get("todo") as String else null)
                    }
                    "ha" -> { exact("connected"); Condition.Connection(entry.get("connected") as Boolean) }
                    "entity" -> { exact("scope", "id", "on"); Condition.Entity(entry.get("scope") as String, entry.get("id") as String, entry.get("on") as Boolean) }
                    else -> error("不支持的显示条件")
                }
            })
        }
    }
}

internal fun parsePanelTime(value: String): LocalTime {
    require(Regex("[0-9]{2}:[0-9]{2}").matches(value)) { "时间格式为 HH:mm" }
    return LocalTime.parse(value)
}
