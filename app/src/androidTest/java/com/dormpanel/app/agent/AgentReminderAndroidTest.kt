package com.dormpanel.app.agent

import android.app.Application
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.agent.core.AgentDataSource
import com.dormpanel.agent.core.FakeAgentRepository
import com.dormpanel.app.lan.AgentManagement
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class AgentReminderAndroidTest {
    @Test
    fun observesAuthorityWithoutNoticesAndConsumesSuppression() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val fake = FakeAgentRepository()
        val source = object : AgentDataSource by fake {
            override val updates = MutableSharedFlow<com.dormpanel.agent.core.AgentNotice>()
        }
        val received = CopyOnWriteArrayList<String>()
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val soundWorks = java.util.concurrent.atomic.AtomicBoolean()
        val notificationAttempts = java.util.concurrent.atomic.AtomicInteger()
        val controller = withContext(Dispatchers.Main) {
            AgentController(context.applicationContext as Application, fake = source,
                soundChannel = { _, allowed, started ->
                    tried.incrementAndGet()
                    if (soundWorks.get() && allowed()) started()
                }, notificationChannel = { notificationAttempts.incrementAndGet(); false }) { delivery, _, _ -> received += delivery.id }
        }
        val host = "fixture-" + UUID.randomUUID()
        val now = System.currentTimeMillis()
        fun frame(sequence: Int, task: String, id: String, delivery: String = "live", time: Long = now): String {
            val row = JSONObject().put("taskId", task).put("hostId", host).put("provider", "codex")
                .put("sessionId", "s").put("turnId", task).put("state", "COMPLETED").put("origin", "live")
                .put("confidence", "reported").put("verification", "UNKNOWN").put("startedAt", time - 1)
                .put("updatedAt", time).put("endedAt", time).put("fresh", false).put("observation", "TERMINAL")
            return JSONObject().put("version", 1).put("hostId", host).put("epoch", "e").put("seq", sequence)
                .put("type", "task.completed").put("delivery", delivery).put("referenceTime", now)
                .put("event", JSONObject().put("version", 1).put("type", "task.completed").put("hostId", host)
                    .put("eventId", "event-$sequence").put("taskId", task).put("origin", "live"))
                .put("task", row).put("alert", JSONObject().put("id", id).put("taskId", task)
                    .put("kind", "COMPLETED").put("time", time).put("acknowledged", false)).toString()
        }
        fun removal(sequence: Int, id: String) = JSONObject().put("version", 1).put("hostId", host)
            .put("epoch", "e").put("seq", sequence).put("type", "alert.removed").put("alertId", id).toString()
        try {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = true, quietStart = 0, quietEnd = 0, mergeCompletions = false, popup = true, sound = false, notification = false) }
                controller.visibility(true, false)
            }
            fake.replace("fake", JSONObject().put("version", 1).put("hostId", host).put("epoch", "e").put("cursor", 0)
                .put("referenceTime", now).put("tasks", JSONArray()).put("providers", JSONArray())
                .put("alerts", JSONArray(listOf(JSONObject().put("id", "snapshot").put("taskId", "prior")
                    .put("kind", "COMPLETED").put("time", now).put("acknowledged", false)))).toString())
            fake.replay("fake", frame(1, "backfill", "replay", "backfill"))
            fake.replayBatch("fake", listOf(frame(2, "removed", "batch"), removal(3, "batch")))
            fake.replay("fake", frame(4, "expired", "expired", time = now - 301_000))
            val live = frame(5, "live", "live")
            fake.replay("fake", live)
            fake.replay("fake", live)
            await { controller.delivery.value?.id == "live" }
            assertTrue(fake.hosts.value.getValue("fake").notificationCandidates().any { it.id == "live" })
            withContext(Dispatchers.Main) { controller.framePresented(checkNotNull(controller.delivery.value)) }
            await { received == listOf("live") && source.hosts.value.getValue("fake").notificationCandidates().isEmpty() }
            val wallHour = LocalTime.now().hour
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(quietStart = wallHour, quietEnd = (wallHour + 1) % 24) }
            }
            fake.replay("fake", frame(6, "quiet", "quiet"))
            await { source.hosts.value.getValue("fake").notificationCandidates().isEmpty() }
            withContext(Dispatchers.Main) { controller.configure { it.copy(quietStart = 0, quietEnd = 0) } }
            delay(200)
            assertEquals(listOf("live"), received)
            assertFalse(source.alerts("fake").getJSONArray("items").getJSONObject(0).getBoolean("acknowledged"))
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(mutedProviders = setOf("codex")) }
                controller.delivery.value?.let { controller.dismiss(it) }
            }
            fake.replay("fake", frame(7, "muted", "muted"))
            await { fake.hosts.value.getValue("fake").notificationCandidates().isEmpty() }
            val snapshot = checkNotNull(fake.hosts.value.getValue("fake").snapshot)
            assertFalse(snapshot.tasks.containsKey("muted"))
            assertEquals("codex", snapshot.alerts.getValue("muted").provider)
            assertEquals("COMPLETED", snapshot.recentResults.getValue("muted").state)
            withContext(Dispatchers.Main) { controller.configure { it.copy(mutedProviders = emptySet()) } }
            delay(200)
            assertEquals(listOf("live"), received)
            withContext(Dispatchers.Main) {
                controller.visibility(true, false, canDraw = false)
                controller.configure { it.copy(sound = true, notification = true) }
            }
            fake.replay("fake", frame(8, "sound-failed", "sound-failed"))
            await { tried.get() > 0 }
            delay(200)
            assertTrue(notificationAttempts.get() > 0)
            assertTrue(fake.hosts.value.getValue("fake").notificationCandidates().any { it.id == "sound-failed" })
            assertEquals(listOf("live"), received)
            withContext(Dispatchers.Main) { controller.visibility(true, false, canDraw = true) }
            await { controller.delivery.value?.id == "sound-failed" }
            withContext(Dispatchers.Main) {
                controller.framePresented(checkNotNull(controller.delivery.value))
            }
            await { received.contains("sound-failed") && fake.hosts.value.getValue("fake").notificationCandidates().isEmpty() }
            withContext(Dispatchers.Main) { controller.visibility(true, false, canDraw = false) }
            soundWorks.set(true)
            fake.replay("fake", frame(9, "sound-started", "sound-started"))
            await { received.contains("sound-started") && fake.hosts.value.getValue("fake").notificationCandidates().isEmpty() }
            withContext(Dispatchers.Main) { controller.configure { it.copy(enabled = false) } }
            fake.replay("fake", frame(10, "disabled", "disabled"))
            delay(200)
            assertEquals(listOf("live", "sound-failed", "sound-started"), received)
            assertNull(controller.delivery.value)
        } finally {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = false) }
                controller.close()
            }
        }
    }

    @Test
    fun validImportantNoticesPrecedeCompletionGroupWhileOneHostCannotConsume() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val fake = FakeAgentRepository()
        val source = object : AgentDataSource by fake {
            override suspend fun consumeNotification(endpointId: String, id: String) {
                if (id == "permission") error("fixture consume failure")
                fake.consumeNotification(endpointId, id)
            }
        }
        val observed = CopyOnWriteArrayList<String>()
        val controller = withContext(Dispatchers.Main) {
            AgentController(context.applicationContext as Application, fake = source) { delivery, _, _ -> observed += delivery.id }
        }
        val stamp = System.currentTimeMillis()
        val first = "host-" + UUID.randomUUID()
        val second = "host-" + UUID.randomUUID()
        fun snapshot(host: String) = JSONObject().put("version", 1).put("hostId", host).put("epoch", "e")
            .put("cursor", 0).put("referenceTime", stamp).put("tasks", JSONArray())
            .put("alerts", JSONArray()).put("providers", JSONArray()).toString()
        fun send(endpoint: String, host: String, seq: Int, id: String, kind: String, provider: String = "claude") {
            val waiting = kind == "PERMISSION" || kind == "INPUT"
            val type = when (kind) {
                "FAILED" -> "task.failed"
                "CANCELLED" -> "task.cancelled"
                "COMPLETED" -> "task.completed"
                else -> "task.updated"
            }
            val row = JSONObject().put("taskId", id).put("hostId", host).put("provider", provider)
                .put("sessionId", "session").put("turnId", id).put("state", if (waiting) "WAITING_USER" else kind)
                .put("origin", "live").put("confidence", "reported").put("verification", "UNKNOWN")
                .put("startedAt", stamp - 10).put("updatedAt", stamp).put("fresh", waiting)
                .put("observation", if (waiting) "ACTIVE" else "TERMINAL")
            val alert = JSONObject().put("id", id).put("taskId", id).put("kind", kind)
                .put("time", stamp).put("acknowledged", false)
            if (waiting) {
                val request = JSONObject().put("requestId", "native").put("kind", kind).put("ambiguous", false)
                row.put("requests", JSONArray(listOf(request))).put("wait", kind).put("observedAt", stamp)
                alert.put("requestId", "native")
            } else row.put("endedAt", stamp)
            fake.replay(endpoint, JSONObject().put("version", 1).put("hostId", host).put("epoch", "e").put("seq", seq)
                .put("type", type).put("referenceTime", stamp).put("delivery", "live").put("task", row).put("alert", alert)
                .put("event", JSONObject().put("version", 1).put("type", type).put("hostId", host)
                    .put("eventId", id).put("taskId", id).put("origin", "live")).toString())
        }
        suspend fun present(vararg expected: String) {
            await { controller.delivery.value?.members?.map { it.id }?.toSet() == expected.toSet() }
            val visible = checkNotNull(controller.delivery.value)
            assertFalse(controller.isVisualPresented(visible))
            withContext(Dispatchers.Main) { controller.framePresented(visible) }
            await { observed.containsAll(expected.toList()) }
            withContext(Dispatchers.Main) { controller.dismiss(visible) }
        }
        try {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = true, island = IslandMode.OFF, quietStart = 0, quietEnd = 0,
                    popup = true, sound = false, notification = false, mergeCompletions = true,
                    mutedProviders = setOf("codex"), kinds = agentKinds.toSet()) }
                controller.visibility(true, false, canDraw = false)
            }
            fake.replace("fixture-a", snapshot(first))
            fake.replace("fixture-b", snapshot(second))
            send("fixture-a", first, 1, "complete-a", "COMPLETED")
            send("fixture-a", first, 2, "permission", "PERMISSION")
            send("fixture-a", first, 3, "muted-fail", "FAILED", "codex")
            send("fixture-a", first, 4, "muted-cancel", "CANCELLED", "codex")
            send("fixture-b", second, 1, "complete-b", "COMPLETED")
            send("fixture-b", second, 2, "resolved", "INPUT")
            fake.replay("fixture-b", JSONObject().put("version", 1).put("hostId", second).put("epoch", "e").put("seq", 3)
                .put("type", "alert.removed").put("alertId", "resolved").toString())
            send("fixture-b", second, 4, "input", "INPUT")
            send("fixture-b", second, 5, "failed", "FAILED")
            await { fake.hosts.value.getValue("fixture-a").notificationCandidates().none { it.id.startsWith("muted-") } }
            assertTrue(observed.isEmpty())
            assertNull(controller.delivery.value)
            withContext(Dispatchers.Main) { controller.visibility(true, false, canDraw = true) }
            // Equal priority may start with either Bridge; the two waits must precede failures and completions.
            await { controller.delivery.value?.kind in setOf("PERMISSION", "INPUT") }
            val next = checkNotNull(controller.delivery.value).id
            present(next)
            present(if (next == "permission") "input" else "permission")
            present("failed")
            present("complete-a", "complete-b")
            assertTrue(fake.hosts.value.getValue("fixture-a").notificationCandidates().any { it.id == "permission" })
            assertTrue(observed.none { it == "resolved" || it.startsWith("muted-") })
            assertEquals(5, observed.distinct().size)
        } finally {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = false, mutedProviders = emptySet()) }
                controller.close()
            }
        }
    }

    @Test
    fun persistentClaimsKeepStillPendingIdentityRegardlessOfHistoricalWallTimes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val store = context.getSharedPreferences("agent-review-journal-fixture", 0)
        val journal = AgentLocalJournal(store)
        val item = AgentDelivery("host", "endpoint", "old", null, "FAILED", "fixture")
        try {
            val edit = store.edit().clear().putLong(journal.key(item.host, item.id), -1)
            repeat(8191) { edit.putLong(journal.key("host", "fixture-$it"), 3_000_000_000_000L + it) }
            assertTrue(edit.commit())
            val other = item.copy(id = "new")
            assertTrue(journal.claim(other, setOf(journal.key(item.host, item.id))))
            assertFalse(AgentLocalJournal(store).claim(item, emptySet()))
            assertEquals(8192, store.all.keys.count { it.startsWith("sent|") })
        } finally {
            context.deleteSharedPreferences("agent-review-journal-fixture")
        }
    }

    @Test
    fun systemWaitNotificationIsRemovedByAuthorityAndBindingRetirement() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        assumeTrue(manager.areNotificationsEnabled())
        val notifications = AgentNotifications(context)
        val item = AgentDelivery("notice-host", "notice-endpoint", "notice-id",
            AgentTaskRef("notice-host", "task"), "PERMISSION", "测试通知")
        val host = com.dormpanel.agent.core.AgentHostState(item.endpoint, item.host, com.dormpanel.agent.core.AgentConnection.ONLINE,
            com.dormpanel.agent.core.AgentSnapshot(item.host, "epoch", 0, emptyMap(), emptyMap(), emptyMap()))
        try {
            assertTrue(notifications.post(item))
            await { manager.activeNotifications.any { it.tag == item.key } }
            notifications.reconcile(mapOf(item.endpoint to item.host), mapOf(item.endpoint to host), allowed = true)
            await { manager.activeNotifications.none { it.tag == item.key } }
            assertTrue(notifications.post(item.copy(kind = "COMPLETED")))
            await { manager.activeNotifications.any { it.tag == item.key } }
            notifications.reconcile(emptyMap(), emptyMap(), allowed = true)
            await { manager.activeNotifications.none { it.tag == item.key } }
        } finally {
            notifications.reconcile(emptyMap(), emptyMap(), allowed = false)
        }
    }

    @Test
    fun statisticsResponseCannotRepublishAfterBindingRetires() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val refreshing = CompletableDeferred<Unit>()
        val refreshReply = CompletableDeferred<Unit>()
        var bQueries = 0
        val fake = FakeAgentRepository()
        val zone = java.time.ZoneId.systemDefault().id
        val query = com.dormpanel.agent.core.AgentStatisticsQuery(zone = zone)
        val start = checkNotNull(statisticsPeriodStart(query, java.time.Instant.now()))
        fun snapshot(host: String) = JSONObject().put("version", 1).put("hostId", host).put("epoch", "epoch")
            .put("cursor", 0).put("tasks", JSONArray()).put("alerts", JSONArray()).put("providers", JSONArray()).toString()
        fake.replace("a", snapshot("host-a"))
        fake.replace("b", snapshot("host-b"))
        val source = object : AgentDataSource by fake {
            override suspend fun statistics(endpointId: String, filters: com.dormpanel.agent.core.AgentStatisticsQuery): JSONObject {
                if (endpointId == "a") { entered.complete(Unit); resume.await() }
                if (endpointId == "b" && ++bQueries > 1) { refreshing.complete(Unit); refreshReply.await() }
                return JSONObject().put("start", start).put("zone", zone)
                    .put("total", JSONObject().put("executions", if (bQueries > 1) 19 else 12))
            }
        }
        withContext(Dispatchers.Main) {
            val cache = AgentStatisticsCache(source)
            cache.reconcile(setOf("a", "b"), zone, start)
            assertFalse(cache.load("b", query).cached)
            val old = async { runCatching { cache.load("a", query) } }
            entered.await()
            cache.reconcile(setOf("b"), zone, start)
            cache.reconcile(setOf("a", "b"), zone, start)
            resume.complete(Unit)
            assertTrue(old.await().isFailure)
            assertEquals(setOf("b"), cache.today.value.keys)
            fake.connection("b", com.dormpanel.agent.core.AgentConnection.OFFLINE)
            cache.reconcile(setOf("a", "b"), zone, start)
            assertTrue(cache.today.value.getValue("b").cached)
            fake.connection("b", com.dormpanel.agent.core.AgentConnection.ONLINE)
            cache.reconcile(setOf("a", "b"), zone, start)
            val refresh = async { cache.load("b", query, automatic = true) }
            refreshing.await()
            assertTrue(cache.today.value.getValue("b").cached)
            assertEquals(12, cache.today.value.getValue("b").data.getJSONObject("total").getInt("executions"))
            refreshReply.complete(Unit)
            assertFalse(refresh.await().cached)
            assertEquals(19, cache.today.value.getValue("b").data.getJSONObject("total").getInt("executions"))
            cache.reconcile(setOf("a", "b"), zone, start + 86_400_000)
            assertTrue(cache.today.value.isEmpty())
        }
    }

    @Test
    fun portalRejectsSecretsAndStaleReviewAndOnlySavesAfterExecution() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val controller = withContext(Dispatchers.Main) { AgentController(context.applicationContext as Application) { _, _, _ -> } }
        val source = "portal-" + UUID.randomUUID()
        val data = JSONObject().put("id", "").put("url", "https://127.0.0.1:18790")
            .put("name", "测试公开配置").put("hostId", source).put("sha256", "f".repeat(64))
        try {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = false) }
                val portal = AgentManagement(controller)
                val revision = portal.read().getString("version")
                val secret = JSONObject(data.toString()).put("code", "secret")
                assertTrue(runCatching { portal.prepare(revision, "host", secret.toString()) }.isFailure)
                val stale = portal.prepare(revision, "host", data.toString())
                assertTrue(controller.settings.value.hosts.none { it.endpoint.hostId == source })
                controller.configure { it.copy(edge = !it.edge) }
                val result = CompletableDeferred<Boolean?>()
                stale.execute { saved, _ -> result.complete(saved) }
                assertFalse(result.await() == true)
                assertTrue(controller.settings.value.hosts.none { it.endpoint.hostId == source })
                val valid = portal.prepare(portal.read().getString("version"), "host", data.toString())
                val saved = CompletableDeferred<Boolean?>()
                valid.execute { success, _ -> saved.complete(success) }
                assertTrue(saved.await() == true)
                assertTrue(controller.settings.value.hosts.single { it.endpoint.hostId == source }.scopes.isEmpty())
                assertFalse(portal.read().toString().contains("secret"))
                assertTrue(controller.source.hosts.value.isEmpty())
                controller.removeHost(source)
            }
        } finally {
            withContext(Dispatchers.Main) { controller.close() }
        }
    }

    @Test
    fun notificationTargetsKeepStableHostAndTaskIdentities() {
        val host = AgentNoticeTarget("endpoint-a", "source-a", null, "offline-a")
        val task = AgentNoticeTarget("endpoint-b", "source-b", AgentTaskRef("source-b", "task-b"), "result-b")
        assertEquals(host, AgentNoticeTarget.parse(host.uri()))
        assertEquals(task, AgentNoticeTarget.parse(task.uri()))
        assertNotEquals(host.uri(), host.copy(endpoint = "endpoint-a-new").uri())
        assertNull(AgentNoticeTarget.parse(android.net.Uri.parse("dormpanel-agent://task/endpoint-a/source-a/offline-a")))
    }

    @Test
    fun resultExpiresWithoutAnActiveTaskOrNewFrame() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".agentpr2.testbed"))
        val fake = FakeAgentRepository()
        val controller = withContext(Dispatchers.Main) { AgentController(context.applicationContext as Application, fake = fake) { _, _, _ -> } }
        val now = System.currentTimeMillis()
        val ended = now - 86_400_000 + 2_500
        val task = JSONObject().put("taskId", "recent").put("provider", "codex").put("hostId", "recent-host")
            .put("sessionId", "session").put("turnId", "turn").put("state", "COMPLETED").put("origin", "live")
            .put("confidence", "reported").put("verification", "UNKNOWN").put("startedAt", ended - 10L)
            .put("updatedAt", ended).put("endedAt", ended).put("fresh", false).put("observation", "TERMINAL")
        val snapshot = JSONObject().put("version", 1).put("hostId", "recent-host").put("epoch", "epoch")
            .put("cursor", 0).put("tasks", JSONArray()).put("alerts", JSONArray()).put("providers", JSONArray())
            .put("referenceTime", now).put("recentResults", JSONArray(listOf(task)))
        try {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = true) }
                controller.visibility(true, false)
            }
            fake.replace("recent-endpoint", snapshot.toString())
            val subscription = launch(Dispatchers.Main) { controller.ui.collect {} }
            try {
                await { controller.ui.value.results.any { it.task.id == "recent" } }
                assertTrue(controller.ui.value.tasks.isEmpty())
                await { controller.ui.value.results.isEmpty() }
                assertTrue(fake.hosts.value.getValue("recent-endpoint").snapshot!!.recentResults.containsKey("recent"))
            } finally { subscription.cancel() }
        } finally { withContext(Dispatchers.Main) { controller.configure { it.copy(enabled = false) }; controller.close() } }
    }

    private suspend fun await(predicate: () -> Boolean) {
        withTimeout(8_000) {
            while (!predicate()) delay(20)
        }
    }
}
