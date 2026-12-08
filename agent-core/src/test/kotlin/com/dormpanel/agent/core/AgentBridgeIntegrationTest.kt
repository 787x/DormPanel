package com.dormpanel.agent.core

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class AgentBridgeIntegrationTest {
    private class Host(private val python: String, private val home: File, id: String) : AutoCloseable {
        private var process: Process? = null
        private val root = File(checkNotNull(System.getProperty("agent.repo")))
        private val setup = command("setup")
        val endpoint = AgentEndpoint(id, setup.getString("url"), setup.getString("sha256"), setup.getString("hostId"))
        val code: String = setup.getString("code")

        private fun builder(action: String, vararg options: String) =
            ProcessBuilder(listOf(python, root.resolve("agent-bridge/tests/fixture_host.py").path, action,
                home.absolutePath) + options).directory(root).redirectErrorStream(true)

        fun command(action: String, vararg options: String): JSONObject {
            val subprocess = builder(action, *options).start()
            check(subprocess.waitFor(20, TimeUnit.SECONDS)) {
                subprocess.destroyForcibly()
                "Fixture command timed out"
            }
            val text = subprocess.inputStream.bufferedReader().use { it.readText() }
            check(subprocess.exitValue() == 0) { "Fixture command failed: " + text }
            return JSONObject(text.ifBlank { "{}" })
        }

        suspend fun start() {
            val log = home.resolve("server-test.log")
            process = builder("serve").redirectOutput(log).start()
            AgentTransport(endpoint).use { transport ->
                withTimeout(15_000) {
                    while (true) {
                        check(process?.isAlive == true) { log.readText() }
                        val healthy = runCatching { transport.rest("health").getBoolean("healthy") }.getOrDefault(false)
                        if (healthy) break
                        delay(100)
                    }
                }
            }
        }

        fun emit(order: Int, type: String, turn: String, data: JSONObject = JSONObject()): Long {
            val result = command("publish", order.toString(), type, turn, Base64.getUrlEncoder().encodeToString(data.toString().encodeToByteArray()))
            assertTrue(result.toString(), result.getBoolean("applied"))
            return result.getLong("seq")
        }

        override fun close() {
            process?.let {
                it.destroy()
                if (!it.waitFor(5, TimeUnit.SECONDS)) {
                    it.destroyForcibly()
                    it.waitFor(5, TimeUnit.SECONDS)
                }
            }
            process = null
        }
    }

    private class Credentials : AgentCredentials {
        private val values = ConcurrentHashMap<String, AgentCredential>()
        override fun read(endpointId: String) = values[endpointId]
        override fun write(endpointId: String, value: AgentCredential?) {
            if (value == null) values.remove(endpointId) else values[endpointId] = value
        }
    }

    private class Cache : AgentCache {
        private val values = ConcurrentHashMap<String, String>()
        val commits = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        override fun read(key: String): String? = values[key]
        override fun write(key: String, snapshot: String) {
            values[key] = snapshot
            commits.add(key.substringBefore('|') to JSONObject(snapshot).getLong("cursor"))
        }
    }

    @Test
    fun realTlsTwoHostsReplayResetRestartAndRevocation() = runBlocking {
        val python = System.getenv("DORMPANEL_AGENT_PYTHON")
        assumeTrue("Set DORMPANEL_AGENT_PYTHON to run the live integration test", python != null)
        val root = Files.createTempDirectory("dormpanel-agent-integration").toFile()
        val credentials = Credentials()
        val cache = Cache()
        try {
            Host(checkNotNull(python), root.resolve("a"), "a").use { a ->
                Host(python, root.resolve("b"), "b").use { b ->
                    a.start()
                    b.start()
                    val rejected = runCatching {
                        AgentPairing.pair(a.endpoint.copy(sha256 = "00".repeat(32)), a.code, "test")
                    }.exceptionOrNull()
                    assertTrue("Untrusted certificate must fail", rejected is SSLException)
                    val client = AgentPairing.pair(a.endpoint, a.code, "test")
                    credentials.write("a", client)
                    credentials.write("b", AgentPairing.pair(b.endpoint, b.code, "test"))
                    AgentRepository(credentials, cache).use { repository ->
                        suspend fun wait(id: String, predicate: (AgentHostState) -> Boolean): AgentHostState =
                            withTimeout(15_000) { repository.hosts.first { it[id]?.let(predicate) == true }.getValue(id) }
                        fun online(host: AgentHostState) = host.connection == AgentConnection.ONLINE
                        repository.enable(a.endpoint)
                        repository.enable(b.endpoint)
                        wait("a", ::online)
                        wait("b", ::online)
                        a.emit(1, "task.started", "shared-turn")
                        b.emit(1, "task.started", "shared-turn")
                        val aTask = wait("a") { online(it) && it.snapshot?.tasks?.size == 1 }.snapshot!!.tasks.values.single()
                        val bTask = wait("b") { online(it) && it.snapshot?.tasks?.size == 1 }.snapshot!!.tasks.values.single()
                        assertNotEquals(aTask.id, bTask.id)
                        a.emit(2, "approval.requested", "shared-turn", JSONObject().put("callId", "approve"))
                        val alert = wait("a") { it.snapshot?.alerts?.size == 1 }.snapshot!!.alerts.values.single()
                        repository.acknowledge("a", alert.id)
                        wait("a") { it.snapshot?.alerts?.get(alert.id)?.acknowledged == true }
                        assertTrue(repository.alerts("a").getJSONArray("items").getJSONObject(0).getBoolean("acknowledged"))

                        repository.disable("a")
                        val seq3 = a.emit(3, "approval.resolved", "shared-turn", JSONObject().put("callId", "approve"))
                        val seq4 = a.emit(4, "usage.updated", "shared-turn",
                            JSONObject().put("mode", "cumulative").put("tokens", 39))
                        val replayStart = cache.commits.size
                        repository.enable(a.endpoint)
                        val reconnected = wait("a") { online(it) && it.snapshot?.cursor == seq4 }
                        assertEquals(39L, reconnected.snapshot!!.tasks.getValue(aTask.id).tokens)
                        assertTrue(cache.commits.drop(replayStart).contains("a" to seq3))
                        assertTrue(wait("b", ::online).snapshot!!.tasks.containsKey(bTask.id))

                        repository.disable("a")
                        var final = seq4
                        for (order in 5..14) {
                            final = a.emit(order, "task.updated", "shared-turn", JSONObject().put("state", "WORKING"))
                        }
                        val resetStart = cache.commits.size
                        repository.enable(a.endpoint)
                        val reset = wait("a") { online(it) && it.snapshot?.cursor == final }
                        assertEquals(listOf("a" to final), cache.commits.drop(resetStart).filter { it.first == "a" })
                        val epoch = reset.snapshot!!.epoch
                        a.close()
                        val offline = wait("a") { !online(it) }
                        assertFalse(offline.current)
                        assertNotNull(offline.snapshot?.tasks?.get(aTask.id))
                        a.start()
                        val restarted = wait("a") { online(it) && it.snapshot?.epoch != epoch }
                        assertFalse(restarted.snapshot!!.tasks.getValue(aTask.id).fresh)
                        assertTrue(restarted.snapshot.alerts.getValue(alert.id).acknowledged)
                        val completed = a.emit(15, "task.completed", "shared-turn")
                        wait("a") { online(it) && it.snapshot?.cursor == completed && it.snapshot.tasks.isEmpty() }
                        assertEquals("COMPLETED", repository.task("a", aTask.id).getString("state"))
                        assertEquals(1, repository.tasks("a").getJSONArray("items").length())
                        assertEquals(39, repository.statistics("a").getJSONObject("total").getInt("tokens"))

                        a.command("revoke", client.clientId)
                        wait("a") { it.connection == AgentConnection.AUTH_FAILED }
                        assertTrue(wait("b", ::online).snapshot!!.tasks.containsKey(bTask.id))

                        repository.disable("b")
                        val moved = b.endpoint.copy(endpointId = "a")
                        credentials.write("a", credentials.read("b"))
                        repository.enable(moved)
                        val replaced = wait("a") { online(it) && it.hostId == moved.hostId }
                        assertEquals(setOf(bTask.id), replaced.snapshot!!.tasks.keys)
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
