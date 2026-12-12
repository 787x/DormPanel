package com.dormpanel.app.f1

import android.os.Bundle
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class F1Section(val label: String) {
    OVERVIEW("总览"), SCHEDULE("赛历"), RESULTS("成绩"), STANDINGS("积分榜"),
    PEOPLE("车手与车队"), HISTORY("历史"), SETTINGS("设置"),
}

internal data class F1Destination(
    val section: F1Section = F1Section.OVERVIEW, val year: Int? = null, val event: String? = null,
    val kind: F1Kind? = null, val objectId: String? = null,
) {
    fun save() = Bundle().apply {
        putString("section", section.name)
        year?.let { putInt("year", it) }
        putString("event", event)
        putString("kind", kind?.name)
        putString("object", objectId)
    }
    companion object {
        fun restore(bundle: Bundle?) = F1Destination(
            F1Section.entries.firstOrNull { it.name == bundle?.getString("section") } ?: F1Section.OVERVIEW,
            bundle?.getInt("year")?.takeIf { it in 1950..2200 }, bundle?.getString("event"),
            F1Kind.entries.firstOrNull { it.name == bundle?.getString("kind") }, bundle?.getString("object"),
        )
    }
}

internal data class F1Weekend(val gp: F1GrandPrix, val session: F1Session) {
    fun time(mode: F1TimeMode): String {
        val zone = mode.displayZone(gp).zone
        return session.start?.atZone(zone)?.format(f1DateTime) ?: "${session.date} · 时间待定"
    }
}

private val f1DateTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

internal fun F1GrandPrix.orderedSessions(zone: ZoneId) = sessions.sortedBy { it.sortTime(zone) }

internal fun f1Next(
    rounds: List<F1GrandPrix>, now: Instant, target: F1Target, settings: F1Settings,
    event: String? = null, type: F1SessionType? = null,
): F1Weekend? {
    val zone = ZoneId.systemDefault()
    val today = now.atZone(zone).toLocalDate()
    val options = rounds.asSequence().filter { gp ->
        when (target) {
            F1Target.FIXED -> event == F1EventKey(gp)
            F1Target.CALENDAR -> settings.selections[gp.season]?.contains(gp.id) != false
            else -> true
        }
    }.flatMap { gp ->
        gp.sessions.asSequence().filter {
            when (target) {
                F1Target.FIXED -> it.type == (type ?: F1SessionType.RACE)
                F1Target.CALENDAR -> it.type in settings.types
                else -> target.type == null || it.type == target.type
            }
        }.filter { target == F1Target.FIXED || (it.start?.isAfter(now) ?: (it.date >= today)) }
            .map { F1Weekend(gp, it) }
    }
    return options.minByOrNull { it.session.sortTime(zone) }
}

internal fun f1Countdown(start: Instant?, now: Instant): String {
    if (start == null) return "时间待定"
    if (start <= now) return "计划时间已到"
    val minutes = (Duration.between(now, start).seconds + 59).coerceAtLeast(1) / 60
    return when {
        minutes >= 1440 -> "${minutes / 1440}天 ${minutes / 60 % 24}时"
        minutes >= 60 -> "${minutes / 60}时 ${minutes % 60}分"
        minutes == 0L -> "即将开始"
        else -> "${minutes}分钟"
    }
}

internal fun F1Repository.recentRounds(year: Int, kind: F1Kind, max: Int = 3): List<F1GrandPrix> {
    val at = now()
    val today = at.atZone(ZoneId.systemDefault()).toLocalDate()
    val type = when (kind) {
        F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
        F1Kind.SPRINT -> F1SessionType.SPRINT
        else -> F1SessionType.RACE
    }
    return listOf(year, year - 1).flatMap { calendar.season(it)?.rounds.orEmpty() }
        .filter { gp -> gp.round != null && gp.sessions.any {
            it.type == type && (it.start?.let { start -> start <= at } ?: (it.date <= today))
        } }.sortedByDescending { gp -> gp.sessions.first { it.type == type }.date }.take(max)
}

internal fun F1GrandPrix.query(kind: F1Kind): F1Query? = round?.let { F1Query(kind, season, it) }

internal val F1Kind.resultLabel: String get() = when (this) {
    F1Kind.RESULTS -> "正赛"
    F1Kind.QUALIFYING -> "排位赛"
    F1Kind.SPRINT -> "冲刺赛"
    F1Kind.LAPS -> "逐圈排名"
    F1Kind.PIT -> "进站分析"
    F1Kind.TEAMS_TABLE, F1Kind.TEAMS -> "车队"
    else -> "车手"
}

internal val f1ResultKinds = listOf(F1Kind.RESULTS, F1Kind.QUALIFYING, F1Kind.SPRINT)
internal val f1BoardKinds = listOf(F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE)
internal fun F1GrandPrix.hasSprint() = sprintWeekend

internal fun JSONObject.driverLabel(short: Boolean = false): String =
    (if (short) f1Text("code") else null)
        ?: listOfNotNull(f1Text("givenName"), f1Text("familyName")).joinToString(" ").ifEmpty { "—" }

internal fun F1Row.name(short: Boolean = false) =
    data.optJSONObject("Driver")?.driverLabel(short) ?: data.optJSONObject("Constructor")?.f1Text("name") ?: "—"

internal fun F1Row.driverId() = data.optJSONObject("Driver")?.f1Text("driverId") ?: data.f1Text("driverId")
internal fun F1Row.teamId() = data.optJSONObject("Constructor")?.f1Text("constructorId")
internal fun F1Row.objectId() = driverId() ?: teamId()
internal fun F1Row.teamName() = data.optJSONObject("Constructor")?.f1Text("name") ?: data.f1Objects("Constructors")
    .mapNotNull { it.f1Text("name") }.joinToString(" / ").ifEmpty { "—" }
internal fun F1Row.rankText() = data.f1Text("positionText") ?: data.f1Text("position") ?: "—"
internal fun F1Row.points() = data.f1Number("points")
internal fun F1Row.fastest() = data.optJSONObject("FastestLap")?.optJSONObject("Time")?.f1Text("time")
internal fun F1Row.time() = data.optJSONObject("Time")?.f1Text("time")
internal fun F1Row.movement() = data.f1Int("grid")?.takeIf { it > 0 }?.let { grid ->
    data.f1Int("position")?.takeIf { rankText().toIntOrNull() != null }?.let { grid - it }
}
internal fun Int.f1Delta() = when { this > 0 -> "+$this"; this < 0 -> toString(); else -> "0" }
internal fun F1Row.isFollowed(prefs: F1Preferences) = driverId() in prefs.drivers || teamId() in prefs.teams ||
    data.f1Objects("Constructors").any { it.f1Text("constructorId") in prefs.teams }

internal fun f1Millis(text: String?): Long? {
    if (text == null || !text.matches(Regex("[0-9]+(?::[0-5][0-9]){0,2}(?:[.][0-9]{1,3})?"))) return null
    return runCatching {
        text.split(':').fold(0L) { total, part -> Math.addExact(Math.multiplyExact(total, 60), part.toBigDecimal().movePointRight(3).longValueExact()) }
    }.getOrNull()
}

internal fun Long.f1Seconds(): String = String.format(Locale.ROOT, "%.3f s", this / 1000.0)
internal fun f1QualifyingGap(row: F1Row, all: List<F1Row>): String {
    val phase = listOf("Q3", "Q2", "Q1").firstOrNull { f1Millis(row.data.f1Text(it)) != null } ?: return "—"
    val time = f1Millis(row.data.f1Text(phase)) ?: return "—"
    val top = all.mapNotNull { f1Millis(it.data.f1Text(phase)) }.minOrNull() ?: return "—"
    return "$phase +${(time - top).f1Seconds()}"
}
