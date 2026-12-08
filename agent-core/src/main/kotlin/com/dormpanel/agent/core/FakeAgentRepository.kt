package com.dormpanel.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** In-process data source for view development. Use Bridge demo for network and persistence tests. */
class FakeAgentRepository : AgentDataSource {
    private val state = MutableStateFlow<Map<String, AgentHostState>>(emptyMap())
    override val hosts = state.asStateFlow()

    @Synchronized
    fun replace(endpointId: String, snapshotJson: String, connection: AgentConnection = AgentConnection.ONLINE) {
        val value = parseAgentJson(snapshotJson, MAX_SNAPSHOT)
        val snapshot = AgentProtocol.snapshot(value, value.getString("hostId"))
        state.value = state.value + (endpointId to AgentHostState(endpointId, snapshot.hostId, connection, snapshot))
    }

    @Synchronized
    fun replay(endpointId: String, frameJson: String) {
        val host = state.value.getValue(endpointId)
        val next = AgentProtocol.apply(parseAgentJson(frameJson, MAX_FRAME), checkNotNull(host.snapshot))
        state.value = state.value + (endpointId to host.copy(snapshot = next))
    }

    private fun snapshot(endpointId: String) = checkNotNull(state.value.getValue(endpointId).snapshot)

    override suspend fun tasks(endpointId: String, filters: AgentTaskQuery): JSONObject {
        val items = snapshot(endpointId).tasks.values.filter { row ->
            (filters.provider == null || row.provider == filters.provider) &&
                (filters.state == null || row.state == filters.state) &&
                (filters.project == null || row.details().optString("projectId") == filters.project) &&
                (filters.start == null || row.startedAt >= filters.start) &&
                (filters.end == null || row.startedAt < filters.end)
        }.take(filters.limit)
        return JSONObject().put("items", JSONArray(items.map { it.details() })).put("next", JSONObject.NULL)
    }

    override suspend fun task(endpointId: String, id: String) = snapshot(endpointId).tasks.getValue(id).details()
    override suspend fun statistics(endpointId: String, filters: AgentStatisticsQuery): JSONObject {
        val active = snapshot(endpointId).tasks.size
        return JSONObject().put("total", JSONObject().put("active", active).put("tokens", JSONObject.NULL))
            .put("groups", JSONArray()).put("partialGroups", true)
    }

    override suspend fun alerts(endpointId: String) = JSONObject().put("items",
        JSONArray(snapshot(endpointId).alerts.values.map {
            JSONObject().put("id", it.id).put("taskId", it.taskId).put("kind", it.kind)
                .put("time", it.time).put("acknowledged", it.acknowledged)
        }))

    @Synchronized
    private fun markRead(endpointId: String, id: String) {
        val host = state.value.getValue(endpointId)
        val snapshot = checkNotNull(host.snapshot)
        val alert = snapshot.alerts.getValue(id).copy(acknowledged = true)
        state.value = state.value + (endpointId to host.copy(snapshot = snapshot.copy(
            alerts = snapshot.alerts + (id to alert),
        )))
    }

    override suspend fun acknowledge(endpointId: String, id: String) = markRead(endpointId, id)
}
