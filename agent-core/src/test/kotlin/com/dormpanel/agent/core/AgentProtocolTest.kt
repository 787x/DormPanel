package com.dormpanel.agent.core

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentProtocolTest {
    @Test
    fun sharedVectorEnforcesIdentityNullAndStreamOrdering() {
        val root = File(checkNotNull(System.getProperty("agent.repo")))
        val fixture = JSONObject(root.resolve("test-vectors/agent-v1/stream.json").readText())
        val snapshot = AgentProtocol.snapshot(fixture.getJSONObject("snapshot"), "fixture-host")
        val frames = fixture.getJSONArray("frames")
        val first = AgentProtocol.apply(frames.getJSONObject(0), snapshot)
        val duplicate = AgentProtocol.apply(frames.getJSONObject(1), first)
        assertEquals(first, duplicate)
        val final = AgentProtocol.apply(frames.getJSONObject(2), duplicate)
        val expected = fixture.getJSONObject("expected")
        assertEquals(expected.getLong("cursor"), final.cursor)
        val ready = fixture.getJSONObject("initialReady")
        AgentProtocol.ready(ready, final, false)
        assertThrows(AgentGap::class.java) { AgentProtocol.ready(ready, snapshot, false) }
        assertThrows(AgentGap::class.java) { AgentProtocol.ready(ready, final, true) }
        val stale = AgentProtocol.apply(fixture.getJSONObject("observationFrame"), final, received = 10_000)
        val recent = stale.tasks.values.single()
        assertEquals(AgentObservation.STALE, recent.observation)
        assertEquals(600_000L, recent.observationAgeMillis(10_000))
        assertEquals(14L + 1, stale.cursor)
        val task = final.tasks.getValue(expected.getString("taskId"))
        assertEquals(expected.getString("state"), task.state)
        assertEquals("fixture-session", task.sessionId)
        assertEquals("first-turn", task.turnId)
        assertEquals(1796083200000L, task.startedAt)
        assertNull(task.tokens)
        assertNotEquals(snapshot, final)
        val invalid = fixture.getJSONArray("invalidFrames")
        assertThrows(AgentGap::class.java) { AgentProtocol.apply(invalid.getJSONObject(0), snapshot) }
        assertThrows(AgentIncompatible::class.java) { AgentProtocol.apply(invalid.getJSONObject(1), snapshot) }
        assertThrows(AgentGap::class.java) { AgentProtocol.apply(invalid.getJSONObject(2), snapshot) }
        assertThrows(AgentIncompatible::class.java) { AgentProtocol.apply(invalid.getJSONObject(3), snapshot) }
        assertThrows(IllegalArgumentException::class.java) {
            AgentProtocol.snapshot(fixture.getJSONObject("snapshot"), "different-host")
        }
    }

    @Test
    fun parserRejectsExcessiveDepthAndSizes() {
        assertThrows(IllegalArgumentException::class.java) {
            parseAgentJson("""{"a":""" + "[".repeat(24) + "0" + "]".repeat(24) + "}", 1024)
        }
        assertThrows(IllegalArgumentException::class.java) { parseAgentJson("""{"a":"123"}""", 4) }
        assertEquals("[]", parseAgentJson("""{"a":"[]"}""", 64).getString("a"))
    }
}
