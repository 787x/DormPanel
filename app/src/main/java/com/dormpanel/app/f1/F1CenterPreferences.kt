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
    val protectFrom: java.time.Instant? = null,
) {
    fun gate(query: F1Query, snapshot: F1Snapshot?, sprintEvidence: Set<String> = emptySet(), seasons: (Int) -> F1Season?): Boolean {
        if (!spoilers || !query.containsResults) return true
        if (snapshot == null || snapshot.rows.isEmpty()) return false
        if (query.kind in f1BoardKinds) {
            val season = query.season?.let(seasons) ?: return false
            val through = snapshot.lastRound ?: return false
            val scope = season.boardScope(through, sprintEvidence) ?: return false
            val proof = snapshot.scoringScope ?: return false
            return proof == scope && scope.all { it.isScoringEvidence() || it in revealed }
        }
        val kind = query.kind.publicationKind ?: return false
        return snapshot.raceIdentities.all { it.publicationKey(kind) in revealed }
    }
}

internal val F1Kind.publicationKind: F1Kind? get() = when (this) {
    F1Kind.RESULTS, F1Kind.QUALIFYING, F1Kind.SPRINT -> this
    F1Kind.LAPS, F1Kind.PIT -> F1Kind.RESULTS
    else -> null
}

internal val F1Kind.resultSession: F1SessionType? get() = when (this) {
    F1Kind.RESULTS -> F1SessionType.RACE
    F1Kind.SPRINT -> F1SessionType.SPRINT
    F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
    else -> null
}

internal fun F1GrandPrix.publicationKey(kind: F1Kind) = "$season/$id/${circuitId}/${kind.name}"

internal fun F1Row.publicationKey(kind: F1Kind): String? {
    val year = season ?: return null
    val event = race?.let(::grandPrixId) ?: return null
    val circuit = circuitId ?: return null
    return "$year/$event/$circuit/${kind.name}"
}

internal fun F1Season.boardScope(through: Int, sprintEvidence: Set<String> = emptySet()): Set<String>? {
    if (feed != F1Feed.JOLPICA) return null
    val included = rounds.filter { it.round?.let { n -> n <= through } == true }
    if (included.none { it.round == through }) return null
    val observed = included.mapNotNull(F1GrandPrix::round).toSet()
    if ((1..through).any { it !in observed && it !in cancelledRounds }) return null
    if (included.any { it.circuitId == null }) return null
    // Ergast standings do not identify the scoring session. Even a sprint-weekend
    // snapshot bearing the right round can already include the race.
    val cancelled = (1..through).filterNot { it in observed }.mapTo(mutableSetOf()) { number ->
        "cancelled/$number/${cancelledRounds.getValue(number)}"
    }
    return included.flatMapTo(cancelled) { gp ->
        listOf(gp.publicationKey(F1Kind.RESULTS)) +
            listOfNotNull(
                gp.publicationKey(F1Kind.SPRINT).takeIf { gp.hasSprint() || gp.formatNeedsEvidence() || it in sprintEvidence },
                gp.formatEvidenceKey().takeIf { gp.formatNeedsEvidence() },
            )
    }
}

internal fun F1Season.championshipFinale(year: Int, through: Int?): F1GrandPrix? {
    // A disputed or incomplete schedule cannot establish the final scoring round.
    if (feed != F1Feed.JOLPICA || through == null || cancelled.isNotEmpty() || cancelledRounds.isNotEmpty()) return null
    if (rounds.any { it.season != year || it.circuitId == null || it.provisional } ||
        rounds.map(F1GrandPrix::id).distinct().size != rounds.size ||
        rounds.mapNotNull(F1GrandPrix::round).sorted() != (1..through).toList()) return null
    return rounds.singleOrNull { it.round == through }
}

internal fun F1GrandPrix.formatNeedsEvidence() = season >= F1Kind.SPRINT.earliest && !hasSprint() &&
    sessions.none { it.type == F1SessionType.FP3 }

internal fun F1GrandPrix.formatEvidenceKey() = "format/" + publicationKey(F1Kind.SPRINT)

internal fun String.isScoringEvidence() = startsWith("cancelled/") || startsWith("format/")

internal fun F1EventKey(gp: F1GrandPrix) = "${gp.season}/${gp.id}"

internal fun F1Preferences.json(includeRevealed: Boolean = true) = JSONObject()
    .put("drivers", JSONArray(drivers.sorted())).put("teams", JSONArray(teams.sorted()))
    .put("grandsPrix", JSONArray(grandsPrix.sorted())).put("time", time.name).put("refresh", refresh.name)
    .put("target", target.name).put("spoilers", spoilers).apply {
        if (includeRevealed) {
            put("revealedSessions", JSONArray(revealed.sorted()))
            put("protectFrom", protectFrom?.toString())
        }
    }

internal fun decodeF1Preferences(json: JSONObject?): F1Preferences {
    if (json == null) return F1Preferences()
    return F1Preferences(
        json.ids("drivers"), json.ids("teams"), json.ids("grandsPrix"),
        json.enum("time", F1TimeMode.DEVICE), json.enum("refresh", F1RefreshMode.AUTO),
        json.enum("target", F1Target.ANY), json.optBoolean("spoilers"),
        // The old revealed array granted the whole weekend, potentially before any results.
        json.ids("revealedSessions", Regex("[0-9]{4}/[a-z0-9-]{1,140}/[A-Za-z0-9_-]{1,80}/(RESULTS|QUALIFYING|SPRINT)"), 5000),
        json.f1Text("protectFrom")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() },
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
