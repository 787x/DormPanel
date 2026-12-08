package com.dormpanel.app.agent

import com.dormpanel.agent.core.AgentConnection
import com.dormpanel.agent.core.AgentHistory
import com.dormpanel.agent.core.AgentHostState
import com.dormpanel.agent.core.FakeAgentRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentProjectionTest {
    @Test
    fun onlyRecentObservationFromCurrentHostConfirmsWaiting() {
        val remote = 1_850_000_000_000L
        val task = task("host-a")
        val source = FakeAgentRepository(now = { remote })
        val snapshot = JSONObject().put("version", 1).put("hostId", "host-a").put("epoch", "epoch")
            .put("cursor", 0).put("referenceTime", remote)
            .put("tasks", JSONArray(listOf(task.put("observedAt", remote - 119_000))))
            .put("alerts", JSONArray()).put("providers", JSONArray())
        source.replace("endpoint", snapshot.toString())
        val online = source.hosts.value.getValue("endpoint")
        val confirmed = agentTasks(source.hosts.value, AgentSettings()).single()
        assertTrue(confirmed.waiting)
        assertEquals(0, confirmed.priority)
        assertEquals("多个待处理请求", confirmed.compactStatus)
        assertTrue("权限" in confirmed.status && "输入" in confirmed.status)
        assertEquals(2, confirmed.task.requests.map { it.key(confirmed.task.id) }.distinct().size)
        assertTrue(confirmed.task.requestsOverflow)
        assertNull(confirmed.task.tokens)
        assertNull(confirmed.task.plan)
        val offline = AgentTaskUi(confirmed.task, online.copy(connection = AgentConnection.OFFLINE), "主机")
        assertFalse(offline.waiting)
        assertTrue(offline.status.startsWith("最后已知"))
        snapshot.getJSONArray("tasks").getJSONObject(0).put("observedAt", remote - 120_001)
        source.replace("endpoint", snapshot.toString())
        val stale = agentTasks(source.hosts.value, AgentSettings()).single()
        assertFalse(stale.active)
        assertTrue(stale.compactStatus.endsWith("陈旧"))
        assertTrue(stale.status.startsWith("最后已知"))
    }

    @Test
    fun identicalNamesAndTaskIdsRemainScopedAndBackupsRejectSecrets() {
        val first = AgentHistory.task(task("host-a"), "host-a")
        val second = AgentHistory.task(task("host-b"), "host-b")
        val a = AgentTaskUi(first, AgentHostState("a", "host-a", AgentConnection.AUTH_FAILED), "共用名称")
        val b = AgentTaskUi(second, AgentHostState("b", "host-b", AgentConnection.TLS_FAILED), "共用名称")
        assertNotEquals(a.ref, b.ref)
        assertTrue(AgentFilter(host = "host-a", project = "shared-project").matches(first))
        assertFalse(AgentFilter(host = "host-a", project = "shared-project").matches(second))
        assertNotEquals(a.host?.connection?.title(), b.host?.connection?.title())
        assertTrue(runCatching { AgentCardConfig.decode(JSONObject().put("token", "credential")) }.isFailure)
        assertTrue(runCatching { AgentCardConfig.decode(JSONObject().put("project", "shared-project")) }.isFailure)
    }

    private fun task(host: String): JSONObject = JSONObject()
        .put("taskId", "same-task").put("hostId", host).put("provider", "codex")
        .put("sessionId", "same-session").put("turnId", "turn-a").put("state", "WAITING_USER")
        .put("wait", "PERMISSION").put("origin", "live").put("confidence", "reported").put("verification", "UNKNOWN")
        .put("startedAt", 1_849_999_800_000L).put("updatedAt", 1_850_000_000_000L)
        .put("observation", "ACTIVE").put("fresh", true).put("projectId", "shared-project")
        .put("requestsOverflow", true).put("requests", JSONArray(listOf("PERMISSION", "INPUT").map {
            JSONObject().put("requestId", "same-native-id").put("kind", it).put("ambiguous", false)
        }))
    @Test
    fun todayCachePeriodChangesAtLocalMidnightAndAcrossZones() {
        val before = java.time.Instant.parse("2026-12-08T15:59:59Z")
        val after = before.plusSeconds(2)
        val shanghai = com.dormpanel.agent.core.AgentStatisticsQuery(zone = "Asia/Shanghai")
        val utc = com.dormpanel.agent.core.AgentStatisticsQuery(zone = "UTC")
        assertNotEquals(statisticsPeriodStart(shanghai, before), statisticsPeriodStart(shanghai, after))
        assertEquals(statisticsPeriodStart(utc, before), statisticsPeriodStart(utc, after))
        assertNotEquals(statisticsPeriodStart(shanghai, after), statisticsPeriodStart(utc, after))
    }

}
