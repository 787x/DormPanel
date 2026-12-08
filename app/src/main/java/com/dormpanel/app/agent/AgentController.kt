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
    private val notify: (AgentDelivery, AgentSettings, Boolean) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val credentials = AndroidAgentCredentials(application)
    private val cache = AndroidAgentCache(application)
    private val endpoints = AndroidAgentEndpoints(application)
    private val repository = if (fake == null) AgentRepository(credentials, cache) else null
    val source: AgentDataSource = fake ?: checkNotNull(repository)
    private val preferences = application.getSharedPreferences("agent-x08e-local-v1", 0)
    private val mutableSettings = MutableStateFlow(AgentSettings())
    val settings = mutableSettings.asStateFlow()
    private val configLock = Mutex()
    private val deliveryLock = Mutex()
    private var hideDelivery: Job? = null
    private var networkWork: Job? = null
    private val signal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private val mutablePulse = MutableStateFlow(0L)
    private val mutableDelivery = MutableStateFlow<AgentDelivery?>(null)
    val delivery = mutableDelivery.asStateFlow()
    private val mutableIssue = MutableStateFlow<String?>(null)
    val issue = mutableIssue.asStateFlow()
    val ui = combine(settings, source.hosts, mutablePulse) { config, hosts, _ ->
        AgentUiState(config, if (config.enabled) hosts else emptyMap())
    }.stateIn(scope, SharingStarted.WhileSubscribed(0), AgentUiState(AgentSettings(), emptyMap()))
    var blackout = false
        private set
    private val journal = AgentLocalJournal(preferences)
    private val statisticsCache = AgentStatisticsCache(source)
    val statistics = statisticsCache.today
    private val loaded = scope.async {
        try {
            val config = withContext(Dispatchers.IO) { readSettings() }
            apply(config)
            withContext(Dispatchers.IO) {
                (credentials.endpointIds() - config.hosts.map { it.endpoint.endpointId }.toSet()).forEach(::erase)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            mutableIssue.value = "AI 配置读取或旧绑定清理失败"
        }
    }

    init {
        scope.launch {
            combine(mutableVisible, settings) { visible, config -> visible && config.enabled }
                .distinctUntilChanged().collectLatest { visible ->
                    if (!visible) return@collectLatest
                    // Refresh only at an observation expiry boundary or for visible elapsed times.
                    while (true) {
                        val tasks = source.hosts.value.values.filter { it.current }
                            .flatMap { it.snapshot?.tasks?.values.orEmpty() }.filter { it.observedRecently() }
                        mutablePulse.value = SystemClock.elapsedRealtime()
                        if (tasks.isEmpty()) {
                            source.hosts.first { hosts -> hosts.values.any { host ->
                                host.current && host.snapshot?.tasks?.values?.any { it.observedRecently() } == true
                            } }
                        } else delay(tasks.minOf { (120_001L - (it.observationAgeMillis() ?: 0)).coerceIn(1L, 15_000L) })
                    }
                }
        }
    }

    fun visibility(visible: Boolean, dark: Boolean) {
        blackout = dark
        mutableVisible.value = visible && !dark
        if (!visible || dark) mutableDelivery.value = null
        signal.trySend(Unit)
    }

    private fun apply(next: AgentSettings) {
        val previous = settings.value
        val running = next.hosts.filter { next.enabled && it.enabled && "observe" in it.scopes }
        previous.hosts.filter { old -> running.none { it.endpoint.endpointId == old.endpoint.endpointId } }
            .forEach { repository?.disable(it.endpoint.endpointId) }
        mutableSettings.value = next
        running.filter { host -> !previous.enabled || previous.hosts.none {
            it.enabled && "observe" in it.scopes && it.endpoint == host.endpoint
        } }.forEach { repository?.enable(it.endpoint) }
        if (next.enabled && networkWork == null) networkWork = scope.launch { runReminders() }
        if (!next.enabled) {
            networkWork?.cancel()
            networkWork = null
            mutableDelivery.value = null
            hideDelivery?.cancel()
            statisticsCache.clear()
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
                        journal.suppress(retired.flatMap { host ->
                            host.snapshot?.pendingNotifications?.keys.orEmpty().map { host.hostId to it }
                        })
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
        try { withContext(Dispatchers.IO) { erase(host.endpoint.endpointId) } }
        catch (_: Exception) { mutableIssue.value = "已解除连接，旧凭据或缓存清理失败。重启后会重试。" }
    }

    private fun erase(endpointId: String) {
        val credential = runCatching { credentials.read(endpointId) }.getOrNull()
        credential?.let { cache.remove("$endpointId|${it.hostId}|${it.clientId}") }
        credentials.write(endpointId, null)
    }

    suspend fun test(host: AgentHostConfig) = AgentPairing.verifyHost(host.endpoint)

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

    suspend fun queryStatistics(endpoint: String, query: AgentStatisticsQuery) = statisticsCache.load(endpoint, query)
    suspend fun archive(ref: AgentTaskRef, value: Boolean) = journal.archive(ref, value)
    fun archived(ref: AgentTaskRef) = journal.archived(ref)
    suspend fun dismiss(delivery: AgentDelivery) {
        journal.dismiss(delivery)
        if (mutableDelivery.value == delivery) mutableDelivery.value = null
    }
    fun dismissed(host: String, alert: String) = journal.dismissed(host, alert)

    private suspend fun runReminders(): Unit = coroutineScope {
        launch { source.hosts.collect { signal.trySend(Unit) } }
        launch { source.updates.collect { signal.trySend(Unit) } }
        launch { watchConnections() }
        for (ignored in signal) {
            for (host in source.hosts.value.values) {
                for (alert in host.notificationCandidates()) process(host, alert)
            }
        }
    }

    private suspend fun watchConnections() = coroutineScope {
        val jobs = mutableMapOf<String, Job>()
        val informed = mutableSetOf<String>()
        combine(source.hosts, settings) { hosts, config ->
            hosts.values.filter { host -> "OFFLINE" in config.kinds && host.lastSynchronizedAt != null &&
                !host.current && config.hosts.any { it.endpoint.endpointId == host.endpointId && !it.muted } }
                .associateBy { it.endpointId }
        }.collect { candidates ->
            (jobs.keys - candidates.keys).forEach { jobs.remove(it)?.cancel(); informed.remove(it) }
            (candidates.keys - jobs.keys).forEach { id ->
                val host = candidates.getValue(id)
                jobs[id] = launch {
                    delay(45_000)
                    val rules = settings.value
                    if (informed.add(id) && rules.enabled && "OFFLINE" in rules.kinds &&
                        source.hosts.value[id]?.current == false && !rules.quiet()) {
                        present(AgentDelivery(host.hostId, id, "offline", null, "OFFLINE", rules.hostName(host)), rules)
                    }
                }
            }
        }
    }

    private suspend fun process(host: AgentHostState, alert: AgentAlert) {
        val key = AgentDelivery(host.hostId, host.endpointId, alert.id, AgentTaskRef(host.hostId, alert.taskId),
            alert.kind, settings.value.hostName(host))
        fun eligible() = settings.value.enabled && source.hosts.value[host.endpointId]
            ?.takeIf { it.hostId == host.hostId }?.notificationCandidates()?.any { it == alert } == true
        if (!eligible()) return
        try {
            val first = deliveryLock.withLock { journal.claim(key) }
            if (!eligible()) return
            val rules = settings.value
            val provider = source.hosts.value[host.endpointId]?.snapshot?.tasks?.get(alert.taskId)?.provider
            if (first && !rules.quiet() && alert.kind in rules.kinds && provider !in rules.mutedProviders &&
                rules.hosts.none { it.endpoint.endpointId == host.endpointId && it.muted }) {
                present(key, rules)
            }
            source.consumeNotification(host.endpointId, alert.id)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            mutableIssue.value = "AI 提醒记录或候选提交失败"
            delay(30_000)
            signal.trySend(Unit)
        }
    }

    private var lastCompletion = 0L
    private fun present(item: AgentDelivery, rules: AgentSettings) {
        val now = SystemClock.elapsedRealtime()
        val grouped = item.kind == "COMPLETED" && rules.mergeCompletions && lastCompletion != 0L && now - lastCompletion < 8_000
        if (item.kind == "COMPLETED" && !grouped) lastCompletion = now
        if (!grouped && mutableVisible.value && !blackout) {
            mutableDelivery.value = item
            hideDelivery?.cancel()
            hideDelivery = scope.launch {
                delay(rules.islandSeconds * 1_000L)
                if (mutableDelivery.value == item) mutableDelivery.value = null
            }
        }
        notify(item, if (grouped) rules.copy(sound = false, edge = false) else rules, blackout)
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

internal class AgentUiState(val settings: AgentSettings, val hosts: Map<String, AgentHostState>) {
    val tasks by lazy(LazyThreadSafetyMode.NONE) { agentTasks(hosts, settings) }
}

internal data class AgentDelivery(
    val host: String, val endpoint: String, val id: String, val task: AgentTaskRef?, val kind: String, val hostName: String,
)
