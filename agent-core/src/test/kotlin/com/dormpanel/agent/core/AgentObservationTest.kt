package com.dormpanel.agent.core

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentObservationTest {
    private val fixture = JSONObject(File(checkNotNull(System.getProperty("agent.repo")))
        .resolve("test-vectors/agent-v1/stream.json").readText())

    @Test
    fun bridgeAgeUsesItsOwnReferenceAndLocalMonotonicProgress() {
        val wall = 1_796_083_200_000L
        for (skew in listOf(-300_000L, 300_000L)) {
            val task = JSONObject(fixture.getJSONArray("frames").getJSONObject(0).getJSONObject("task").toString())
                .put("observedAt", wall + skew - 3_000)
            val snapshot = fixture.getJSONObject("snapshot")
                .put("tasks", JSONArray().put(task)).put("referenceTime", wall + skew)
            val received = AgentProtocol.snapshot(snapshot, "fixture-host", received = 10_000)
            val row = received.tasks.values.single()
            assertEquals(3_000L, row.observationAgeMillis(10_000))
            assertTrue(row.observedRecently(monotonicNow = 10_000))
            assertFalse(row.observedRecently(monotonicNow = 130_000))
            snapshot.put("referenceTime", wall + skew - 500_000)
            assertEquals(3_000L, row.observationAgeMillis(10_000))
            assertNull(AgentProtocol.snapshot(snapshot, "fixture-host", cached = true)
                .tasks.values.single().observationAgeMillis(10_000))
            task.put("observation", "STALE").put("fresh", false)
            val stale = AgentProtocol.snapshot(snapshot, "fixture-host", received = 10_000)
            assertFalse(stale.tasks.values.single().observedRecently(monotonicNow = 10_000))
        }
    }

    @Test
    fun candidatesHavePriorityTimeLimitsAndRecoverablePressure() {
        val now = 1_796_083_200_000L
        var state = AgentProtocol.snapshot(fixture.getJSONObject("snapshot"), "fixture-host")
        fun append(id: Int, kind: String) {
            val alert = AgentAlert("alert-$id", "task-$id", kind, now, false)
            state = NotificationPolicy.update(state.copy(alerts = state.alerts + (alert.id to alert)), now, alert)
        }
        for (i in 0..139) append(i, "COMPLETED")
        assertEquals(96, state.pendingNotifications.size)
        append(140, "FAILED")
        assertTrue("alert-140" in state.pendingNotifications)
        state = NotificationPolicy.update(state, now + 6 * 60_000)
        assertEquals(setOf("alert-140"), state.pendingNotifications.keys)
        assertTrue(state.notificationDiscards >= 140)

        for (i in 141..268) append(i, "FAILED")
        assertEquals(128, state.pendingNotifications.size)
        assertTrue(state.notificationsOverflow)
        state = NotificationPolicy.consume(state, "alert-140", now)
        assertFalse(state.notificationsOverflow)
        assertFalse(state.alerts.getValue("alert-140").acknowledged)
        val count = state.notificationDiscards
        val authoritative = state.copy(alerts = state.alerts - "alert-141",
            pendingNotifications = emptyMap(), bridgeTime = AgentTimeAnchor(now, 0))
        val rebuilt = NotificationPolicy.reconcile(authoritative, state)
        assertFalse("alert-141" in rebuilt.pendingNotifications)
        assertEquals(count + 1, rebuilt.notificationDiscards)
    }
}
