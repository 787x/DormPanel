package com.dormpanel.app.agent

import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.MainActivity
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.agent.core.AgentManagedTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.startsWith
import org.hamcrest.Matchers.containsString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AgentManagedAndroidTest {
    @Test
    fun createsOfficialCodexTurnFromMainActivity() = withManagedHost { model, endpoint ->
        val title = "Codex 真机验收 " + UUID.randomUUID().toString().take(8)
        createTask(title, "Reply exactly DORMPANEL_X08E_MANAGED without using tools.")
        val task = awaitTask(80_000) {
            runBlocking {
                model.agent.source.control(endpoint).tasks.firstOrNull {
                    it.title == title && it.state in setOf("succeeded", "failed", "unknown")
                }
            }
        }
        assertEquals("succeeded", task.state)
        val detail = runBlocking { model.agent.source.controlTask(endpoint, task.id) }
        assertTrue(detail.messages.any { it.role == "assistant" && it.text.contains("DORMPANEL_X08E_MANAGED") })
        assertNotNull(detail.task.observation)
        await { model.agent.source.hosts.value[endpoint]?.snapshot?.recentResults?.containsKey(task.observation) == true }
        assertEquals(1, runBlocking { model.agent.source.control(endpoint).tasks.count { it.title == title } })
    }

    @Test
    fun deniesRealCodexPermissionFromTaskDetail() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedApproval") == "true")
        withManagedHost { model, endpoint ->
            val marker = "approval-" + UUID.randomUUID().toString().take(8) + ".txt"
            val title = "Codex 审批 " + marker
            createTask(title, "Use the official shell tool exactly once with PowerShell: Set-Content -LiteralPath '$marker' " +
                "-Value 'DORMPANEL_FIXTURE'. Wait if the host asks for confirmation. If denied, stop and report the denial. " +
                "Do not retry or try another tool.")
            val task = awaitTask(75_000) {
                runBlocking { model.agent.source.control(endpoint).tasks.firstOrNull { it.title == title && it.state == "waiting" } }
            }
            val request = runBlocking { model.agent.source.controlTask(endpoint, task.id).requests.single() }
            assertTrue(request.description.contains(marker))
            onView(withText("关闭")).perform(click())
            SystemClock.sleep(500)
            onView(withText("核对具体操作")).perform(scrollTo(), click())
            onView(withText(containsString(marker))).check(matches(isDisplayed()))
            onView(withText("拒绝本次")).perform(click())
            await(45_000) {
                runBlocking { model.agent.source.controlReceipts(endpoint).any {
                    it.target == request.id && it.action == "decide" && it.state == "accepted"
                } }
            }
            assertTrue(runBlocking { model.agent.source.controlTask(endpoint, task.id).requests.isEmpty() })
        }
    }

    private fun withManagedHost(test: (DashboardViewModel, String) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val encoded = InstrumentationRegistry.getArguments().getString("managedBridge")
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr3.testbed") && encoded != null)
        val pair = JSONObject(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT).decodeToString())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            runBlocking(Dispatchers.Main) {
                model.agent.configure { it.copy(enabled = true, quietStart = 0, quietEnd = 0) }
                if (model.agent.settings.value.hosts.none { it.endpoint.hostId == pair.getString("hostId") }) {
                    model.agent.saveHost(null, "托管真机验证", pair.getString("url"), pair.getString("sha256"),
                        pair.getString("hostId"), pair.getString("code"))
                }
            }
            await { model.agent.source.hosts.value.values.any { it.current && it.hostId == pair.getString("hostId") } }
            val endpoint = model.agent.settings.value.hosts.single { it.endpoint.hostId == pair.getString("hostId") }.endpoint.endpointId
            await { runBlocking { runCatching { model.agent.source.control(endpoint).projects.any { it.id == "fixture" } }.getOrDefault(false) } }
            test(model, endpoint)
        }
    }

    private fun createTask(title: String, prompt: String) {
        onView(withText("托管任务")).perform(click())
        onView(withText("托管真机验证")).perform(scrollTo(), click())
        onView(withText(startsWith("新建任务 · fixture"))).perform(scrollTo(), click())
        onView(withHint("任务标题")).perform(replaceText(title))
        onView(withHint("任务指令")).perform(replaceText(prompt), closeSoftKeyboard())
        onView(withText("确认提交")).perform(click())
    }

    private fun await(limit: Long = 25_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + limit
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(220)
        }
        error("X08E managed condition timed out")
    }

    private fun awaitTask(limit: Long, lookup: () -> AgentManagedTask?): AgentManagedTask {
        var result: AgentManagedTask? = null
        await(limit) { lookup().also { result = it } != null }
        return checkNotNull(result)
    }
}
