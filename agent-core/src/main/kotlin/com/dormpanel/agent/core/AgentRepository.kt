package com.dormpanel.agent.core

import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import kotlin.random.Random

enum class AgentConnection {
    UNCONFIGURED, CONNECTING, SYNCHRONIZING, ONLINE, RECONNECTING, OFFLINE,
    AUTH_FAILED, INCOMPATIBLE, TLS_FAILED, CACHE_FAILED,
}

data class AgentHostState(
    val endpointId: String,
    val hostId: String,
    val connection: AgentConnection,
    val snapshot: AgentSnapshot? = null,
    val lastSynchronizedAt: Long? = null,
) {
    val current: Boolean get() = connection == AgentConnection.ONLINE
}

/** A committed stream update. Consumers get durable alerts and cursor from hosts. */
data class AgentNotice(
    val endpointId: String, val hostId: String, val cursor: Long,
    val alertId: String?, val newLiveAlert: Boolean,
)

interface AgentCredentials {
    fun read(endpointId: String): AgentCredential?
    fun write(endpointId: String, value: AgentCredential?)
}

interface AgentCache {
    fun read(key: String): String?
    fun write(key: String, snapshot: String)
}

interface AgentDataSource {
    val hosts: StateFlow<Map<String, AgentHostState>>
    suspend fun tasks(endpointId: String, filters: AgentTaskQuery = AgentTaskQuery()): JSONObject
    suspend fun task(endpointId: String, id: String): JSONObject
    suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery = AgentStatisticsQuery()): JSONObject
    suspend fun alerts(endpointId: String): JSONObject
    suspend fun acknowledge(endpointId: String, id: String)
}

data class AgentTaskQuery(
    val provider: String? = null, val project: String? = null, val state: String? = null,
    val start: Long? = null, val end: Long? = null, val before: String? = null, val limit: Int = 25,
) {
    internal fun parameters() = mapOf(
        "provider" to provider, "project" to project, "state" to state, "start" to start?.toString(),
        "end" to end?.toString(), "before" to before, "limit" to limit.toString(),
    ).mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
}

data class AgentStatisticsQuery(
    val period: String = "today", val zone: String = "UTC", val start: Long? = null, val end: Long? = null,
) {
    internal fun parameters() = buildMap {
        put("period", period)
        put("zone", zone)
        start?.let { put("start", it.toString()) }
        end?.let { put("end", it.toString()) }
    }
}

class AgentRepository(
    private val credentials: AgentCredentials,
    private val cache: AgentCache,
) : AgentDataSource, AutoCloseable {
    private class Host(val endpoint: AgentEndpoint, val generation: Long, val lifecycle: Job) {
        var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<Map<String, AgentHostState>>(emptyMap())
    override val hosts: StateFlow<Map<String, AgentHostState>> = state.asStateFlow()
    private val notices = MutableSharedFlow<AgentNotice>(extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val updates = notices.asSharedFlow()
    private val cacheLock = Mutex()
    private val configured = ConcurrentHashMap<String, Host>()
    private var generation = 0L
    private var closed = false

    @Synchronized
    fun enable(endpoint: AgentEndpoint) {
        check(!closed)
        val current = configured[endpoint.endpointId]
        if (current?.endpoint == endpoint && current.job?.isActive == true) return
        require(current != null || configured.size < 8)
        require(configured.values.none { it !== current && it.endpoint.hostId == endpoint.hostId })
        val host = Host(endpoint, ++generation, SupervisorJob(scope.coroutineContext[Job]))
        val old = configured.put(endpoint.endpointId, host)
        old?.lifecycle?.cancel()
        publish(host, AgentConnection.CONNECTING)
        host.job = scope.launch(host.lifecycle) {
            old?.job?.join()
            collect(host)
        }
    }

    @Synchronized
    fun disable(endpointId: String) {
        configured.remove(endpointId)?.lifecycle?.cancel()
        state.value = state.value - endpointId
    }

    @Synchronized
    private fun publish(host: Host, connection: AgentConnection, snapshot: AgentSnapshot? = null) {
        val endpoint = host.endpoint
        if (configured[endpoint.endpointId]?.generation != host.generation) return
        val previous = state.value[endpoint.endpointId]
        val now = if (connection == AgentConnection.ONLINE) System.currentTimeMillis() else previous?.lastSynchronizedAt
        state.value = state.value + (endpoint.endpointId to AgentHostState(
            endpoint.endpointId, endpoint.hostId, connection, snapshot, now,
        ))
    }

    private suspend fun collect(host: Host) {
        val endpoint = host.endpoint
        val credential = try {
            credentials.read(endpoint.endpointId)
        } catch (_: Exception) {
            publish(host, AgentConnection.CACHE_FAILED)
            return
        }
        if (credential == null) {
            publish(host, AgentConnection.UNCONFIGURED)
            return
        }
        val cacheKey = "${endpoint.endpointId}|${endpoint.hostId}|${credential.clientId}"
        var snapshot = runCatching {
            cache.read(cacheKey)?.let { AgentProtocol.snapshot(parseAgentJson(it, MAX_SNAPSHOT), endpoint.hostId) }
        }.getOrNull()
        var cursorValid = snapshot != null
        var failures = 0
        AgentTransport(endpoint).use { transport ->
            while (scope.isActive) {
                try {
                    publish(host, AgentConnection.SYNCHRONIZING, snapshot)
                    if (!cursorValid) {
                        val full = transport.rest("snapshot", credential)
                        snapshot = AgentProtocol.snapshot(full, endpoint.hostId)
                        persist(host, cacheKey, snapshot)
                        cursorValid = true
                        publish(host, AgentConnection.SYNCHRONIZING, snapshot)
                    }
                    transport.connect(checkNotNull(snapshot), credential).use { stream ->
                        var online = false
                        while (true) {
                            val raw = withTimeout(32_000) { stream.frames.receive() }
                            val frame = parseAgentJson(raw, MAX_FRAME)
                            val current = checkNotNull(snapshot)
                            if (frame.getString("type") == "ready") {
                                AgentProtocol.checkFrame(frame, current)
                                val cursor = with(AgentProtocol) { frame.number("cursor") }
                                if (cursor != current.cursor) throw AgentGap()
                                if (!online) publish(host, AgentConnection.ONLINE, current)
                                online = true
                                failures = 0
                            } else {
                                val next = AgentProtocol.apply(frame, current)
                                if (next != current) {
                                    persist(host, cacheKey, next)
                                    snapshot = next
                                    publish(host, if (online) AgentConnection.ONLINE else AgentConnection.SYNCHRONIZING, next)
                                    notice(host, frame, next, online)
                                }
                            }
                        }
                    }
                } catch (exception: Exception) {
                    val terminal = when (exception) {
                        is AgentAuth -> AgentConnection.AUTH_FAILED
                        is AgentIncompatible -> AgentConnection.INCOMPATIBLE
                        is SSLException -> AgentConnection.TLS_FAILED
                        is AgentCacheException -> AgentConnection.CACHE_FAILED
                        else -> null
                    }
                    if (terminal != null) {
                        publish(host, terminal, snapshot)
                        return
                    }
                    if (exception is CancellationException && exception !is TimeoutCancellationException) throw exception
                    if (exception is AgentGap || exception is JSONException || exception is IllegalArgumentException) {
                        cursorValid = false
                    }
                    publish(host, if (failures == 0) AgentConnection.RECONNECTING else AgentConnection.OFFLINE, snapshot)
                    val base = minOf(30_000L, 500L shl failures.coerceAtMost(6))
                    failures = (failures + 1).coerceAtMost(7)
                    delay(base + Random.nextLong(base / 2 + 1))
                }
            }
        }
    }

    @Synchronized
    private fun notice(host: Host, frame: JSONObject, snapshot: AgentSnapshot, online: Boolean) {
        if (configured[host.endpoint.endpointId]?.generation != host.generation) return
        val alertId = frame.optJSONObject("alert")?.optString("id")
        val live = alertId != null && online && frame.optString("delivery") == "live" &&
            frame.optJSONObject("event")?.optString("origin") == "live"
        notices.tryEmit(AgentNotice(host.endpoint.endpointId, snapshot.hostId, snapshot.cursor, alertId, live))
    }

    private suspend fun persist(host: Host, key: String, snapshot: AgentSnapshot) {
        cacheLock.withLock {
            if (configured[host.endpoint.endpointId]?.generation != host.generation) {
                throw CancellationException("Endpoint changed")
            }
            kotlin.coroutines.coroutineContext.ensureActive()
            val serialized = snapshot.json()
            if (serialized.length > MAX_SNAPSHOT) throw AgentCacheException()
            try {
                cache.write(key, serialized)
            } catch (_: Exception) {
                throw AgentCacheException()
            }
        }
    }

    private suspend fun query(endpointId: String, path: String, values: Map<String, String> = emptyMap(),
                              body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val host = configured[endpointId] ?: throw AgentAuth()
        val request = scope.async(host.lifecycle) {
            val credential = credentials.read(endpointId) ?: throw AgentAuth()
            AgentTransport(host.endpoint).use {
                val result = it.rest(path, credential, values, body)
                if (configured[endpointId]?.generation != host.generation) throw CancellationException("Endpoint changed")
                result
            }
        }
        try {
            request.await()
        } finally {
            request.cancel()
        }
    }

    override suspend fun tasks(endpointId: String, filters: AgentTaskQuery) =
        query(endpointId, "tasks", filters.parameters())
    override suspend fun task(endpointId: String, id: String) =
        query(endpointId, "tasks/" + AgentProtocol.identity(id))
    override suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery) =
        query(endpointId, "statistics", filters.parameters())
    override suspend fun alerts(endpointId: String) = query(endpointId, "alerts")
    override suspend fun acknowledge(endpointId: String, id: String) {
        query(endpointId, "alerts/" + AgentProtocol.identity(id) + "/ack", body = JSONObject())
    }

    @Synchronized
    override fun close() {
        closed = true
        configured.clear()
        scope.cancel()
        state.value = emptyMap()
    }
}

private class AgentCacheException : Exception("Agent cache could not be saved")
