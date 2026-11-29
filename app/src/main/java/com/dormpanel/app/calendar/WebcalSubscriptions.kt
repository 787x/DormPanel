package com.dormpanel.app.calendar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import okhttp3.HttpUrl
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

internal class WebcalPreview(
    val url: HttpUrl, val download: WebcalDownload, val checkedAt: Long, val summary: CalendarFileSummary,
) {
    val file: CalendarFile get() = checkNotNull(download.file)
    val publicName get() = file.calendar.name?.redactWebcalLink(url)?.take(120)?.ifBlank { null }
}

/** Main thread owns scheduling and request lifetimes. Room writes share the projection worker. */
internal class WebcalSubscriptions(
    private val context: Context,
    private val calendars: ImportedCalendars,
    private val db: WebcalDatabase,
    private val http: WebcalHttp = WebcalHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val connectedOverride: (() -> Boolean)? = null,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    private val dao = db.subscriptions()
    private val cipher = webcalCipher()
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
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
    private val retryOnRecovery = mutableSetOf<String>()
    private var closed = false
    private val timer = Runnable { schedule() }
    private val timeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = schedule()
    }

    init {
        ContextCompat.registerReceiver(context, timeChange, IntentFilter(Intent.ACTION_TIME_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { main.post { networkChanged() } }
        override fun onLost(network: Network) { main.post { networkChanged() } }
    }
    private val registered = runCatching { connectivity.registerDefaultNetworkCallback(network) }.isSuccess

    private fun isOnline() = connectedOverride?.invoke() ?: runCatching { connectivity.activeNetwork != null }.getOrDefault(false)

    internal fun networkChanged() = schedule()

    fun schedule() {
        main.removeCallbacks(timer)
        if (closed || calendars.loading || calendars.webcalLoadError) return
        val connected = isOnline()
        if (connected && !online) {
            calendars.sources.filter { (it.webcal?.failures ?: 0) > 0 }.mapTo(retryOnRecovery) { it.id }
        }
        online = connected
        if (!online && registered) return
        val current = now()
        val uptime = elapsed()
        var wakeIn = Long.MAX_VALUE
        for (source in calendars.sources) {
            val info = source.webcal ?: continue
            if (!info.automatic || source.id in active) continue
            val delay = maxOf((localRetry[source.id] ?: 0) - uptime,
                webcalRefreshDelay(info, current, source.id in retryOnRecovery), info.cooldown.remaining(uptime, boot))
            if (delay == 0L) {
                if (active.size < 2) refresh(source, manual = false)
            } else wakeIn = minOf(wakeIn, delay)
        }
        if (wakeIn != Long.MAX_VALUE) main.postDelayed(timer, wakeIn.coerceIn(1, 86_400_000))
    }

    fun refreshing(id: String) = id in active

    fun refresh(source: CalendarSourceInfo, manual: Boolean = true, checkSettings: Boolean = false,
        done: (Result<Unit>) -> Unit = {},
    ): (() -> Unit)? {
        if (closed || source.id in active) {
            if (manual) done(Result.failure(WebcalFailure("订阅正在刷新或服务已关闭。")))
            return null
        }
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
            val row = current(source, checkSettings)
            require(manual || row.automatic)
            if (cooldownRemaining(row.cooldown) > 0) throw WebcalFailure("服务器冷却中，请稍后刷新。")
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
                    val rateLimit = result.exceptionOrNull() as? WebcalFailure
                    val cooldown = if (rateLimit != null && rateLimit.retryDelay > 0)
                        WebcalCooldown.after(now(), elapsed(), boot, rateLimit.retryDelay)
                    else WebcalCooldown(0, 0, 0, -1)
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
                                    dao.failed(latest.id, checked, cooldown.wallUntil, cooldown.delay, cooldown.elapsedUntil,
                                        cooldown.boot, (latest.failures + 1).coerceAtMost(9), error.webcalMessage())
                                }
                            }) { stored ->
                                if (active[source.id] === request) {
                                    retryOnRecovery.remove(source.id)
                                    if (stored.isFailure) localRetry[source.id] = elapsed() + 60_000
                                    else localRetry.remove(source.id)
                                }
                                finish(stored.mapCatching { result.getOrThrow(); Unit })
                            }
                        }
                    }
                }
            }.onFailure {
                if (!manual) localRetry[source.id] = elapsed() + 60_000
                finish(Result.failure(it))
            }
        }
        return {
            if (active[source.id] === request) {
                cancel(source.id)
                schedule()
            }
        }
    }

    fun preview(url: HttpUrl, target: CalendarSourceInfo?, zone: ZoneId, checkSettings: Boolean = false,
        done: (Result<WebcalPreview>) -> Unit,
    ): WebcalRequest {
        val request = WebcalRequest()
        val current = elapsed()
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
        calendars.run({ validateTarget(url, target, checkSettings) }) { validation ->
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
                            val delay = (result.exceptionOrNull() as? WebcalFailure)?.retryDelay ?: 0
                            if (delay > 0) {
                                previewCooldowns[url] = WebcalCooldown.after(now(), elapsed(), boot, delay).elapsedUntil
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

    fun save(preview: WebcalPreview, target: CalendarSourceInfo?, checkSettings: Boolean = false, done: (Result<Unit>) -> Unit) =
        calendars.mutate({
            val old = validateTarget(preview.url, target, checkSettings)
            val row = StoredWebcal(
                old?.id ?: UUID.randomUUID().toString(), cipher.encrypt(preview.url.toString()),
                (old?.revision ?: 0) + 1,
                old?.let(::publicName) ?: preview.publicName ?: "网络日历",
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
        automatic: Boolean, minutes: Int, checkSettings: Boolean = false, done: (Result<Unit>) -> Unit,
    ) {
        calendars.mutate({
            current(source, checkSettings)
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
        retryOnRecovery.remove(id)
        localRetry.remove(id)
        active.remove(id)?.cancel()
    }

    fun delete(source: CalendarSourceInfo, checkSettings: Boolean = false, done: (Result<Unit>) -> Unit) {
        calendars.mutate({
            current(source, checkSettings)
            check(dao.delete(source.id) == 1)
        }) { result ->
            if (result.isSuccess) cancel(source.id)
            done(result)
            schedule()
        }
    }

    private fun current(source: CalendarSourceInfo, checkSettings: Boolean = false): StoredWebcal =
        dao.source(source.id)?.takeIf { row ->
            val info = source.webcal ?: return@takeIf false
            row.revision == info.revision && (!checkSettings ||
                row.name == source.name && row.color == source.color && row.visible == source.visible &&
                row.automatic == info.automatic && row.minutes == info.minutes)
        }
            ?: throw WebcalFailure("订阅已变化，请重新打开来源。")

    private fun validateTarget(url: HttpUrl, target: CalendarSourceInfo?, checkSettings: Boolean = false): StoredWebcal? {
        val old = target?.let { current(it, checkSettings) }
        val canonical = url.toString()
        if (old != null && cipher.decrypt(old.encryptedUrl) == canonical) {
            throw WebcalFailure("订阅链接未变化。")
        }
        val links = dao.links(old?.id)
        if (links.any { cipher.decrypt(it) == canonical }) {
            throw WebcalFailure("此链接已保存为订阅。")
        }
        if (old == null && links.size >= 16) throw WebcalFailure("最多保存 16 个网络日历订阅。")
        return old
    }

    fun publicName(row: StoredWebcal): String {
        val url = runCatching { cipher.decrypt(row.encryptedUrl)?.let(::webcalUrl) }.getOrNull()
        return if (url != null) row.name.redactWebcalLink(url) else row.name.redactWebcalLink()
    }

    fun cooldownRemaining(cooldown: WebcalCooldown): Long = cooldown.remaining(elapsed(), boot)

    fun close() {
        closed = true
        main.removeCallbacks(timer)
        context.unregisterReceiver(timeChange)
        if (registered) connectivity.unregisterNetworkCallback(network)
        (active.values + previews).forEach(WebcalRequest::cancel)
        downloads.shutdownNow()
    }
}

internal fun Throwable.webcalMessage(): String = (this as? WebcalFailure)?.label ?: "无法读取或保存订阅，请重试。"

private val webcalLinkText = Regex("(?i)(?:https?|webcals?)://\\S+")

internal fun String.redactWebcalLink(url: HttpUrl? = null): String {
    var safe = webcalLinkText.replace(this, "〔链接已隐藏〕")
    if (url != null) {
        val tokens = (0 until url.querySize).mapNotNull(url::queryParameterValue) +
            url.pathSegments.filter { it.length >= 12 && !it.endsWith(".ics", ignoreCase = true) }
        for (token in tokens.filter(String::isNotBlank).distinct().sortedByDescending(String::length)) {
            safe = safe.replace(token, "〔已隐藏〕")
        }
    }
    return safe.take(120)
}
