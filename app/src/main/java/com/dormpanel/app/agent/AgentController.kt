package com.dormpanel.app.agent

import android.app.Application
import android.os.SystemClock
import com.dormpanel.agent.core.*
import java.time.LocalTime
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class IslandMode(val label: String) { OFF("关闭"), IMPORTANT("仅重要事件"), ACTIVE("有活动时") }

internal data class AgentHostConfig(
    val endpoint: AgentEndpoint, val name: String, val enabled: Boolean = true,
    val scopes: Set<String> = emptySet(), val muted: Boolean = false,
)

internal data class AgentSettings(
    val ready: Boolean = false, val enabled: Boolean = false,
    val hosts: List<AgentHostConfig> = emptyList(), val island: IslandMode = IslandMode.ACTIVE,
    val kinds: Set<String> = setOf("PERMISSION", "INPUT", "COMPLETED", "FAILED"),
    val popup: Boolean = true, val edge: Boolean = false, val sound: Boolean = false,
    val notification: Boolean = false, val blackoutSound: Boolean = false,
    val quietStart: Int = 23, val quietEnd: Int = 7, val tone: Int = 0, val volume: Int = 0,
    val mutedProviders: Set<String> = emptySet(), val islandSeconds: Int = 12,
    val mergeCompletions: Boolean = true, val leftIsland: Boolean = false,
    val revision: Long = 0,
) {
    fun hostName(host: AgentHostState) =
        hosts.find { it.endpoint.hostId == host.hostId }?.name?.takeIf(String::isNotBlank)
            ?: host.snapshot?.hostLabel ?: "主机 ${host.hostId.take(8)}"

    fun quiet(hour: Int = LocalTime.now().hour) = when {
        quietStart == quietEnd -> false
        quietStart < quietEnd -> hour in quietStart until quietEnd
        else -> hour >= quietStart || hour < quietEnd
    }
}

internal class AgentController(
    application: Application,
    fake: AgentDataSource? = null,
    private val onDisabled: () -> Unit = {},
    private val soundChannel: suspend (AgentSettings, () -> Boolean, () -> Unit) -> Unit = { _, _, _ -> },
    private val notificationChannel: ((AgentDelivery) -> Boolean)? = null,
    private val notify: (AgentDelivery, AgentSettings, Boolean) -> Unit,
) : AutoCloseable {
    private val applicationContext = application.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val credentials = AndroidAgentCredentials(application)
    private val cache = AndroidAgentCache(application)
    private val endpoints = AndroidAgentEndpoints(application)
    internal val operations = AndroidAgentOperations(application)
    private val repository = if (fake == null) AgentRepository(credentials, cache, operations).apply {
        completeTodo = { host, task, intent ->
            checkNotNull(todoActions).restoreLink(host, task, AgentTodoLink(intent.dataset, intent.owner, intent.task, intent.occurrence))
        }
        validateRecoveryTodo = { intent ->
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine { continuation ->
                    val actions = todoActions
                    if (actions == null) continuation.resumeWith(Result.success(false))
                    else actions.validate(AgentTodoLink(intent.dataset, intent.owner, intent.task, intent.occurrence)) { error ->
                        if (continuation.isActive) continuation.resumeWith(Result.success(error == null))
                    }
                }
            }
        }
    } else null
    val source: AgentDataSource = fake ?: checkNotNull(repository)
    var todoActions: AgentTodoActions? = null
    private val preferences = application.getSharedPreferences("agent-x08e-local-v1", 0)
    private val mutableSettings = MutableStateFlow(AgentSettings())
    val settings = mutableSettings.asStateFlow()
    private val configLock = Mutex()
    private val deliveryLock = Mutex()
    private var visualDeadline = 0L
    private var visualQueuedAt = 0L
    private var visualAcknowledged: AgentDelivery? = null
    private var nextPresentation: Job? = null
    private val localOffline = linkedMapOf<String, AgentDelivery>()
    private val excludedUntil = mutableMapOf<String, Long>()
    private val drawRetry = mutableMapOf<String, Long>()
    private val channelRetry = mutableMapOf<String, Long>()
    private val knownUnsent = mutableSetOf<String>()
    private val completing = mutableMapOf<String, Job>()
    private var visualReady = false
    private var completionBatchAt: Long? = null
    private var journalFailed = false
    private val serviceOrder = mutableMapOf<String, Long>()
    private var served = 0L
    private val notifications = AgentNotifications(application)
    private var networkWork: Job? = null
    private val signal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private val mutablePulse = MutableStateFlow(0L)
    private val mutableDelivery = MutableStateFlow<AgentDelivery?>(null)
    val delivery = mutableDelivery.asStateFlow()
    private val mutableIssue = MutableStateFlow<String?>(null)
    val issue = mutableIssue.asStateFlow()
    private val bindingVersions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private var nextBindingVersion = 0L
    val ui = combine(settings, source.hosts, mutablePulse, bindingVersions) { config, hosts, _, bindings ->
        AgentUiState(config, if (config.enabled) hosts.mapValues { (_, host) ->
            if (host.connection == AgentConnection.AUTH_FAILED) host.copy(snapshot = null) else host
        } else emptyMap(), bindings)
    }.stateIn(scope, SharingStarted.WhileSubscribed(0), AgentUiState(AgentSettings(), emptyMap()))
    var blackout = false
        private set
    private val journal = AgentLocalJournal(preferences)
    private val statisticsCache = AgentStatisticsCache(source)
    val statistics = statisticsCache.today.asStateFlow()
    private val statisticsDemand = MutableStateFlow(0)
    private val statisticsWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val statisticsStamp = mutableMapOf<String, Triple<String, Long, Long>>()

    suspend fun watchCardStatistics() {
        statisticsDemand.value++
        try { awaitCancellation() }
        finally { statisticsDemand.value-- }
    }

    private fun validEndpoints(config: AgentSettings = settings.value): Set<String> =
        if (!config.enabled) emptySet() else config.hosts.filter {
            it.enabled && "observe" in it.scopes && source.hosts.value[it.endpoint.endpointId]?.connection != AgentConnection.AUTH_FAILED
        }.mapTo(hashSetOf()) { it.endpoint.endpointId }

    fun currentUi(): AgentUiState = AgentUiState(settings.value,
        if (settings.value.enabled) source.hosts.value.mapValues { (_, host) ->
            if (host.connection == AgentConnection.AUTH_FAILED) host.copy(snapshot = null) else host
        } else emptyMap(), bindingVersions.value)

    private fun reconcileStatistics() {
        val valid = validEndpoints()
        val prior = bindingVersions.value
        bindingVersions.value = valid.associateWith { prior[it] ?: ++nextBindingVersion }
        val zone = java.time.ZoneId.systemDefault().id
        statisticsCache.reconcile(valid, zone, statisticsPeriodStart(AgentStatisticsQuery(zone = zone), java.time.Instant.now()))
        statisticsStamp.keys.retainAll(valid.filter { source.hosts.value[it]?.current == true }.toSet())
    }

    private suspend fun refreshCardStatistics() = coroutineScope {
        val jobs = mutableMapOf<String, Job>()
        val attempts = mutableMapOf<String, Long>()
        while (isActive) {
            reconcileStatistics()
            val zone = java.time.ZoneId.systemDefault().id
            val query = AgentStatisticsQuery(zone = zone)
            val start = statisticsPeriodStart(query, java.time.Instant.now()) ?: continue
            val now = SystemClock.elapsedRealtime()
            val hosts = source.hosts.value
            jobs.entries.toList().filter { (id, job) -> !job.isActive || hosts[id]?.current != true }.forEach {
                jobs.remove(it.key)?.cancel()
            }
            val active = hosts.filterValues { it.current && it.snapshot != null }
            statisticsStamp.keys.retainAll(active.keys)
            var wakeIn = 30_000L
            for ((id, host) in active) {
                if (id !in validEndpoints() || id in jobs) continue
                val snapshot = checkNotNull(host.snapshot)
                val stamp = Triple(zone, start, snapshot.cursor)
                if (statisticsStamp[id] == stamp) continue
                val remaining = (attempts[id]?.plus(20_000L) ?: 0) - now
                if (remaining > 0) {
                    wakeIn = minOf(wakeIn, remaining)
                    continue
                }
                attempts[id] = now
                jobs[id] = launch {
                    try {
                        val result = statisticsCache.load(id, query, automatic = true)
                        if (!result.cached && result.fetchedAt >= now) statisticsStamp[id] = stamp
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                    } finally {
                        statisticsWake.trySend(Unit)
                    }
                }
            }
            withTimeoutOrNull(wakeIn) { statisticsWake.receive() }
        }
    }
    private val loaded = scope.async {
        try {
            val config = withContext(Dispatchers.IO) { readSettings() }
            apply(config)
            withContext(Dispatchers.IO) {
                val paired = config.hosts.map { it.endpoint.endpointId }.toSet()
                val credentialIds = credentials.endpointIds()
                (credentialIds - paired).forEach(::erase)
                val legacy = runCatching { paired.mapNotNull { id ->
                    credentials.read(id)?.let { "$id|${it.hostId}|${it.clientId}" }
                }.toSet() }.getOrNull()
                cache.pruneOrphans(paired, legacy)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            mutableIssue.value = "AI 配置读取或旧绑定清理失败"
        }
    }

    init {
        scope.launch {
            combine(settings, source.hosts) { _, _ -> Unit }.collect {
                reconcileStatistics()
                statisticsWake.trySend(Unit)
            }
        }
        scope.launch {
            combine(settings, mutableVisible, statisticsDemand) { rules, visible, demand -> rules.enabled && visible && demand > 0 }
                .distinctUntilChanged().collectLatest { if (it) refreshCardStatistics() }
        }
        scope.launch {
            combine(mutableVisible, settings) { visible, config -> visible && config.enabled }
                .distinctUntilChanged().collectLatest { visible ->
                    if (!visible) return@collectLatest
                    source.hosts.collectLatest { hosts ->
                        while (true) {
                            val snapshots = hosts.values.mapNotNull { it.snapshot }
                            val active = hosts.values.filter { it.current }.flatMap { it.snapshot?.tasks?.values.orEmpty() }
                                .filter { it.observedRecently() }
                            mutablePulse.value = SystemClock.elapsedRealtime()
                            val next = (active.mapNotNull { it.observationAgeMillis()?.let { age -> (120_001L - age).coerceIn(1L, 15_000L) } } +
                                snapshots.mapNotNull { it.nextResultExpiry() }).minOrNull()
                            if (next == null) awaitCancellation()
                            delay(next)
                        }
                    }
                }
        }
    }

    fun visibility(visible: Boolean, dark: Boolean, canDraw: Boolean = visible && !dark) {
        visualReady = canDraw
        blackout = dark
        mutableVisible.value = visible && !dark
        if (!canDraw) clearPresentation()
        signal.trySend(Unit)
    }

    private fun apply(next: AgentSettings) {
        val previous = settings.value
        val running = next.hosts.filter { next.enabled && it.enabled && "observe" in it.scopes }
        previous.hosts.filter { old -> running.none { it.endpoint.endpointId == old.endpoint.endpointId } }
            .forEach { repository?.disable(it.endpoint.endpointId) }
        mutableSettings.value = next
        reconcileStatistics()
        running.filter { host -> !previous.enabled || previous.hosts.none {
            it.enabled && "observe" in it.scopes && it.endpoint == host.endpoint
        } }.forEach { repository?.enable(it.endpoint) }
        if (next.enabled && networkWork == null) networkWork = scope.launch { runReminders() }
        if (!next.enabled) {
            networkWork?.cancel()
            networkWork = null
            clearPresentation()
            nextPresentation?.cancel()
            excludedUntil.clear()
            drawRetry.clear()
            channelRetry.clear()
            completing.values.toList().forEach { it.cancel() }
            localOffline.clear()
            serviceOrder.clear()
            journalFailed = false
            notifications.reconcile(emptyMap(), emptyMap(), false)
            onDisabled()
        }
        signal.trySend(Unit)
    }

    private suspend fun commit(next: AgentSettings) {
        val saved = next.copy(revision = settings.value.revision + 1)
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { writeSettings(saved) }
            val retired = source.hosts.value.values.filter { host ->
                !saved.enabled || saved.hosts.none { it.enabled && it.endpoint.endpointId == host.endpointId }
            }
            apply(saved)
            if (retired.isNotEmpty()) {
                try {
                    deliveryLock.withLock {
                        val claims = retired.flatMap { host ->
                            host.snapshot?.pendingNotifications?.keys.orEmpty().map { host.hostId to it }
                        }
                        val protected = source.hosts.value.values.flatMap { host ->
                            host.snapshot?.pendingNotifications?.keys.orEmpty().map { journal.key(host.hostId, it) }
                        }.toSet()
                        journal.suppress(claims, protected)
                        retired.forEach { host ->
                            host.snapshot?.pendingNotifications?.keys.orEmpty().forEach { knownUnsent.remove(host.endpointId + "|" + it) }
                        }
                    }
                } catch (_: Exception) { mutableIssue.value = "停用已保存，候选消除记录写入失败" }
            }
        }
    }

    suspend fun configure(expectedRevision: Long? = null, transform: (AgentSettings) -> AgentSettings) {
        loaded.await()
        configLock.withLock {
            val old = settings.value
            require(old.ready && (expectedRevision == null || old.revision == expectedRevision)) { "AI 配置已变化" }
            commit(transform(old))
        }
    }

    suspend fun saveHost(hostId: String?, name: String, address: String, fingerprint: String,
                         sourceId: String, code: String, expectedRevision: Long? = null) {
        loaded.await()
        configLock.withLock {
            val current = settings.value
            require(current.ready && (expectedRevision == null || current.revision == expectedRevision) && address.length <= 250 && name.length <= 48 && name.none(Char::isISOControl))
            val old = current.hosts.find { it.endpoint.hostId == hostId }
            require(hostId == null || old != null)
            require(old != null || current.hosts.size < 8)
            require(current.hosts.none { it != old && it.endpoint.hostId == sourceId })
            require(old == null || sourceId == old.endpoint.hostId || code.isNotBlank())
            val newSlot = old == null || code.isNotBlank()
            val endpoint = AgentEndpoint(if (newSlot) UUID.randomUUID().toString() else checkNotNull(old).endpoint.endpointId,
                address, fingerprint.lowercase(), sourceId)
            require(old == null || newSlot || endpoint.hub == old.endpoint.hub) { "切换直连与 Hub 需要重新配对" }
            val grant = if (code.isNotBlank()) AgentPairing.pair(endpoint, code, "DormPanel-X08E") else null
            if (grant == null && old != null && old.endpoint != endpoint && "observe" in old.scopes) {
                AgentPairing.verifyHost(endpoint)
            }
            val host = AgentHostConfig(endpoint, name, old?.enabled ?: true, grant?.scopes ?: old?.scopes.orEmpty(), old?.muted ?: false)
            withContext(NonCancellable) {
                if (grant != null) withContext(Dispatchers.IO) { credentials.write(endpoint.endpointId, grant) }
                try {
                    commit(current.copy(hosts = if (old == null) current.hosts + host else current.hosts.map { if (it == old) host else it }))
                } catch (error: Exception) {
                    if (grant != null) withContext(Dispatchers.IO) { erase(endpoint.endpointId) }
                    throw error
                }
                if (old != null && newSlot) cleanup(old)
            }
        }
    }

    suspend fun removeHost(hostId: String, expectedRevision: Long? = null) {
        loaded.await()
        configLock.withLock {
            val current = settings.value
            require(current.ready && (expectedRevision == null || current.revision == expectedRevision))
            val old = current.hosts.first { it.endpoint.hostId == hostId }
            withContext(NonCancellable) {
                commit(current.copy(hosts = current.hosts - old))
                cleanup(old)
            }
        }
    }

    private suspend fun cleanup(host: AgentHostConfig) {
        repository?.disableAndJoin(host.endpoint.endpointId)
        try { withContext(Dispatchers.IO) {
            erase(host.endpoint.endpointId)
            pruneCaches(settings.value.hosts.map { it.endpoint.endpointId }.toSet())
        } }
        catch (_: Exception) { mutableIssue.value = "已解除连接，旧凭据或缓存清理失败。重启后会重试。" }
    }

    private fun pruneCaches(paired: Set<String>) {
        val legacy = runCatching { paired.mapNotNull { id ->
            credentials.read(id)?.let { "$id|${it.hostId}|${it.clientId}" }
        }.toSet() }.getOrNull()
        cache.pruneOrphans(paired, legacy)
    }

    private fun erase(endpointId: String) {
        val credential = runCatching { credentials.read(endpointId) }.getOrNull()
        credential?.let { cache.remove("$endpointId|${it.hostId}|${it.clientId}") }
        cache.removeEndpoint(endpointId)
        // Re-pairing creates a new route. Keep evidence for operations whose
        // original Bridge identity may already have produced effects.
        credential?.let {
            val binding = "$endpointId|${it.hostId}|${it.clientId}"
            if (operations.entries(binding).isEmpty() && operations.archived(binding).isEmpty()) {
                operations.removeEndpoint(endpointId)
            }
        }
        credentials.write(endpointId, null)
    }

    suspend fun notificationBinding(endpoint: String, host: String): Boolean {
        loaded.await()
        return settings.value.enabled && source.hosts.value[endpoint]?.connection != AgentConnection.AUTH_FAILED && settings.value.hosts.any {
            it.endpoint.endpointId == endpoint && it.endpoint.hostId == host && it.enabled && "observe" in it.scopes
        }
    }

    suspend fun test(host: AgentHostConfig) {
        check(settings.value.hosts.any { it.endpoint == host.endpoint })
        AgentPairing.verifyHost(host.endpoint)
    }

    fun reconnect(host: AgentHostConfig) {
        val config = settings.value
        if (!config.enabled || !host.enabled || host !in config.hosts || "observe" !in host.scopes) return
        repository?.disable(host.endpoint.endpointId)
        repository?.enable(host.endpoint)
    }

    suspend fun acknowledge(endpoint: String, alert: String) {
        require(settings.value.enabled && settings.value.hosts.any {
            it.endpoint.endpointId == endpoint && it.enabled && "acknowledge" in it.scopes
        })
        source.acknowledge(endpoint, alert)
    }

    suspend fun queryStatistics(endpoint: String, query: AgentStatisticsQuery): AgentStats {
        reconcileStatistics()
        return statisticsCache.load(endpoint, query)
    }
    suspend fun archive(ref: AgentTaskRef, value: Boolean) = journal.archive(ref, value)
    fun archived(ref: AgentTaskRef) = journal.archived(ref)
    suspend fun dismiss(delivery: AgentDelivery) {
        delivery.members.forEach { journal.dismiss(it) }
        if (mutableDelivery.value == delivery) clearPresentation()
        signal.trySend(Unit)
    }
    fun dismissed(host: String, alert: String) = journal.dismissed(host, alert)

    private suspend fun runReminders(): Unit = coroutineScope {
        launch { source.hosts.collect { signal.trySend(Unit) } }
        launch { source.updates.collect { signal.trySend(Unit) } }
        launch { watchConnections() }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                signal.trySend(Unit)
                statisticsWake.trySend(Unit)
            }
        }
        val context = applicationContext
        androidx.core.content.ContextCompat.registerReceiver(context, receiver, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_TIME_TICK)
            addAction(android.content.Intent.ACTION_TIME_CHANGED)
            addAction(android.content.Intent.ACTION_TIMEZONE_CHANGED)
            addAction(android.content.Intent.ACTION_DATE_CHANGED)
        }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            for (ignored in signal) pump(this)
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    fun isVisualPresented(item: AgentDelivery) = mutableDelivery.value == item && visualDeadline > 0

    fun canDraw(item: AgentDelivery) = visualReady && mutableDelivery.value == item &&
        item.members.all { allowed(it, settings.value) && (visualDeadline > 0 || eligible(it)) }

    fun framePresented(item: AgentDelivery) {
        if (canDraw(item)) {
            visualAcknowledged = item
            signal.trySend(Unit)
        }
    }

    private fun clearPresentation() {
        mutableDelivery.value = null
        visualAcknowledged = null
        visualDeadline = 0
        visualQueuedAt = 0
    }

    private fun bindingValid(item: AgentDelivery): Boolean {
        val rules = settings.value
        val host = source.hosts.value[item.endpoint] ?: return false
        return rules.enabled && host.hostId == item.host && host.connection != AgentConnection.AUTH_FAILED &&
            (repository == null || rules.hosts.any { it.endpoint.endpointId == item.endpoint && it.enabled && "observe" in it.scopes })
    }

    private fun eligible(item: AgentDelivery): Boolean = bindingValid(item) && if (item.kind == "OFFLINE") {
        localOffline[item.endpoint] == item && source.hosts.value[item.endpoint]?.current == false
    } else source.hosts.value[item.endpoint]?.notificationCandidates()?.any { it.id == item.id } == true

    private fun allowed(item: AgentDelivery, rules: AgentSettings): Boolean =
        !rules.quiet() && !journal.dismissed(item.host, item.id) && item.kind in rules.kinds && (item.provider?.let { it !in rules.mutedProviders }
            ?: (rules.mutedProviders.isEmpty() || item.kind == "OFFLINE")) &&
            rules.hosts.none { it.endpoint.endpointId == item.endpoint && it.muted }

    private fun wakeAt(delayMillis: Long) {
        nextPresentation?.cancel()
        nextPresentation = scope.launch {
            delay(delayMillis.coerceAtLeast(1))
            signal.trySend(Unit)
        }
    }

    private fun pump(owner: CoroutineScope) {
        val rules = settings.value
        val hosts = source.hosts.value
        val bindings = rules.hosts.filter { rules.enabled && it.enabled && "observe" in it.scopes }
            .associate { it.endpoint.endpointId to it.endpoint.hostId }
        notifications.reconcile(bindings, hosts, rules.enabled && rules.notification && !rules.quiet() && !blackout)
        val now = SystemClock.elapsedRealtime()
        val queue = hosts.values.flatMap { host ->
            host.notificationCandidates().map { alert ->
                AgentDelivery(host.hostId, host.endpointId, alert.id, AgentTaskRef(host.hostId, alert.taskId), alert.kind,
                    rules.hostName(host), alert.provider ?: host.snapshot?.tasks?.get(alert.taskId)?.provider, alert.time)
            }
        } + localOffline.values
        serviceOrder.keys.retainAll(hosts.keys)
        val activeKeys = queue.mapTo(hashSetOf()) { it.key }
        val recoverable = hosts.values.flatMap { host -> host.snapshot?.pendingNotifications?.keys.orEmpty()
            .map { host.endpointId + "|" + it } }.toSet()
        val configured = rules.hosts.mapTo(hashSetOf()) { it.endpoint.endpointId }
        knownUnsent.removeAll { key ->
            val endpoint = key.substringBefore('|')
            key !in recoverable && key !in activeKeys && (endpoint in hosts || endpoint !in configured)
        }
        excludedUntil.keys.retainAll(activeKeys)
        channelRetry.entries.removeAll { (key, expiry) -> key !in activeKeys || expiry <= now }
        drawRetry.entries.removeAll { (key, expiry) -> key !in activeKeys || expiry <= now }
        completing.entries.toList().filter { it.key !in activeKeys }.forEach { (_, job) -> job.cancel() }
        val protected = hosts.values.flatMap { host -> host.snapshot?.pendingNotifications?.keys.orEmpty()
            .map { journal.key(host.hostId, it) } }.toSet()
        val ready = queue.filter { eligible(it) && it.key !in completing && (excludedUntil[it.key] ?: 0) <= now }
        val already = ready.filter { it.key !in knownUnsent && journal.claimed(it) }
        val suppressed = ready.filterNot { it in already }.filter {
            !allowed(it, rules) || (blackout && !(rules.sound && rules.blackoutSound)) ||
                (!rules.popup && !rules.edge && !rules.notification && !rules.sound)
        }
        (already + suppressed).forEach { settle(owner, it, protected, effects = false) }
        val pending = ready.filterNot { it in already || it in suppressed }
        val onScreen = mutableDelivery.value
        if (onScreen != null) {
            if (visualDeadline == 0L) {
                if (onScreen.members.any { !eligible(it) || !allowed(it, rules) } || !visualReady) clearPresentation()
                else if (visualAcknowledged == onScreen) {
                    visualDeadline = now + rules.islandSeconds * 1_000
                    onScreen.members.forEachIndexed { index, item ->
                        settle(owner, item, protected, effects = true, visual = true, quietGroup = index != 0)
                    }
                    onScreen.members.map { it.endpoint }.distinct().forEach { serviceOrder[it] = ++served }
                } else if (now - visualQueuedAt > 2_000) {
                    onScreen.members.forEach { drawRetry[it.key] = now + 3_000 }
                    clearPresentation()
                }
            } else if (now >= visualDeadline || onScreen.members.any {
                    !bindingValid(it) || !allowed(it, rules) ||
                        it.kind in setOf("PERMISSION", "INPUT") && hosts[it.endpoint]?.current == true &&
                        hosts[it.endpoint]?.snapshot?.activeRequest(it.id) != true
                }) clearPresentation()
        }
        val fresh = pending.filter { it.key !in completing && it.key !in drawRetry }
        val visual = rules.popup || rules.edge
        if (mutableDelivery.value == null && visual && visualReady && fresh.isNotEmpty()) {
            val sorted = fresh.sortedWith(compareBy<AgentDelivery> { it.priority }
                .thenBy { serviceOrder[it.endpoint] ?: 0L }.thenBy { it.time }.thenBy { it.key })
            val first = sorted.first()
            if (first.kind == "COMPLETED" && rules.mergeCompletions) {
                val batchAt = completionBatchAt ?: now.also { completionBatchAt = it }
                if (now >= batchAt + 850) {
                    completionBatchAt = null
                    val group = sorted.filter { it.kind == "COMPLETED" }.take(8)
                    visualQueuedAt = now
                    mutableDelivery.value = first.copy(group = group.takeIf { it.size > 1 }.orEmpty())
                }
            } else {
                completionBatchAt = null
                visualQueuedAt = now
                mutableDelivery.value = first
            }
        }
        if (!visual || !visualReady) {
            // Popup/edge-only notices remain authoritative until a window can draw them.
            if ((!blackout && rules.notification && notifications.canPost()) || (rules.sound && (!blackout || rules.blackoutSound))) {
                fresh.filter { it.key !in channelRetry }.forEach { settle(owner, it, protected, effects = true) }
            }
        }
        if (fresh.none { it.kind == "COMPLETED" }) completionBatchAt = null
        val deadline = listOfNotNull(visualDeadline.takeIf { it > now },
            completionBatchAt?.plus(850)?.takeIf { it > now }, excludedUntil.values.filter { it > now }.minOrNull(),
            drawRetry.values.minOrNull(), channelRetry.values.minOrNull(),
            (now + 1_000).takeIf { mutableDelivery.value != null || fresh.isNotEmpty() }).minOrNull()
        if (deadline != null) wakeAt(deadline - now) else nextPresentation?.cancel()
        updateDeliveryIssue()
    }

    private fun settle(owner: CoroutineScope, item: AgentDelivery, protected: Set<String>, effects: Boolean, visual: Boolean = false, quietGroup: Boolean = false) {
        if (item.key in completing) return
        val job = owner.launch(start = CoroutineStart.LAZY) {
            var reserved = false
            var delivered = visual || !effects
            fun permitted() = eligible(item) && allowed(item, settings.value)
            try {
                if (!eligible(item)) return@launch
                val first = deliveryLock.withLock {
                    if (!eligible(item)) return@withLock false
                    try {
                        withContext(NonCancellable) {
                            if (item.key in knownUnsent) {
                                journal.releaseUnsent(item)
                                knownUnsent.remove(item.key)
                            }
                            journal.claim(item, protected).also { reserved = it; journalFailed = false }
                        }
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        journalFailed = true
                        throw failure
                    }
                }
                if (!eligible(item)) return@launch
                val rules = settings.value
                if (first && effects && allowed(item, rules)) {
                    if (rules.notification && !blackout) {
                        delivered = (notificationChannel?.invoke(item) ?: notifications.post(item)) || delivered
                    }
                    fun soundAllowed() = permitted() && settings.value.sound && (!blackout || settings.value.blackoutSound)
                    if (!quietGroup && soundAllowed()) {
                        withTimeoutOrNull(2_500) {
                            soundChannel(rules, ::soundAllowed) { delivered = true }
                        }
                    }
                    if (delivered) notify(item, if (quietGroup) rules.copy(sound = false) else rules, blackout)
                }
                if (first && !delivered && permitted()) {
                    channelRetry[item.key] = SystemClock.elapsedRealtime() + 5_000
                    return@launch
                }
                if (!eligible(item)) return@launch
                if (!permitted()) delivered = true // Explicit policy suppression.
                if (item.kind == "OFFLINE") localOffline.remove(item.endpoint, item)
                else source.consumeNotification(item.endpoint, item.id)
                excludedUntil.remove(item.key)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (eligible(item)) excludedUntil[item.key] = SystemClock.elapsedRealtime() + 30_000
            } finally {
                if (reserved && !delivered) {
                    withContext(NonCancellable) {
                        try { deliveryLock.withLock { journal.releaseUnsent(item) } }
                        catch (_: Exception) {
                            knownUnsent.add(item.key)
                            excludedUntil[item.key] = SystemClock.elapsedRealtime() + 30_000
                            journalFailed = true
                        }
                    }
                }
                completing.remove(item.key)
                signal.trySend(Unit)
            }
        }
        completing[item.key] = job
        job.start()
    }

    private fun updateDeliveryIssue() {
        val previous = mutableIssue.value
        if (previous == null || previous.startsWith("AI 提醒")) mutableIssue.value = when {
            journalFailed -> "AI 提醒去重记录无法写入"
            excludedUntil.isNotEmpty() -> "AI 提醒局部提交失败（${excludedUntil.size} 项等待重试）"
            else -> null
        }
    }

    private suspend fun watchConnections() = coroutineScope {
        val jobs = mutableMapOf<String, Job>()
        combine(source.hosts, settings) { hosts, config ->
            hosts.values.filter { host -> "OFFLINE" in config.kinds && host.lastSynchronizedAt != null &&
                !host.current && config.hosts.any { it.endpoint.endpointId == host.endpointId && !it.muted } }
                .associateBy { it.endpointId }
        }.collect { candidates ->
            (jobs.keys - candidates.keys).forEach { id -> jobs.remove(id)?.cancel(); localOffline.remove(id) }
            (candidates.keys - jobs.keys).forEach { id ->
                val host = candidates.getValue(id)
                jobs[id] = launch {
                    delay(45_000)
                    localOffline[id] = AgentDelivery(host.hostId, id, "offline-" + UUID.randomUUID(), null, "OFFLINE",
                        settings.value.hostName(host), time = System.currentTimeMillis())
                    signal.trySend(Unit)
                }
            }
        }
    }

    private fun strings(value: JSONArray?) = value?.let { list -> List(list.length(), list::getString).toSet() }.orEmpty()
    private fun readSettings(): AgentSettings {
        val value = JSONObject(endpoints.metadata())
        val defaults = AgentSettings()
        val hosts = endpoints.read().map { endpoint ->
            val data = value.optJSONObject(endpoint.endpointId) ?: JSONObject()
            val grant = runCatching { credentials.read(endpoint.endpointId) }.getOrNull()
            AgentHostConfig(endpoint, data.optString("name"), data.optBoolean("enabled", true),
                grant?.takeIf { it.hostId == endpoint.hostId }?.scopes.orEmpty(), data.optBoolean("muted"))
        }
        require(hosts.distinctBy { it.endpoint.hostId }.size == hosts.size)
        return AgentSettings(ready = true, enabled = value.optBoolean("enabled"), hosts = hosts,
            island = IslandMode.entries.getOrElse(value.optInt("island", 2)) { IslandMode.ACTIVE },
            kinds = value.optJSONArray("kinds")?.let(::strings) ?: defaults.kinds,
            popup = value.optBoolean("popup", true), edge = value.optBoolean("edge"), sound = value.optBoolean("sound"),
            notification = value.optBoolean("notification"), blackoutSound = value.optBoolean("blackoutSound"),
            quietStart = value.optInt("quietStart", 23), quietEnd = value.optInt("quietEnd", 7),
            tone = value.optInt("tone"), volume = value.optInt("volume"), mutedProviders = strings(value.optJSONArray("mutedProviders")),
            islandSeconds = value.optInt("islandSeconds", 12), mergeCompletions = value.optBoolean("mergeCompletions", true),
            leftIsland = value.optBoolean("leftIsland"), revision = value.optLong("revision"))
    }

    private fun writeSettings(value: AgentSettings) {
        val data = JSONObject().put("enabled", value.enabled).put("revision", value.revision)
            .put("island", value.island.ordinal).put("kinds", JSONArray(value.kinds.toList())).put("popup", value.popup)
            .put("edge", value.edge).put("sound", value.sound).put("notification", value.notification)
            .put("blackoutSound", value.blackoutSound).put("quietStart", value.quietStart).put("quietEnd", value.quietEnd)
            .put("tone", value.tone).put("volume", value.volume).put("mutedProviders", JSONArray(value.mutedProviders.toList()))
            .put("islandSeconds", value.islandSeconds).put("mergeCompletions", value.mergeCompletions)
            .put("leftIsland", value.leftIsland)
        value.hosts.forEach {
            data.put(it.endpoint.endpointId, JSONObject().put("name", it.name).put("enabled", it.enabled).put("muted", it.muted))
        }
        endpoints.write(value.hosts.map { it.endpoint }, data.toString())
    }

    override fun close() {
        scope.cancel()
        repository?.close()
    }
}

internal class AgentUiState(
    val settings: AgentSettings, val hosts: Map<String, AgentHostState>, val bindings: Map<String, Long> = emptyMap(),
) {
    val tasks by lazy(LazyThreadSafetyMode.NONE) { agentTasks(hosts, settings) }
    val results by lazy(LazyThreadSafetyMode.NONE) {
        hosts.values.flatMap { host ->
            val pending = host.notificationCandidates().mapTo(hashSetOf()) { it.taskId }
            host.snapshot?.recentResultsForDisplay().orEmpty().map {
                AgentTaskUi(it, host, settings.hostName(host), it.id in pending)
            }
        }.sortedWith(compareBy<AgentTaskUi> { it.priority }.thenByDescending { it.task.endedAt })
    }
}

internal data class AgentDelivery(
    val host: String, val endpoint: String, val id: String, val task: AgentTaskRef?, val kind: String, val hostName: String,
    val provider: String? = null, val time: Long = 0L, val group: List<AgentDelivery> = emptyList(),
) {
    val key get() = "$endpoint|$id"
    val members get() = group.ifEmpty { listOf(this) }
    val priority get() = when (kind) {
        "PERMISSION", "INPUT" -> 0
        "FAILED" -> 1
        "OFFLINE" -> 2
        else -> 3
    }
}
