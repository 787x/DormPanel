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

    fun save(settings: F1Settings) {
        prefs.edit().putString("settings", encodeF1Settings(settings)).apply()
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
    if (error !is F1HttpException || error.status !in setOf(429, 503)) return delay
    return maxOf(delay, error.retryAfter?.coerceAtMost(Duration.ofDays(7)) ?: Duration.ZERO)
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
        // A drastically reduced season or a season-wide loss of timing fields suggests a partial feed.
        require(rounds.size * 2 >= previous.rounds.size)
        val oldSessions = previous.rounds.sumOf { it.sessions.size - 1 }
        require(oldSessions < previous.rounds.size || rounds.any { it.sessions.size > 1 })
        require(previous.rounds.none { it.race.start != null } || rounds.any { it.race.start != null })
    }
    val updatedAt = now()
    save(payload, updatedAt)
    return F1Season(payload.feed, updatedAt, rounds)
}
