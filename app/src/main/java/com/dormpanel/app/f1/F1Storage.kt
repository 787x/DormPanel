package com.dormpanel.app.f1

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Duration
import java.time.Instant

internal class F1Storage(context: Context) {
    private val prefs = context.getSharedPreferences("f1_calendar", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "f1-calendar")

    fun settings(): F1Settings = runCatching {
        decodeF1Settings(prefs.getString("settings", null) ?: "{}")
    }.getOrDefault(F1Settings())

    fun save(settings: F1Settings): Boolean {
        val previous = prefs.getString("settings", null)
        if (!prefs.edit().putString("settings", encodeF1Settings(settings)).commit()) {
            prefs.edit().putString("settings", previous).apply()
            return false
        }
        return true
    }

    private fun file(year: Int) = AtomicFile(File(directory, "$year.json"))

    fun read(year: Int): F1Season? = synchronized(diskLock) {
        runCatching {
            val record = JSONObject(file(year).readFully().toString(Charsets.UTF_8))
            val payload = F1Payload(F1Feed.valueOf(record.getString("feed")), record.getString("body"))
            F1Season(payload.feed, Instant.parse(record.getString("updatedAt")), payload.parse(year))
        }.getOrNull()
    }

    fun write(year: Int, payload: F1Payload, updatedAt: Instant) = synchronized(diskLock) {
        val record = JSONObject().put("feed", payload.feed.name).put("body", payload.body)
            .put("updatedAt", updatedAt.toString()).toString().toByteArray(Charsets.UTF_8)
        val file = file(year)
        val stream = file.startWrite()
        try {
            stream.write(record)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private companion object {
        // AtomicFile requires callers to serialize access, including during Activity replacement.
        val diskLock = Any()
    }
}

internal fun encodeF1Settings(settings: F1Settings): String {
    val rounds = JSONObject()
    settings.selections.forEach { (year, ids) -> rounds.put(year.toString(), JSONArray(ids.sorted())) }
    return JSONObject().put("enabled", settings.enabled)
        .put("types", JSONArray(settings.types.map { it.name }))
        .put("rounds", rounds).toString()
}

internal fun decodeF1Settings(text: String): F1Settings {
    val raw = JSONObject(text)
    val types = raw.optJSONArray("types")?.let { array ->
        val names = List(array.length()) { array.getString(it) }.toSet()
        F1SessionType.entries.filter { it.name in names }.toSet()
    } ?: F1SessionType.defaults
    val rounds = raw.optJSONObject("rounds")
    val selections = rounds?.keys()?.asSequence()?.associate { key ->
        val ids = rounds.getJSONArray(key)
        key.toInt() to List(ids.length()) { ids.getString(it) }.toSet()
    }.orEmpty()
    return F1Settings(raw.optBoolean("enabled"), types, selections)
}

internal val f1RefreshInterval: Duration = Duration.ofHours(24)

internal fun f1RetryDelay(failures: Int, error: Exception): Duration {
    if (error is F1SeasonUnavailable) return f1RefreshInterval
    val delay = Duration.ofMinutes(15L shl (failures - 1).coerceIn(0, 7)).coerceAtMost(f1RefreshInterval)
    if (error !is F1HttpException || !error.holdRetry) return delay
    return maxOf(delay, error.retryAfter ?: Duration.ZERO)
}

internal fun refreshF1Season(
    year: Int,
    previous: F1Season?,
    api: F1Api,
    now: () -> Instant,
    save: (F1Payload, Instant) -> Unit,
): F1Season {
    val payload = api.fetch(year, previous?.feed)
    check(previous?.feed != F1Feed.JOLPICA || payload.feed == F1Feed.JOLPICA)
    val rounds = payload.parse(year)
    if (previous != null) {
        val incoming = rounds.associateBy { it.id }
        val missing = previous.rounds.filter { it.id !in incoming }.mapTo(mutableSetOf()) { it.id }
        previous.rounds.forEach { old -> incoming[old.id]?.let { validateSessions(old, it) } }
        if (missing.isNotEmpty()) {
            // A valid response count only describes the response. Removal needs explicit cancellation.
            val cancelled = when (payload.feed) {
                F1Feed.CALENDAR_F1 -> parseCalendarF1(year, payload.body).cancelled
                F1Feed.JOLPICA -> api.confirmedCancellations(year)
            }
            require(cancelled.containsAll(missing)) { "Missing rounds without cancellation confirmation" }
        }
    }
    val updatedAt = now()
    save(payload, updatedAt)
    return F1Season(payload.feed, updatedAt, rounds)
}


private val extraPractice = setOf(F1SessionType.FP2, F1SessionType.FP3)
private val sprintSessions = setOf(F1SessionType.SPRINT, F1SessionType.SPRINT_QUALIFYING)

private fun validateSessions(previous: F1GrandPrix, next: F1GrandPrix) {
    val old = previous.sessions.associateBy { it.type }
    val upcoming = next.sessions.associateBy { it.type }
    val removed = old.keys - upcoming.keys
    if (removed.isNotEmpty()) {
        // A complete replacement pair identifies a standard/sprint format change.
        val validFormatChange = listOf(extraPractice to sprintSessions, sprintSessions to extraPractice)
            .any { (oldFormat, newFormat) ->
                removed.all { it in oldFormat } && old.keys.none { it in newFormat } &&
                    upcoming.keys.none { it in oldFormat } && newFormat.all { upcoming[it]?.start != null }
            }
        require(validFormatChange) { "Missing published sessions for ${previous.id}" }
    }
    old.forEach { (type, session) ->
        val replacement = upcoming[type]
        require(replacement == null || session.start == null || replacement.start != null) {
            "Missing published start time for ${previous.id}/$type"
        }
    }
}
