package com.dormpanel.app.f1

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal enum class F1Availability(val label: String) {
    IDLE("尚未加载"), LOADING("正在加载"), READY("已更新"), STALE("缓存已过期"), OFFLINE("离线"),
    WAITING("等待成绩发布"), EMPTY("暂无数据"), UNSUPPORTED("无历史覆盖"), FAILED("获取失败"),
    THROTTLED("请求退避中"), HIDDEN("防剧透 · 内容已隐藏"),
}

internal data class F1DataState(
    val availability: F1Availability, val snapshot: F1Snapshot? = null, val retryAt: Instant? = null,
) {
    val rows get() = snapshot?.rows.orEmpty()
}

internal data class F1Diagnostics(
    val lastSuccess: Instant? = null, val lastError: String? = null, val retryAt: Instant? = null,
    val cacheBytes: Long? = null,
)

internal class F1Repository(
    context: Context,
    val calendar: F1CalendarService,
    private val source: F1PageSource,
    private val network: F1Network,
    val now: () -> Instant = Instant::now,
) {
    private val disk = F1SnapshotCache(File(context.filesDir, "f1-center"))
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)
    private val entries = LinkedHashMap<F1Query, Entry>(16, 0.75f, true)
    private val tick = Runnable { due() }
    private var networkListener: (() -> Unit)? = null
    private var closed = false
    private var clearing = false
    private var wasOffline = false
    private var lastResultRefresh: Pair<Int, Int>? = null
    var diagnostics = F1Diagnostics()
        private set
    val preferences get() = calendar.settings.center
    val online get() = network.state() != F1NetworkState.OFFLINE

    private class Entry {
        val observers = mutableSetOf<() -> Unit>()
        var loaded = false
        var snapshot: F1Snapshot? = null
        var job: Future<*>? = null
        var generation = 0L
        var failures = 0
        var failure: F1Availability? = null
        var retry: Instant? = null
        var refresh = false
        var force = false
        var recoverable = false
        var recovered = false
    }

    init {
        calendar.setCenterAuto(preferences.refresh != F1RefreshMode.MANUAL)
    }

    fun update(next: F1Preferences): Boolean = updateSettings(calendar.settings.copy(center = next))

    fun updateSettings(settings: F1Settings): Boolean {
        if (!calendar.update(settings)) return false
        calendar.setCenterAuto(settings.center.refresh != F1RefreshMode.MANUAL)
        entries.values.flatMap { it.observers }.toSet().forEach { it() }
        due()
        return true
    }

    fun reveal(gp: F1GrandPrix): Boolean {
        if (gp.round == null) return false
        return update(preferences.copy(revealed = preferences.revealed + F1EventKey(gp)))
    }

    fun watch(query: F1Query, observer: () -> Unit): AutoCloseable {
        val entry = entries.getOrPut(query, ::Entry)
        val callback = { observer() }
        entry.observers += callback
        due()
        return AutoCloseable {
            entry.observers -= callback
            if (entry.observers.isEmpty()) {
                entry.generation++
                entry.job?.cancel(true)
                entry.job = null
                entry.force = false
                entry.refresh = false
            }
            due()
        }
    }

    fun state(query: F1Query, waiting: Boolean = false): F1DataState {
        if (!query.supported) return F1DataState(F1Availability.UNSUPPORTED)
        val entry = entries[query]
        val snapshot = entry?.snapshot
        val season = query.season?.let(calendar::season)
        if (!preferences.gate(query, snapshot, season)) {
            return F1DataState(F1Availability.HIDDEN)
        }
        val expected = query.round?.let { round -> season?.rounds?.singleOrNull { it.round == round } }
        if (expected != null && query.kind.table == "RaceTable" &&
            snapshot?.rows?.any { row -> row.circuitId != expected.circuitId || row.race?.let(::grandPrixId) != expected.id } == true) {
            return F1DataState(F1Availability.FAILED)
        }
        val retry = maxOf(entry?.retry ?: Instant.MIN, f1JolpicaBudget.retryAt).takeIf { it > now() }
        val availability = when {
            !online && entry != null -> F1Availability.OFFLINE
            retry != null && (entry?.failure == F1Availability.THROTTLED || f1JolpicaBudget.retryAt > now()) ->
                F1Availability.THROTTLED
            entry?.job != null && snapshot == null -> F1Availability.LOADING
            entry?.failure != null && snapshot == null -> checkNotNull(entry.failure)
            snapshot == null -> F1Availability.IDLE
            entry?.failure != null || expiresAt(query, snapshot) <= now() -> F1Availability.STALE
            snapshot.rows.isEmpty() && waiting -> F1Availability.WAITING
            snapshot.rows.isEmpty() -> F1Availability.EMPTY
            else -> F1Availability.READY
        }
        return F1DataState(availability, snapshot, retry)
    }

    fun refresh(queries: Set<F1Query>, years: Set<Int>) {
        years.forEach(calendar::refresh)
        queries.forEach { query -> entries[query]?.let { if (it.job == null || !it.loaded) it.force = true } }
        due()
    }

    private fun due() {
        main.removeCallbacks(tick)
        if (closed || clearing) return
        val active = entries.entries.filter { it.value.observers.isNotEmpty() }
        if (active.isEmpty()) {
            networkListener?.invoke()
            networkListener = null
        } else if (networkListener == null) {
            networkListener = network.observe { main.post { networkChanged() } }
            wasOffline = !online
        }
        val now = now()
        var next: Instant? = null
        active.forEach { (query, entry) ->
            if (!query.supported || entry.job != null) return@forEach
            val loadOnly = !entry.loaded
            val blocked = maxOf(f1JolpicaBudget.retryAt, entry.retry ?: Instant.MIN)
            val expires = entry.snapshot?.let { expiresAt(query, it) } ?: now
            val target = maxOf(blocked, if (entry.force || entry.refresh) now else expires)
            val auto = preferences.refresh != F1RefreshMode.MANUAL
            if (loadOnly || online && (auto || entry.force) && target <= now) {
                start(query, entry, loadOnly)
            } else if (online && (auto || entry.force)) {
                next = minOf(next ?: target, target)
            }
        }
        var residentRows = entries.values.sumOf { it.snapshot?.rows?.size ?: 0 }
        while (entries.size > 28 || residentRows > 6_000) {
            val removable = entries.entries.firstOrNull { it.value.observers.isEmpty() } ?: break
            residentRows -= removable.value.snapshot?.rows?.size ?: 0
            entries.remove(removable.key)
        }
        next?.let { main.postDelayed(tick, Duration.between(now, it).seconds.coerceIn(1, 86400) * 1000) }
    }

    private fun networkChanged() {
        if (closed) return
        val offline = !online
        if (wasOffline && !offline) entries.values.filter { it.recoverable && !it.recovered }.forEach {
            it.retry = null
            it.recovered = true
            it.refresh = true
        }
        wasOffline = offline
        entries.values.flatMap { it.observers }.toSet().forEach { it() }
        due()
    }

    private fun start(query: F1Query, entry: Entry, loadOnly: Boolean) {
        val generation = ++entry.generation
        val previous = entry.snapshot
        if (!loadOnly) {
            entry.force = false
            entry.refresh = false
        }
        entry.job = pool.submit {
            val result = runCatching {
                if (loadOnly) return@runCatching disk.read(query)
                if (!online) throw IOException("F1 offline")
                val next = fetchF1Snapshot(query, source, now) { !Thread.currentThread().isInterrupted }
                if (previous != null && previous.rows.isNotEmpty() && next.rows.isEmpty()) {
                    throw F1InvalidResponse("Previously complete F1 data returned empty")
                }
                if (query.kind in setOf(F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE) &&
                    (next.lastRound ?: 0) < (previous?.lastRound ?: 0)) {
                    throw F1InvalidResponse("F1 standings round regressed")
                }
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                disk.write(query, next)
                next
            }
            val bytes = disk.bytes
            main.post {
                if (closed || entry.generation != generation) return@post
                entry.job = null
                entry.loaded = true
                diagnostics = diagnostics.copy(cacheBytes = bytes)
                result.onSuccess { snapshot ->
                    entry.snapshot = snapshot
                    entry.failure = null
                    entry.retry = null
                    entry.failures = 0
                    entry.recoverable = false
                    entry.recovered = false
                    if (snapshot != null) {
                        val last = maxOf(diagnostics.lastSuccess ?: Instant.MIN, snapshot.at)
                        diagnostics = diagnostics.copy(lastSuccess = last,
                            lastError = if (loadOnly) diagnostics.lastError else null)
                    }
                    if (query.kind == F1Kind.RESULTS && query.season == calendar.currentYear &&
                        snapshot?.rows?.isNotEmpty() == true && previous?.rows.isNullOrEmpty()) {
                        standingsChanged(query.season, snapshot.lastRound)
                    }
                }.onFailure { error ->
                    val cause = error as? Exception ?: throw error
                    val retry = runCatching { now().plus(f1RetryDelay(++entry.failures, cause)) }
                        .getOrDefault(Instant.MAX)
                    entry.retry = retry
                    entry.failure = when {
                        error is F1HttpException && error.holdRetry -> F1Availability.THROTTLED
                        !online -> F1Availability.OFFLINE
                        else -> F1Availability.FAILED
                    }
                    entry.recoverable = entry.failure == F1Availability.OFFLINE || error is SocketException ||
                        error is UnknownHostException || error is InterruptedIOException
                    diagnostics = diagnostics.copy(lastError = if (error is F1HttpException) error.message else
                        entry.failure?.label, retryAt = retry.takeIf { entry.failure == F1Availability.THROTTLED })
                }
                due()
                entry.observers.toList().forEach { it() }
            }
        }
    }

    private fun standingsChanged(year: Int, round: Int?) {
        if (round == null || lastResultRefresh?.let { it.first == year && it.second >= round } == true) return
        lastResultRefresh = year to round
        entries.forEach { (query, entry) ->
            if (query.season == year && (query.round == null || query.round == round) &&
                query.kind in setOf(F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE) &&
                (entry.snapshot?.lastRound ?: 0) < round) entry.refresh = true
        }
    }

    private fun expiresAt(query: F1Query, snapshot: F1Snapshot): Instant {
        val usual = snapshot.at.plus(ttl(query, snapshot))
        if (preferences.refresh != F1RefreshMode.AUTO || query.kind !in f1ResultKinds ||
            snapshot.rows.isNotEmpty() || query.season == null || query.round == null) return usual
        val type = when (query.kind) {
            F1Kind.SPRINT -> F1SessionType.SPRINT
            F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
            else -> F1SessionType.RACE
        }
        val planned = calendar.season(query.season)?.rounds?.firstOrNull { it.round == query.round }
            ?.sessions?.firstOrNull { it.type == type }?.start?.plusSeconds(20 * 60)
        return planned?.takeIf { it > snapshot.at }?.let { minOf(it, usual) } ?: usual
    }

    private fun ttl(query: F1Query, snapshot: F1Snapshot): Duration {
        if (preferences.refresh == F1RefreshMode.LOW) return Duration.ofDays(2)
        val current = calendar.currentYear
        val recent = query.season == current && (query.round == null ||
            calendar.season(current)?.rounds?.any {
                it.round == query.round && it.race.start?.let { start ->
                    now() in start.minus(Duration.ofDays(3))..start.plus(Duration.ofDays(2))
                } == true
            } == true)
        return when (query.kind) {
            F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE -> {
                val newest = lastResultRefresh?.takeIf { it.first == query.season }?.second
                if (newest != null && (query.round == null || query.round == newest) && (snapshot.lastRound ?: 0) < newest) {
                    Duration.ofMinutes(20)
                } else if (recent) Duration.ofHours(18) else Duration.ofDays(30)
            }
            F1Kind.RESULTS, F1Kind.SPRINT, F1Kind.QUALIFYING ->
                if (recent) Duration.ofMinutes(if (snapshot.rows.isEmpty()) 20 else 180) else Duration.ofDays(30)
            F1Kind.RACES -> Duration.ofHours(24)
            F1Kind.LAPS, F1Kind.PIT -> Duration.ofDays(if (recent && snapshot.rows.isEmpty()) 1 else 30)
            else -> Duration.ofDays(if (recent || query.season == null) 7 else 60)
        }
    }

    fun inspectCache(done: () -> Unit) {
        if (closed || diagnostics.cacheBytes != null) return
        pool.submit {
            val info = disk.info()
            main.post {
                if (closed) return@post
                diagnostics = diagnostics.copy(cacheBytes = info.second,
                    lastSuccess = listOfNotNull(info.first, diagnostics.lastSuccess).maxOrNull())
                done()
            }
        }
    }

    fun clearCache(done: (Boolean) -> Unit) {
        if (closed || clearing) return
        clearing = true
        entries.values.forEach {
            it.generation++
            it.job?.cancel(true)
            it.job = null
        }
        pool.submit {
            val ok = disk.clear()
            main.post {
                if (closed) return@post
                clearing = false
                if (ok) entries.values.forEach { it.snapshot = null; it.loaded = true }
                diagnostics = diagnostics.copy(cacheBytes = disk.bytes, lastSuccess = diagnostics.lastSuccess.takeUnless { ok })
                done(ok)
                entries.values.flatMap { it.observers }.toSet().forEach { it() }
                due()
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacks(tick)
        networkListener?.invoke()
        entries.values.forEach { it.job?.cancel(true) }
        pool.shutdownNow()
    }
}

private class F1SnapshotCache(private val directory: File) {
    @Volatile var bytes: Long? = null
        private set

    private fun file(query: F1Query): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(query.path.toByteArray(Charsets.UTF_8))
        return File(directory, hash.joinToString("") { "%02x".format(it) } + ".json")
    }

    fun read(query: F1Query): F1Snapshot? = synchronized(lock) {
        val base = file(query)
        bytes = records().sumOf(File::length)
        runCatching {
            require(base.length() <= maxFile)
            decodeF1Snapshot(AtomicFile(base).readFully().toString(Charsets.UTF_8), query).also {
                base.setLastModified(System.currentTimeMillis())
            }
        }.getOrNull()
    }

    fun write(query: F1Query, snapshot: F1Snapshot) = synchronized(lock) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val data = snapshot.encode().toByteArray(Charsets.UTF_8)
        check(data.size <= maxFile)
        val base = file(query)
        val file = AtomicFile(base)
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        var size = 0L
        records().sortedByDescending(File::lastModified).forEachIndexed { index, old ->
            if (index >= 100 || size + old.length() > 16L * 1024 * 1024) AtomicFile(old).delete()
            else size += old.length()
        }
        bytes = size
        runCatching {
            val marker = AtomicFile(latest())
            val previous = runCatching { Instant.parse(marker.readFully().toString(Charsets.UTF_8)) }.getOrNull()
            if (previous == null || snapshot.at > previous) {
                val stream = marker.startWrite()
                try {
                    stream.write(snapshot.at.toString().toByteArray(Charsets.UTF_8))
                    marker.finishWrite(stream)
                } catch (error: Exception) {
                    marker.failWrite(stream)
                    throw error
                }
            }
        }
    }

    fun info(): Pair<Instant?, Long> = synchronized(lock) {
        val success = runCatching { Instant.parse(AtomicFile(latest()).readFully().toString(Charsets.UTF_8)) }.getOrNull()
        success to records().sumOf(File::length).also { bytes = it }
    }

    fun clear(): Boolean = synchronized(lock) {
        AtomicFile(latest()).delete()
        records().forEach { AtomicFile(it).delete() }
        bytes = records().sumOf(File::length)
        records().isEmpty()
    }

    private fun latest() = File(directory, "last-success")

    private fun records() = directory.listFiles { file -> file.name.endsWith(".json") }.orEmpty()

    private companion object {
        val lock = Any()
        const val maxFile = 3 * 1024 * 1024
    }
}
