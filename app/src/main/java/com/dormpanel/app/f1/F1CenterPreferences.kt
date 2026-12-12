package com.dormpanel.app.f1

import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZoneOffset

internal enum class F1TimeMode(val label: String) { DEVICE("设备时间"), UTC("UTC"), CIRCUIT("赛道当地时间") }
internal enum class F1RefreshMode(val label: String) { AUTO("自动"), LOW("低频"), MANUAL("仅手动") }
internal enum class F1Target(val label: String, val type: F1SessionType? = null) {
    ANY("下一场任意场次"), RACE("下一场正赛", F1SessionType.RACE),
    QUALIFYING("下一场排位赛", F1SessionType.QUALIFYING), SPRINT("下一场冲刺赛", F1SessionType.SPRINT),
    CALENDAR("跟随日历选择"), FIXED("指定分站及场次"),
}

internal data class F1Preferences(
    val drivers: Set<String> = emptySet(), val teams: Set<String> = emptySet(), val grandsPrix: Set<String> = emptySet(),
    val time: F1TimeMode = F1TimeMode.DEVICE, val refresh: F1RefreshMode = F1RefreshMode.AUTO,
    val target: F1Target = F1Target.ANY, val spoilers: Boolean = false, val revealed: Set<String> = emptySet(),
) {
    fun gate(query: F1Query, snapshot: F1Snapshot?, season: F1Season?): Boolean {
        if (!spoilers || !query.containsResults) return true
        if (query.season == null) return false
        val cumulative = query.kind in f1BoardKinds
        if (!cumulative) query.round?.let { round ->
            val gp = season?.rounds?.singleOrNull { it.round == round } ?: return false
            return F1EventKey(gp) in revealed
        }
        val through = snapshot?.lastRound ?: query.round ?: return false
        val rounds = season?.rounds?.filter { it.round != null && it.round <= through }.orEmpty()
        // A gap leaves the provenance of an aggregate unknown.
        return rounds.mapNotNull(F1GrandPrix::round).toSet() == (1..through).toSet() &&
            rounds.all { F1EventKey(it) in revealed }
    }
}

internal fun F1EventKey(gp: F1GrandPrix) = "${gp.season}/${gp.id}"

internal fun F1Preferences.json(includeRevealed: Boolean = true) = JSONObject()
    .put("drivers", JSONArray(drivers.sorted())).put("teams", JSONArray(teams.sorted()))
    .put("grandsPrix", JSONArray(grandsPrix.sorted())).put("time", time.name).put("refresh", refresh.name)
    .put("target", target.name).put("spoilers", spoilers).apply {
        if (includeRevealed) put("revealed", JSONArray(revealed.sorted()))
    }

internal fun decodeF1Preferences(json: JSONObject?): F1Preferences {
    if (json == null) return F1Preferences()
    return F1Preferences(
        json.ids("drivers"), json.ids("teams"), json.ids("grandsPrix"),
        json.enum("time", F1TimeMode.DEVICE), json.enum("refresh", F1RefreshMode.AUTO),
        json.enum("target", F1Target.ANY), json.optBoolean("spoilers"),
        json.ids("revealed", Regex("[0-9]{4}/[a-z0-9-]{1,140}"), 5000),
    )
}

internal inline fun <reified T : Enum<T>> JSONObject.enum(key: String, default: T): T =
    enumValues<T>().firstOrNull { it.name == f1Text(key) } ?: default

private fun JSONObject.ids(
    key: String, pattern: Regex = Regex("[a-zA-Z0-9_-]{1,80}"), max: Int = 200,
): Set<String> {
    val array = optJSONArray(key) ?: return emptySet()
    return (0 until minOf(array.length(), max)).mapNotNull { array.optString(it).takeIf(pattern::matches) }.toSet()
}

internal data class F1DisplayZone(val zone: ZoneId, val label: String)

internal fun F1TimeMode.displayZone(gp: F1GrandPrix?): F1DisplayZone {
    val local = ZoneId.systemDefault()
    return when (this) {
        F1TimeMode.DEVICE -> F1DisplayZone(local, "设备时间")
        F1TimeMode.UTC -> F1DisplayZone(ZoneOffset.UTC, "UTC")
        F1TimeMode.CIRCUIT -> circuitZones[gp?.circuitId]?.let { F1DisplayZone(ZoneId.of(it), "赛道当地时间") }
            ?: F1DisplayZone(local, "设备时间 · 赛道时区未知")
    }
}

// Explicit IANA mappings for modern venues. Unknown historic circuits use device time.
private val circuitZones = mapOf(
    "albert_park" to "Australia/Melbourne", "shanghai" to "Asia/Shanghai", "suzuka" to "Asia/Tokyo",
    "bahrain" to "Asia/Bahrain", "jeddah" to "Asia/Riyadh", "miami" to "America/New_York",
    "villeneuve" to "America/Toronto", "monaco" to "Europe/Monaco", "catalunya" to "Europe/Madrid",
    "madring" to "Europe/Madrid", "red_bull_ring" to "Europe/Vienna", "silverstone" to "Europe/London",
    "spa" to "Europe/Brussels", "hungaroring" to "Europe/Budapest", "zandvoort" to "Europe/Amsterdam",
    "monza" to "Europe/Rome", "imola" to "Europe/Rome", "baku" to "Asia/Baku", "marina_bay" to "Asia/Singapore",
    "americas" to "America/Chicago", "rodriguez" to "America/Mexico_City", "interlagos" to "America/Sao_Paulo",
    "vegas" to "America/Los_Angeles", "losail" to "Asia/Qatar", "yas_marina" to "Asia/Dubai",
    "istanbul" to "Europe/Istanbul", "portimao" to "Europe/Lisbon", "mugello" to "Europe/Rome",
)
