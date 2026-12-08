package com.dormpanel.agent.core

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRequestReviewTest {
    private val fixture = JSONObject(File(checkNotNull(System.getProperty("agent.repo")))
        .resolve("test-vectors/agent-v1/stream.json").readText())
    private val epochMillis = 1796083200000L

    @Test
    fun fakeBatchPublishesOnlyCandidatesStillEligibleWithCompleteRequestIdentity() = runBlocking {
        val fake = FakeAgentRepository(elapsed = { 10_000 }, now = { epochMillis + 100 })
        fake.replace("host", fixture.getJSONObject("snapshot").toString())
        fake.replay("host", fixture.getJSONArray("frames").getJSONObject(0).toString())
        val vector = fixture.getJSONObject("requestIdentity")
        val permission = vector.getString("permissionAlertId")
        val input = vector.getString("inputAlertId")
        val frames = vector.getJSONArray("frames")
        val observed = async(start = CoroutineStart.UNDISPATCHED) { fake.updates.take(3).toList() }
        fake.replayBatch("host", List(frames.length()) { frames.getJSONObject(it).toString() })
        val notices = withTimeout(2_000) { observed.await() }
        val state = fake.hosts.value.getValue("host")
        assertEquals(setOf(permission, input), state.snapshot!!.alerts.keys)
        assertEquals(listOf(input), state.notificationCandidates(10_000).map(AgentAlert::id))
        assertFalse(notices.single { it.alertId == permission }.newLiveAlert)
        assertTrue(notices.single { it.alertId == input }.newLiveAlert)
        assertEquals(AgentRequestKey(state.snapshot.tasks.values.single().id, "call-A", "INPUT"),
            state.notificationCandidates(10_000).single().requestKey)
        fake.consumeNotification("host", input)
        assertFalse(fake.hosts.value.getValue("host").snapshot!!.alerts.getValue(input).acknowledged)
    }

    @Test
    fun replacedAndRemovedCandidatesLoseCommitEligibility() {
        val bridge = AgentProtocol.snapshot(fixture.getJSONObject("snapshot"), "fixture-host", received = 10_000)
            .copy(bridgeTime = AgentTimeAnchor(epochMillis, 10_000))
        var next = bridge
        fun append(id: Int) {
            val alert = AgentAlert("alert-$id", "task", "COMPLETED", epochMillis + id, false)
            next = NotificationPolicy.update(next.copy(alerts = next.alerts + (alert.id to alert)), epochMillis + id, alert)
        }
        for (i in 0..96) append(i)
        assertFalse(next.pendingNotifications.containsKey("alert-0"))
        val deleted = JSONObject().put("version", 1).put("hostId", bridge.hostId).put("epoch", bridge.epoch)
            .put("seq", bridge.cursor + 1).put("type", "alert.removed").put("alertId", "alert-96")
        next = AgentProtocol.apply(deleted, next, true, 10_000)
        val updated = NotificationPolicy.committedNotices(
            listOf("alert-0", "alert-96", "alert-1").map { AgentNotice("endpoint", next.hostId, next.cursor, it, true) },
            AgentHostState("endpoint", next.hostId, AgentConnection.ONLINE, next), 10_000,
        )
        assertEquals(listOf("alert-1"), updated.filter { it.newLiveAlert }.map { it.alertId })
    }

    @Test
    fun fakeAgeAndActivityUseAnInjectedMonotonicClock() = runBlocking {
        var elapsed = 10_000L
        var wall = epochMillis + 100
        val fake = FakeAgentRepository(elapsed = { elapsed }, now = { wall })
        val old = fixture.getJSONArray("frames").getJSONObject(0).getJSONObject("task")
        val supplied = fixture.getJSONObject("snapshot").put("tasks", JSONArray().put(old))
        fake.replace("host", supplied.toString())
        fun one() = fake.hosts.value.getValue("host").snapshot!!.tasks.values.single()
        suspend fun active() = fake.statistics("host", AgentStatisticsQuery(period = "range", start = epochMillis - 1,
            end = epochMillis + 5_000)).getJSONObject("total").getInt("active")
        assertEquals(1, active())
        assertEquals(100L, one().observationAgeMillis(elapsed))
        wall += 300_000
        assertEquals(1, active())
        elapsed += 120_000
        fake.connection("host", AgentConnection.OFFLINE)
        assertEquals(0, active())
        assertFalse(one().observedRecently(monotonicNow = elapsed))
        old.put("observation", "STALE").put("fresh", false)
        fake.replace("host", supplied.toString())
        assertEquals(0, active())
        old.put("observation", "ACTIVE").put("fresh", true).put("observedAt", wall)
        fake.replace("host", supplied.toString())
        assertEquals(1, active())
    }
}
