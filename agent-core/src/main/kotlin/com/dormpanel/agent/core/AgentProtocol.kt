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
data class AgentRequestKey(val taskId: String, val requestId: String, val kind: String)
data class AgentWaitRequest(val id: String, val kind: String, val ambiguous: Boolean) {
    fun key(taskId: String): AgentRequestKey = AgentRequestKey(taskId, id, kind)
}

internal fun monotonicMillis(): Long = if (System.getProperty("java.vm.name") == "Dalvik") {
    android.os.SystemClock.elapsedRealtime()
} else System.nanoTime() / 1_000_000

data class AgentTimeAnchor(val referenceTime: Long, val receivedMonotonic: Long) {
    internal fun estimate(now: Long): Long = referenceTime + (now - receivedMonotonic).coerceAtLeast(0)
}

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
    val tokensPartial: Boolean,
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
    internal val anchor: AgentTimeAnchor? = null,
) {
    fun details(): JSONObject = JSONObject(raw)
    val managed: Boolean get() = details().optBoolean("managed")
    fun observationAgeMillis(monotonicNow: Long = monotonicMillis()): Long? {
        val observation = observedAt ?: return null
        return anchor?.let { (it.estimate(monotonicNow) - observation).coerceAtLeast(0) }
    }

    fun observedRecently(maxAgeMillis: Long = 120_000, monotonicNow: Long = monotonicMillis()): Boolean =
        fresh && observationAgeMillis(monotonicNow)?.let { it <= maxAgeMillis } == true
}

data class AgentAlert(
    val id: String, val taskId: String, val kind: String, val time: Long,
    val acknowledged: Boolean, val requestId: String? = null, val provider: String? = null,
) {
    val requestKey: AgentRequestKey? get() = requestId?.let { AgentRequestKey(taskId, it, kind) }

    internal fun json(): JSONObject = JSONObject().put("id", id).put("taskId", taskId)
        .put("kind", kind).put("time", time).put("acknowledged", acknowledged).put("requestId", requestId).put("provider", provider)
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
    val notificationDiscards: Long = 0,
    val alertCapacityPressure: Boolean = false,
    val alertCoverageGaps: Int = 0,
    internal val bridgeTime: AgentTimeAnchor? = null,
    val recentResults: Map<String, AgentTask> = emptyMap(),
    val controlRevision: Long = 0,
    val managedQueued: Int? = null,
    val sharedHandled: Set<String> = emptySet(),
) {
    val waitingTasks: List<AgentTask> get() = tasks.values.filter { it.requests.isNotEmpty() || it.wait != null }

    fun notificationCandidates(monotonicNow: Long = monotonicMillis()): List<AgentAlert> =
        bridgeTime?.let { NotificationPolicy.valid(this, it.estimate(monotonicNow)).values.toList() }.orEmpty()

    /** Milliseconds until the next result exits the display window, in Bridge time. */
    fun nextResultExpiry(monotonicNow: Long = monotonicMillis()): Long? {
        val now = bridgeTime?.estimate(monotonicNow) ?: return null
        return recentResults.values.mapNotNull { it.endedAt?.plus(86_400_001L)?.minus(now)?.takeIf { age -> age > 0 } }.minOrNull()
    }

    val recentResultsTimeConfirmed get() = bridgeTime != null

    fun recentResultsForDisplay(monotonicNow: Long = monotonicMillis()): List<AgentTask> {
        val floor = bridgeTime?.estimate(monotonicNow)?.minus(86_400_000) ?: return recentResults.values.toList()
        return recentResults.values.filter { (it.endedAt ?: 0) >= floor }
    }

    internal fun json(): String = JSONObject()
        .put("version", AGENT_VERSION).put("hostId", hostId).put("epoch", epoch).put("cursor", cursor)
        .put("alertsOverflow", alertsOverflow)
        .put("tasks", JSONArray(tasks.values.map { it.details() }))
        .put("hostLabel", hostLabel)
        .put("recentResults", JSONArray(recentResults.values.map { it.details() }))
        .put("alerts", JSONArray(alerts.values.map(AgentAlert::json)))
        .put("pendingNotifications", JSONArray(pendingNotifications.values.map(AgentAlert::json)))
        .put("notificationsOverflow", notificationsOverflow)
        .put("notificationDiscards", notificationDiscards)
        .put("alertCapacityPressure", alertCapacityPressure)
        .put("alertCoverageGaps", alertCoverageGaps)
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

    fun task(value: JSONObject, expectedHost: String, anchor: AgentTimeAnchor? = null): AgentTask = with(value) {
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
            updated, ended, optionalNumber("tokens"), getBoolean("fresh"), optBoolean("tokensPartial"),
            observation, optionalNumber("observedAt"), optionalString("projectId"), label("projectLabel"),
            label("taskTitle"), label("actionLabel"), label("resultSummary"), label("phase"),
            optJSONArray("plan")?.items(16) { AgentStep(it.id("id"), it.id("status"), it.label("title")) },
            optJSONArray("files")?.items(12) { AgentFile(it.id("id"), it.id("access"), it.label("label")) }.orEmpty(),
            optJSONArray("requests")?.items(8) {
                AgentWaitRequest(it.id("requestId"), it.id("kind"), it.getBoolean("ambiguous"))
            }.orEmpty(), optBoolean("requestsOverflow"), toString(), anchor)
    }

    private fun JSONObject.label(key: String): String? = optionalString(key)?.also { require(it.length <= 192) }

    private fun alert(value: JSONObject): AgentAlert = with(value) {
        AgentAlert(id("id"), id("taskId"), getString("kind"), number("time"), getBoolean("acknowledged"), optionalString("requestId"), optionalString("provider")?.let(::identity))
    }

    private fun provider(value: JSONObject): AgentProvider = with(value) {
        val capabilities = getJSONArray("capabilities")
        require(capabilities.length() <= 32)
        AgentProvider(id("id"), id("state"), List(capabilities.length()) { identity(capabilities.getString(it)) })
    }

    fun snapshot(value: JSONObject, expectedHost: String, cached: Boolean = false,
                 received: Long = monotonicMillis()): AgentSnapshot = with(value) {
        version(this)
        val host = id("hostId")
        require(host == expectedHost)
        val anchor = if (cached) null else optionalNumber("referenceTime")?.let { AgentTimeAnchor(it, received) }
        AgentSnapshot(host, id("epoch"), number("cursor"),
            getJSONArray("tasks").items(64) { task(it, host, anchor).also { row -> require(row.endedAt == null) } }
                .unique(AgentTask::id),
            getJSONArray("alerts").items(128, ::alert).unique(AgentAlert::id),
            getJSONArray("providers").items(32, ::provider).unique(AgentProvider::id), optBoolean("alertsOverflow"),
            label("hostLabel"),
            if (cached) optJSONArray("pendingNotifications")?.items(128, ::alert)?.unique(AgentAlert::id).orEmpty()
            else emptyMap(), cached && optBoolean("notificationsOverflow"),
            if (cached) optionalNumber("notificationDiscards") ?: 0 else 0,
            optBoolean("alertCapacityPressure"), optInt("alertCoverageGaps"), anchor,
            optJSONArray("recentResults")?.items(16) { task(it, host).also { row -> require(row.endedAt != null) } }
                ?.unique(AgentTask::id).orEmpty(), managedQueued = if (cached) null else queueCount(),
            sharedHandled = if (cached) emptySet() else sharedHandled())
    }

    internal fun JSONObject.sharedHandled(): Set<String> = optJSONArray("sharedHandled")?.let {
        require(it.length() <= 512)
        List(it.length()) { index -> identity(it.getString(index)) }.toSet()
    }.orEmpty()

    private fun JSONObject.queueCount(): Int? = optionalNumber("managedQueued")?.also { require(it <= 512) }?.toInt()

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

    fun apply(value: JSONObject, state: AgentSnapshot, online: Boolean = false,
              received: Long = monotonicMillis()): AgentSnapshot = with(value) {
        checkFrame(this, state)
        val seq = number("seq")
        if (seq <= state.cursor) return state
        if (seq != state.cursor + 1) throw AgentGap()
        val kind = getString("type")
        val anchor = optionalNumber("referenceTime")?.let { AgentTimeAnchor(it, received) } ?: state.bridgeTime
        var next = state.copy(cursor = seq, alertsOverflow = optBoolean("alertsOverflow", state.alertsOverflow),
            alertCapacityPressure = optBoolean("alertCapacityPressure", state.alertCapacityPressure),
            alertCoverageGaps = optInt("alertCoverageGaps", state.alertCoverageGaps), bridgeTime = anchor)
        var candidate: AgentAlert? = null
        when (kind) {
            in taskEvents -> {
                val event = getJSONObject("event")
                version(event)
                require(event.id("hostId") == state.hostId && event.getString("type") == kind)
                event.id("eventId")
                val row = task(getJSONObject("task"), state.hostId, anchor)
                require(row.id == event.id("taskId"))
                next = next.copy(tasks = if (optBoolean("active", row.observation == AgentObservation.ACTIVE)) next.tasks + (row.id to row)
                    else next.tasks - row.id)
                if (row.endedAt != null) {
                    val from = (anchor?.estimate(received) ?: row.updatedAt) - 86_400_000
                    val results = (next.recentResults + (row.id to row)).values
                        .filter { (it.endedAt ?: 0) >= from }
                        .sortedWith(compareByDescending<AgentTask> { it.endedAt }.thenBy { it.id })
                        .take(16).associateBy { it.id }
                    next = next.copy(recentResults = results)
                }
                if (!isNull("alert")) {
                    val parsed = alert(getJSONObject("alert"))
                    require(parsed.taskId == row.id && (parsed.provider == null || parsed.provider == row.provider))
                    val alert = parsed.copy(provider = row.provider)
                    next = next.copy(alerts = next.alerts + (alert.id to alert))
                    val live = online && optString("delivery") == "live" && event.optString("origin") == "live"
                    if (live && alert.id !in state.alerts) candidate = alert
                }
            }
            "task.observation" -> {
                val row = task(getJSONObject("task"), state.hostId, anchor)
                require(row.endedAt == null && row.id in state.tasks)
                next = next.copy(tasks = next.tasks + (row.id to row))
            }
            "task.removed" -> next = next.copy(tasks = next.tasks - id("taskId"))
            "alert.acknowledged" -> {
                val id = id("alertId")
                val current = next.alerts[id] ?: throw AgentGap()
                next = next.copy(alerts = next.alerts + (id to current.copy(acknowledged = true)))
            }
            "alert.removed" -> next = next.copy(alerts = next.alerts - id("alertId"))
            "host.status" -> {
                if (!isNull("provider")) {
                    val item = provider(getJSONObject("provider"))
                    next = next.copy(providers = next.providers + (item.id to item))
                }
                if (opt("controlChanged") == true) next = next.copy(controlRevision = next.cursor)
                if (has("managedQueued")) next = next.copy(managedQueued = queueCount())
            }
            "session.started", "session.updated", "session.ended", "cursor" -> Unit
            else -> if (opt("optional") != true) throw AgentIncompatible()
        }
        require(next.tasks.size <= 64 && next.alerts.size <= 128 && next.providers.size <= 32)
        NotificationPolicy.update(next, anchor?.estimate(received), candidate)
    }

    fun synchronize(value: JSONObject, state: AgentSnapshot, initial: Boolean,
                    received: Long = monotonicMillis()): AgentSnapshot {
        val ref = value.optionalNumber("referenceTime") ?: return state
        val clock = AgentTimeAnchor(ref, received)
        val tasks = if (initial) state.tasks.mapValues { (_, task) ->
            if (task.anchor == null) task.copy(anchor = clock) else task
        } else state.tasks
        return NotificationPolicy.update(state.copy(tasks = tasks, bridgeTime = clock,
            managedQueued = value.queueCount() ?: state.managedQueued), ref)
    }
}

/** Validate identifiers and decode task rows returned by the history endpoints. */
object AgentHistory {
    fun identity(value: String) = AgentProtocol.identity(value)
    fun task(value: JSONObject, hostId: String) = AgentProtocol.task(value, hostId)
}
