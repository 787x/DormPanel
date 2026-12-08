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
            val expected = AgentCredential("instrumentation-client", "a".repeat(43), setOf("observe"))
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
    fun androidNineCanPairSynchronizeAndAcknowledge() = runBlocking {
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
            AgentRepository(stored, cache).use { repository ->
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
                        state != null && state.cursor > first.snapshot!!.cursor && state.alerts.isNotEmpty()
                    }.getValue(endpoint.endpointId)
                }
                val alert = later.snapshot!!.alerts.values.first()
                repository.acknowledge(endpoint.endpointId, alert.id)
                withTimeout(10_000) {
                    repository.hosts.first { it[endpoint.endpointId]?.snapshot?.alerts?.get(alert.id)?.acknowledged == true }
                }
                assertNotNull(repository.task(endpoint.endpointId, alert.taskId).getString("taskId"))
                assertTrue(repository.statistics(endpoint.endpointId).getJSONObject("total").getInt("executions") > 0)
            }
        } finally {
            withContext(Dispatchers.IO) { stored.write(endpoint.endpointId, null) }
        }
    }
}
