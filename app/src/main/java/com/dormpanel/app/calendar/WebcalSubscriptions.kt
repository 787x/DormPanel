package com.dormpanel.app.calendar

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import okhttp3.HttpUrl
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

internal class WebcalPreview(
    val url: HttpUrl, val download: WebcalDownload, val checkedAt: Long, val summary: CalendarFileSummary,
) {
    val file: CalendarFile get() = checkNotNull(download.file)
}

/** Main thread owns scheduling and request lifetimes. Room writes share the projection worker. */
internal class WebcalSubscriptions(
    context: Context,
    private val calendars: ImportedCalendars,
    private val db: WebcalDatabase,
    private val http: WebcalHttp = WebcalHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val connectedOverride: (() -> Boolean)? = null,
) {
    private val dao = db.subscriptions()
    private val cipher = webcalCipher()
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val downloads = Executors.newFixedThreadPool(2)
    private val active = mutableMapOf<String, WebcalRequest>()
    private val automaticRequests = mutableSetOf<String>()
    private val localRetry = mutableMapOf<String, Long>()
    private val previews = mutableSetOf<WebcalRequest>()
    // Temporary cooldowns also cover URLs which have yet to be saved.
    private val previewCooldowns = linkedMapOf<HttpUrl, Long>()
    private var online = isOnline()
    private var resumedAt = 0L
    private var closed = false
    private val timer = Runnable { schedule() }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { main.post { networkChanged() } }
        override fun onLost(network: Network) { main.post { networkChanged() } }
    }
    private val registered = runCatching { connectivity.registerDefaultNetworkCallback(network) }.isSuccess

    private fun isOnline() = connectedOverride?.invoke() ?: runCatching { connectivity.activeNetwork != null }.getOrDefault(false)

    internal fun networkChanged() {
        if (closed) return
        val connected = isOnline()
        if (connected && !online) resumedAt = now()
        online = connected
        schedule()
    }

    fun schedule() {
        main.removeCallbacks(timer)
        if (closed || calendars.loading || calendars.webcalLoadError) return
        online = isOnline()
        if (!online && registered) return
        val current = now()
        var wakeAt = Long.MAX_VALUE
        for (source in calendars.sources) {
            val info = source.webcal ?: continue
            if (!info.automatic || source.id in active) continue
            val due = maxOf(localRetry[source.id] ?: 0, if (info.failures > 0 && resumedAt > info.checkedAt) {
                minOf(info.nextAt, maxOf(info.retryAt, info.checkedAt + 60_000))
            } else info.nextAt)
            if (due <= current) {
                if (active.size < 2) refresh(source, manual = false)
            } else wakeAt = minOf(wakeAt, due)
        }
        if (wakeAt != Long.MAX_VALUE) main.postDelayed(timer, (wakeAt - current).coerceIn(1, 86_400_000))
    }

    fun refreshing(id: String) = id in active

    fun refresh(source: CalendarSourceInfo, manual: Boolean = true, done: (Result<Unit>) -> Unit = {}) {
        if (closed || source.id in active) return
        val request = WebcalRequest()
        active[source.id] = request
        if (!manual) automaticRequests += source.id
        fun finish(result: Result<Unit>) {
            if (active[source.id] === request) {
                active.remove(source.id)
                automaticRequests.remove(source.id)
                if (manual) done(result)
                schedule()
            }
        }
        calendars.run({
            val row = current(source)
            require(manual || row.automatic)
            if (row.retryAt > now()) throw WebcalFailure("服务器冷却中，请稍后刷新。")
            row
        }) { prepared ->
            prepared.onSuccess { row ->
                if (request.cancelled) return@onSuccess
                downloads.execute {
                    val result = runCatching {
                        val url = cipher.decrypt(row.encryptedUrl)?.let(::webcalUrl)
                            ?: throw WebcalFailure("无法读取订阅链接，请重新填写。")
                        val hasCache = source.summary != null
                        http.fetch(url, ZoneId.systemDefault(), request,
                            row.etag.takeIf { hasCache }, row.modified.takeIf { hasCache }, row.digest.takeIf { hasCache })
                    }
                    main.post {
                        if (!closed && !request.cancelled) {
                            calendars.mutate({
                                val latest = current(source)
                                if (request.cancelled || (!manual && !latest.automatic)) throw WebcalFailure("刷新已取消。")
                                val checked = now()
                                result.onSuccess { download ->
                                    if (download.file == null) {
                                        dao.checked(latest.id, download.etag, download.modified, checked)
                                    } else {
                                        dao.update(latest.refreshed(download, checked))
                                    }
                                }.onFailure { error ->
                                    dao.failed(latest.id, checked, (error as? WebcalFailure)?.retryAt ?: 0,
                                        (latest.failures + 1).coerceAtMost(9), error.webcalMessage())
                                }
                            }) { stored ->
                                if (active[source.id] === request) {
                                    if (stored.isFailure) localRetry[source.id] = now() + 60_000
                                    else localRetry.remove(source.id)
                                }
                                finish(stored.mapCatching { result.getOrThrow(); Unit })
                            }
                        }
                    }
                }
            }.onFailure {
                if (!manual) localRetry[source.id] = now() + 60_000
                finish(Result.failure(it))
            }
        }
    }

    fun preview(url: HttpUrl, target: CalendarSourceInfo?, zone: ZoneId, done: (Result<WebcalPreview>) -> Unit): WebcalRequest {
        val request = WebcalRequest()
        val current = now()
        previewCooldowns.entries.removeAll { it.value <= current }
        if (previewCooldowns.containsKey(url)) {
            main.post { if (!request.cancelled) done(Result.failure(WebcalFailure("服务器冷却中，请稍后重试。"))) }
            return request
        }
        previews += request
        fun finish(result: Result<WebcalPreview>) {
            previews.remove(request)
            if (!closed && !request.cancelled) done(result)
        }
        calendars.run({ validateTarget(url, target) }) { validation ->
            if (request.cancelled) {
                previews.remove(request)
                return@run
            }
            validation.onSuccess {
                downloads.execute {
                    val result = runCatching {
                        val download = http.fetch(url, zone, request)
                        WebcalPreview(url, download, now(), checkNotNull(download.file).summary(zone))
                    }
                    main.post {
                        if (!closed) {
                            val until = (result.exceptionOrNull() as? WebcalFailure)?.retryAt ?: 0
                            if (until > now()) {
                                previewCooldowns[url] = until
                                if (previewCooldowns.size > 32) previewCooldowns.remove(previewCooldowns.keys.first())
                            }
                            finish(result)
                        }
                    }
                }
            }.onFailure { finish(Result.failure(it)) }
        }
        return request
    }

    fun save(preview: WebcalPreview, target: CalendarSourceInfo?, done: (Result<Unit>) -> Unit) =
        calendars.mutate({
            val old = validateTarget(preview.url, target)
            val row = StoredWebcal(
                old?.id ?: UUID.randomUUID().toString(), cipher.encrypt(preview.url.toString()),
                (old?.revision ?: 0) + 1,
                old?.name ?: preview.file.calendar.name?.take(120)?.ifBlank { null } ?: "网络日历",
                old?.color ?: DEFAULT_ICS_COLOR, old?.visible ?: true, old?.automatic ?: true,
                old?.minutes ?: 60, preview.url.isHttps, preview.file.fingerprint, preview.file.bytes,
                preview.download.etag, preview.download.modified, preview.checkedAt, preview.checkedAt,
                if (old?.digest == preview.file.fingerprint) old.updatedAt else preview.checkedAt,
                0, 0, null,
            )
            if (old == null) dao.insert(row) else check(dao.update(row) == 1)
        }) { result ->
            if (result.isSuccess && target != null) cancel(target.id)
            done(result)
            schedule()
        }

    fun configure(source: CalendarSourceInfo, name: String, color: Int, visible: Boolean,
        automatic: Boolean, minutes: Int, done: (Result<Unit>) -> Unit,
    ) {
        calendars.mutate({
            current(source)
            require(name.isNotBlank() && name.length <= 120 && minutes in webcalIntervals)
            check(dao.configure(source.id, name, color, visible, automatic, minutes) == 1)
        }) { result ->
            if (result.isSuccess && !automatic && source.id in automaticRequests) cancel(source.id)
            done(result)
            schedule()
        }
    }

    private fun cancel(id: String) {
        automaticRequests.remove(id)
        localRetry.remove(id)
        active.remove(id)?.cancel()
    }

    fun delete(source: CalendarSourceInfo, done: (Result<Unit>) -> Unit) {
        cancel(source.id)
        calendars.mutate({
            current(source)
            check(dao.delete(source.id) == 1)
        }, done)
    }

    private fun current(source: CalendarSourceInfo): StoredWebcal =
        dao.source(source.id)?.takeIf { it.revision == source.webcal?.revision }
            ?: throw WebcalFailure("订阅已变化，请重新打开来源。")

    private fun validateTarget(url: HttpUrl, target: CalendarSourceInfo?): StoredWebcal? {
        val old = target?.let(::current)
        val links = dao.links()
        if (links.any { cipher.decrypt(it) == url.toString() }) {
            throw WebcalFailure("此链接已保存为订阅。")
        }
        if (old == null && links.size >= 16) throw WebcalFailure("最多保存 16 个网络日历订阅。")
        return old
    }

    fun close() {
        closed = true
        main.removeCallbacks(timer)
        if (registered) connectivity.unregisterNetworkCallback(network)
        (active.values + previews).forEach(WebcalRequest::cancel)
        downloads.shutdownNow()
    }
}

internal fun Throwable.webcalMessage(): String = (this as? WebcalFailure)?.label ?: "无法读取或保存订阅，请重试。"
