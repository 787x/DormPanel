package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import okhttp3.OkHttpClient
import java.time.Instant
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/** Scheduler-confined cache. Only HTTP callbacks read and parse response bodies. */
internal class HaSensorHistory(
    private val http: OkHttpClient,
    private val scheduler: HaScheduler,
    private val elapsedMillis: () -> Long = scheduler::elapsedMillis,
    private val clock: () -> Instant = Instant::now,
) {
    private data class Key(val id: String, val range: HistoryRange)
    private class Retry { var cancel: (() -> Unit)? = null }
    private class Entry {
        val observers = linkedSetOf<(HistoryResult) -> Unit>()
        var query: HaHistoryQuery? = null
        var retries = 0
        var retry: Retry? = null
        var lastManualRefresh: Long? = null
        var result = HistoryResult(HistoryStatus.LOADING)
        var cached: SensorHistory? = null
        var requestedAt: Instant? = null
        var expires: (() -> Unit)? = null
        val queued get() = observers.isNotEmpty() && query == null && retry == null && requestedAt == null
    }
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var endpoint: HaEndpoint? = null
    private var token: String? = null
    private var connected = false
    private var disconnectedStatus = HistoryStatus.OFFLINE
    private var pumping = false
    // A server cooldown applies to new history requests for this endpoint and credentials,
    // even if the user closes the detail, changes ranges, or reconnects the WebSocket.
    private var serverRetryAt = 0L

    fun configure(endpoint: HaEndpoint?, token: String?) {
        if (this.endpoint != endpoint || this.token != token) serverRetryAt = 0
        this.endpoint = endpoint
        this.token = token
        connected = false
        disconnectedStatus = HistoryStatus.OFFLINE
        entries.values.toList().forEach {
            cancel(it)
            it.cached = null
            it.requestedAt = null
            it.retries = 0
            it.lastManualRefresh = null
            emit(it, HistoryStatus.OFFLINE)
        }
        entries.entries.removeAll { it.value.observers.isEmpty() }
    }

    fun connection(connected: Boolean, authError: Boolean = false) {
        val unavailable = if (authError) HistoryStatus.AUTH else HistoryStatus.OFFLINE
        if (this.connected == connected && disconnectedStatus == unavailable) return
        this.connected = connected
        disconnectedStatus = unavailable
        entries.values.toList().forEach { entry ->
            entry.retries = 0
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
        else if (entry.query == null && entry.retry == null && due) {
            entry.retries = 0
            entry.requestedAt = null
            entry.result = HistoryResult(if (entry.cached == null) HistoryStatus.LOADING else HistoryStatus.STALE, entry.cached)
        }
        listener(entry.result)
        if (entry.expires == null && entry.result.status in setOf(HistoryStatus.READY, HistoryStatus.EMPTY)) expire(key, entry)
        pump()
        return {
            entry.observers -= listener
            if (entry.observers.isEmpty()) {
                if (entry.query != null || entry.retry != null) entry.requestedAt = null
                cancel(entry)
                entries.entries.filter { it.value.observers.isEmpty() }.dropLast(16).forEach { entries.remove(it.key) }
                pump()
            }
        }
    }

    fun refresh(id: String, range: HistoryRange) {
        val entry = entries[Key(id, range)] ?: return
        if (entry.query != null || entry.observers.isEmpty() || !connected) return
        val now = elapsedMillis()
        if (serverRetryAt > now) {
            showRateLimit(entry)
            return
        }
        if (entry.lastManualRefresh?.let { now - it < 10_000 } == true) return
        if (entry.retry == null) {
            if (entry.requestedAt?.plusSeconds(10)?.isAfter(clock()) == true) return
            entry.retries = 0
        }
        entry.lastManualRefresh = now
        cancelRetry(entry)
        entry.requestedAt = null
        pump()
    }

    private fun cancel(entry: Entry) {
        entry.expires?.invoke()
        entry.expires = null
        cancelRetry(entry)
        entry.query?.cancel()
        entry.query = null
    }

    private fun cancelRetry(entry: Entry) {
        val retry = entry.retry
        entry.retry = null
        retry?.cancel?.invoke()
    }

    private fun emit(entry: Entry, status: HistoryStatus) {
        entry.result = HistoryResult(status, entry.cached)
        entry.observers.toList().forEach { it(entry.result) }
    }

    private fun showRateLimit(entry: Entry) {
        if (entry.result.status != HistoryStatus.RATE_LIMITED) emit(entry, HistoryStatus.RATE_LIMITED)
    }

    private fun expire(key: Key, entry: Entry) {
        val requestedAt = entry.requestedAt ?: return
        val delay = requestedAt.plusSeconds(key.range.freshSeconds()).toEpochMilli() - clock().toEpochMilli()
        entry.expires = scheduler.after(delay.coerceAtLeast(0)) {
            entry.expires = null
            if (entry.query == null && entry.observers.isNotEmpty()) {
                entry.retries = 0
                entry.requestedAt = null
                emit(entry, HistoryStatus.STALE)
                pump()
            }
        }
    }

    private fun pump() {
        if (pumping) return
        pumping = true
        try {
            while (connected && entries.values.count { it.query != null } < 2) {
                val endpoint = endpoint ?: return
                val token = token ?: return
                val wait = serverRetryAt - elapsedMillis()
                if (wait > 0) {
                    entries.values.filter { it.queued }.forEach { waiting ->
                        if (waiting.queued) queueRetry(waiting, wait)
                        showRateLimit(waiting)
                    }
                    return
                }
                val (key, entry) = entries.entries.firstOrNull { it.value.queued } ?: return
                start(endpoint, token, key, entry, clock())
            }
        } finally {
            pumping = false
        }
    }

    private fun start(endpoint: HaEndpoint, token: String, key: Key, entry: Entry, end: Instant) {
        lateinit var query: HaHistoryQuery
        query = HaHistoryQuery(http, endpoint, token, key.id, end.minus(key.range.duration), end) { outcome ->
            scheduler.execute {
                if (entry.query !== query) return@execute
                entry.query = null
                val limited = outcome.retryAfterSeconds > 0
                if (limited) {
                    val now = elapsedMillis()
                    val wait = TimeUnit.SECONDS.toMillis(outcome.retryAfterSeconds).coerceAtMost(Long.MAX_VALUE - now)
                    serverRetryAt = maxOf(serverRetryAt, now + wait)
                }
                when (outcome.status) {
                    HistoryStatus.READY, HistoryStatus.EMPTY -> {
                        entry.retries = 0
                        entry.cached = outcome.history
                        if (entry.observers.isNotEmpty()) expire(key, entry)
                    }
                    else -> if (outcome.retryable && entry.observers.isNotEmpty()) scheduleRetry(key, entry)
                }
                emit(entry, if (limited) HistoryStatus.RATE_LIMITED else outcome.status)
                pump()
            }
        }
        entry.expires?.invoke()
        entry.expires = null
        entry.query = query
        entry.requestedAt = end
        emit(entry, HistoryStatus.LOADING)
        query.start()
    }

    private fun scheduleRetry(key: Key, entry: Entry) {
        // After the initial retry budget, visible queries only probe at the normal
        // refresh cadence (at least 15 minutes). A success restores the short budget.
        val interval = if (entry.retries < RETRY_SECONDS.size) RETRY_SECONDS[entry.retries++]
            else maxOf(900, key.range.freshSeconds())
        val delay = maxOf(interval * 1000, serverRetryAt - elapsedMillis())
        queueRetry(entry, delay)
    }

    private fun queueRetry(entry: Entry, delay: Long) {
        val retry = Retry()
        entry.retry = retry
        // Each wakeup passes through pump's monotonic deadline check. Very long
        // cooldowns use bounded timer intervals while keeping the full server deadline.
        retry.cancel = scheduler.after(delay.coerceAtMost(MAX_RETRY_MILLIS)) {
            if (entry.retry !== retry) return@after
            entry.retry = null
            if (connected && entry.observers.isNotEmpty()) {
                entry.requestedAt = null
                pump()
            }
        }
    }

    private companion object {
        val RETRY_SECONDS = longArrayOf(5, 30, 120)
        const val MAX_RETRY_MILLIS = 86_400_000L
    }
}

private fun HistoryRange.freshSeconds() = when (this) {
    HistoryRange.HOUR -> 300L
    HistoryRange.DAY -> 900L
    HistoryRange.WEEK -> 3600L
}
