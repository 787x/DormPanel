package com.dormpanel.agent.core

import org.json.JSONArray
import org.json.JSONObject

const val AGENT_VERSION = 1
internal const val MAX_SNAPSHOT = 2 * 1024 * 1024
internal const val MAX_FRAME = 64 * 1024
internal const val MAX_SEQUENCE = 9_007_199_254_740_991L
private val identityPattern = Regex("[a-zA-Z0-9_.:-]{1,128}")
private val terminal = setOf("COMPLETED", "FAILED", "CANCELLED")
private val states = terminal + setOf("IDLE", "THINKING", "WORKING", "WAITING_USER", "UNKNOWN")
private val taskEvents = setOf(
    "task.started", "task.updated", "task.completed", "task.failed", "task.cancelled",
    "tool.started", "tool.completed", "plan.updated", "usage.updated",
    "approval.requested", "approval.resolved",
)

class AgentIncompatible : Exception("Unsupported agent protocol")
internal class AgentGap : Exception("Agent stream requires synchronization")
internal class AgentAuth : Exception("Agent authorization failed")

enum class AgentObservation { ACTIVE, STALE, HISTORICAL, TERMINAL }
data class AgentStep(val id: String, val status: String, val title: String?)
data class AgentFile(val id: String, val access: String, val label: String?)
data class AgentWaitRequest(val id: String, val kind: String, val ambiguous: Boolean)

data class AgentTask(
    val id: String,
    val hostId: String,
    val provider: String,
    val sessionId: String,
    val turnId: String,
    val state: String,
    val wait: String?,
    val origin: String,
    val confidence: String,
    val verification: String,
    val startedAt: Long,
    val updatedAt: Long,
    val endedAt: Long?,
    val tokens: Long?,
    val fresh: Boolean,
    val observation: AgentObservation,
    val observedAt: Long?,
    val projectId: String?,
    val projectLabel: String?,
    val title: String?,
    val actionLabel: String?,
    val resultSummary: String?,
    val phase: String?,
    val plan: List<AgentStep>?,
    val files: List<AgentFile>,
    val requests: List<AgentWaitRequest>,
    val requestsOverflow: Boolean,
    private val raw: String,
) {
    fun details(): JSONObject = JSONObject(raw)
    fun observedRecently(now: Long, maxAgeMillis: Long): Boolean =
        (observedAt ?: updatedAt).let { fresh && it <= now && now - it <= maxAgeMillis }
}

data class AgentAlert(
    val id: String, val taskId: String, val kind: String, val time: Long,
    val acknowledged: Boolean, val requestId: String? = null,
) {
    internal fun json(): JSONObject = JSONObject().put("id", id).put("taskId", taskId)
        .put("kind", kind).put("time", time).put("acknowledged", acknowledged).put("requestId", requestId)
}
data class AgentProvider(val id: String, val state: String, val capabilities: List<String>)

data class AgentSnapshot(
    val hostId: String,
    val epoch: String,
    val cursor: Long,
    val tasks: Map<String, AgentTask>,
    val alerts: Map<String, AgentAlert>,
    val providers: Map<String, AgentProvider>,
    val alertsOverflow: Boolean = false,
    val hostLabel: String? = null,
    val pendingNotifications: Map<String, AgentAlert> = emptyMap(),
    val notificationsOverflow: Boolean = false,
) {
    internal fun json(): String = JSONObject()
        .put("version", AGENT_VERSION).put("hostId", hostId).put("epoch", epoch).put("cursor", cursor)
        .put("alertsOverflow", alertsOverflow)
        .put("tasks", JSONArray(tasks.values.map { it.details() }))
        .put("hostLabel", hostLabel)
        .put("alerts", JSONArray(alerts.values.map(AgentAlert::json)))
        .put("pendingNotifications", JSONArray(pendingNotifications.values.map(AgentAlert::json)))
        .put("notificationsOverflow", notificationsOverflow)
        .put("providers", JSONArray(providers.values.map {
            JSONObject().put("id", it.id).put("state", it.state).put("capabilities", JSONArray(it.capabilities))
        })).toString()
}

internal object AgentProtocol {
    fun identity(value: String): String = value.also { require(identityPattern.matches(it)) }
    fun JSONObject.id(key: String): String = identity(get(key) as? String ?: throw IllegalArgumentException("Invalid identity"))
    fun JSONObject.number(key: String): Long {
        val value = get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it in 0..MAX_SEQUENCE) }
    }
    fun version(value: JSONObject) {
        if (value.number("version") != AGENT_VERSION.toLong()) throw AgentIncompatible()
    }

    private fun JSONObject.optionalNumber(key: String): Long? = if (isNull(key)) null else number(key)
    private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)
    private fun <T> JSONArray.items(limit: Int, transform: (JSONObject) -> T): List<T> {
        require(length() <= limit)
        return List(length()) { transform(getJSONObject(it)) }
    }
    private fun <T> List<T>.unique(id: (T) -> String): Map<String, T> =
        associateBy(id).also { require(it.size == size) }

    fun task(value: JSONObject, expectedHost: String): AgentTask = with(value) {
        val host = id("hostId")
        require(host == expectedHost)
        val state = getString("state")
        require(state in states)
        val started = number("startedAt")
        val updated = number("updatedAt")
        val ended = optionalNumber("endedAt")
        require(updated >= started && (ended != null) == (state in terminal))
        require(ended == null || ended in started..updated)
        val wait = optionalString("wait")
        require(wait == null || (wait in setOf("INPUT", "PERMISSION") && state == "WAITING_USER"))
        val observation = optionalString("observation")?.let(AgentObservation::valueOf)
            ?: if (ended != null) AgentObservation.TERMINAL else AgentObservation.ACTIVE
        require((observation == AgentObservation.TERMINAL) == (ended != null))
        AgentTask(id("taskId"), host, id("provider"), id("sessionId"), id("turnId"), state, wait,
            getString("origin"), getString("confidence"), getString("verification"), started,
            updated, ended, optionalNumber("tokens"), getBoolean("fresh"),
            observation, optionalNumber("observedAt"), optionalString("projectId"), label("projectLabel"),
            label("taskTitle"), label("actionLabel"), label("resultSummary"), label("phase"),
            optJSONArray("plan")?.items(16) { AgentStep(it.id("id"), it.id("status"), it.label("title")) },
            optJSONArray("files")?.items(12) { AgentFile(it.id("id"), it.id("access"), it.label("label")) }.orEmpty(),
            optJSONArray("requests")?.items(8) {
                AgentWaitRequest(it.id("requestId"), it.id("kind"), it.getBoolean("ambiguous"))
            }.orEmpty(), optBoolean("requestsOverflow"), toString())
    }

    private fun JSONObject.label(key: String): String? = optionalString(key)?.also { require(it.length <= 192) }

    private fun alert(value: JSONObject): AgentAlert = with(value) {
        AgentAlert(id("id"), id("taskId"), getString("kind"), number("time"), getBoolean("acknowledged"), optionalString("requestId"))
    }

    private fun provider(value: JSONObject): AgentProvider = with(value) {
        val capabilities = getJSONArray("capabilities")
        require(capabilities.length() <= 32)
        AgentProvider(id("id"), id("state"), List(capabilities.length()) { identity(capabilities.getString(it)) })
    }

    fun snapshot(value: JSONObject, expectedHost: String, cached: Boolean = false): AgentSnapshot = with(value) {
        version(this)
        val host = id("hostId")
        require(host == expectedHost)
        AgentSnapshot(host, id("epoch"), number("cursor"),
            getJSONArray("tasks").items(64) { task(it, host).also { row -> require(row.observation == AgentObservation.ACTIVE) } }
                .unique(AgentTask::id),
            getJSONArray("alerts").items(128, ::alert).unique(AgentAlert::id),
            getJSONArray("providers").items(32, ::provider).unique(AgentProvider::id), optBoolean("alertsOverflow"),
            label("hostLabel"),
            if (cached) optJSONArray("pendingNotifications")?.items(128, ::alert)?.unique(AgentAlert::id).orEmpty()
            else emptyMap(), cached && optBoolean("notificationsOverflow"))
    }

    fun checkFrame(value: JSONObject, state: AgentSnapshot) {
        version(value)
        if (value.getString("type") == "reset") throw AgentGap()
        if (value.id("epoch") != state.epoch || value.id("hostId") != state.hostId) throw AgentGap()
    }

    fun ready(value: JSONObject, state: AgentSnapshot, online: Boolean) {
        checkFrame(value, state)
        if (!value.has("initial")) throw AgentIncompatible()
        if (value.getString("type") != "ready" || value.number("cursor") != state.cursor ||
            value.getBoolean("initial") == online
        ) throw AgentGap()
    }

    fun apply(value: JSONObject, state: AgentSnapshot, online: Boolean = false): AgentSnapshot = with(value) {
        checkFrame(this, state)
        val seq = number("seq")
        if (seq <= state.cursor) return state
        if (seq != state.cursor + 1) throw AgentGap()
        val kind = getString("type")
        var next = state.copy(cursor = seq, alertsOverflow = optBoolean("alertsOverflow", state.alertsOverflow))
        when (kind) {
            in taskEvents -> {
                val event = getJSONObject("event")
                version(event)
                require(event.id("hostId") == state.hostId && event.getString("type") == kind)
                event.id("eventId")
                val row = task(getJSONObject("task"), state.hostId)
                require(row.id == event.id("taskId"))
                next = next.copy(tasks = if (optBoolean("active", row.observation == AgentObservation.ACTIVE)) next.tasks + (row.id to row)
                    else next.tasks - row.id)
                if (!isNull("alert")) {
                    val alert = alert(getJSONObject("alert"))
                    require(alert.taskId == row.id)
                    next = next.copy(alerts = next.alerts + (alert.id to alert))
                    val live = online && optString("delivery") == "live" && event.optString("origin") == "live"
                    if (live && alert.id !in next.pendingNotifications && alert.id !in state.alerts) {
                        next = if (next.pendingNotifications.size < 128) {
                            next.copy(pendingNotifications = next.pendingNotifications + (alert.id to alert))
                        } else next.copy(notificationsOverflow = true)
                    }
                }
            }
            "task.removed" -> next = next.copy(tasks = next.tasks - id("taskId"))
            "alert.acknowledged" -> {
                val id = id("alertId")
                val current = next.alerts[id] ?: throw AgentGap()
                next = next.copy(alerts = next.alerts + (id to current.copy(acknowledged = true)))
            }
            "alert.removed" -> next = next.copy(alerts = next.alerts - id("alertId"))
            "host.status" -> if (!isNull("provider")) {
                val item = provider(getJSONObject("provider"))
                next = next.copy(providers = next.providers + (item.id to item))
            }
            "session.started", "session.updated", "session.ended", "cursor" -> Unit
            else -> if (opt("optional") != true) throw AgentIncompatible()
        }
        require(next.tasks.size <= 64 && next.alerts.size <= 128 && next.providers.size <= 32)
        next
    }
}
