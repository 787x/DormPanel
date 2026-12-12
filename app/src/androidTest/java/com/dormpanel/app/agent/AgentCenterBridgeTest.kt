package com.dormpanel.app.agent

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAction
import androidx.test.espresso.UiController
import android.view.View
import org.hamcrest.Matcher
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.click
import com.dormpanel.app.appearance.ThemeMode
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.agent.core.AgentTaskQuery
import com.dormpanel.agent.core.AgentStatisticsQuery
import com.dormpanel.app.MainActivity
import com.dormpanel.app.dashboard.DashboardBackup
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.PlacedCard
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentCenterBridgeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun formalActivityUsesTwoTlsBridgesAndPreservesAckSemantics() {
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") &&
            args.containsKey("bridge1") && args.containsKey("bridge2"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            assertFalse(model.agent.settings.value.enabled)
            onView(withText("AI 智能体中心")).check(matches(isDisplayed()))
            onView(withText("主机")).perform(press())
            onView(org.hamcrest.Matchers.allOf(withText("AI 设置"), isDisplayed())).perform(press())
            onView(withText("启用 AI 智能体监控")).perform(press())
            onView(withText("保存")).perform(press())
            await { model.agent.settings.value.enabled }
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(quietStart = 0, quietEnd = 0, islandSeconds = 2, mutedProviders = emptySet()) } }
            for (index in 1..2) {
                val data = android.util.Base64.decode(checkNotNull(args.getString("bridge$index")), android.util.Base64.DEFAULT).decodeToString()
                onView(withText("添加主机")).perform(press())
                onView(withHint("粘贴 Bridge 配对 JSON")).perform(replaceText(data))
                onView(withText("导入并查看连接材料")).perform(press())
                onView(withHint("本机显示名称")).perform(replaceText("测试主机 $index"))
                onView(withText("核对")).perform(press())
                onView(withText("已核对，保存")).perform(press())
                try {
                    await { model.agent.settings.value.hosts.size == index && model.agent.source.hosts.value.values.count { it.current } == index }
                } catch (error: AssertionError) {
                    throw AssertionError("Host $index, configured ${model.agent.settings.value.hosts.size}, connections " +
                        model.agent.source.hosts.value.values.map { it.connection }, error)
                }
            }
            val configs = model.agent.settings.value.hosts
            assertEquals(2, configs.map { it.endpoint.hostId }.distinct().size)
            assertTrue("acknowledge" in configs[0].scopes)
            assertFalse("acknowledge" in configs[1].scopes)
            SystemClock.sleep(2500)
            onView(withText("测试主机 1")).perform(click())
            screenshot("ai-hosts")
            onView(withText("实时任务")).perform(press())
            await { model.agent.ui.value.tasks.count { it.active } >= 4 }
            screenshot("ai-center")
            val first = model.agent.source.hosts.value.getValue(configs[0].endpoint.endpointId)
            val second = model.agent.source.hosts.value.getValue(configs[1].endpoint.endpointId)
            await(45_000) { model.agent.delivery.value?.let(model.agent::isVisualPresented) == true }
            val shown = checkNotNull(model.agent.delivery.value)
            await { shown.members.all { member ->
                model.agent.source.hosts.value[member.endpoint]?.notificationCandidates()?.none { it.id == member.id } == true
            } }
            val alert = runBlocking { model.agent.source.alerts(first.endpointId).getJSONArray("items").getJSONObject(0) }
            val alertId = alert.getString("id")
            runBlocking(Dispatchers.Main) {
                model.agent.acknowledge(first.endpointId, alertId)
                val saved = model.agent.source.alerts(first.endpointId).getJSONArray("items")
                assertTrue((0 until saved.length()).map(saved::getJSONObject).any {
                    it.getString("id") == alertId && it.getBoolean("acknowledged")
                })
                assertTrue(runCatching { model.agent.acknowledge(second.endpointId, alertId) }.isFailure)
                for (host in listOf(first, second)) {
                    assertTrue(model.agent.source.tasks(host.endpointId, AgentTaskQuery(limit = 2)).getJSONArray("items").length() > 0)
                    assertTrue(model.agent.queryStatistics(host.endpointId,
                        AgentStatisticsQuery(zone = ZoneId.systemDefault().id)).data.getJSONObject("total").getInt("executions") > 0)
                }
            }
            scenario.recreate()
            scenario.onActivity { assertSame(model, ViewModelProvider(it)[DashboardViewModel::class.java]) }
            await { model.agent.source.hosts.value.values.count { it.current } == 2 }
            scenario.onActivity { it.openAgent(model.agent.ui.value.tasks.firstOrNull { row -> row.active }?.ref) }
            screenshot("ai-task")
            scenario.onActivity { model.appearance.setTheme(ThemeMode.LIGHT) }
            screenshot("ai-task-light")
            scenario.onActivity { model.appearance.setTheme(ThemeMode.DARK) }
            onView(withText("返回")).perform(press())
            await(40_000) { model.agent.delivery.value != null }
            screenshot("ai-island")
            onView(withContentDescription(org.hamcrest.Matchers.endsWith("展开"))).perform(click())
            screenshot("ai-island-expanded")
            onView(withContentDescription(org.hamcrest.Matchers.endsWith("收起"))).perform(click())
            withContextUi {
                model.agent.configure { it.copy(island = IslandMode.OFF, popup = true, islandSeconds = 1) }
            }
            // Keep page setup independent of the popup currently occupying the touch surface.
            val show = MainActivity::class.java.getDeclaredMethod("showPage", com.dormpanel.app.navigation.PanelPage::class.java,
                com.dormpanel.app.navigation.SwipeDirection::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            for (page in com.dormpanel.app.navigation.PanelPage.entries) {
                scenario.onActivity { show.invoke(it, page, null, false) }
                // Clear any previous page's already-visible event and wait for the next actual draw.
                val previous = model.agent.delivery.value
                await(30_000) {
                    model.agent.delivery.value?.let { it != previous && model.agent.isVisualPresented(it) } == true
                }
            }
            scenario.onActivity { show.invoke(it, com.dormpanel.app.navigation.PanelPage.HOME, null, false) }
            fun assertOverlayHidden() = scenario.onActivity {
                assertEquals(View.GONE, it.findViewById<View>(com.dormpanel.app.R.id.agent_layer).visibility)
            }
            scenario.onActivity { model.deviceControls.enterBlackout() }
            SystemClock.sleep(550)
            assertOverlayHidden()
            scenario.onActivity { model.deviceControls.exitBlackout() }
            lateinit var modal: android.app.AlertDialog
            scenario.onActivity {
                modal = android.app.AlertDialog.Builder(it).setMessage("Fixture modal").setPositiveButton("OK", null).show()
            }
            SystemClock.sleep(550)
            assertOverlayHidden()
            scenario.onActivity { modal.dismiss() }
            scenario.onActivity {
                val page = it.findViewById<android.view.ViewGroup>(com.dormpanel.app.R.id.page_container).getChildAt(0)
                val methods = page.javaClass
                methods.getDeclaredMethod("enterEditMode").apply { isAccessible = true }.invoke(page)
            }
            SystemClock.sleep(350)
            assertOverlayHidden()
            scenario.onActivity {
                val page = it.findViewById<android.view.ViewGroup>(com.dormpanel.app.R.id.page_container).getChildAt(0)
                page.javaClass.getDeclaredMethod("leaveEditMode").apply { isAccessible = true }.invoke(page)
            }
            val backupConfig = AgentCardConfig(AgentFilter(first.hostId, "codex", "demo"), elapsed = true)
            val cards = listOf(PlacedCard(id = "ai-1", providerType = AI_CARD, column = 0, row = 0,
                size = CardSize(4, 3), configurationJson = backupConfig.encode().toString()))
            val bytes = DashboardBackup.encode(cards)
            assertEquals(backupConfig, AgentCardConfig.decode(org.json.JSONObject(DashboardBackup.decode(bytes, model.registry)
                .cards.single().configurationJson)))
            assertTrue(bytes.decodeToString().contains(first.hostId))
            assertFalse(bytes.decodeToString().contains("sha256"))
            val layout = listOf(
                cards.single().copy(column = 4, row = 0),
                cards.single().copy(id = "ai-2", column = 0, row = 0, size = CardSize(2, 1)),
                cards.single().copy(id = "ai-3", column = 2, row = 0, size = CardSize(2, 2),
                    configurationJson = AgentCardConfig(AgentFilter(second.hostId)).encode().toString()),
                cards.single().copy(id = "ai-4", column = 0, row = 3, size = CardSize(4, 2),
                    configurationJson = AgentCardConfig().encode().toString()),
            )
            await { model.stateHolder.editVersion != null }
            runBlocking(Dispatchers.Main) {
                val saved = CompletableDeferred<Result<Unit>>()
                model.stateHolder.savePortalEdit(checkNotNull(model.stateHolder.editVersion), layout) { saved.complete(it) }
                saved.await().getOrThrow()
            }
            await { model.agent.ui.value.tasks.count { it.active } >= 4 }
            scenario.onActivity { activity ->
                fun text(view: View): List<String> = when (view) {
                    is android.widget.TextView -> listOf(view.text.toString())
                    is android.view.ViewGroup -> (0 until view.childCount).flatMap { text(view.getChildAt(it)) }
                    else -> emptyList()
                }
                assertTrue(text(activity.findViewById(com.dormpanel.app.R.id.page_container)).count {
                    it in setOf("AI 智能体", "主要任务", "近期任务", "AI 任务概览")
                } == 4)
            }
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(popup = false, island = IslandMode.OFF) } }
            await(35_000) { model.agent.statistics.value[first.endpointId]?.cached == false }
            val initialExecutions = model.agent.statistics.value.getValue(first.endpointId).data
                .getJSONObject("total").getLong("executions")
            await(60_000) {
                (model.agent.statistics.value[first.endpointId]?.data?.getJSONObject("total")?.getLong("executions") ?: 0L) >
                    initialExecutions
            }
            assertTrue(model.agent.currentUi().results.any {
                it.ref.host == first.hostId && it.task.endedAt != null &&
                    model.agent.source.hosts.value[first.endpointId]?.snapshot?.tasks?.containsKey(it.ref.task) == false
            })
            screenshot("ai-cards")
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(popup = true, island = IslandMode.ACTIVE) } }
            runBlocking(Dispatchers.Main) {
                model.stateHolder.move("ai-2", 0, 1)
                model.stateHolder.resize("ai-2", CardSize(2, 2))
            }
            await { model.stateHolder.state.cards.any { it.id == "ai-2" && it.row == 1 && it.size == CardSize(2, 2) } }
            scenario.recreate()
            await { model.stateHolder.state.cards.any { it.id == "ai-2" && it.row == 1 && it.size == CardSize(2, 2) } }
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(enabled = false) } }
            await { model.agent.source.hosts.value.isEmpty() && model.agent.delivery.value == null }
        }
    }

    @Test
    fun reopensSavedBindingsAndRecoversOneHostAcrossBridgeRestart() {
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") && args.getString("recover") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            val hosts = model.agent.settings.value.hosts
            assertEquals(2, hosts.size)
            assertFalse(model.agent.settings.value.enabled)
            await { model.stateHolder.state.loaded }
            assertTrue(model.stateHolder.state.cards.any { it.providerType == AI_CARD })
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(enabled = true) } }
            val first = hosts[0].endpoint.endpointId
            val second = hosts[1].endpoint.endpointId
            await(18_000) {
                val states = model.agent.source.hosts.value
                states[first]?.let { !it.current && it.snapshot == null } == true && states[second]?.current == true
            }
            var previous = ""
            await(75_000) {
                val states = model.agent.source.hosts.value.values.joinToString { it.connection.name }
                if (previous != states) {
                    previous = states
                    android.util.Log.i("AgentRecoveryTest", states)
                }
                model.agent.source.hosts.value[first]?.current == true
            }
            await(45_000) {
                model.agent.source.hosts.value[second]?.connection == com.dormpanel.agent.core.AgentConnection.AUTH_FAILED
            }
            assertTrue(model.agent.source.hosts.value[first]?.current == true)
            runBlocking(Dispatchers.Main) { model.agent.configure { it.copy(enabled = false) } }
            await { model.agent.source.hosts.value.isEmpty() }
        }
    }

    @Test
    fun liveBridgeTerminalEventsRespectProviderMute() {
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") && args.getString("checkMute") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            withContextUi {
                model.agent.configure { it.copy(enabled = true, popup = true, island = IslandMode.OFF, islandSeconds = 1,
                    quietStart = 0, quietEnd = 0, mutedProviders = setOf("codex"), kinds = agentKinds.toSet()) }
            }
            try {
                await { model.agent.source.hosts.value.values.count { it.current } == 2 }
                val previous = model.agent.source.hosts.value.values.flatMap { it.snapshot?.alerts?.keys.orEmpty() }.toSet()
                val terminalKinds = setOf("COMPLETED", "FAILED", "CANCELLED")
                val end = SystemClock.elapsedRealtime() + 42_000
                var codexTerminal = false
                var otherTerminalDrawn = false
                while (SystemClock.elapsedRealtime() < end && !(codexTerminal && otherTerminalDrawn)) {
                    val shown = model.agent.delivery.value
                    if (shown != null && model.agent.isVisualPresented(shown)) {
                        assertTrue(shown.members.none { it.provider == "codex" })
                        otherTerminalDrawn = otherTerminalDrawn || shown.members.any { it.kind in terminalKinds }
                    }
                    codexTerminal = codexTerminal || model.agent.source.hosts.value.values.any { host ->
                        val snapshot = host.snapshot
                        snapshot != null && snapshot.alerts.values.any {
                            it.id !in previous && it.provider == "codex" && it.kind in terminalKinds &&
                                it.taskId !in snapshot.tasks && it.id !in snapshot.pendingNotifications
                        }
                    }
                    SystemClock.sleep(60)
                }
                assertTrue("Codex terminal alert was not consumed with its provider identity", codexTerminal)
                assertTrue("Another provider's terminal alert was not drawn", otherTerminalDrawn)
            } finally {
                withContextUi { model.agent.configure { it.copy(enabled = false, mutedProviders = emptySet()) } }
            }
        }
    }

    @Test
    fun replacesSameHostGrantWithoutShowingPreviousBindingData() {
        val encoded = args.getString("newGrant")
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") && encoded != null)
        val material = org.json.JSONObject(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT).decodeToString())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            val previous = model.agent.settings.value.hosts.single { it.endpoint.hostId == material.getString("hostId") }
            val other = model.agent.settings.value.hosts.single { it != previous }
            val before = previous.endpoint
            withContextUi { model.agent.configure { it.copy(enabled = true) } }
            await { model.agent.source.hosts.value.values.count { it.current } == 2 }
            withContextUi {
                assertTrue("acknowledge" in previous.scopes)
                assertTrue(model.agent.source.tasks(before.endpointId).getJSONArray("items").length() > 0)
                assertTrue(model.agent.source.alerts(before.endpointId).has("items"))
                model.agent.queryStatistics(before.endpointId, AgentStatisticsQuery(zone = ZoneId.systemDefault().id))
                model.agent.saveHost(before.hostId, previous.name, material.getString("url"),
                    material.getString("sha256"), before.hostId, material.getString("code"))
                assertFalse(model.agent.statistics.value.containsKey(before.endpointId))
            }
            val next = model.agent.settings.value.hosts.single { it.endpoint.hostId == before.hostId }
            assertNotEquals(before.endpointId, next.endpoint.endpointId)
            assertEquals(setOf("observe"), next.scopes)
            await { model.agent.source.hosts.value[next.endpoint.endpointId]?.current == true }
            withContextUi {
                assertTrue(runCatching { model.agent.source.tasks(before.endpointId) }.isFailure)
                assertTrue(runCatching { model.agent.acknowledge(next.endpoint.endpointId, "unused") }.isFailure)
                model.agent.configure { rules ->
                    rules.copy(hosts = rules.hosts.map { if (it == next) it.copy(enabled = false) else it })
                }
            }
            await { model.agent.source.hosts.value[next.endpoint.endpointId] == null }
            assertTrue(model.agent.source.hosts.value[other.endpoint.endpointId]?.current == true)
            withContextUi { model.agent.removeHost(next.endpoint.hostId) }
            assertFalse(model.agent.currentUi().results.any { it.ref.host == before.hostId })
            assertTrue(model.stateHolder.state.cards.any { it.configurationJson.contains(before.hostId) })
            withContextUi { model.agent.configure { it.copy(enabled = false) } }
        }
    }

    @Test
    fun existingCourseCardTakesVisualPriorityWhileAiCandidateStaysPending() {
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") && args.getString("checkCourse") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            lateinit var course: com.dormpanel.app.today.ReminderCard
            scenario.onActivity { activity ->
                model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                course = MainActivity::class.java.getDeclaredField("reminderCard").apply { isAccessible = true }
                    .get(activity) as com.dormpanel.app.today.ReminderCard
            }
            await { model.agent.settings.value.ready }
            withContextUi {
                model.agent.configure { it.copy(enabled = true, popup = true, island = IslandMode.OFF, islandSeconds = 2,
                    quietStart = 0, quietEnd = 0, sound = false, notification = false, mutedProviders = emptySet()) }
            }
            try {
                await { model.agent.source.hosts.value.values.any { it.current } }
                await(38_000) {
                    model.agent.currentUi().tasks.any { it.active && it.task.actionLabel == "Read" && it.task.requests.isEmpty() }
                }
                val stamp = java.time.Instant.now()
                scenario.onActivity {
                    assertTrue(course.show(listOf(com.dormpanel.app.today.ReminderEvent(
                        "ai-review-course", com.dormpanel.app.today.ReminderKind.COURSE, "Fixture course", "",
                        java.time.LocalDate.now(), stamp, stamp, stamp, false, null, null, null))))
                }
                await(9_000) { model.agent.source.hosts.value.values.any { it.notificationCandidates().isNotEmpty() } }
                scenario.onActivity {
                    assertTrue(course.showing)
                    assertEquals(View.GONE, it.findViewById<View>(com.dormpanel.app.R.id.agent_layer).visibility)
                    course.hide()
                }
                await(28_000) { model.agent.delivery.value?.let(model.agent::isVisualPresented) == true }
            } finally {
                withContextUi { model.agent.configure { it.copy(enabled = false) } }
            }
        }
    }

    @Test
    fun offlineNotificationRoutesColdAndWarmWithoutCrossingBindings() {
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".agentpr2.testbed") && args.getString("checkRouting") == "true")
        lateinit var endpoints: List<com.dormpanel.agent.core.AgentEndpoint>
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity { model = ViewModelProvider(it)[DashboardViewModel::class.java] }
            await { model.agent.settings.value.ready }
            endpoints = model.agent.settings.value.hosts.map { it.endpoint }
            assertEquals(2, endpoints.size)
            withContextUi { model.agent.configure { it.copy(enabled = true) } }
        }
        fun intent(endpoint: com.dormpanel.agent.core.AgentEndpoint, binding: String = endpoint.endpointId) =
            android.content.Intent(instrumentation.targetContext, MainActivity::class.java)
                .setData(AgentNoticeTarget(binding, endpoint.hostId, null, "offline-fixture").uri())
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val (first, second) = endpoints
        ActivityScenario.launch<MainActivity>(intent(first)).use { scenario ->
            fun deliver(activity: MainActivity, next: android.content.Intent) {
                val launchIntent = activity.intent
                MainActivity::class.java.getDeclaredMethod("onNewIntent", android.content.Intent::class.java)
                    .apply { isAccessible = true }.invoke(activity, next)
                // ActivityScenario matches its launch intent when tearing down this Activity.
                activity.intent = launchIntent
            }
            fun verify(endpoint: com.dormpanel.agent.core.AgentEndpoint) {
                await {
                    var matched = false
                    scenario.onActivity {
                        matched = ViewModelProvider(it)[DashboardViewModel::class.java].agentCenter.notificationHost ==
                            (endpoint.endpointId to endpoint.hostId)
                    }
                    matched
                }
            }
            verify(first)
            scenario.onActivity {
                assertEquals(first.endpointId to first.hostId, ViewModelProvider(it)[DashboardViewModel::class.java].agentCenter.notificationHost)
                deliver(it, intent(second))
            }
            instrumentation.waitForIdleSync()
            verify(second)
            scenario.onActivity {
                assertEquals(second.endpointId to second.hostId, ViewModelProvider(it)[DashboardViewModel::class.java].agentCenter.notificationHost)
                deliver(it, intent(first, "retired-endpoint"))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                assertEquals(second.endpointId to second.hostId, model.agentCenter.notificationHost)
            }
        }
    }

    private fun withContextUi(action: suspend () -> Unit) = runBlocking(Dispatchers.Main) { action() }

    private fun press() = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isDisplayed()
        override fun getDescription() = "activate visible control"
        override fun perform(uiController: UiController, view: View) {
            view.performClick()
            uiController.loopMainThreadUntilIdle()
        }
    }

    private fun await(timeout: Long = 18_000, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!predicate() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100)
        assertTrue("The expected feature state was not observed", predicate())
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(310)
        val shot = instrumentation.uiAutomation.takeScreenshot() ?: return
        instrumentation.targetContext.openFileOutput("$name.png", 0).use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }
}
