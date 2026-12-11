package com.dormpanel.agent.core

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class AndroidAgentBridgeTest {
    @Test
    fun androidKeystoreRoundTrip() = runBlocking {
        withContext(Dispatchers.IO) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val key = "keystore-instrumentation"
            val expected = AgentCredential("instrumentation-client", "a".repeat(43), setOf("observe"), "instrumentation-host")
            val storage = AndroidAgentCredentials(context)
            try {
                storage.write(key, expected)
                assertEquals(expected, AndroidAgentCredentials(context).read(key))
            } finally {
                storage.write(key, null)
            }
            assertNull(storage.read(key))
        }
    }

    @Test
    fun androidNineRestoresEligibleNotificationAndUsesBridgeAge(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("agentUrl")
        assumeTrue("Live Bridge arguments are required", url != null)
        val endpoint = AgentEndpoint("live-instrumentation", checkNotNull(url),
            checkNotNull(args.getString("agentSha256")), checkNotNull(args.getString("agentHostId")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val stored = AndroidAgentCredentials(context)
        val cache = AndroidAgentCache(context)
        val credential = AgentPairing.pair(endpoint, checkNotNull(args.getString("agentPairCode")), "x08e-instrumentation")
        withContext(Dispatchers.IO) { stored.write(endpoint.endpointId, credential) }
        try {
            val notificationId = AgentRepository(stored, cache).use { repository ->
                repository.enable(endpoint)
                val first = withTimeout(20_000) {
                    repository.hosts.first {
                        it[endpoint.endpointId]?.connection == AgentConnection.ONLINE
                    }.getValue(endpoint.endpointId)
                }
                assertEquals(endpoint.hostId, first.hostId)
                val later = withTimeout(30_000) {
                    repository.hosts.first {
                        val state = it[endpoint.endpointId]?.snapshot
                        state != null && state.cursor > first.snapshot!!.cursor &&
                            it[endpoint.endpointId]?.notificationCandidates().orEmpty().any { candidate ->
                                candidate.requestId != null && state.tasks[candidate.taskId]?.observedRecently() == true
                            }
                    }.getValue(endpoint.endpointId)
                }
                val alert = later.notificationCandidates().first { it.requestId != null }
                assertTrue(later.snapshot!!.tasks.getValue(alert.taskId).observationAgeMillis()!! < 120_000)
                assertTrue(later.notificationCandidates(monotonicMillis() + 1_900_000).isEmpty())
                repository.acknowledge(endpoint.endpointId, alert.id)
                withTimeout(10_000) {
                    repository.hosts.first { it[endpoint.endpointId]?.snapshot?.alerts?.get(alert.id)?.acknowledged == true }
                }
                assertNotNull(repository.task(endpoint.endpointId, alert.taskId).getString("taskId"))
                assertTrue(repository.statistics(endpoint.endpointId).getJSONObject("total").getInt("executions") > 0)
                assertTrue(alert.id in repository.hosts.value.getValue(endpoint.endpointId).snapshot!!.pendingNotifications)
                alert.id
            }
            AgentRepository(stored, cache).use { restored ->
                restored.enable(endpoint)
                withTimeout(15_000) {
                    restored.hosts.first {
                        it[endpoint.endpointId]?.connection == AgentConnection.ONLINE &&
                            it[endpoint.endpointId]?.notificationCandidates().orEmpty().any { candidate -> candidate.id == notificationId }
                    }
                }
                restored.consumeNotification(endpoint.endpointId, notificationId)
                assertTrue(notificationId !in restored.hosts.value.getValue(endpoint.endpointId)
                    .snapshot!!.pendingNotifications)
                val mismatched = if (endpoint.hub) {
                    assertTrue(runCatching { endpoint.copy(hostId = "different-host") }.exceptionOrNull() is IllegalArgumentException)
                    endpoint.copy(hostId = "different-host",
                        url = endpoint.url.replace("/hub/v1/${endpoint.hostId}", "/hub/v1/different-host"))
                } else endpoint.copy(hostId = "different-host")
                restored.enable(mismatched)
                withTimeout(5_000) {
                    restored.hosts.first { it[endpoint.endpointId]?.connection == AgentConnection.UNCONFIGURED }
                }
            }
        } finally {
            withContext(Dispatchers.IO) { stored.write(endpoint.endpointId, null) }
        }
    }
}
