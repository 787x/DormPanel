package com.dormpanel.app.ha

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import okhttp3.OkHttpClient
import org.json.JSONObject

internal class HaStandby(val socket: HaWebSocketClient, val snapshot: JSONObject)

/** All transitions run on the HA scheduler. At most one standby socket can exist. */
internal class HaRouting(
    private val http: OkHttpClient, private val scheduler: HaScheduler,
    private val ha: HaDashboardDataSource, private val token: (HaAddress) -> String?,
    private val switch: (HaAddress?, HaStandby?) -> Unit,
) {
    private var addresses = emptyList<HaAddress>()
    private var active: HaAddress? = null
    private var round = HaRound(addresses)
    private var standby: HaWebSocketClient? = null
    private var timer: (() -> Unit)? = null
    private var scope = ""
    private val retryAt = mutableMapOf<Pair<String, String>, Long>()
    val rejectedKeys: Set<String> get() = retryAt.keys.filter { it.first == scope }.mapTo(mutableSetOf()) { it.second }
    val cooldownMillis: Long get() {
        val earliest = addresses.minOfOrNull { retryAt[scope to it.key] ?: 0L } ?: return 0L
        return (earliest - scheduler.elapsedMillis()).coerceAtLeast(0L)
    }
    private fun reject(address: HaAddress) {
        retryAt[scope to address.key] = scheduler.elapsedMillis() + 300_000L
    }
    private fun available(address: HaAddress) =
        (retryAt[scope to address.key] ?: 0L) <= scheduler.elapsedMillis()

    fun credentialsChanged(before: HaFleet, after: HaFleet) {
        // An edited token can retry immediately. Reordering routes or switching servers cannot reset the cooldown.
        retryAt.keys.removeAll { (owner, id) ->
            val old = before.servers.find { it.scope == owner }?.keys?.find { it.id == id }
            val updated = after.servers.find { it.scope == owner }?.keys?.find { it.id == id }
            updated == null || updated.token != old?.token
        }
    }
    private var attempts = 0
    private var generation = 0
    private var unregister: (() -> Unit)? = null

    fun watchNetwork(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            private fun changed() = scheduler.execute {
                if (addresses.isEmpty() || standby != null) return@execute
                if (ha.connected) checkPreferred()
                else if (ha.status.state == HaConnectionState.RECONNECTING) start(addresses, scope)
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback)
            unregister = { manager.unregisterNetworkCallback(callback) }
        }
    }

    private val listener: (HaStatus) -> Unit = { status ->
        val current = active
        if (current != null) when (status.state) {
            HaConnectionState.CONNECTED -> {
                retryAt.remove(scope to current.key)
                attempts = 0
                round = HaRound(addresses.filterNot { it == current })
                scheduleCheck()
            }
            HaConnectionState.AUTH_ERROR, HaConnectionState.RECONNECTING -> {
                cancel()
                if (status.state == HaConnectionState.AUTH_ERROR) reject(current)
                val next = round.next(current.key.takeIf { status.state == HaConnectionState.AUTH_ERROR }, ::available)
                val expected = generation
                if (next != null) scheduler.execute { if (expected == generation) connect(next) }
                else scheduleRetry()
            }
            else -> Unit
        }
    }
    init {
        ha.addStatusListener(listener)
    }
    private fun scheduleRetry() {
        val expected = generation
        val delay = cooldownMillis.takeIf { it > 0 } ?: reconnectDelay(attempts++)
        timer = scheduler.after(delay) {
            if (expected == generation) {
                round = HaRound(addresses)
                round.next(available = ::available)?.let { connect(it) } ?: scheduleRetry()
            }
        }
    }

    fun start(routes: List<HaAddress>, owner: String = "") {
        scope = owner
        addresses = routes
        attempts = 0
        round = HaRound(routes)
        val next = round.next(available = ::available)
        connect(next)
        if (next == null && routes.isNotEmpty()) scheduleRetry()
    }
    private fun cancel() {
        generation++
        timer?.invoke()
        timer = null
        standby?.stop()
        standby = null
    }
    private fun connect(address: HaAddress?, ready: HaStandby? = null) {
        if (ready != null) standby = null
        cancel()
        active = address
        switch(address, ready)
    }
    private fun scheduleCheck() {
        timer?.invoke()
        timer = if (addresses.indexOf(active) > 0) scheduler.after(300000L, ::checkPreferred) else null
    }
    internal fun checkPreferred() {
        if (!ha.connected || standby != null || addresses.indexOf(active) <= 0) return
        timer?.invoke()
        probe(HaRound(addresses.takeWhile { it != active }))
    }
    private fun probe(checks: HaRound, denied: String? = null) {
        val address = checks.next(denied, ::available) ?: return scheduleCheck()
        val expected = generation
        lateinit var candidate: HaWebSocketClient
        candidate = HaWebSocketClient(http, scheduler, { status ->
            if (status.state == HaConnectionState.AUTH_ERROR || status.state == HaConnectionState.RECONNECTING) {
                timer?.invoke()
                if (status.state == HaConnectionState.AUTH_ERROR) reject(address)
                candidate.stop()
                standby = null
                scheduler.execute {
                    if (generation == expected && standby == null) probe(checks, address.key.takeIf { status.state == HaConnectionState.AUTH_ERROR })
                }
            }
        }, {
            val subscribe = JSONObject().put("type", "subscribe_events").put("event_type", "state_changed")
            candidate.request(subscribe) { subscription ->
                if (!subscription.optBoolean("success")) candidate.resyncFailed()
                else verify(candidate) {
                    candidate.synchronized()
                    timer = scheduler.after(10000L) {
                        // Recheck liveness and transfer this exact snapshot on the serialized scheduler.
                        if (standby === candidate && ha.connected) verify(candidate) { snapshot ->
                            connect(address, HaStandby(candidate, snapshot))
                        }
                    }
                }
            }
        }, {})
        standby = candidate
        candidate.externallyManaged = true
        candidate.start(HaEndpoint.parse(address.url), checkNotNull(token(address)))
    }
    private fun verify(candidate: HaWebSocketClient, success: (JSONObject) -> Unit) {
        val sent = candidate.request(JSONObject().put("type", "get_states")) { response ->
            val rows = response.optJSONArray("result")
            if (!response.optBoolean("success") || rows == null ||
                (0 until rows.length()).any { rows.optJSONObject(it)?.optString("entity_id").isNullOrBlank() }) {
                candidate.resyncFailed()
            } else success(response)
        }
        if (!sent) candidate.resyncFailed()
    }

    fun close() {
        addresses = emptyList()
        cancel()
        ha.removeStatusListener(listener)
        runCatching { unregister?.invoke() }
        unregister = null
    }
}
