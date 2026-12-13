package com.dormpanel.app.f1

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal data class F1Row(
    val season: Int?, val round: Int?, val race: String?, val circuitId: String?,
    val lap: Int?, val data: JSONObject,
) {
    fun encoded() = JSONObject().put("season", season).put("round", round).put("race", race)
        .put("circuitId", circuitId).put("lap", lap).put("data", data)
}

internal data class F1Snapshot(val at: Instant, val rows: List<F1Row>, val scoringScope: Set<String>? = null) {
    val lastRound = rows.maxOfOrNull { it.round ?: 0 }?.takeIf { it > 0 }
    val raceIdentities by lazy {
        rows.asSequence().map { F1RaceIdentity(it.season, it.round, it.race, it.circuitId) }.distinct().toList()
    }
}

internal data class F1RaceIdentity(val year: Int?, val round: Int?, val race: String?, val circuit: String?) {
    val id by lazy { race?.let(::grandPrixId) }

    fun publicationKey(kind: F1Kind): String? =
        if (year == null || id == null || circuit == null) null else "$year/$id/$circuit/" + kind.name
}

internal fun JSONObject.f1Text(key: String): String? =
    if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)

internal fun JSONObject.f1Int(key: String) = f1Text(key)?.toIntOrNull()
internal fun JSONObject.f1Number(key: String) = f1Text(key)?.toBigDecimalOrNull()
internal fun JSONObject.f1Objects(key: String): List<JSONObject> = optJSONArray(key)?.objects().orEmpty()
private fun JSONArray.objects() = List(length(), ::getJSONObject)

private fun F1Row.identity(kind: F1Kind): List<Any?> {
    fun id(field: String) = requireNotNull(data.f1Text(field))
        .also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,80}"))) }
    fun driver() = requireNotNull(data.optJSONObject("Driver")).let { requireNotNull(it.f1Text("driverId")) }
    fun team() = requireNotNull(data.optJSONObject("Constructor")).let { requireNotNull(it.f1Text("constructorId")) }
    fun number(field: String) = requireNotNull(data.f1Int(field))
    val key = when (kind) {
        F1Kind.DRIVERS -> listOf(id("driverId"))
        F1Kind.TEAMS -> listOf(id("constructorId"))
        F1Kind.CIRCUITS -> listOf(id("circuitId"))
        F1Kind.STATUS -> listOf(number("statusId"))
        F1Kind.SEASONS -> listOf(number("season"))
        F1Kind.RACES -> listOf(requireNotNull(circuitId))
        F1Kind.LAPS -> listOf(requireNotNull(lap), id("driverId")).also { require(number("position") > 0) }
        F1Kind.PIT -> listOf(id("driverId"), number("stop")).also { require(number("lap") > 0) }
        F1Kind.DRIVERS_TABLE -> listOf(driver()).also { require(number("position") > 0) }
        F1Kind.TEAMS_TABLE -> listOf(team()).also { require(number("position") > 0) }
        F1Kind.RESULTS, F1Kind.SPRINT, F1Kind.QUALIFYING ->
            listOf(driver(), team(), number("position").also { require(it > 0) }, data.f1Text("number"))
    }
    return listOf(season, round) + key
}

internal fun fetchF1Snapshot(
    query: F1Query, source: F1PageSource, now: () -> Instant, active: () -> Boolean,
): F1Snapshot {
    val rows = ArrayList<F1Row>()
    val identities = HashSet<List<Any?>>()
    val circuits = HashMap<Pair<Int?, Int?>, Pair<String?, String?>>()
    var total: Int? = null
    do {
        if (!active()) throw InterruptedException("F1 consumer left")
        val offset = rows.size
        val data = JSONObject(source.fetch(query, offset, 100)).getJSONObject("MRData")
        require(data.getString("series") == "f1")
        val declared = requireNotNull(data.f1Int("total"))
        val limit = requireNotNull(data.f1Int("limit"))
        require(declared in 0..query.kind.maxRows && (total == null || total == declared))
        require(data.f1Int("offset") == offset && limit in 1..100)
        val table = data.getJSONObject(query.kind.table)
        require(query.season == null || table.f1Int("season") == query.season)
        require(query.round == null || table.f1Int("round") == query.round)
        query.filters.forEach { (filter, id) ->
            val field = when (filter) {
                F1Filter.DRIVER -> "driverId"
                F1Filter.TEAM -> "constructorId"
                F1Filter.CIRCUIT -> "circuitId"
                F1Filter.FASTEST -> null
            }
            if (field != null) table.f1Text(field)?.let { require(it == id) }
        }
        val page = table.getJSONArray(query.kind.collection).objects().flatMap { group ->
            val season = group.f1Int("season")
            val round = group.f1Int("round")
            val race = group.f1Text("raceName")
            val circuit = group.optJSONObject("Circuit")?.f1Text("circuitId")
            if (query.kind.table == "RaceTable" || query.kind.table == "StandingsTable") {
                require(season != null && round != null && round > 0)
                require(query.season == null || season == query.season)
                require(query.round == null || round == query.round)
                val identity = race to circuit
                val previous = circuits.putIfAbsent(season to round, identity)
                require(previous == null || previous == identity)
            }
            if (query.kind.table == "RaceTable") {
                require(race != null && circuit?.matches(Regex("[a-zA-Z0-9_-]{1,80}")) == true)
            }
            val nested = query.kind.nested
            when {
                nested == null -> listOf(F1Row(season, round, race, circuit, null, group))
                query.kind == F1Kind.LAPS -> group.getJSONArray(nested).objects().flatMap { lap ->
                    val n = requireNotNull(lap.f1Int("number")).also { require(it > 0) }
                    lap.getJSONArray("Timings").objects().map { F1Row(season, round, race, circuit, n, it) }
                }
                else -> group.getJSONArray(nested).objects().map { F1Row(season, round, race, circuit, null, it) }
            }
        }
        require(page.size == minOf(limit, declared - offset))
        page.forEach { row ->
            require(identities.add(row.identity(query.kind))) { "Repeated F1 record" }
            if (query.kind.table == "RaceTable") {
                query.filters[F1Filter.CIRCUIT]?.let { require(row.circuitId == it) }
            }
            if (query.kind in f1ResultKinds) {
                query.filters[F1Filter.DRIVER]?.let { require(row.driverId() == it) }
                query.filters[F1Filter.TEAM]?.let { require(row.teamId() == it) }
            }
        }
        rows.addAll(page)
        total = declared
    } while (rows.size < total!!)
    return F1Snapshot(now(), rows)
}

internal fun F1Snapshot.encode(): String = JSONObject().put("at", at.toString())
    .put("rows", JSONArray(rows.map(F1Row::encoded)))
    .put("scoringScope", scoringScope?.let { JSONArray(it.sorted()) }).toString()

internal fun decodeF1Snapshot(body: String, query: F1Query): F1Snapshot {
    val record = JSONObject(body)
    val objects = record.getJSONArray("rows").objects()
    require(objects.size <= query.kind.maxRows)
    val rows = objects.map {
        F1Row(it.f1Int("season"), it.f1Int("round"), it.f1Text("race"), it.f1Text("circuitId"),
            it.f1Int("lap"), it.getJSONObject("data"))
    }
    require(rows.distinctBy { it.identity(query.kind) }.size == rows.size)
    require(rows.all { (query.season == null || it.season == query.season || query.kind.table !in setOf("RaceTable", "StandingsTable")) &&
        (query.round == null || it.round == query.round || query.kind.table !in setOf("RaceTable", "StandingsTable")) })
    val scope = record.optJSONArray("scoringScope")?.let { array ->
        require(array.length() in 1..200)
        (0 until array.length()).map(array::getString).toSet()
    }
    return F1Snapshot(Instant.parse(record.getString("at")), rows, scope)
}
