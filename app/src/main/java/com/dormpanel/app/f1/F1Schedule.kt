package com.dormpanel.app.f1

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class F1SessionType(val label: String, vararg val fields: String) {
    RACE("正赛"),
    QUALIFYING("排位赛", "Qualifying"),
    SPRINT("冲刺赛", "Sprint"),
    SPRINT_QUALIFYING("冲刺排位赛", "SprintQualifying", "SprintShootout"),
    FP1("第一次自由练习赛", "FirstPractice"),
    FP2("第二次自由练习赛", "SecondPractice"),
    FP3("第三次自由练习赛", "ThirdPractice");

    val shortLabel get() = if (name.startsWith("FP")) name else label

    companion object {
        val defaults = setOf(RACE, QUALIFYING, SPRINT, SPRINT_QUALIFYING)
    }
}

internal data class F1Session(val type: F1SessionType, val date: LocalDate, val start: Instant?) {
    fun day(zone: ZoneId): LocalDate = start?.atZone(zone)?.toLocalDate() ?: date
    fun sortTime(zone: ZoneId): Instant = start ?: date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1)
}

internal data class F1GrandPrix(
    val season: Int,
    val id: String,
    val name: String,
    val circuit: String,
    val location: String,
    val sessions: List<F1Session>,
    val provisional: Boolean = false,
    val round: Int? = null,
    val circuitId: String? = null,
    val city: String? = null,
    val country: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val sprintWeekend: Boolean = sessions.any { it.type == F1SessionType.SPRINT },
    val weekendStart: LocalDate = sessions.minOf { it.date },
) {
    val race get() = sessions.first { it.type == F1SessionType.RACE }
    val label get() = chineseNames[id]?.let { "${it}大奖赛" } ?: name

    companion object {
        private val chineseNames = mapOf(
            "australian" to "澳大利亚", "chinese" to "中国", "japanese" to "日本",
            "bahrain" to "巴林", "bahrain-in-malaysia" to "巴林（马来西亚）", "saudi-arabian" to "沙特阿拉伯",
            "miami" to "迈阿密", "canadian" to "加拿大", "monaco" to "摩纳哥",
            "barcelona" to "巴塞罗那", "austrian" to "奥地利", "british" to "英国",
            "belgian" to "比利时", "hungarian" to "匈牙利", "dutch" to "荷兰",
            "italian" to "意大利", "spanish" to "西班牙", "azerbaijan" to "阿塞拜疆",
            "singapore" to "新加坡", "united-states" to "美国", "mexico-city" to "墨西哥城",
            "brazilian" to "圣保罗", "las-vegas" to "拉斯维加斯", "qatar" to "卡塔尔",
            "abu-dhabi" to "阿布扎比", "portuguese" to "葡萄牙", "turkish" to "土耳其",
            "emilia-romagna" to "艾米利亚-罗马涅",
        )
    }
}

internal enum class F1Feed(val label: String) {
    JOLPICA("Jolpica F1"),
    CALENDAR_F1("CalendarF1 · 分站赛程"),
}

internal data class F1Season(
    val feed: F1Feed, val updatedAt: Instant, val rounds: List<F1GrandPrix>,
    val cancelled: Set<String> = emptySet(),
    val cancelledRounds: Map<Int, String> = emptyMap(),
)

internal enum class F1ReminderMode(val label: String) {
    CALENDAR("沿用日历提醒"), ENABLED("独立赛事提醒"), DISABLED("关闭赛事提醒"),
}

internal data class F1ReminderOptions(
    val mode: F1ReminderMode = F1ReminderMode.CALENDAR,
    val types: Set<F1SessionType> = setOf(F1SessionType.RACE),
    val lead: Int = 15,
) {
    init { require(lead in leads) }

    val active get() = mode == F1ReminderMode.ENABLED && types.isNotEmpty()

    companion object { val leads = listOf(0, 5, 15, 30, 60) }
}

internal data class F1Settings(
    val enabled: Boolean = false,
    val types: Set<F1SessionType> = F1SessionType.defaults,
    // Absent = all rounds. An empty set is an explicit custom selection.
    val selections: Map<Int, Set<String>> = emptyMap(),
    val center: F1Preferences = F1Preferences(),
    val reminders: F1ReminderOptions = F1ReminderOptions(),
) {
    fun events(season: F1Season): List<F1Event> {
        if (!enabled) return emptyList()
        return season.rounds.flatMap { gp ->
            val selected = selections[gp.season]
            if (selected != null && gp.id !in selected) emptyList()
            else gp.sessions.filter { it.type in types }.map { F1Event(gp, it, season.feed) }
        }
    }
}

internal data class F1Event(
    val gp: F1GrandPrix,
    val session: F1Session,
    val feed: F1Feed,
) {
    val id get() = "${gp.season}/${gp.id}/${session.type.name}"
    val title get() = "${gp.label} · ${session.type.shortLabel}"
}
