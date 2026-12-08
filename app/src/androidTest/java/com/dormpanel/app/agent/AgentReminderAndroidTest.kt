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
        val controller = withContext(Dispatchers.Main) {
            AgentController(context.applicationContext as Application, fake = source) { delivery, _, _ -> received += delivery.id }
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
                controller.configure { it.copy(enabled = true, quietStart = 0, quietEnd = 0, mergeCompletions = false) }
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
            withContext(Dispatchers.Main) { controller.configure { it.copy(enabled = false) } }
            fake.replay("fake", frame(7, "disabled", "disabled"))
            delay(200)
            assertEquals(listOf("live"), received)
            assertNull(controller.delivery.value)
        } finally {
            withContext(Dispatchers.Main) {
                controller.configure { it.copy(enabled = false) }
                controller.close()
            }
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

    private suspend fun await(predicate: () -> Boolean) {
        withTimeout(8_000) {
            while (!predicate()) delay(20)
        }
    }
}
