package com.dormpanel.agent.core

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collect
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

        fun authenticatedRequests(): Long = home.resolve("authenticated-requests").length()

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
        val failure = ConcurrentHashMap<String, Boolean>()
        val hold = ConcurrentHashMap<String, Pair<CountDownLatch, CountDownLatch>>()
        val commits = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        override fun read(key: String): String? = values[key]
        override fun write(key: String, snapshot: String) {
            val endpoint = key.substringBefore('|')
            hold.remove(endpoint)?.let { (entered, release) ->
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "Test cache was not released" }
            }
            val fail = failure.remove(endpoint)
            if (fail == false) error("injected before commit")
            values[key] = snapshot
            commits.add(endpoint to JSONObject(snapshot).getLong("cursor"))
            if (fail == true) error("injected after commit")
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
                    credentials.write("b", AgentPairing.pair(b.endpoint, b.command("pair-observe").getString("code"), "test"))
                    AgentRepository(credentials, cache).use { repository ->
                        var checkpoint = 0
                        suspend fun wait(id: String, predicate: (AgentHostState) -> Boolean): AgentHostState {
                            checkpoint++
                            return try {
                                withTimeout(15_000) { repository.hosts.first { it[id]?.let(predicate) == true }.getValue(id) }
                            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                                val last = repository.hosts.value[id]
                                throw AssertionError("Checkpoint $checkpoint, endpoint $id: ${last?.connection}, " +
                                    "cursor ${last?.snapshot?.cursor}", error)
                            }
                        }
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
                        a.emit(3, "approval.resolved", "shared-turn", JSONObject().put("callId", "approve"))
                        val seq4 = a.emit(4, "usage.updated", "shared-turn",
                            JSONObject().put("mode", "cumulative").put("tokens", 39))
                        a.command("inject", "shared-turn", "5")
                        val replayStart = cache.commits.size
                        repository.enable(a.endpoint)
                        val reconnected = wait("a") { online(it) && it.snapshot?.cursor == seq4 + 1 }
                        val liveAtBoundary = reconnected.snapshot!!.pendingNotifications.values
                            .single { it.requestId == "boundary-new" }
                        repository.consumeNotification("a", liveAtBoundary.id)
                        assertTrue(liveAtBoundary.id !in repository.hosts.value.getValue("a").snapshot!!.pendingNotifications)
                        assertEquals(39L, reconnected.snapshot!!.tasks.getValue(aTask.id).tokens)
                        assertTrue(cache.commits.drop(replayStart).contains("a" to (seq4 + 1)))

                        val beforeBurst = cache.commits.toList().count { it.first == "b" }
                        val burstHead = b.command("burst", "2", "48", "shared-turn").getLong("seq")
                        val burst = wait("b") { online(it) && it.snapshot?.cursor == burstHead }
                        val checkpoints = cache.commits.toList().count { it.first == "b" } - beforeBurst
                        println("Burst projection 48 frames, $checkpoints cache writes (previous policy 48)")
                        assertTrue("48 frames must be committed in substantially fewer writes", checkpoints in 1..24)
                        assertEquals(repository.task("b", bTask.id).getLong("sourceOrder"),
                            burst.snapshot!!.tasks.getValue(bTask.id).details().getLong("sourceOrder"))

                        cache.failure["b"] = false
                        val firstFailure = b.emit(50, "task.updated", "shared-turn", JSONObject().put("state", "THINKING"))
                        assertEquals(burstHead, wait("b") { it.connection == AgentConnection.CACHE_FAILED }.snapshot!!.cursor)
                        repository.enable(b.endpoint)
                        wait("b") { online(it) && it.snapshot?.cursor == firstFailure }
                        cache.failure["b"] = true
                        val secondFailure = b.emit(51, "task.updated", "shared-turn", JSONObject().put("state", "WORKING"))
                        wait("b") { it.connection == AgentConnection.CACHE_FAILED }
                        repository.enable(b.endpoint)
                        wait("b") { online(it) && it.snapshot?.cursor == secondFailure }
                        assertTrue(wait("b", ::online).snapshot!!.tasks.containsKey(bTask.id))

                        val entered = CountDownLatch(1)
                        val release = CountDownLatch(1)
                        cache.hold["b"] = entered to release
                        val blockedHead = b.emit(52, "task.updated", "shared-turn", JSONObject().put("state", "WORKING"))
                        try {
                            assertTrue(entered.await(8, TimeUnit.SECONDS))
                            val independent = a.emit(6, "task.updated", "shared-turn", JSONObject().put("state", "WORKING"))
                            wait("a") { online(it) && it.snapshot?.cursor == independent }
                            assertEquals(secondFailure, repository.hosts.value.getValue("b").snapshot!!.cursor)
                        } finally {
                            release.countDown()
                        }
                        wait("b") { online(it) && it.snapshot?.cursor == blockedHead }
                        val waitingHead = b.command("wait-batch", "53", "shared-turn").getLong("seq")
                        val waiting = wait("b") { online(it) && it.snapshot?.cursor == waitingHead }
                        val twoKinds = waiting.snapshot!!.alerts.values.filter { it.requestId == "shared-kind" }
                        assertEquals(setOf("PERMISSION", "INPUT"), twoKinds.map(AgentAlert::kind).toSet())
                        assertEquals(2, twoKinds.map(AgentAlert::id).distinct().size)
                        assertTrue(runCatching { repository.acknowledge("b", twoKinds.first().id) }.isFailure)
                        assertTrue(repository.hosts.value.getValue("b").current)
                        assertEquals(listOf("INPUT"), waiting.notificationCandidates()
                            .filter { it.requestId == "shared-kind" }.map(AgentAlert::kind))

                        repository.disable("a")
                        var final = seq4
                        for (order in 7..16) {
                            final = a.emit(order, "task.updated", "shared-turn", JSONObject().put("state", "WORKING"))
                        }
                        val resetStart = cache.commits.size
                        repository.enable(a.endpoint)
                        val reset = wait("a") { online(it) && it.snapshot?.cursor == final }
                        assertEquals(listOf("a" to final), cache.commits.drop(resetStart).filter { it.first == "a" })
                        val epoch = reset.snapshot!!.epoch
                        val staleCursor = a.command("age", aTask.id).getLong("seq")
                        val stale = wait("a") { online(it) && it.snapshot?.cursor == staleCursor }
                        val staleTask = stale.snapshot!!.tasks.getValue(aTask.id)
                        assertEquals(AgentObservation.STALE, staleTask.observation)
                        assertFalse(staleTask.observedRecently())
                        assertTrue(staleTask.observationAgeMillis()!! >= 600_000)
                        a.close()
                        val offline = wait("a") { !online(it) }
                        assertFalse(offline.current)
                        assertNotNull(offline.snapshot?.tasks?.get(aTask.id))
                        a.start()
                        val restartedEpoch = AgentTransport(a.endpoint).use { transport ->
                            val snapshot = transport.rest("snapshot", client)
                            assertEquals(a.endpoint.hostId, snapshot.getString("hostId"))
                            snapshot.getString("epoch")
                        }
                        assertNotEquals(epoch, restartedEpoch)
                        val restarted = wait("a") { online(it) && it.snapshot?.epoch == restartedEpoch }
                        assertTrue(restarted.notificationCandidates().isEmpty())
                        assertEquals(AgentObservation.STALE, restarted.snapshot!!.tasks.getValue(aTask.id).observation)
                        assertEquals("STALE", repository.task("a", aTask.id).getString("observation"))
                        assertTrue(restarted.snapshot.alerts.getValue(alert.id).acknowledged)
                        val completed = a.emit(17, "task.completed", "shared-turn")
                        wait("a") { online(it) && it.snapshot?.cursor == completed && it.snapshot.tasks.isEmpty() }
                        assertEquals("COMPLETED", repository.task("a", aTask.id).getString("state"))
                        assertEquals(1, repository.tasks("a").getJSONArray("items").length())
                        assertEquals(39, repository.statistics("a").getJSONObject("total").getInt("tokens"))

                        a.command("revoke", client.clientId)
                        assertEquals(null, wait("a") { it.connection == AgentConnection.AUTH_FAILED }.snapshot)
                        suspend fun rejectsWithoutProjection(target: AgentRepository, restart: () -> Unit) {
                            val visible = mutableListOf<AgentSnapshot>()
                            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                                target.hosts.collect { it["a"]?.snapshot?.let(visible::add) }
                            }
                            try {
                                restart()
                                withTimeout(15_000) {
                                    target.hosts.first { it["a"]?.connection == AgentConnection.AUTH_FAILED }
                                }
                                assertTrue(visible.isEmpty())
                            } finally { observer.cancel() }
                        }
                        rejectsWithoutProjection(repository) { repository.enable(a.endpoint) }
                        rejectsWithoutProjection(repository) { repository.disable("a"); repository.enable(a.endpoint) }
                        AgentRepository(credentials, cache).use { cold ->
                            rejectsWithoutProjection(cold) { cold.enable(a.endpoint) }
                            val newCode = a.command("pair").getString("code")
                            credentials.write("new-a", AgentPairing.pair(a.endpoint, newCode, "replacement"))
                            cold.disable("a")
                            cold.enable(a.endpoint.copy(endpointId = "new-a"))
                            val fresh = withTimeout(15_000) { cold.hosts.first { it["new-a"]?.current == true } }
                            assertEquals("COMPLETED", fresh.getValue("new-a").snapshot!!.recentResults[aTask.id]?.state)
                        }
                        assertTrue(wait("b", ::online).snapshot!!.tasks.containsKey(bTask.id))

                        repository.disable("b")
                        val moved = b.endpoint.copy(endpointId = "a")
                        val priorRequests = b.authenticatedRequests()
                        repository.enable(moved)
                        wait("a") { it.connection == AgentConnection.UNCONFIGURED }
                        assertTrue(runCatching { repository.tasks("a") }.exceptionOrNull() is AgentAuth)
                        assertEquals(priorRequests, b.authenticatedRequests())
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
