package com.dormpanel.agent.core

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.time.DayOfWeek
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Isolated UI source using the same snapshot, frame and notification projection as a Bridge connection. */
class FakeAgentRepository(
    private val elapsed: () -> Long = ::monotonicMillis,
    private val now: () -> Long = System::currentTimeMillis,
) : AgentDataSource {
    private val state = MutableStateFlow<Map<String, AgentHostState>>(emptyMap())
    override val hosts = state.asStateFlow()
    private val notices = MutableSharedFlow<AgentNotice>(extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val updates = notices.asSharedFlow()
    private val history = mutableMapOf<String, LinkedHashMap<String, AgentTask>>()

    @Synchronized
    fun replace(endpointId: String, snapshotJson: String, connection: AgentConnection = AgentConnection.ONLINE) {
        val value = parseAgentJson(snapshotJson, MAX_SNAPSHOT)
        if (value.isNull("referenceTime")) value.put("referenceTime", now())
        val snapshot = AgentProtocol.snapshot(value, value.getString("hostId"), received = elapsed())
        val previous = state.value[endpointId]
        if (previous?.hostId != snapshot.hostId) history.remove(endpointId)
        val next = NotificationPolicy.reconcile(snapshot, previous?.snapshot?.takeIf { it.hostId == snapshot.hostId })
        history.getOrPut(endpointId, ::linkedMapOf).putAll(snapshot.tasks)
        state.value = state.value + (endpointId to AgentHostState(endpointId, snapshot.hostId, connection, next))
    }

    @Synchronized
    fun connection(endpointId: String, status: AgentConnection) {
        val host = state.value.getValue(endpointId)
        state.value = state.value + (endpointId to host.copy(connection = status))
    }

    fun replay(endpointId: String, frameJson: String) = replayBatch(endpointId, listOf(frameJson))

    @Synchronized
    fun replayBatch(endpointId: String, frames: List<String>) {
        require(frames.size in 1..32)
        val host = state.value.getValue(endpointId)
        var next = checkNotNull(host.snapshot)
        var online = host.current
        val applied = mutableListOf<AgentNotice>()
        val records = LinkedHashMap(history.getValue(endpointId))
        for (frameJson in frames) {
            val frame = parseAgentJson(frameJson, MAX_FRAME)
            val received = elapsed()
            if (frame.getString("type") == "ready") {
                AgentProtocol.ready(frame, next, online)
                next = AgentProtocol.synchronize(frame, next, !online, received)
                online = true
                continue
            }
            val previous = next
            next = AgentProtocol.apply(frame, previous, online, received)
            if (next === previous) continue
            frame.optJSONObject("task")?.let {
                val task = AgentProtocol.task(it, host.hostId, next.bridgeTime)
                records[task.id] = task
            }
            if (frame.getString("type") == "task.removed") {
                val id = frame.getString("taskId")
                records[id]?.let {
                    records[id] = AgentProtocol.task(it.details().put("fresh", false).put("observation", "STALE"), host.hostId)
                }
            }
            val candidate = frame.optJSONObject("alert")?.optString("id")
            applied += AgentNotice(endpointId, host.hostId, next.cursor, candidate,
                candidate != null && candidate in next.pendingNotifications && candidate !in previous.pendingNotifications)
        }
        while (records.size > 2048) records.remove(records.keys.first())
        history[endpointId] = records
        val committed = host.copy(snapshot = next, connection = if (online) AgentConnection.ONLINE else host.connection)
        state.value = state.value + (endpointId to committed)
        NotificationPolicy.committedNotices(applied, committed, elapsed()).forEach(notices::tryEmit)
    }

    private fun snapshot(endpointId: String) = checkNotNull(state.value.getValue(endpointId).snapshot)

    @Synchronized
    private fun rows(endpointId: String): List<AgentTask> = history.getValue(endpointId).values.toList()

    override suspend fun tasks(endpointId: String, filters: AgentTaskQuery): JSONObject {
        require(filters.limit in 1..50)
        val end = filters.end ?: now() + 1
        val start = filters.start ?: end - 30L * 86_400_000
        require(end - start in 1..366L * 86_400_000)
        val before = filters.before?.split(':', limit = 2)
        if (before != null) require(before.size == 2)
        val page = rows(endpointId).asSequence().filter { row ->
            (filters.provider == null || row.provider == filters.provider) &&
                (filters.state == null || row.state == filters.state) &&
                (filters.project == null || row.projectId == filters.project) &&
                row.startedAt in start until end && (before == null ||
                row.startedAt < before[0].toLong() ||
                row.startedAt == before[0].toLong() && row.id < before[1])
        }.sortedWith(compareByDescending<AgentTask> { it.startedAt }.thenByDescending { it.id })
            .take(filters.limit + 1).toList()
        val visible = page.take(filters.limit)
        val next = if (page.size > filters.limit) visible.last().let { "${it.startedAt}:${it.id}" } else JSONObject.NULL
        return JSONObject().put("items", JSONArray(visible.map { it.details() })).put("next", next)
    }

    override suspend fun task(endpointId: String, id: String) = rows(endpointId).first { it.id == id }.details()

    override suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery): JSONObject {
        val current = now()
        val zone = ZoneId.of(filters.zone)
        val today = Instant.ofEpochMilli(current).atZone(zone).toLocalDate()
        val start = when (filters.period) {
            "today" -> today
            "week" -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            "month" -> today.withDayOfMonth(1)
            "range" -> null
            else -> throw IllegalArgumentException("Invalid period")
        }?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: requireNotNull(filters.start)
        val end = if (filters.period == "range") requireNotNull(filters.end) else current + 1
        require(end - start in 1..366L * 86_400_000)
        val observedTime = elapsed()
        val active = snapshot(endpointId).tasks.values.filter { it.observedRecently(monotonicNow = observedTime) }
            .map { it.id }.toSet()
        val tasks = rows(endpointId).filter { it.startedAt in start until end }
        fun aggregate(source: List<AgentTask>): JSONObject {
            val closed = source.filter { it.endedAt != null }
            val observed = source.count { it.id in active }
            val tokens = source.mapNotNull(AgentTask::tokens)
            val wait = source.mapNotNull { it.details().optLong("waitingMs", -1).takeIf { value -> value >= 0 } }
            val tools = source.mapNotNull { it.details().optLong("toolCalls", -1).takeIf { value -> value >= 0 } }
            fun metric(values: List<Long>): Any = if (values.isEmpty()) JSONObject.NULL else values.sum()
            return JSONObject().put("executions", source.size).put("ended", closed.size)
                .put("failed", source.count { it.state == "FAILED" }).put("cancelled", source.count { it.state == "CANCELLED" })
                .put("active", observed).put("observedActive", observed).put("unknownOutcome", source.size - closed.size - observed)
                .put("executionMs", metric(closed.map { checkNotNull(it.endedAt) - it.startedAt }))
                .put("executionSamples", closed.size).put("tokens", metric(tokens)).put("tokenSamples", tokens.size)
                .put("partialTokenSamples", source.count { it.tokensPartial })
                .put("waitingMs", metric(wait)).put("waitingSamples", wait.size)
                .put("toolCalls", metric(tools)).put("toolSamples", tools.size)
        }
        val groups = tasks.groupBy { it.provider to it.projectId }.entries
            .sortedWith(compareByDescending<Map.Entry<Pair<String, String?>, List<AgentTask>>> { it.value.size }
                .thenBy { it.key.first }.thenBy { it.key.second })
        return JSONObject().put("start", start).put("end", end).put("zone", filters.zone).put("period", filters.period)
            .put("total", aggregate(tasks)).put("partialGroups", groups.size > 100)
            .put("groups", JSONArray(groups.take(100).map {
                aggregate(it.value).put("provider", it.key.first).put("project", it.key.second ?: JSONObject.NULL)
            }))
    }

    override suspend fun alerts(endpointId: String) = JSONObject().put("items", JSONArray(
        snapshot(endpointId).alerts.values.sortedWith(compareBy(AgentAlert::time, AgentAlert::id)).map(AgentAlert::json),
    ))

    @Synchronized
    private fun change(endpointId: String, transform: (AgentSnapshot) -> AgentSnapshot) {
        val host = state.value.getValue(endpointId)
        state.value = state.value + (endpointId to host.copy(snapshot = transform(checkNotNull(host.snapshot))))
    }

    override suspend fun acknowledge(endpointId: String, id: String) = change(endpointId) {
        val alert = it.alerts.getValue(id).copy(acknowledged = true)
        it.copy(alerts = it.alerts + (id to alert))
    }

    override suspend fun consumeNotification(endpointId: String, id: String) = change(endpointId) {
        NotificationPolicy.consume(it, id, it.bridgeTime?.estimate(elapsed()))
    }
}
