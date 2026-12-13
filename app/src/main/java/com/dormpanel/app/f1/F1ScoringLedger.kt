package com.dormpanel.app.f1

import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal const val F1_SCORING_ATTEMPTS = 2
internal enum class F1ScoringExecution { QUEUED, MANUAL, RUNNING, RESPONSE, BACKOFF, COMPLETE, FAILED }
internal enum class F1ScoringConfirmation { UNCONFIRMED, CONFIRMED }

internal data class F1ScoringState(
    val execution: F1ScoringExecution, val confirmation: F1ScoringConfirmation, val remaining: Int,
)

internal data class F1ScoringObservation(
    val key: String, val year: Int, val round: Int, val at: Instant, val revision: Long,
    val scores: Map<String, String>, val full: Boolean, val corrected: Boolean = false,
)

internal data class F1ScoringCheck(
    val revision: Long, val attempts: Int = 0, val nextAt: Instant = Instant.MIN, val lastSuccess: Boolean = false,
)

internal data class F1ScoringConflict(
    val generation: Long, val claims: Map<String, String>, val seen: Set<String>,
    val attempts: Int = 0, val compared: Boolean = false, val nextAt: Instant = Instant.MIN,
) {
    val pending get() = !compared && attempts < F1_SCORING_ATTEMPTS
}

/** Persist only validated scoring versions and the attempts made against each version. */
internal data class F1ScoringLedger(
    val sequence: Long = 0,
    val observations: Map<String, F1ScoringObservation> = emptyMap(),
    val checks: Map<String, F1ScoringCheck> = emptyMap(),
    val sprints: Set<String> = emptySet(),
    val conflicts: Map<String, F1ScoringConflict> = emptyMap(),
) {
    fun check(query: F1Query): F1ScoringCheck? {
        if (query.kind !in f1BoardKinds || query.filters.isNotEmpty()) return null
        val revision = observations.values.asSequence()
            .filter { it.year == query.season && (query.round == null || it.round <= query.round) }
            .maxOfOrNull(F1ScoringObservation::revision) ?: return null
        return checks[query.path]?.takeIf { it.revision == revision } ?: F1ScoringCheck(revision)
    }

    fun observe(
        query: F1Query, snapshot: F1Snapshot, startedAtVersion: Long, currentYear: Int,
        acceptsFiltered: (String) -> Boolean = { true },
    ): F1ScoringLedger {
        if (query.kind != F1Kind.RESULTS && query.kind != F1Kind.SPRINT || snapshot.rows.isEmpty()) return this
        val next = observations.toMutableMap()
        var version = sequence
        val sprintKeys = sprints.toMutableSet()
        val disputes = conflicts.toMutableMap()
        snapshot.rows.groupBy { it.publicationKey(query.kind) }.forEach { (key, rows) ->
            if (key == null) return@forEach
            val year = rows.first().season ?: return@forEach
            val round = rows.first().round ?: return@forEach
            if (query.kind == F1Kind.SPRINT) sprintKeys += key
            val previous = next[key]
            val full = query.filters.isEmpty()
            val filteredAgainstFull = previous?.full == true && !full
            // Cross-season scans can flag disagreement with a known baseline
            // without inventing score versions for every event they visit.
            if (query.season == null && !filteredAgainstFull) return@forEach
            if (previous != null && snapshot.at < previous.at) return@forEach
            val scoreRows = if (filteredAgainstFull) rows.filter {
                it.points() != null && it.data.f1Int("position") != null && it.data.f1Text("positionText") != null
            } else rows
            val scores = scoreRows.map(F1Row::scoringEntry).groupBy({ it.first }, { it.second })
                .mapValues { (_, values) -> values.sorted().joinToString() }
            val dispute = disputes[key]
            if (previous?.full == true && !full) {
                if (!acceptsFiltered(key) || previous.round != round || previous.revision > startedAtVersion ||
                    query.filters.keys.any { it != F1Filter.DRIVER && it != F1Filter.TEAM && it != F1Filter.CIRCUIT }) return@forEach
                val reported = scores.filter { (id, score) ->
                    previous.scores[id] != score && (!id.endsWith("/null") || id in previous.scores)
                }
                val previousClaims = dispute?.claims.orEmpty()
                val additions = if (dispute != null && dispute.generation > startedAtVersion)
                    reported.filterKeys { it !in previousClaims } else reported
                val seen = dispute?.seen.orEmpty()
                val fresh = additions.toSortedMap().map { (id, score) -> Triple(id, score, conflictFingerprint(id, score)) }
                    .filter { (_, _, fingerprint) -> fingerprint !in seen }.take(64 - seen.size)
                if (fresh.isNotEmpty()) {
                    disputes[key] = F1ScoringConflict(++version, previousClaims + fresh.associate { it.first to it.second },
                        seen + fresh.map { it.third })
                }
                return@forEach
            }
            if (full && dispute != null && dispute.generation > startedAtVersion) return@forEach
            if (previous != null && previous.revision > startedAtVersion) {
                val conflicts = previous.scores.any { (id, score) ->
                    val incoming = scores[id]
                    if (full) incoming != score else incoming != null && incoming != score
                }
                if (conflicts || previous.full) return@forEach
            }
            // A filtered response can extend a partial publication. Once the full
            // classification is known, only another full response can change it.
            val merged = if (full) scores else previous?.scores.orEmpty() + scores
            val corrected = previous != null && (merged.any { (id, value) ->
                previous.scores[id]?.let { it != value } == true
            } || full && previous.scores.keys.any { it !in scores })
            if (full && dispute != null) {
                val unresolved = dispute.claims.filter { (id, score) -> scores[id] != score }
                if (unresolved.isEmpty()) disputes.remove(key)
                else disputes[key] = dispute.copy(claims = unresolved, compared = true)
            }
            val changed = previous == null || previous.scores != merged || previous.round != round
            if (!changed && (!full || previous?.full == true)) return@forEach
            val record = F1ScoringObservation(key, year, round, snapshot.at,
                if (changed) ++version else checkNotNull(previous).revision, merged, full || previous?.full == true,
                corrected || previous?.corrected == true)
            next[key] = record
        }
        val kept = next.values.sortedWith(compareByDescending<F1ScoringObservation> { it.year in currentYear - 1..currentYear }
            .thenByDescending { it.key in disputes }.thenByDescending { it.corrected }.thenByDescending { it.at })
            .take(256).associateBy { it.key }
        return copy(sequence = version, observations = kept, sprints = sprintKeys.sortedDescending().take(1024).toSet(),
            conflicts = disputes.filterKeys { it in kept })
    }

    fun failedValidation(key: String, startedAtVersion: Long, nextAt: Instant): F1ScoringLedger {
        val dispute = conflicts[key]?.takeIf { it.pending && it.generation <= startedAtVersion } ?: return this
        return copy(conflicts = conflicts + (key to dispute.copy(attempts = dispute.attempts + 1, nextAt = nextAt)))
    }

    fun finish(query: F1Query, revision: Long, at: Instant, success: Boolean, currentYear: Int): F1ScoringLedger {
        val check = check(query)?.takeIf { it.revision == revision && it.attempts < F1_SCORING_ATTEMPTS } ?: return this
        val next = LinkedHashMap(checks)
        next.remove(query.path)
        next[query.path] = check.copy(attempts = check.attempts + 1, nextAt = at.plus(Duration.ofMinutes(15)),
            lastSuccess = success)
        val oldestHistoryFirst = next.entries.sortedBy { it.key.substringBefore('/').toIntOrNull() in currentYear - 1..currentYear }
        return copy(checks = oldestHistoryFirst.takeLast(256).associate { it.toPair() })
    }

    fun encode(): String = JSONObject().put("version", 1).put("sequence", sequence)
        .put("sprints", JSONArray(sprints.toList()))
        .put("observations", JSONArray(observations.values.map {
            JSONObject().put("key", it.key).put("year", it.year).put("round", it.round).put("at", it.at.toString())
                .put("revision", it.revision).put("full", it.full).put("scores", JSONObject(it.scores))
                .put("corrected", it.corrected)
        })).put("checks", JSONArray(checks.map { (path, check) ->
            JSONObject().put("path", path).put("revision", check.revision).put("attempts", check.attempts)
                .put("next", check.nextAt.toString()).put("success", check.lastSuccess)
        })).put("conflicts", JSONArray(conflicts.map { (key, conflict) ->
            JSONObject().put("key", key).put("generation", conflict.generation).put("claims", JSONObject(conflict.claims))
                .put("seen", JSONArray(conflict.seen.toList()))
                .put("attempts", conflict.attempts).put("compared", conflict.compared).put("next", conflict.nextAt.toString())
        })).toString()

    companion object {
        fun decode(encoded: String): F1ScoringLedger {
            val json = JSONObject(encoded)
            require(json.getInt("version") == 1)
            val sequence = json.getLong("sequence").also { require(it >= 0) }
            val observations = json.getJSONArray("observations").objects(256).associate { row ->
                val key = row.getString("key").also { require(publicationPattern.matches(it)) }
                val revision = row.getLong("revision").also { require(it in 1..sequence) }
                val scores = row.getJSONObject("scores")
                require(scores.length() in 1..150)
                key to F1ScoringObservation(key, row.getInt("year"), row.getInt("round"),
                    Instant.parse(row.getString("at")), revision,
                    scores.keys().asSequence().associateWith(scores::getString), row.getBoolean("full"), row.optBoolean("corrected"))
            }
            val checks = json.getJSONArray("checks").objects(256).associate { row ->
                row.getString("path") to F1ScoringCheck(row.getLong("revision"),
                    row.getInt("attempts").also { require(it in 1..F1_SCORING_ATTEMPTS) },
                    Instant.parse(row.getString("next")), row.getBoolean("success"))
            }
            val sprintArray = json.getJSONArray("sprints")
            require(sprintArray.length() <= 1024)
            val sprints = (0 until sprintArray.length()).map { sprintArray.getString(it) }.toSet()
            require(sprints.all { publicationPattern.matches(it) && it.endsWith("/SPRINT") })
            val conflictRows = if (json.has("conflicts")) json.getJSONArray("conflicts").objects(256) else emptyList()
            val conflicts = conflictRows.associate { row ->
                val key = row.getString("key").also { require(observations[it]?.full == true) }
                val claims = row.getJSONObject("claims").also { require(it.length() in 1..64) }
                val fingerprints = row.getJSONArray("seen").also { require(it.length() in 1..64) }
                val seen = (0 until fingerprints.length()).map { fingerprints.getString(it) }.toSet()
                require(seen.all { it.matches(Regex("[a-f0-9]{64}")) })
                key to F1ScoringConflict(row.getLong("generation").also { require(it in 1..sequence) },
                    claims.keys().asSequence().associateWith(claims::getString), seen,
                    row.getInt("attempts").also { require(it in 0..F1_SCORING_ATTEMPTS) },
                    row.getBoolean("compared"), Instant.parse(row.getString("next")))
            }
            return F1ScoringLedger(sequence, observations, checks, sprints, conflicts)
        }

        private fun conflictFingerprint(id: String, score: String): String =
            MessageDigest.getInstance("SHA-256").digest((id + '\u0000' + score).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private val publicationPattern = Regex("[0-9]{4}/[a-z0-9-]{1,140}/[A-Za-z0-9_-]{1,80}/(RESULTS|SPRINT)")
        private fun JSONArray.objects(max: Int): List<JSONObject> {
            require(length() <= max)
            return (0 until length()).map(::getJSONObject)
        }
    }
}
