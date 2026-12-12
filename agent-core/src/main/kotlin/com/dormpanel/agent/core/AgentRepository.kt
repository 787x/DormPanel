package com.dormpanel.agent.core

import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import java.security.cert.CertificateException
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
import kotlinx.coroutines.flow.SharedFlow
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
    val notificationPrincipal: String? = null,
) {
    val current: Boolean get() = connection == AgentConnection.ONLINE
    fun notificationCandidates(monotonicNow: Long = monotonicMillis()): List<AgentAlert> =
        if (current) snapshot?.notificationCandidates(monotonicNow).orEmpty() else emptyList()
}

/**
 * A committed stream update. newLiveAlert is true only for a candidate still eligible at this
 * batch's commit. Read the current host candidates before dispatching a queued update.
 */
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
    val updates: SharedFlow<AgentNotice>
    /** Remove an already-dispatched local candidate. This does not acknowledge it on the Bridge. */
    suspend fun consumeNotification(endpointId: String, id: String)
    suspend fun consumeNotification(endpointId: String, id: String, principal: String?) = consumeNotification(endpointId, id)
    suspend fun tasks(endpointId: String, filters: AgentTaskQuery = AgentTaskQuery()): JSONObject
    suspend fun task(endpointId: String, id: String): JSONObject
    suspend fun observedTask(endpointId: String, id: String): AgentTask {
        val host = hosts.value[endpointId] ?: throw AgentAuth()
        return AgentProtocol.task(task(endpointId, id), host.hostId, host.snapshot?.bridgeTime)
    }
    suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery = AgentStatisticsQuery()): JSONObject
    suspend fun git(endpointId: String, project: String): JSONObject = error("Git information unavailable")
    suspend fun alerts(endpointId: String): JSONObject
    suspend fun acknowledge(endpointId: String, id: String)
    suspend fun shareAlert(endpointId: String, id: String): Unit = error("Collaboration unavailable")
    suspend fun businessEvents(endpointId: String): AgentBusinessEvents = error("fnOS business events unavailable")
    suspend fun sharedTodo(endpointId: String, task: String): AgentSharedTodo = error("Collaboration unavailable")
    suspend fun saveSharedTodo(endpointId: String, task: String, revision: Long, link: AgentTodoIntent?): AgentSharedTodo =
        error("Collaboration unavailable")
    suspend fun control(endpointId: String): AgentControlSnapshot = error("Managed control unavailable")
    suspend fun controlTask(endpointId: String, id: String): AgentControlDetail = error("Managed control unavailable")
    suspend fun managedObservation(endpointId: String, id: String): AgentControlDetail = error("Managed control unavailable")
    suspend fun sendControl(endpointId: String, operation: String, command: AgentControlCommand,
        todo: AgentTodoIntent? = null): AgentControlReceipt =
        error("Managed control unavailable")
    suspend fun controlPage(endpointId: String, filters: Map<String, String>): AgentControlPage =
        error("Managed control unavailable")
    suspend fun controlReceipt(endpointId: String, operation: String): AgentControlReceipt = error("Managed control unavailable")
    suspend fun controlReceipts(endpointId: String): List<AgentControlReceipt> = emptyList()
    suspend fun pendingControl(endpointId: String): Set<String> = emptySet()
    suspend fun localControlOperations(endpointId: String): List<AgentLocalOperation> = emptyList()
    suspend fun controlReceiptPage(endpointId: String, before: String?): AgentReceiptPage =
        error("Managed control unavailable")
    suspend fun recoverControlTodo(endpointId: String, operation: String, task: String? = null): AgentTodoRecovery =
        error("Managed control unavailable")
    suspend fun stopControlRetry(endpointId: String, operation: String): Unit = error("Managed control unavailable")
    suspend fun detachControlRetry(endpointId: String, operation: String) = Unit
    suspend fun controlWorkspace(endpointId: String, workspace: String, diff: Boolean): JSONObject =
        error("Managed control unavailable")
    suspend fun controlAudit(endpointId: String): JSONObject = error("Managed control unavailable")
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
    private val operations: AgentOperationJournal? = null,
) : AgentDataSource, AutoCloseable {
    var completeTodo: (String, String, AgentTodoIntent) -> AgentTodoRecovery = { _, _, _ -> AgentTodoRecovery.STORAGE_FAILED }
    var validateRecoveryTodo: suspend (AgentTodoIntent) -> Boolean = { true }
    private val commandsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private class Host(val endpoint: AgentEndpoint, val generation: Long, val lifecycle: Job, val write: Mutex) {
        var job: Job? = null
        @Volatile var cacheKey: String? = null
        var committed: AgentSnapshot? = null
        @Volatile var credential: AgentCredential? = null
        @Volatile var rejected = false
        @Volatile var synchronizedGrant = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<Map<String, AgentHostState>>(emptyMap())
    override val hosts: StateFlow<Map<String, AgentHostState>> = state.asStateFlow()
    private val notices = MutableSharedFlow<AgentNotice>(extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val updates = notices.asSharedFlow()
    private val retiring = mutableMapOf<String, Host>()
    private val configured = ConcurrentHashMap<String, Host>()
    private var generation = 0L
    private var closed = false

    @Synchronized
    fun enable(endpoint: AgentEndpoint) {
        check(!closed)
        val current = configured[endpoint.endpointId]
        val connection = state.value[endpoint.endpointId]?.connection
        val retryable = connection in setOf(AgentConnection.UNCONFIGURED, AgentConnection.AUTH_FAILED,
            AgentConnection.INCOMPATIBLE, AgentConnection.TLS_FAILED, AgentConnection.CACHE_FAILED)
        if (current?.endpoint == endpoint && current.job?.isActive == true && !retryable) return
        require(current != null || configured.size < 8)
        require(configured.values.none { it !== current && it.endpoint.hostId == endpoint.hostId })
        val write = (current ?: retiring[endpoint.endpointId])?.write ?: Mutex()
        val host = Host(endpoint, ++generation, SupervisorJob(scope.coroutineContext[Job]), write)
        val old = configured.put(endpoint.endpointId, host)
        val preceding = old?.lifecycle ?: retiring.values.firstOrNull { it.endpoint.hostId == endpoint.hostId }?.lifecycle
        preceding?.cancel()
        publish(host, AgentConnection.CONNECTING)
        host.job = scope.launch(host.lifecycle) {
            preceding?.join()
            collect(host)
        }
    }

    @Synchronized
    fun disable(endpointId: String) {
        configured.remove(endpointId)?.let { old ->
            retiring[endpointId] = old
            old.lifecycle.invokeOnCompletion {
                synchronized(this) {
                    if (retiring[endpointId] === old) retiring.remove(endpointId)
                }
            }
            old.lifecycle.cancel()
        }
        state.value = state.value - endpointId
    }

    suspend fun disableAndJoin(endpointId: String) {
        val job = synchronized(this) {
            disable(endpointId)
            retiring[endpointId]?.lifecycle
        }
        job?.join()
    }

    @Synchronized
    private fun publish(
        host: Host, connection: AgentConnection, snapshot: AgentSnapshot? = null, fromStream: Boolean = true,
    ) {
        val endpoint = host.endpoint
        if (configured[endpoint.endpointId]?.generation != host.generation || host.rejected && connection != AgentConnection.AUTH_FAILED) return
        val previous = state.value[endpoint.endpointId]
        val now = if (connection == AgentConnection.ONLINE && fromStream) System.currentTimeMillis() else previous?.lastSynchronizedAt
        state.value = state.value + (endpoint.endpointId to AgentHostState(
            endpoint.endpointId, endpoint.hostId, connection,
            snapshot.takeIf { host.synchronizedGrant && !host.rejected && connection != AgentConnection.AUTH_FAILED }, now,
            host.credential?.clientId.takeIf { host.synchronizedGrant && !host.rejected },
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
        if (credential == null || credential.hostId != endpoint.hostId) {
            publish(host, AgentConnection.UNCONFIGURED)
            return
        }
        val cacheKey = "${endpoint.endpointId}|${endpoint.hostId}|${credential.clientId}"
        host.cacheKey = cacheKey
        host.credential = credential
        val checkpoint = host.write.withLock {
            runCatching {
                cache.read(cacheKey)?.let {
                    AgentProtocol.snapshot(parseAgentJson(it, MAX_SNAPSHOT), endpoint.hostId, cached = true)
                }
            }.getOrNull().also { host.committed = it }
        }
        var cursorValid = checkpoint != null
        var failures = 0
        AgentTransport(endpoint).use { transport ->
            while (scope.isActive) {
                try {
                    publish(host, AgentConnection.SYNCHRONIZING, host.committed)
                    if (!cursorValid) {
                        val full = transport.rest("snapshot", credential)
                        val replacement = AgentProtocol.snapshot(full, endpoint.hostId)
                        host.write.withLock {
                            val snapshot = NotificationPolicy.reconcile(replacement, host.committed)
                            persist(host, cacheKey, snapshot)
                        }
                        cursorValid = true
                        publish(host, AgentConnection.SYNCHRONIZING, host.committed)
                    }
                    transport.connect(checkNotNull(host.committed), credential).use { stream ->
                        var online = false
                        while (true) {
                            val first = withTimeout(32_000) { stream.frames.receive() }
                            val batch = mutableListOf(first)
                            // Read one bounded burst, then publish one consistent cache checkpoint.
                            delay(45)
                            repeat(31) {
                                stream.frames.tryReceive().getOrNull()?.let(batch::add)
                            }
                            host.write.withLock {
                                var next = checkNotNull(host.committed)
                                val applied = mutableListOf<AgentNotice>()
                                var protocolError: Exception? = null
                                for (raw in batch) {
                                    try {
                                        val frame = parseAgentJson(raw, MAX_FRAME)
                                        if (frame.getString("type") == "ready") {
                                            AgentProtocol.ready(frame, next, online)
                                            next = AgentProtocol.synchronize(frame, next, !online)
                                            if (endpoint.hub) {
                                                val handled = with(AgentProtocol) { frame.sharedHandled() }
                                                next = next.copy(sharedHandled = handled)
                                            }
                                            online = true
                                            failures = 0
                                        } else {
                                            val updated = AgentProtocol.apply(frame, next, online)
                                            if (updated != next) {
                                                val alert = frame.optJSONObject("alert")?.optString("id")
                                                val live = alert != null && alert in updated.pendingNotifications &&
                                                    alert !in next.pendingNotifications
                                                applied += AgentNotice(endpoint.endpointId, next.hostId, updated.cursor, alert, live)
                                                next = updated
                                            }
                                        }
                                    } catch (error: Exception) {
                                        protocolError = error
                                        break
                                    }
                                }
                                val previous = checkNotNull(host.committed)
                                if (next.cursor != previous.cursor || next.pendingNotifications != previous.pendingNotifications ||
                                    next.notificationDiscards != previous.notificationDiscards ||
                                    next.notificationsOverflow != previous.notificationsOverflow
                                ) persist(host, cacheKey, next)
                                else host.committed = next
                                if (online && protocolError == null) host.synchronizedGrant = true
                                publish(host, if (online && host.synchronizedGrant) AgentConnection.ONLINE else AgentConnection.SYNCHRONIZING, host.committed)
                                publishNotices(host, applied)
                                protocolError?.let { throw it }
                            }
                        }
                    }
                } catch (exception: Exception) {
                    val terminal = when (exception) {
                        is AgentAuth -> AgentConnection.AUTH_FAILED
                        is AgentIncompatible -> AgentConnection.INCOMPATIBLE
                        is SSLException -> if (certificateFailure(exception)) AgentConnection.TLS_FAILED else null
                        is AgentCacheException -> AgentConnection.CACHE_FAILED
                        else -> null
                    }
                    if (terminal != null) {
                        if (terminal == AgentConnection.AUTH_FAILED) host.rejected = true
                        publish(host, terminal, host.committed)
                        return
                    }
                    if (exception is CancellationException && exception !is TimeoutCancellationException) throw exception
                    if (exception is AgentGap || exception is JSONException || exception is IllegalArgumentException) {
                        cursorValid = false
                    }
                    // A restarted peer can leave idle HTTPS sockets from the previous epoch in the pool.
                    // Keep command transports independent and reconnect observation on fresh sockets.
                    transport.discardIdleConnections()
                    val retry = when {
                        exception is SSLException && !interruptedHandshake(exception) -> AgentConnection.TLS_FAILED
                        failures == 0 -> AgentConnection.RECONNECTING
                        else -> AgentConnection.OFFLINE
                    }
                    publish(host, retry, host.committed)
                    val base = minOf(30_000L, 500L shl failures.coerceAtMost(6))
                    failures = (failures + 1).coerceAtMost(7)
                    delay(base + Random.nextLong(base / 2 + 1))
                }
            }
        }
    }

    @Synchronized
    private fun publishNotices(host: Host, applied: List<AgentNotice>) {
        if (configured[host.endpoint.endpointId] === host) {
            val committed = state.value.getValue(host.endpoint.endpointId)
            NotificationPolicy.committedNotices(applied, committed).forEach(notices::tryEmit)
        }
    }

    private suspend fun persist(host: Host, key: String, snapshot: AgentSnapshot) {
        if (configured[host.endpoint.endpointId] !== host) throw CancellationException("Endpoint changed")
        kotlin.coroutines.coroutineContext.ensureActive()
        val serialized = snapshot.json()
        if (serialized.length > MAX_SNAPSHOT) throw AgentCacheException()
        try {
            cache.write(key, serialized)
        } catch (_: Exception) {
            throw AgentCacheException()
        }
        host.committed = snapshot
    }

    override suspend fun consumeNotification(endpointId: String, id: String) =
        consumeNotification(endpointId, id, state.value[endpointId]?.notificationPrincipal)

    override suspend fun consumeNotification(endpointId: String, id: String, principal: String?) = withContext(Dispatchers.IO) {
        val host = configured[endpointId] ?: throw AgentAuth()
        val request = scope.async(host.lifecycle) {
            host.write.withLock {
                if (host.rejected || host.credential?.clientId != principal) return@withLock
                val snapshot = host.committed ?: return@withLock
                if (id !in snapshot.pendingNotifications) return@withLock
                val consumed = NotificationPolicy.consume(snapshot, id,
                    snapshot.bridgeTime?.estimate(monotonicMillis()))
                try {
                    persist(host, checkNotNull(host.cacheKey), consumed)
                } catch (error: AgentCacheException) {
                    throw error
                }
                val connection = state.value[endpointId]?.connection ?: AgentConnection.OFFLINE
                publish(host, connection, consumed, fromStream = false)
            }
        }
        try {
            request.await()
        } finally {
            request.cancel()
        }
    }

    // Android reports EOF during a TLS handshake as SSLHandshakeException (e.g. a Bridge restart
    // behind a still-listening TCP relay). Only trust and identity failures require new configuration.
    private fun certificateFailure(error: SSLException): Boolean =
        generateSequence<Throwable>(error) { it.cause }.take(12).any {
            it is CertificateException || it is SSLPeerUnverifiedException
        }

    private fun interruptedHandshake(error: SSLException): Boolean =
        generateSequence<Throwable>(error) { it.cause }.take(12).any {
            it is java.io.EOFException || it is java.net.SocketException
        }

    private suspend fun query(endpointId: String, path: String, values: Map<String, String> = emptyMap(),
                              body: JSONObject? = null, operation: String? = null,
                              todo: AgentTodoIntent? = null): JSONObject = withContext(Dispatchers.IO) {
        val host = configured[endpointId] ?: throw AgentAuth()
        val request = scope.async(host.lifecycle) {
            val credential = host.credential?.takeIf { host.synchronizedGrant && !host.rejected } ?: throw AgentAuth()
            val privileged = path == "control" || path.startsWith("control/")
            if (privileged && state.value[endpointId]?.current != true) throw java.io.IOException("Host not synchronized")
            val binding = "$endpointId|${credential.hostId}|${credential.clientId}"
            var actual: String? = null
            var flight: String? = null
            var firstSend = false
            try {
                if (operation != null && body != null) {
                    val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(body.toString().encodeToByteArray())
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                    val time = host.committed?.bridgeTime?.estimate(monotonicMillis()) ?: System.currentTimeMillis()
                    val journal = checkNotNull(operations)
                    val critical = body.getString("action") in setOf("decide", "answer", "interrupt", "cancel")
                    val reserved = journal.reserve(binding, operation.ifBlank { newOperationId(time) }, fingerprint, todo, critical)
                    actual = reserved
                    val key = "$binding|$reserved"
                    check(commandsInFlight.add(key)) { "Control operation already in flight" }
                    flight = key
                    if (reserved in journal.archived(binding) || journal.disposition(binding, reserved).stopped) {
                        return@async query(endpointId, "control/receipts/" + reserved)
                    }
                    firstSend = journal.beginSend(binding, reserved)
                    body.put("operationId", actual)
                }
                AgentTransport(host.endpoint).use {
                    val result = try { it.rest(path, credential, values, body) }
                    catch (error: AgentHttpError) {
                        when {
                            actual != null && error.notAccepted == actual ->
                                JSONObject().put("operationId", actual).put("action", body?.optString("action"))
                                    .put("state", if (firstSend) "rejected" else "retryNotAccepted").put("reason", error.detail)
                            error.status == 410 && error.detail == "operation_window_closed" &&
                                (actual != null || path.startsWith("control/receipts/")) ->
                                JSONObject().put("operationId", actual ?: path.substringAfterLast('/'))
                                    .put("action", body?.optString("action").orEmpty()).put("state", "archived")
                                    .put("reason", "operation_window_closed")
                            path.startsWith("control/receipts/") && error.status in setOf(403, 404) ->
                                JSONObject().put("operationId", path.substringAfterLast('/')).put("action", "")
                                    .put("state", if (error.status == 403) "forbidden" else "notFound")
                            else -> throw error
                        }
                    }
                    if (configured[endpointId]?.generation != host.generation || host.rejected) {
                        throw CancellationException("Endpoint changed")
                    }
                    if (privileged && state.value[endpointId]?.current != true) throw java.io.IOException("Host not synchronized")
                    if (path == "control/commands" || path.startsWith("control/receipts/")) reconcileReceipt(binding, credential.hostId, result)
                    if (path == "control/receipts") result.getJSONArray("items").objects()
                        .forEach { row -> reconcileReceipt(binding, credential.hostId, row) }
                    result
                }
            } catch (denied: AgentAuth) {
                host.rejected = true
                host.job?.cancel()
                publish(host, AgentConnection.AUTH_FAILED)
                throw actual?.let { AgentOperationPending(it, denied) } ?: denied
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw actual?.let { AgentOperationPending(it, error) } ?: error
            } finally {
                flight?.let(commandsInFlight::remove)
            }
        }
        try {
            request.await()
        } finally {
            request.cancel()
        }
    }

    internal fun reconcileReceipt(binding: String, host: String, row: JSONObject) {
        val journal = operations ?: return
        synchronized(journal) { reconcileReceipt(journal, binding, host, row) }
    }

    private fun reconcileReceipt(journal: AgentOperationJournal, binding: String, host: String, row: JSONObject) {
        val operation = row.getString("operationId")
        val state = row.getString("state")
        val action = row.getString("action")
        try {
            if (state == "retryNotAccepted") {
                journal.noteRetryNotAccepted(binding, operation)
                return
            }
            if (state == "archived" && row.optString("reason") == "operation_window_closed") {
                journal.confirmWindowClosed(binding, operation)
            }
            val todo = journal.todo(binding, operation)
            if (todo != null && (state == "received" || state == "archived")) {
                val target = (if (state == "received") row.optString("target").ifBlank { null } else null)
                    ?: journal.target(binding, operation)
                if (target != null) {
                    journal.rememberTarget(binding, operation, target)
                    row.put("target", target)
                    val outcome = completeTodo(host, target, todo)
                    row.put("associationOutcome", outcome.name)
                    if (outcome in setOf(AgentTodoRecovery.STORAGE_FAILED, AgentTodoRecovery.INVALID)) {
                        row.put("associationPending", true)
                    } else journal.remove(binding, operation)
                    return
                }
                row.put("associationPending", true)
            }
            when {
                state in setOf("unknown", "archived") -> journal.archive(binding, operation)
                state in setOf("observed", "failed", "expired", "rejected") ||
                    state == "received" && !row.isNull("target") ||
                    state == "accepted" && action != "interrupt" -> journal.remove(binding, operation)
            }
        } catch (_: Exception) {
            row.put("associationPending", true)
        }
    }

    override suspend fun tasks(endpointId: String, filters: AgentTaskQuery) =
        query(endpointId, "tasks", filters.parameters())
    override suspend fun task(endpointId: String, id: String) =
        query(endpointId, "tasks/" + AgentProtocol.identity(id))
    override suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery) =
        query(endpointId, "statistics", filters.parameters())
    override suspend fun git(endpointId: String, project: String) = query(endpointId, "projects/" + AgentProtocol.identity(project) + "/git")
    override suspend fun alerts(endpointId: String) = query(endpointId, "alerts")
    private suspend fun collaboration(endpointId: String, action: String, id: String, configure: JSONObject.() -> Unit = {}) =
        query(endpointId, "collaboration", body = JSONObject().put("action", action).put("id", AgentProtocol.identity(id)).apply(configure))

    override suspend fun shareAlert(endpointId: String, id: String) {
        check(collaboration(endpointId, "handleAlert", id).optBoolean("sharedHandled"))
    }

    override suspend fun businessEvents(endpointId: String) = AgentBusinessEvents(query(endpointId, "business-events"))

    override suspend fun sharedTodo(endpointId: String, task: String) =
        AgentSharedTodo(collaboration(endpointId, "readTodo", task))

    override suspend fun saveSharedTodo(endpointId: String, task: String, revision: Long, link: AgentTodoIntent?) =
        AgentSharedTodo(collaboration(endpointId, "saveTodo", task) {
            put("revision", revision)
            val row = link?.json()?.apply { if (link.occurrence == null) put("occurrence", JSONObject.NULL) }
            put("link", row ?: JSONObject.NULL)
        })
    override suspend fun control(endpointId: String) = AgentControlSnapshot(query(endpointId, "control")).also {
        check(it.hostId == configured[endpointId]?.endpoint?.hostId)
    }
    override suspend fun controlTask(endpointId: String, id: String) =
        AgentControlDetail(query(endpointId, "control/tasks/" + AgentProtocol.identity(id)))
    override suspend fun managedObservation(endpointId: String, id: String) =
        AgentControlDetail(query(endpointId, "control/observations/" + AgentProtocol.identity(id)))
    override suspend fun sendControl(endpointId: String, operation: String, command: AgentControlCommand, todo: AgentTodoIntent?) =
        AgentControlReceipt(query(endpointId, "control/commands", body = command.payload(), operation = operation, todo = todo))
    override suspend fun controlPage(endpointId: String, filters: Map<String, String>) =
        AgentControlPage(query(endpointId, "control/tasks", filters))
    override suspend fun controlReceipt(endpointId: String, operation: String) =
        AgentControlReceipt(query(endpointId, "control/receipts/" + AgentProtocol.identity(operation)))
    override suspend fun controlReceipts(endpointId: String): List<AgentControlReceipt> =
        query(endpointId, "control/receipts").getJSONArray("items").objects().map(::AgentControlReceipt)
    override suspend fun controlReceiptPage(endpointId: String, before: String?): AgentReceiptPage {
        val params = mutableMapOf("limit" to "16")
        before?.let { params["before"] = it }
        val row = query(endpointId, "control/receipts", params)
        return AgentReceiptPage(row.getJSONArray("items").objects().map(::AgentControlReceipt),
            row.optString("next").takeUnless { row.isNull("next") || it.isBlank() })
    }

    private fun controlBinding(endpointId: String): Pair<Host, String> {
        val host = configured[endpointId] ?: throw AgentAuth()
        val credential = host.credential?.takeIf { host.synchronizedGrant && !host.rejected } ?: throw AgentAuth()
        check(state.value[endpointId]?.current == true)
        return host to "$endpointId|${credential.hostId}|${credential.clientId}"
    }

    private fun localControlBinding(endpointId: String): String {
        val host = configured[endpointId] ?: throw AgentAuth()
        val credential = host.credential ?: throw AgentAuth()
        return "$endpointId|${credential.hostId}|${credential.clientId}"
    }

    override suspend fun localControlOperations(endpointId: String): List<AgentLocalOperation> = withContext(Dispatchers.IO) {
        val binding = localControlBinding(endpointId)
        val now = state.value[endpointId]?.takeIf { it.current }?.snapshot?.bridgeTime?.estimate(monotonicMillis())
        val journal = operations ?: return@withContext emptyList()
        synchronized(journal) {
            val archived = journal.archived(binding)
            (journal.entries(binding).sorted() + archived.sorted()).distinct().map {
                try {
                    AgentLocalOperation(it, it in archived, journal.todo(binding, it), journal.target(binding, it),
                        journal.disposition(binding, it), windowRemainingMillis = now?.let { time -> commandWindowRemaining(it, time) })
                } catch (_: Exception) {
                    AgentLocalOperation(it, it in archived, null, null, recoveryError = true)
                }
            }
        }
    }

    override suspend fun stopControlRetry(endpointId: String, operation: String): Unit = withContext(Dispatchers.IO) {
        val binding = localControlBinding(endpointId)
        val journal = checkNotNull(operations)
        synchronized(journal) {
            check("$binding|$operation" !in commandsInFlight) { "Control operation is still in flight" }
            journal.stopRetry(binding, AgentProtocol.identity(operation))
        }
    }

    override suspend fun recoverControlTodo(endpointId: String, operation: String, task: String?): AgentTodoRecovery = withContext(Dispatchers.IO) {
        val (host, binding) = controlBinding(endpointId)
        val journal = checkNotNull(operations)
        val intent = journal.todo(binding, operation) ?: return@withContext AgentTodoRecovery.INVALID
        if (task != null) {
            controlTask(endpointId, task)
            if (!validateRecoveryTodo(intent)) return@withContext AgentTodoRecovery.INVALID
        }
        synchronized(journal) {
            check(controlBinding(endpointId).first === host)
            recoverTodo(journal, binding, host.endpoint.hostId, operation, task, intent)
        }
    }

    internal fun recoverTodo(journal: AgentOperationJournal, binding: String, host: String, operation: String,
                             task: String?, intent: AgentTodoIntent): AgentTodoRecovery {
        return try {
            if (journal.todo(binding, operation) != intent) return AgentTodoRecovery.INVALID
            val target = journal.target(binding, operation)
            if (task != null && target != null && target != task) return AgentTodoRecovery.CONFLICT
            val outcome = if (task == null) AgentTodoRecovery.ABANDONED else completeTodo(host, task, intent)
            if (outcome in setOf(AgentTodoRecovery.SAVED, AgentTodoRecovery.ALREADY_LINKED, AgentTodoRecovery.ABANDONED)) {
                journal.abandonTodo(binding, operation)
            }
            outcome
        } catch (_: Exception) {
            AgentTodoRecovery.STORAGE_FAILED
        }
    }
    override suspend fun pendingControl(endpointId: String): Set<String> = withContext(Dispatchers.IO) {
        val host = configured[endpointId] ?: throw AgentAuth()
        val credential = host.credential?.takeIf { host.synchronizedGrant && !host.rejected } ?: throw AgentAuth()
        val binding = "$endpointId|${credential.hostId}|${credential.clientId}"
        operations?.let { it.entries(binding) + it.archived(binding) }.orEmpty()
    }
    override suspend fun detachControlRetry(endpointId: String, operation: String) = withContext(Dispatchers.IO) {
        val host = configured[endpointId] ?: throw AgentAuth()
        val credential = host.credential?.takeIf { host.synchronizedGrant && !host.rejected } ?: throw AgentAuth()
        operations?.detachRetry("$endpointId|${credential.hostId}|${credential.clientId}", AgentProtocol.identity(operation))
        Unit
    }
    override suspend fun controlWorkspace(endpointId: String, workspace: String, diff: Boolean) =
        query(endpointId, "control/workspaces/" + AgentProtocol.identity(workspace), mapOf("diff" to diff.toString()))
    override suspend fun controlAudit(endpointId: String) = query(endpointId, "control/audit")
    override suspend fun acknowledge(endpointId: String, id: String) {
        val result = query(endpointId, "alerts/" + AgentProtocol.identity(id) + "/ack", body = JSONObject())
        check(result.opt("acknowledged") == true)
    }

    @Synchronized
    override fun close() {
        closed = true
        configured.clear()
        retiring.clear()
        scope.cancel()
        state.value = emptyMap()
    }
}

private class AgentCacheException : Exception("Agent cache could not be saved")
