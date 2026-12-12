package com.dormpanel.app.f1

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/** Activity lifecycle and listeners are managed on the main thread. Disk and HTTPS share one worker. */
class F1CalendarService internal constructor(
    context: Context,
    private val api: F1Api = F1HttpApi(),
    private val network: F1Network = AndroidF1Network(context.getSystemService(ConnectivityManager::class.java)),
    private val clock: () -> Instant = Instant::now,
) {
    internal companion object {
        var overrideFactory: ((Context) -> F1CalendarService)? = null
        fun create(context: Context) = overrideFactory?.invoke(context) ?: F1CalendarService(context)
        fun independentReminders(context: Context) = F1Storage(context.applicationContext).settings().reminders.active
    }

    private val storage = F1Storage(context.applicationContext)
    private val repositoryDelegate = lazy {
        F1Repository(context.applicationContext, this, api as? F1PageSource ?: F1HttpApi(), network, clock)
    }
    internal val repository by repositoryDelegate
    private val centerSeasons = mutableMapOf<Int, Int>()
    private var centerAuto = true
    private var reminderDemand = false

    internal fun setReminderDemand(enabled: Boolean) {
        if (reminderDemand == enabled) return
        reminderDemand = enabled
        refreshDue()
    }

    internal fun reminderEvents(): List<F1Event> = when (settings.reminders.mode) {
        F1ReminderMode.CALENDAR -> events
        F1ReminderMode.DISABLED -> emptyList()
        F1ReminderMode.ENABLED -> seasons.values.flatMap { season ->
            settings.copy(enabled = true, types = settings.reminders.types).events(season)
                .filter { it.session.start != null && !it.gp.provisional }
        }
    }

    internal fun observeSeason(year: Int): AutoCloseable {
        centerSeasons[year] = (centerSeasons[year] ?: 0) + 1
        refreshDue()
        return AutoCloseable {
            val count = centerSeasons[year] ?: return@AutoCloseable
            if (count == 1) centerSeasons.remove(year) else centerSeasons[year] = count - 1
            refreshDue()
        }
    }

    internal fun setCenterAuto(auto: Boolean) {
        centerAuto = auto
        refreshDue()
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val seasons = mutableMapOf<Int, F1Season>()
    private val loads = mutableSetOf<Int>()
    private val loaded = mutableSetOf<Int>()
    private val checking = mutableSetOf<Int>()
    private val attempts = mutableMapOf<Int, Failure>()
    private val listeners = mutableSetOf<() -> Unit>()
    private val statusListeners = mutableSetOf<() -> Unit>()
    private var visibleSeason: Int? = null
    private var started = false
    @Volatile private var closed = false
    @Volatile private var requestScope: Any? = null
    @Volatile private var requestYears = emptySet<Int>()
    private var stopObservingNetwork: (() -> Unit)? = null
    private var networkState = F1NetworkState.OFFLINE
    private var recovery = 0L
    private var projection = emptyList<F1Event>()
    private val wakeup = Runnable { refreshDue() }

    internal var settings = storage.settings()
        private set

    internal val currentYear get() = LocalDate.now().year
    internal val events: List<F1Event> get() = projection
    internal fun season(year: Int) = seasons[year]
    internal fun loading(year: Int) = year in loads || year in checking
    internal fun failed(year: Int) = year in attempts
    internal fun unavailable(year: Int) = attempts[year]?.unavailable == true
    internal fun refreshAllowed(year: Int): Boolean {
        val failure = attempts[year]
        return !loading(year) && (failure == null || !failure.throttled || Instant.now() >= failure.retryAt)
    }
    internal fun stale(year: Int) = season(year)?.let { failed(year) || !isFresh(it, Instant.now()) } == true

    internal fun addListener(listener: () -> Unit) { listeners += listener }
    internal fun removeListener(listener: () -> Unit) { listeners -= listener }
    internal fun addStatusListener(listener: () -> Unit) { statusListeners += listener }
    internal fun removeStatusListener(listener: () -> Unit) { statusListeners -= listener }

    internal fun start() {
        started = true
        refreshDue()
    }

    internal fun stop() {
        started = false
        requestScope = null
        requestYears = emptySet()
        main.removeCallbacks(wakeup)
        observeNetwork(false)
    }

    internal fun refreshOnResume() = refreshDue()

    internal fun close() {
        stop()
        closed = true
        worker.shutdownNow()
        if (repositoryDelegate.isInitialized()) repository.close()
    }

    internal fun update(settings: F1Settings): Boolean {
        if (this.settings == settings) return true
        val demandChanged = this.settings.enabled != settings.enabled || this.settings.reminders != settings.reminders
        if (!storage.save(settings)) {
            notifyStatus()
            return false
        }
        this.settings = settings
        publish()
        if (demandChanged) refreshDue()
        return true
    }

    internal fun setRoundSelection(year: Int, ids: Set<String>?): Boolean {
        if (seasons[year]?.rounds.isNullOrEmpty()) return false
        val selections = settings.selections
        return update(settings.copy(selections = if (ids == null) selections - year else selections + (year to ids)))
    }

    internal fun selectAllRounds(year: Int): Boolean {
        val rounds = seasons[year]?.rounds ?: return false
        return setRoundSelection(year, rounds.mapTo(mutableSetOf()) { it.id })
    }

    internal fun showSeason(year: Int?) {
        visibleSeason = year
        refreshDue()
    }

    internal fun canRefresh(year: Int) = started && (settings.enabled || year in centerSeasons) && year in loaded && refreshAllowed(year) && Instant.now() >= f1JolpicaBudget.retryAt

    internal fun refresh(year: Int): Boolean {
        if (!canRefresh(year)) return false
        request(year, force = true)
        return year in checking
    }

    private fun refreshDue() {
        main.removeCallbacks(wakeup)
        val needsReminders = reminderDemand && settings.reminders.active
        val active = started && (settings.enabled || needsReminders || centerSeasons.isNotEmpty()) && !closed
        observeNetwork(active)
        if (!active) {
            requestScope = null
            requestYears = emptySet()
            return
        }
        if (requestScope == null) requestScope = Any()
        val state = network.state()
        if (state > networkState) recovery++
        networkState = state
        val year = currentYear
        val calendarYears = if (settings.enabled || needsReminders) setOf(year, year + 1) + listOfNotNull(visibleSeason) else emptySet()
        requestYears = (calendarYears + centerSeasons.keys).toSet()
        val wanted = calendarYears + if (centerAuto) centerSeasons.keys else emptySet()
        (calendarYears + centerSeasons.keys + listOfNotNull((year - 1).takeIf { settings.enabled })).forEach(::load)
        // Historical page navigation cannot grow the resident calendar history without bound.
        val keep = wanted + centerSeasons.keys + (year - 1..year + 1)
        (loaded - keep).take((loaded.size - 16).coerceAtLeast(0)).forEach {
            loaded.remove(it)
            seasons.remove(it)
            attempts.remove(it)
        }
        wanted.forEach { if (it in loaded) request(it, force = false) }
        scheduleWakeup(wanted)
    }

    internal fun loadReminderCache(years: IntRange) {
        if (settings.enabled || settings.reminders.active) years.forEach(::load)
    }
    internal fun loadingReminderCache(years: IntRange) =
        (settings.enabled || settings.reminders.active) && years.any { it !in loaded }

    private fun load(year: Int) {
        if (year in loaded || !loads.add(year)) return
        worker.execute {
            val cached = storage.read(year)
            main.post {
                if (closed) return@post
                loads.remove(year)
                loaded.add(year)
                if (cached != null) seasons[year] = cached
                publish()
                refreshDue()
            }
        }
    }

    private fun request(year: Int, force: Boolean) {
        val scope = requestScope ?: return
        if (year in checking || Instant.now() < f1JolpicaBudget.retryAt) return
        val now = Instant.now()
        val failure = attempts[year]
        val recovered = failure?.recoverAfter?.let { recovery > it && networkState != F1NetworkState.OFFLINE } == true
        if (failure != null && now < failure.retryAt && (failure.throttled || (!force && !recovered))) return
        val previous = seasons[year]
        if (!force && !recovered && previous != null && isFresh(previous, now)) return
        val startedAtRecovery = recovery
        checking.add(year)
        notifyStatus()
        worker.execute {
            val result = if (requestScope !== scope || year !in requestYears) null else runCatching {
                if (network.state() == F1NetworkState.OFFLINE) throw F1Offline()
                var payload: F1Payload? = null
                refreshF1Season(year, previous, api, Instant::now) { incoming, _ -> payload = incoming }.also {
                    if (!closed && requestScope === scope && year in requestYears) storage.write(year, checkNotNull(payload), it.updatedAt, it.cancelled)
                }
            }
            main.post {
                if (closed) return@post
                checking.remove(year)
                result?.takeIf { requestScope === scope && year in requestYears }?.onSuccess {
                    seasons[year] = it
                    attempts.remove(year)
                }?.onFailure {
                    val count = (attempts[year]?.count ?: 0) + 1
                    val error = it as? Exception ?: throw it
                    val throttled = error is F1HttpException && error.holdRetry
                    // Only one immediate recovery in a retry window, even if the link keeps flapping.
                    val recoverAfter = when (error) {
                        is F1Offline -> startedAtRecovery - 1
                        is SocketException, is UnknownHostException, is InterruptedIOException ->
                            startedAtRecovery.takeUnless { recovered }
                        else -> null
                    }
                    val retryAt = runCatching { Instant.now().plus(f1RetryDelay(count, error)) }
                        .getOrDefault(Instant.MAX)
                    attempts[year] = Failure(count, retryAt, throttled, error is F1SeasonUnavailable, recoverAfter)
                }
                publish()
                refreshDue()
            }
        }
    }

    private fun scheduleWakeup(wanted: Set<Int>) {
        val now = Instant.now()
        val nextYear = LocalDate.of(currentYear + 1, 1, 1).atStartOfDay(ZoneId.systemDefault()).toInstant()
        val next = wanted.filter { it in loaded && it !in checking }.mapNotNull { year ->
            val successDue = seasons[year]?.updatedAt?.plus(f1RefreshInterval)
            val retry = attempts[year]?.retryAt
            listOfNotNull(successDue, retry).maxOrNull()?.takeIf { it > now }
        }.minOrNull()
        val hold = f1JolpicaBudget.retryAt.takeIf { wanted.isNotEmpty() && it > now }
        val delay = Duration.between(now, minOf(maxOf(next ?: now, hold ?: now).takeIf { next != null || hold != null } ?: nextYear, nextYear)).toMillis().coerceAtLeast(1000)
        main.postDelayed(wakeup, delay)
    }

    private fun observeNetwork(active: Boolean) {
        if (active && stopObservingNetwork == null) {
            stopObservingNetwork = network.observe { main.post { refreshDue() } }
        } else if (!active) {
            stopObservingNetwork?.invoke()
            stopObservingNetwork = null
        }
    }

    private fun publish() {
        val next = seasons.values.flatMap(settings::events)
        if (next != projection) {
            projection = next
            listeners.toList().forEach { it() }
        }
        notifyStatus()
    }

    private fun notifyStatus() = statusListeners.toList().forEach { it() }

    private fun isFresh(season: F1Season, now: Instant): Boolean =
        season.updatedAt <= now && now < season.updatedAt.plus(f1RefreshInterval)

    private data class Failure(
        val count: Int, val retryAt: Instant, val throttled: Boolean, val unavailable: Boolean,
        val recoverAfter: Long?,
    )
}


private class F1Offline : IOException("No default internet network")

internal enum class F1NetworkState { OFFLINE, CONNECTED, VALIDATED }

internal interface F1Network {
    fun state(): F1NetworkState
    fun observe(onChange: () -> Unit): (() -> Unit)?
}

private class AndroidF1Network(private val connectivity: ConnectivityManager) : F1Network {
    override fun state(): F1NetworkState {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return when {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true -> F1NetworkState.OFFLINE
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> F1NetworkState.VALIDATED
            else -> F1NetworkState.CONNECTED
        }
    }

    override fun observe(onChange: () -> Unit): (() -> Unit)? {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
            override fun onLost(network: Network) = onChange()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = onChange()
        }
        return runCatching {
            connectivity.registerDefaultNetworkCallback(callback)
            val unregister: () -> Unit = { connectivity.unregisterNetworkCallback(callback) }
            unregister
        }.getOrNull()
    }
}
