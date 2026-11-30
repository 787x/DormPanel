package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.LinkedHashMap
import java.util.TreeMap
import java.util.concurrent.TimeUnit

internal fun parseSensorHistory(json: JSONArray, id: String, start: Instant, end: Instant): SensorHistory {
    data class Reading(val value: Double?, val unit: String)
    val readings = TreeMap<Instant, Reading>()
    for (index in 0 until json.length()) {
        val rows = json.getJSONArray(index)
        for (position in 0 until rows.length()) {
            val row = rows.getJSONObject(position)
            if (row.text("entity_id") != id) continue
            val timestamp = row.text("last_updated").ifEmpty { row.text("last_changed") }
            val at = runCatching { OffsetDateTime.parse(timestamp).toInstant() }.getOrNull() ?: continue
            if (at < start || at > end) continue
            val reading = Reading(row.text("state").toDoubleOrNull()?.takeIf { it.isFinite() },
                row.optJSONObject("attributes")?.text("unit_of_measurement").orEmpty())
            val previous = readings.putIfAbsent(at, reading)
            // Contradictory duplicates provide no safe value for this instant.
            if (previous != null && previous != reading) readings[at] = Reading(null, "")
        }
    }
    val unit = readings.descendingMap().values.firstOrNull { it.value != null }?.unit.orEmpty()
    val changed = readings.values.any { it.value != null && it.unit != unit }
    val buckets = arrayOfNulls<Pair<HistoryPoint, HistoryPoint>>(120)
    var segment = 0
    val span = end.toEpochMilli() - start.toEpochMilli()
    readings.forEach { (at, reading) ->
        val value = reading.value
        if (value == null || reading.unit != unit) {
            segment++
        } else {
            val point = HistoryPoint(at, value, segment)
            val index = ((at.toEpochMilli() - start.toEpochMilli()) * buckets.size / span)
                .toInt().coerceIn(buckets.indices)
            val pair = buckets[index]
            buckets[index] = if (pair == null) point to point else
                (if (point.value < pair.first.value) point else pair.first) to
                    (if (point.value >= pair.second.value) point else pair.second)
        }
    }
    return SensorHistory(start, end, unit, buckets.filterNotNull().flatMap { listOf(it.first, it.second) }
        .distinct().sortedBy { it.at }, changed)
}

/** Scheduler-confined cache. Only HTTP callbacks read and parse response bodies. */
internal class HaSensorHistory(
    private val http: OkHttpClient,
    private val scheduler: HaScheduler,
    private val clock: () -> Instant = Instant::now,
) {
    private data class Key(val id: String, val range: HistoryRange)
    private class Entry {
        val observers = linkedSetOf<(HistoryResult) -> Unit>()
        var call: Call? = null
        var result = HistoryResult(HistoryStatus.LOADING)
        var cached: SensorHistory? = null
        var requestedAt: Instant? = null
        var expires: (() -> Unit)? = null
    }
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var endpoint: HaEndpoint? = null
    private var token: String? = null
    private var connected = false
    private var disconnectedStatus = HistoryStatus.OFFLINE

    fun configure(endpoint: HaEndpoint?, token: String?) {
        this.endpoint = endpoint
        this.token = token
        connected = false
        disconnectedStatus = HistoryStatus.OFFLINE
        entries.values.toList().forEach {
            cancel(it)
            it.cached = null
            it.requestedAt = null
            emit(it, HistoryStatus.OFFLINE)
        }
        entries.entries.removeAll { it.value.observers.isEmpty() }
    }

    fun connection(connected: Boolean, authError: Boolean = false) {
        this.connected = connected
        disconnectedStatus = if (authError) HistoryStatus.AUTH else HistoryStatus.OFFLINE
        entries.values.toList().forEach { entry ->
            if (!connected) {
                cancel(entry)
                if (entry.cached == null) entry.requestedAt = null
                emit(entry, disconnectedStatus)
            } else if (entry.observers.isNotEmpty()) {
                entry.requestedAt = null
                emit(entry, if (entry.cached == null) HistoryStatus.LOADING else HistoryStatus.STALE)
            }
        }
        pump()
    }

    fun observe(id: String, range: HistoryRange, listener: (HistoryResult) -> Unit): () -> Unit {
        val key = Key(id, range)
        val entry = entries.getOrPut(key) { Entry() }
        entry.observers += listener
        val due = entry.requestedAt?.plusSeconds(range.freshSeconds())?.isAfter(clock()) != true
        if (!connected) entry.result = HistoryResult(disconnectedStatus, entry.cached)
        else if (entry.call == null && due) {
            entry.requestedAt = null
            entry.result = HistoryResult(if (entry.cached == null) HistoryStatus.LOADING else HistoryStatus.STALE, entry.cached)
        }
        listener(entry.result)
        if (entry.expires == null && entry.result.status in setOf(HistoryStatus.READY, HistoryStatus.EMPTY)) expire(key, entry)
        pump()
        return {
            entry.observers -= listener
            if (entry.observers.isEmpty()) {
                if (entry.call != null) entry.requestedAt = null
                cancel(entry)
                entries.entries.filter { it.value.observers.isEmpty() }.dropLast(16).forEach { entries.remove(it.key) }
                pump()
            }
        }
    }

    fun refresh(id: String, range: HistoryRange) {
        val entry = entries[Key(id, range)] ?: return
        if (entry.call != null || !connected || entry.requestedAt?.plusSeconds(10)?.isAfter(clock()) == true) return
        entry.requestedAt = null
        pump()
    }

    private fun cancel(entry: Entry) {
        entry.expires?.invoke()
        entry.expires = null
        entry.call?.cancel()
        entry.call = null
    }

    private fun emit(entry: Entry, status: HistoryStatus) {
        entry.result = HistoryResult(status, entry.cached)
        entry.observers.toList().forEach { it(entry.result) }
    }

    private fun expire(key: Key, entry: Entry) {
        val requestedAt = entry.requestedAt ?: return
        val delay = requestedAt.plusSeconds(key.range.freshSeconds()).toEpochMilli() - clock().toEpochMilli()
        entry.expires = scheduler.after(delay.coerceAtLeast(0)) {
            entry.expires = null
            if (entry.call == null && entry.observers.isNotEmpty()) {
                entry.requestedAt = null
                emit(entry, HistoryStatus.STALE)
                pump()
            }
        }
    }

    private fun pump() {
        val endpoint = endpoint?.takeIf { connected } ?: return
        val token = token ?: return
        val available = 2 - entries.values.count { it.call != null }
        if (available <= 0) return
        val now = clock()
        entries.entries.filter { (_, entry) ->
            entry.observers.isNotEmpty() && entry.call == null && entry.requestedAt == null
        }.take(available).forEach { (key, entry) -> start(endpoint, token, key, entry, now) }
    }

    private fun start(endpoint: HaEndpoint, token: String, key: Key, entry: Entry, end: Instant) {
        val start = end.minus(key.range.duration)
        val url = endpoint.api.toHttpUrl().newBuilder().addPathSegments("history/period")
            .addPathSegment(start.toString()).addQueryParameter("end_time", end.toString())
            .addQueryParameter("filter_entity_id", key.id)
            .addQueryParameter("significant_changes_only", "0").build()
        val call = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").build())
        call.timeout().timeout(25, TimeUnit.SECONDS)
        entry.expires?.invoke()
        entry.expires = null
        entry.call = call
        entry.requestedAt = end
        emit(entry, HistoryStatus.LOADING)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(
                if (e is InterruptedIOException) HistoryStatus.TIMEOUT else HistoryStatus.FAILED)

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val body = it.body
                        when {
                            it.code == 401 -> complete(HistoryStatus.AUTH)
                            it.code == 403 -> complete(HistoryStatus.DENIED)
                            it.code in listOf(404, 503) -> complete(HistoryStatus.RECORDER)
                            !it.isSuccessful || body == null -> complete(HistoryStatus.FAILED)
                            body.contentLength() > MAX_BYTES || body.source().request(MAX_BYTES + 1) ->
                                complete(HistoryStatus.TOO_LARGE)
                            else -> {
                                val series = parseSensorHistory(JSONArray(body.string()), key.id, start, end)
                                if (series.points.isEmpty()) complete(HistoryStatus.EMPTY)
                                else complete(HistoryStatus.READY, series)
                            }
                        }
                    }
                } catch (e: InterruptedIOException) {
                    complete(HistoryStatus.TIMEOUT)
                } catch (_: Exception) {
                    complete(HistoryStatus.FAILED)
                }
            }

            private fun complete(status: HistoryStatus, series: SensorHistory? = null) {
                scheduler.execute {
                    if (entry.call !== call) return@execute
                    entry.call = null
                    if (status == HistoryStatus.READY || status == HistoryStatus.EMPTY) entry.cached = series
                    emit(entry, status)
                    if (entry.observers.isNotEmpty() && status in setOf(HistoryStatus.READY, HistoryStatus.EMPTY)) expire(key, entry)
                    pump()
                }
            }
        })
    }

    private companion object {
        const val MAX_BYTES = 2L * 1024 * 1024
    }
}

private fun HistoryRange.freshSeconds() = when (this) {
    HistoryRange.HOUR -> 300L
    HistoryRange.DAY -> 900L
    HistoryRange.WEEK -> 3600L
}
