package com.dormpanel.agent.core

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeAgentRepositoryTest {
    @Test
    fun commonContractKeepsTerminalHistoryAndLocalNotificationIndependentOfAck() = runBlocking {
        val root = File(checkNotNull(System.getProperty("agent.repo")))
        val fixture = JSONObject(root.resolve("test-vectors/agent-v1/stream.json").readText())
        val fake = FakeAgentRepository { 1796083200015L }
        val data: AgentDataSource = fake
        val frame = fixture.getJSONArray("frames").getJSONObject(0)
        fake.replace("endpoint", fixture.getJSONObject("snapshot").toString())
        fake.replay("endpoint", frame.toString())
        val first = data.hosts.value.getValue("endpoint").snapshot!!.tasks.values.single()
        assertEquals("Agent task", first.title)
        val rawTask = frame.getJSONObject("task")
        val finished = rawTask.getLong("startedAt") + 10
        val completed = frame.put("seq", 14).put("type", "task.completed").put("active", false).put("delivery", "live")
            .put("alert", JSONObject().put("id", "fixture-alert").put("taskId", first.id)
                .put("kind", "COMPLETED").put("time", finished).put("acknowledged", false))
        completed.getJSONObject("event").put("type", "task.completed")
        rawTask.put("state", "COMPLETED").put("observation", "TERMINAL").put("fresh", false)
            .put("updatedAt", finished).put("endedAt", finished)
        fake.replay("endpoint", completed.toString())
        fake.replay("endpoint", completed.toString())
        assertTrue(data.hosts.value.getValue("endpoint").snapshot!!.tasks.isEmpty())
        assertEquals("COMPLETED", data.task("endpoint", first.id).getString("state"))
        assertEquals(1, data.tasks("endpoint", AgentTaskQuery(state = "COMPLETED", limit = 1))
            .getJSONArray("items").length())
        assertEquals(1, data.statistics("endpoint").getJSONObject("total").getInt("ended"))
        assertEquals(setOf("fixture-alert"), data.hosts.value.getValue("endpoint").snapshot!!.pendingNotifications.keys)
        data.consumeNotification("endpoint", "fixture-alert")
        assertFalse(data.alerts("endpoint").getJSONArray("items").getJSONObject(0).getBoolean("acknowledged"))
        data.acknowledge("endpoint", "fixture-alert")
        assertTrue(data.alerts("endpoint").getJSONArray("items").getJSONObject(0).getBoolean("acknowledged"))
        fake.connection("endpoint", AgentConnection.AUTH_FAILED)
        assertFalse(data.hosts.value.getValue("endpoint").current)
    }
    @Test
    fun terminalProviderAndResultSurviveJsonCacheWithoutReenteringActiveTasks() {
        val root = File(checkNotNull(System.getProperty("agent.repo")))
        val fixture = JSONObject(root.resolve("test-vectors/agent-v1/stream.json").readText())
        val host = "fixture-host"
        val now = 1796083200015L
        val initial = AgentProtocol.snapshot(fixture.getJSONObject("snapshot").put("referenceTime", now), host, received = now)
        val active = AgentProtocol.apply(fixture.getJSONArray("frames").getJSONObject(0), initial, true, now)
        val terminal = fixture.getJSONObject("terminalNotification")
        // A v1 Bridge without the optional alert field can still prove identity through its task frame.
        terminal.getJSONObject("alert").remove("provider")
        val projected = AgentProtocol.apply(terminal, active, true, now)
        val task = projected.recentResults.values.single()
        assertTrue(projected.tasks.isEmpty())
        assertEquals("custom", projected.notificationCandidates(now).single().provider)
        val cache = AgentProtocol.snapshot(JSONObject(projected.json()), host, cached = true)
        assertEquals(task.id, cache.recentResults.values.single().id)
        assertTrue(cache.tasks.isEmpty())
        assertTrue(cache.notificationCandidates(now).isEmpty())
        val synced = AgentProtocol.synchronize(JSONObject().put("referenceTime", now), cache, true, now)
        assertEquals("custom", synced.notificationCandidates(now).single().provider)
    }

}
