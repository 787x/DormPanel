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
    private val rejected = linkedSetOf<String>()
    val rejectedKeys: Set<String> get() = rejected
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
                else if (ha.status.state == HaConnectionState.RECONNECTING) start(addresses)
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
                rejected.remove(current.key)
                attempts = 0
                round = HaRound(addresses.filterNot { it == current })
                scheduleCheck()
            }
            HaConnectionState.AUTH_ERROR, HaConnectionState.RECONNECTING -> {
                cancel()
                if (status.state == HaConnectionState.AUTH_ERROR) rejected.add(current.key)
                val next = round.next(current.key.takeIf { status.state == HaConnectionState.AUTH_ERROR })
                val expected = generation
                if (next != null) scheduler.execute { if (expected == generation) connect(next) }
                else timer = scheduler.after(if (status.state == HaConnectionState.AUTH_ERROR) 300000L else reconnectDelay(attempts++)) {
                    if (expected == generation) {
                        round = HaRound(addresses)
                        connect(round.next())
                    }
                }
            }
            else -> Unit
        }
    }
    init {
        ha.addStatusListener(listener)
    }
    fun start(routes: List<HaAddress>) {
        if (addresses != routes) rejected.clear()
        addresses = routes
        attempts = 0
        round = HaRound(routes)
        connect(round.next())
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
        val address = checks.next(denied) ?: return scheduleCheck()
        val expected = generation
        lateinit var candidate: HaWebSocketClient
        candidate = HaWebSocketClient(http, scheduler, { status ->
            if (status.state == HaConnectionState.AUTH_ERROR || status.state == HaConnectionState.RECONNECTING) {
                timer?.invoke()
                if (status.state == HaConnectionState.AUTH_ERROR) rejected.add(address.key)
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
