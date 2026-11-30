package com.dormpanel.app.ha

import com.dormpanel.app.data.HistoryPoint
import com.dormpanel.app.data.HistoryStatus
import com.dormpanel.app.data.SensorHistory
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.TimeUnit

internal fun parseSensorHistory(json: JSONArray, id: String, start: Instant, end: Instant): SensorHistory =
    HistoryReadings(id, start, end).apply { check(add(json, start, end)) }.series()

private class HistoryReadings(private val id: String, private val start: Instant, private val end: Instant) {
    private data class Reading(val value: Double?, val unit: String)
    private val readings = TreeMap<Instant, Reading>()
    private var initialAt: Instant? = null
    private var initial: Reading? = null
    private val invalid = Reading(null, "")

    fun add(json: JSONArray, from: Instant, until: Instant): Boolean {
        for (index in 0 until json.length()) {
            val rows = json.getJSONArray(index)
            for (position in 0 until rows.length()) {
                val row = rows.getJSONObject(position)
                if (row.text("entity_id") != id) continue
                val timestamp = row.text("last_updated").ifEmpty { row.text("last_changed") }
                val at = runCatching { OffsetDateTime.parse(timestamp).toInstant() }.getOrNull() ?: continue
                if (at > until || at < from && from != start) continue
                val value = row.text("state").toDoubleOrNull()?.takeIf { it.isFinite() }
                val reading = if (value == null) invalid else Reading(value,
                    row.optJSONObject("attributes")?.text("unit_of_measurement").orEmpty())
                if (at < start) {
                    // The most recent pre-range record wins, including an explicit unavailable state.
                    val previous = initialAt
                    if (previous == null || at > previous) {
                        initialAt = at
                        initial = reading
                    } else if (at == previous && initial != reading) initial = invalid
                    continue
                }
                val previous = readings.putIfAbsent(at, reading)
                if (previous != null && previous != reading) readings[at] = invalid
                if (readings.size > 32_768) return false
            }
        }
        return true
    }

    fun series(): SensorHistory {
        val initialUsed = initial != null && start !in readings
        if (initialUsed) readings[start] = checkNotNull(initial)
        val unit = readings.descendingMap().values.firstOrNull { it.value != null }?.unit.orEmpty()
        val changed = readings.values.any { it.value != null && it.unit != unit }
        // At most 236 bucket extrema and four points to preserve the edges and held values.
        val buckets = arrayOfNulls<Pair<HistoryPoint, HistoryPoint>>(118)
        val span = Duration.between(start, end).toMillis().coerceAtLeast(1)
        var segment = 0
        var first: HistoryPoint? = null
        var last: HistoryPoint? = null
        readings.forEach { (at, reading) ->
            val value = reading.value
            if (value == null || reading.unit != unit) {
                segment++
            } else {
                val point = HistoryPoint(at, value, segment, boundary = initialUsed && at == start)
                if (first == null) first = point
                last = point
                val index = (Duration.between(start, at).toMillis() * buckets.size / span)
                    .toInt().coerceIn(buckets.indices)
                val pair = buckets[index]
                buckets[index] = if (pair == null) point to point else
                    (if (point.value < pair.first.value) point else pair.first) to
                        (if (point.value >= pair.second.value) point else pair.second)
            }
        }
        val tail = last?.takeIf { it.at < end && it.segment == segment }
            ?.copy(at = end, boundary = true)
        val beforeFirstChange = readings.higherKey(start)?.minusNanos(1)?.takeIf { it > start }
        val heldInitial = first?.takeIf { it.boundary }?.let { point ->
            beforeFirstChange?.let { point.copy(at = it) }
        }
        val edges = listOfNotNull(first, heldInitial, last, tail)
        val points = (buckets.filterNotNull().flatMap { listOf(it.first, it.second) } + edges)
            .distinct().sortedBy { it.at }
        return SensorHistory(start, end, unit, points, changed)
    }
}

internal data class HaHistoryOutcome(
    val status: HistoryStatus,
    val history: SensorHistory? = null,
    val retryable: Boolean = false,
    val retryAfterSeconds: Long = 0,
)

/** One lookup keeps one network slot and fetches its windows sequentially on OkHttp callbacks. */
internal class HaHistoryQuery(
    private val http: OkHttpClient,
    endpoint: HaEndpoint,
    private val token: String,
    private val id: String,
    private val start: Instant,
    private val end: Instant,
    private val done: (HaHistoryOutcome) -> Unit,
) {
    private data class Window(val start: Instant, val end: Instant)
    private val base = endpoint.api.toHttpUrl()
    private val readings = HistoryReadings(id, start, end)
    private val windows = ArrayDeque<Window>()
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
    private var requests = 0
    private var bytes = 0L
    private var current: Call? = null
    @Volatile private var cancelled = false

    init {
        var from = start
        while (from < end) {
            val until = minOf(from.plus(Duration.ofDays(1)), end)
            windows.addLast(Window(from, until))
            from = until
        }
    }

    @Synchronized fun cancel() {
        cancelled = true
        current?.cancel()
        current = null
    }

    fun start() = next()

    private fun next() {
        if (cancelled) return
        val window = windows.pollFirst()
        if (window == null) {
            val series = readings.series()
            done(if (series.points.isEmpty()) HaHistoryOutcome(HistoryStatus.EMPTY)
                else HaHistoryOutcome(HistoryStatus.READY, series))
            return
        }
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) {
            done(HaHistoryOutcome(HistoryStatus.TIMEOUT, retryable = true))
            return
        }
        // HA's bounds are exclusive. A tiny overlap picks up events exactly on a seam.
        // Only the first window needs a start-state lookup. Keep full attributes because
        // minimal_response can omit a unit-only change even with significant_changes_only=0.
        val url = base.newBuilder().addPathSegments("history/period")
            .addPathSegment(window.start.minusMillis(1).toString())
            .addQueryParameter("end_time", window.end.toString())
            .addQueryParameter("filter_entity_id", id)
            .addQueryParameter("significant_changes_only", "0")
            .apply { if (window.start != start) addQueryParameter("skip_initial_state", null) }.build()
        val call = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").build())
        call.timeout().timeout(minOf(remaining, TimeUnit.SECONDS.toNanos(25)), TimeUnit.NANOSECONDS)
        synchronized(this) {
            if (cancelled) return
            current = call
            requests++
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cancelled) done(networkFailure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use {
                            if (cancelled) return
                            read(window, it)
                        }
                    } catch (e: IOException) {
                        networkFailure(e)
                    } catch (_: Exception) {
                        HaHistoryOutcome(HistoryStatus.FAILED)
                    }
                    if (!cancelled) {
                        if (outcome == null) next() else done(outcome)
                    }
                }
            })
        }
    }

    /** Null advances the scan. No partial data is published. */
    private fun read(window: Window, response: Response): HaHistoryOutcome? {
        when (response.code) {
            401 -> return HaHistoryOutcome(HistoryStatus.AUTH)
            403 -> return HaHistoryOutcome(HistoryStatus.DENIED)
            404 -> return HaHistoryOutcome(HistoryStatus.RECORDER)
            408, 429, in 500..599 -> return HaHistoryOutcome(
                if (response.code == 408) HistoryStatus.TIMEOUT else HistoryStatus.FAILED, retryable = true,
                retryAfterSeconds = retryAfter(response.header("Retry-After"), response.header("Date")))
        }
        val body = response.body?.takeIf { response.isSuccessful } ?: return HaHistoryOutcome(HistoryStatus.FAILED)
        val source = body.source()
        val limit = minOf(MAX_RESPONSE_BYTES, MAX_TOTAL_BYTES - bytes)
        if (limit <= 0) return HaHistoryOutcome(HistoryStatus.TOO_LARGE)
        val oversized = body.contentLength() > limit || source.request(limit + 1)
        bytes += source.buffer.size
        if (oversized) {
            val seconds = Duration.between(window.start, window.end).seconds
            if (seconds < 7200 || requests + windows.size + 2 > MAX_REQUESTS || bytes >= MAX_TOTAL_BYTES)
                return HaHistoryOutcome(HistoryStatus.TOO_LARGE)
            val middle = window.start.plusSeconds(seconds / 2)
            windows.addFirst(Window(middle, window.end))
            windows.addFirst(Window(window.start, middle))
            return null
        }
        return if (readings.add(JSONArray(body.string()), window.start, window.end)) null
        else HaHistoryOutcome(HistoryStatus.TOO_LARGE)
    }

    private fun networkFailure(e: IOException) = HaHistoryOutcome(
        if (e is InterruptedIOException) HistoryStatus.TIMEOUT else HistoryStatus.FAILED, retryable = true)

    private fun retryAfter(value: String?, date: String?): Long {
        val header = value?.trim()?.takeUnless { it.isEmpty() } ?: return 0
        if (header.all { it in '0'..'9' }) return header.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
        fun parseDate(text: String) = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        return runCatching {
            val now = date?.let { runCatching { parseDate(it) }.getOrNull() } ?: Instant.now()
            val remaining = Duration.between(now, parseDate(header))
            (remaining.seconds + if (remaining.nano > 0) 1 else 0).coerceAtLeast(0)
        }.getOrDefault(0)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
        const val MAX_REQUESTS = 24
    }
}
