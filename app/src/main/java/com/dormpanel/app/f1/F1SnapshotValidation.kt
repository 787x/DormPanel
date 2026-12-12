package com.dormpanel.app.f1

import org.json.JSONArray
import org.json.JSONObject

internal fun F1Snapshot.matchesSchedule(query: F1Query, schedules: Map<Int, F1Season>): Boolean {
    if (query.kind.table != "RaceTable" || rows.isEmpty()) return true
    return raceIdentities.all { identity ->
        val season = schedules[identity.year]
        val gp = season?.rounds?.singleOrNull { it.round == identity.round }
        when {
            gp != null -> identity.circuit == gp.circuitId && identity.id == gp.id
            query.round != null || season?.feed == F1Feed.JOLPICA -> false
            else -> identity.id != null && identity.circuit != null
        }
    }
}

private fun F1Row.coverageKey(query: F1Query): String {
    val entry = when (query.kind) {
        F1Kind.LAPS -> listOf(driverId(), lap)
        F1Kind.PIT -> listOf(driverId(), data.f1Int("stop"))
        in f1BoardKinds -> listOf(objectId())
        in f1ResultKinds -> listOf(driverId(), teamId(), data.f1Text("number"))
        else -> return encoded().toString()
    }
    val raceKey = if (query.kind in f1BoardKinds) emptyList() else listOf(season, race?.let(::grandPrixId), circuitId)
    return (raceKey + entry).joinToString("/")
}

internal fun F1Snapshot.losesCoverage(query: F1Query, previous: F1Snapshot): Boolean {
    if (query.kind !in f1BoardKinds + f1ResultKinds + listOf(F1Kind.LAPS, F1Kind.PIT)) return false
    val next = rows.groupingBy { it.coverageKey(query) }.eachCount()
    return previous.rows.groupingBy { it.coverageKey(query) }.eachCount()
        .any { (identity, count) -> (next[identity] ?: 0) < count }
}

private fun canonical(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().sorted().joinToString(prefix = "{", postfix = "}") {
        JSONObject.quote(it) + ":" + canonical(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

internal fun F1Snapshot.contentFingerprint(): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    rows.map { canonical(it.encoded()) }.sorted().forEach { digest.update(it.toByteArray(Charsets.UTF_8)) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun F1Row.scoringEntry(): Pair<String, String> {
    val id = listOf(driverId(), teamId()).joinToString("/")
    val classification = data.f1Text("positionText")?.let { it.toIntOrNull()?.toString() ?: it }
    val score = listOf(points()?.stripTrailingZeros(), data.f1Int("position"), classification)
    return id to score.toString()
}
