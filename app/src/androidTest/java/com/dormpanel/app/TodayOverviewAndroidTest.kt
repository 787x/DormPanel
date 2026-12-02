package com.dormpanel.app

import android.app.NotificationManager
import android.graphics.Bitmap
import android.view.View
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.schedule.*
import com.dormpanel.app.today.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.*
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class TodayOverviewAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun deadlineEditorAndDashboardFollowTodoEditsAndDeletedSource() {
        requireIsolated()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor(scenario) { vm.stateHolder.state.loaded && vm.productivity.ready }
            val state = vm.stateHolder
            var clock = ""
            var todo = ""
            scenario.onActivity {
                state.state.cards.forEach { state.delete(it.id) }
                fun add(type: String): String {
                    assertTrue(state.add(vm.catalog.candidates.first { it.providerType == type }) is LayoutMutationResult.Success)
                    return state.state.cards.last().id
                }
                clock = add("clock")
                todo = add("todo")
            }
            waitFor(scenario) { vm.productivity.writable(todo) }
            val date = vm.schedule.clock.today()
            scenario.onActivity { vm.productivity.addTodo(todo, "隔离验证待办", TodoPlan(ProductivityDate(date.plusDays(4).toString()))) }
            waitFor(scenario) { vm.productivity.state(todo).todos.isNotEmpty() && runCatching { state.backupCards() }.isSuccess }
            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(org.hamcrest.Matchers.allOf(withContentDescription("显示条件 · 始终显示"),
                withParent(hasSibling(withTagValue(org.hamcrest.Matchers.equalTo<Any>(clock)))))).perform(click())
            onView(withText("添加显示条件")).perform(click())
            onView(withText("事项截止临近")).perform(click())
            onView(withText("待办来源 · 请选择清单")).perform(click())
            onView(withText(org.hamcrest.Matchers.startsWith("本机待办 · 第"))).perform(click())
            onView(withText("截止范围 · 今天截止（含逾期）")).perform(click())
            onView(withText("未来 3 天（含逾期）")).perform(click())
            onView(withText("当前判断 · 不成立")).check(matches(isDisplayed()))
            onView(withText("保存")).perform(click())
            onView(withText("组合结果 · 不成立")).check(matches(isDisplayed()))
            onView(withText("保存")).perform(click())
            waitFor(scenario) { state.state.cards.first { it.id == clock }.visibilityRuleJson != null }
            onView(withContentDescription("显示条件 · 不成立")).perform(click())
            onView(withText(org.hamcrest.Matchers.startsWith("未来 3 天（含逾期） · 待办"))).perform(click())
            onView(withText(org.hamcrest.Matchers.startsWith("待办来源 · 本机待办"))).check(matches(isDisplayed()))
            onView(withText("截止范围 · 未来 3 天（含逾期）")).perform(click())
            onView(withText("未来 7 天（含逾期）")).perform(click())
            onView(withText("当前判断 · 成立")).check(matches(isDisplayed()))
            onView(withText("取消")).perform(click())
            onView(withText("组合结果 · 不成立")).check(matches(isDisplayed()))
            onView(withText("取消")).perform(click())
            onView(withId(R.id.dashboard_done)).perform(click())
            waitFor(scenario) { cardContainer(it, clock)?.visibility == View.INVISIBLE }

            scenario.onActivity {
                val task = vm.productivity.state(todo).todos.single()
                vm.productivity.editTodo(todo, task.id, task.text, TodoPlan(ProductivityDate(date.toString())))
            }
            waitFor(scenario) { cardContainer(it, clock)?.visibility == View.VISIBLE }
            scenario.onActivity { vm.productivity.toggleTodo(todo, vm.productivity.state(todo).todos.single().id) }
            waitFor(scenario) { cardContainer(it, clock)?.visibility == View.INVISIBLE }
            scenario.onActivity { assertTrue(state.delete(todo) is LayoutMutationResult.Success) }
            waitFor(scenario) { cardContainer(it, clock)?.visibility == View.VISIBLE }
            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(withContentDescription("显示条件 · 无法判断 · 保持显示")).perform(click())
            onView(withText("无法判断 · 所选本机待办卡片不可用")).check(matches(isDisplayed()))
        }
    }

    @Test fun overviewAndRulesWorkOnLandscapeAndPersistAcrossActivityRecreation() {
        requireIsolated()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor(scenario) { vm.stateHolder.state.loaded && vm.schedule.ready && vm.productivity.ready }
            val state = vm.stateHolder
            val today = vm.schedule.clock.today()
            val now = vm.schedule.clock.instant()
            val zone = vm.schedule.clock.zone()
            val minute = now.atZone(zone).toLocalTime().toSecondOfDay() / 60
            lateinit var clock: String
            lateinit var todo: String
            lateinit var overview: String
            scenario.onActivity {
                vm.appearance.setTheme(ThemeMode.DARK)
                state.state.cards.forEach { card -> state.delete(card.id) }
                fun add(type: String): String {
                    assertTrue(state.add(vm.catalog.candidates.first { it.providerType == type }) is LayoutMutationResult.Success)
                    return state.state.cards.last().id
                }
                clock = add("clock")
                todo = add("todo")
                assertTrue(state.resize(clock, CardSize(2, 1)) is LayoutMutationResult.Success)
                state.move(clock, 6, 0)
                state.move(todo, 6, 3)
                val courseDay = if (minute == 1439) today.plusDays(1) else today
                val start = if (courseDay == today) (minute - 5).coerceAtLeast(0) else 0
                val end = if (courseDay == today) (minute + 35).coerceAtMost(1439) else 35
                assertTrue(vm.schedule.saveEntry("操作系统", courseDay.dayOfWeek.value, start, end, "教学楼 B204"))
                val meeting = minOf(now.plusSeconds(3600), today.plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1))
                vm.schedule.saveEvent("项目碰头会", meeting.toEpochMilli(), meeting.plusSeconds(1800).toEpochMilli())
                vm.schedule.saveEvent("图书归还", now.minusSeconds(600).toEpochMilli(), now.plusSeconds(600).toEpochMilli())
                vm.productivity.addTodo(todo, "提交实验报告", TodoPlan(ProductivityDate(today.minusDays(1).toString()), TodoPriority.HIGH))
                vm.productivity.addTodo(todo, "复习第六章", TodoPlan(ProductivityDate(today.toString()), TodoPriority.HIGH))
            }
            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(withId(R.id.dashboard_add)).perform(click())
            onView(withText("今日概览")).perform(scrollTo(), click())
            onView(withId(R.id.dashboard_done)).perform(click())
            scenario.onActivity {
                overview = state.state.cards.single { it.providerType == TodayCardProvider.TYPE }.id
                assertTrue(state.move(overview, 0, 0) is LayoutMutationResult.Success)
                assertTrue(state.resize(overview, CardSize(6, 4)) is LayoutMutationResult.Success)
            }
            waitFor(scenario) { runCatching { state.backupCards() }.isSuccess }
            val done = CompletableFuture<Boolean>()
            scenario.onActivity {
                val card = state.state.cards.first { it.id == overview }
                assertTrue(state.updateTodayConfig(overview, card.configurationJson,
                    TodayConfig(TodaySection.entries.filterNot { it == TodaySection.ACADEMICS }.toSet(), "local:$todo"), done::complete) is LayoutMutationResult.Success)
            }
            assertTrue(done.get(8, TimeUnit.SECONDS))
            waitFor(scenario) { activity ->
                activity.window.decorView.findViewWithTag<TodayCardView>(overview)?.let { view ->
                    view.width > 800 && findText(view, "提交实验报告") && findText(view, "图书归还") &&
                        findText(view, "24°C") && findText(view, "19–27°C")
                } == true
            }
            screenshot("x08e-today-overview.png")

            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(withContentDescription("配置概览分区与来源")).perform(click())
            onView(withText("天气")).perform(scrollTo(), click())
            onView(withText("保存")).perform(click())
            waitFor(scenario) { activity ->
                val view = activity.window.decorView.findViewWithTag<TodayCardView>(overview)
                view != null && !findText(view, "24°C") &&
                    state.state.cards.single { it.id == overview }.let { TodaySection.WEATHER !in vm.today.config(it).sections }
            }
            onView(withContentDescription("配置概览分区与来源")).perform(click())
            onView(withText("天气")).perform(scrollTo(), click())
            onView(withText("保存")).perform(click())
            waitFor(scenario) { activity ->
                activity.window.decorView.findViewWithTag<TodayCardView>(overview)?.let { findText(it, "24°C") } == true
            }
            onView(withId(R.id.dashboard_done)).perform(click())

            val clockCard = state.state.cards.first { it.id == clock }
            onView(withId(R.id.dashboard_edit)).perform(click())
            val configure = onView(org.hamcrest.Matchers.allOf(withContentDescription("显示条件 · 始终显示"),
                withParent(hasSibling(withTagValue(org.hamcrest.Matchers.equalTo<Any>(clock))))))
            configure.perform(click())
            onView(withText("添加显示条件")).perform(click())
            onView(withText("HA 连接状态")).perform(click())
            onView(withText("已连接")).perform(click())
            onView(withText("保存")).perform(click())
            waitFor(scenario) { state.state.cards.first { it.id == clock }.visibilityRuleJson != null }
            onView(withContentDescription("显示条件 · 不成立")).perform(click())
            screenshot("x08e-visibility-rule.png")
            onView(withText("取消")).perform(click())
            val exitEdit = onView(withId(R.id.dashboard_done))
            exitEdit.perform(click())
            waitFor(scenario) { activity -> cardContainer(activity, clock)?.visibility == View.INVISIBLE }
            scenario.onActivity { assertEquals(clockCard, state.state.cards.first { it.id == clock }.copy(visibilityRuleJson = null)) }

            var backup: ByteArray? = null
            scenario.onActivity { backup = vm.layoutBackup.export() }
            scenario.recreate()
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor(scenario) { activity -> cardContainer(activity, clock)?.visibility == View.INVISIBLE }
            val bytes = checkNotNull(backup)
            assertNotNull(vm.layoutBackup.decode(bytes).cards.first { it.id == clock }.visibilityRuleJson)
            val backupOverview = vm.layoutBackup.decode(bytes).cards.first { it.id == overview }
            assertTrue(TodaySection.WEATHER in TodayConfig.decode(org.json.JSONObject(backupOverview.configurationJson)).sections)
            verifyPortalRestore(scenario, vm, bytes, clock)

            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(withContentDescription("显示条件 · 不成立")).check(matches(isDisplayed()))
            exitEdit.perform(click())
            scenario.onActivity { assertTrue(vm.stateHolder.resize(overview, CardSize(3, 2)) is LayoutMutationResult.Success) }
            waitFor(scenario) { activity ->
                activity.window.decorView.findViewWithTag<TodayCardView>(overview)?.let { it.width in 400..500 && findText(it, "操作系统") && findText(it, "24°C") && !findText(it, "19–27°C") } == true
            }
            screenshot("x08e-today-compact.png")
            onView(withSubstring("项目碰头会")).perform(click())
            waitFor(scenario) { vm.scheduleSession.mode == ScheduleMode.CALENDAR &&
                it.window.decorView.findViewWithTag<View>(overview) == null && vm.today.snapshot == null }
            scenario.onActivity {
                assertTrue(vm.stateHolder.resize(overview, CardSize(6, 4)) is LayoutMutationResult.Success)
            }
            waitFor(scenario) { runCatching { vm.stateHolder.backupCards() }.isSuccess }
        }
    }

    @Test fun systemAlarmDeliversAfterActivityFinishesAndNotificationOpensDate() {
        requireIsolated()
        val runtime = ReminderRuntime.get(context)
        val notices = context.getSystemService(NotificationManager::class.java)
        val title = "日程提醒验证 ${System.currentTimeMillis()}"
        val old = runtime.settings()
        lateinit var scheduledDate: LocalDate
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var vm: DashboardViewModel
                scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
                waitFor(scenario) { vm.schedule.ready && vm.stateHolder.state.loaded }
                scenario.onActivity {
                    assertTrue(runtime.update(ReminderSettings()))
                    assertTrue(notices.activeNotifications.none { it.notification.extras.getString("android.title") == title })
                    val start = Instant.now().plusSeconds(335)
                    scheduledDate = start.atZone(vm.schedule.clock.zone()).toLocalDate()
                    assertTrue(vm.schedule.saveEvent(title, start.toEpochMilli(), start.plusSeconds(3600).toEpochMilli()))
                    vm.stateHolder.state.cards.forEach { vm.stateHolder.delete(it.id) }
                }
                Thread.sleep(1200)
                scenario.onActivity {
                    com.dormpanel.app.today.showReminderSettings(it, vm.appearance, runtime) {}
                }
                screenshot("x08e-reminder-settings.png")
                onView(withText("取消")).perform(click())
                scenario.onActivity { assertTrue(runtime.update(ReminderSettings(true, courseLead = null, calendarLead = 5))) }
                Thread.sleep(1400)
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + 110_000
            var notification: android.service.notification.StatusBarNotification? = null
            while (notification == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                notification = notices.activeNotifications.singleOrNull { it.notification.extras.getString("android.title") == title }
                if (notification == null) Thread.sleep(500)
            }
            assertNotNull("Android did not post the scheduled calendar notification", notification)
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            try {
                checkNotNull(notification).notification.contentIntent.send()
                val activity = instrumentation.waitForMonitorWithTimeout(monitor, 8000) as? MainActivity
                assertNotNull("Notification did not open DormPanel", activity)
                instrumentation.runOnMainSync {
                    val vm = ViewModelProvider(checkNotNull(activity))[DashboardViewModel::class.java]
                    assertEquals(ScheduleMode.CALENDAR, vm.scheduleSession.mode)
                    assertEquals(scheduledDate, vm.scheduleSession.selectedDate)
                    assertTrue(runtime.update(ReminderSettings()))
                    activity.finish()
                }
            } finally { instrumentation.removeMonitor(monitor) }
            assertTrue(notices.activeNotifications.none { it.notification.extras.getString("android.title") == title })
        } finally {
            instrumentation.runOnMainSync { runtime.update(old.copy(enabled = false)) }
        }
    }

    @Test fun prepareColdTodoAlarmProbe() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coldTodo") == "true")
        requireIsolated()
        val runtime = ReminderRuntime.get(context)
        val done = CompletableFuture<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor(scenario) { vm.schedule.ready && vm.productivity.ready && vm.stateHolder.state.loaded }
            val detached = InstrumentationRegistry.getArguments().getString("detachedTodo") == "true"
            val delaySeconds = InstrumentationRegistry.getArguments().getString("todoDelaySeconds")?.toLong() ?: 135
            val start = Instant.now().plusSeconds(delaySeconds).truncatedTo(ChronoUnit.MINUTES).atOffset(ZoneOffset.UTC)
            val due = ProductivityDate(start.toLocalDate().toString(), start.toLocalTime().toString(), "+00:00")
            var owner = ""
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings()))
                val catalog = vm.catalog.candidates.first { it.providerType == "todo" }
                vm.stateHolder.state.cards.filter { it.providerType == "todo" }.forEach { vm.stateHolder.delete(it.id) }
                assertTrue(vm.stateHolder.add(catalog) is LayoutMutationResult.Success)
                owner = vm.stateHolder.state.cards.last().id
                val plan = if (detached) TodoPlan(due) else TodoPlan(due, repeat = TodoRepeat.DAILY,
                    rule = TodoRecurrence(interval = 2, count = 2))
                vm.productivity.addTodo(owner, "PR118 cold Todo probe", plan)
            }
            waitFor(scenario) { vm.productivity.state(owner).todos.any { it.text == "PR118 cold Todo probe" } }
            scenario.onActivity { runtime.todoChoices(emptySet()) { choices -> done.complete(choices.single { it.id == "local:$owner" }.label) } }
            val option = done.get(5, TimeUnit.SECONDS)
            scenario.onActivity { showReminderSettings(it, vm.appearance, runtime) {} }
            onView(withText("启用提醒")).perform(scrollTo(), click())
            onView(withText("待办提醒")).perform(scrollTo(), click())
            onView(withText("选择待办提醒来源")).perform(scrollTo(), click())
            Thread.sleep(650)
            onView(withText(option)).perform(scrollTo(), click())
            onView(withText("保存")).perform(click())
            scenario.onActivity {
                assertTrue(runtime.settings().enabled && runtime.settings().todo.enabled)
                assertEquals(setOf("local:$owner"), runtime.settings().todoSources)
                assertTrue(runtime.update(ReminderSettings(enabled = true, courseLead = null, calendarLead = null,
                    todo = DeadlineReminder(true, 0), todoSources = setOf("local:$owner"))))
                assertEquals(setOf("local:$owner"), runtime.settings().todoSources)
                assertTrue(runtime.settings().todo.enabled)
                assertEquals(0, runtime.settings().todo.lead)
                assertFalse(runtime.settings().homework.enabled)
                assertFalse(runtime.settings().exam.enabled)
            }
            if (detached) {
                scenario.onActivity { assertTrue(vm.stateHolder.delete(owner) is LayoutMutationResult.Success) }
                waitFor(scenario) { vm.stateHolder.state.cards.none { it.id == owner } && runCatching { vm.stateHolder.backupCards() }.isSuccess }
                scenario.recreate()
                waitFor(scenario) { activity -> ViewModelProvider(activity)[DashboardViewModel::class.java].let {
                    it.stateHolder.state.loaded && it.stateHolder.state.cards.none { card -> card.id == owner } && it.productivity.ready
                } }
                val checked = CompletableFuture<TodoReminderSource>()
                scenario.onActivity { runtime.todoChoices(setOf("local:$owner")) {
                    checked.complete(it.single { source -> source.id == "local:$owner" })
                } }
                val source = checked.get(7, TimeUnit.SECONDS)
                assertEquals(TodoReminderAvailability.READABLE, source.availability)
                assertEquals(due, source.items.single().due)
                assertEquals(setOf("local:$owner"), runtime.settings().todoSources)
            }
            File(context.filesDir, "pr118-cold-todo.txt").writeText("${start.toInstant().toEpochMilli()} $owner")
            Thread.sleep(1000)
        }
    }

    @Test fun verifyColdTodoDeliveryAndAdvance() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coldTodo") == "true")
        requireIsolated()
        val runtime = ReminderRuntime.get(context)
        val owner = File(context.filesDir, "pr118-cold-todo.txt").readText().substringAfter(' ')
        val notices = context.getSystemService(NotificationManager::class.java)
        val notification = notices.activeNotifications.single { it.notification.extras.getString("android.title") == "PR118 cold Todo probe" }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            notification.notification.contentIntent.send()
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 8000) as MainActivity
            onView(withContentDescription(org.hamcrest.Matchers.containsString("完成本期 · PR118 cold Todo probe")))
                .perform(scrollTo(), click())
            lateinit var vm: DashboardViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(activity)[DashboardViewModel::class.java] }
            var updated = false
            for (attempt in 1..50) {
                instrumentation.runOnMainSync {
                    val tasks = vm.productivity.state(owner).todos
                    updated = tasks.singleOrNull()?.plan?.occurrence == 1 && tasks.none { it.completed }
                }
                if (updated) break
                Thread.sleep(100)
            }
            assertTrue(updated)
            instrumentation.runOnMainSync {
                runtime.update(ReminderSettings())
                activity.finish()
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun verifyDetachedNotificationAndRetiming() {
        val phase = InstrumentationRegistry.getArguments().getString("detachedPhase")
        assumeTrue(phase in setOf("retime", "finish"))
        requireIsolated()
        val file = File(context.filesDir, "pr118-cold-todo.txt")
        val (deadline, owner) = file.readText().split(' ')
        val runtime = ReminderRuntime.get(context)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val match = notifications.activeNotifications.single { it.notification.extras.getString("android.title") == "PR118 cold Todo probe" &&
            it.notification.`when` == deadline.toLong() }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            match.notification.contentIntent.send()
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 8000) as MainActivity
            onView(withText("已保存的本机待办")).check(matches(isDisplayed()))
            onView(withSubstring("PR118 cold Todo probe")).check(matches(isDisplayed()))
            if (phase == "retime") {
                File(context.filesDir, "pr118-first-tag.txt").writeText(match.tag)
                val next = Instant.now().plusSeconds(100).truncatedTo(ChronoUnit.MINUTES).atOffset(ZoneOffset.UTC)
                val saved = CompletableFuture<Boolean>()
                val store = com.dormpanel.app.productivity.ProductivityStores.create(context)
                try {
                    store.edit(owner, { state ->
                        val task = state.todos.single()
                        check(!task.completed && task.plan.repeat == TodoRepeat.NONE)
                        val due = ProductivityDate(next.toLocalDate().toString(), next.toLocalTime().toString(), "+00:00")
                        state.copy(todos = listOf(task.copy(plan = task.plan.copy(anchor = due))))
                    }) { saved.complete(it.failure == null) }
                    assertTrue(saved.get(8, TimeUnit.SECONDS))
                } finally { store.close() }
                file.writeText("${next.toInstant().toEpochMilli()} $owner")
                Thread.sleep(1000)
            } else {
                assertNotEquals(File(context.filesDir, "pr118-first-tag.txt").readText(), match.tag)
                instrumentation.runOnMainSync { assertTrue(runtime.update(ReminderSettings())) }
            }
            onView(withText("关闭")).perform(click())
            instrumentation.runOnMainSync { activity.finish() }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun unavailableTodoSettingsWarnAndCanRemoveMissingSource() {
        requireIsolated()
        val runtime = ReminderRuntime.get(context)
        val old = runtime.settings()
        val missing = "local:${java.util.UUID.randomUUID()}"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    assertTrue(runtime.update(ReminderSettings(enabled = true,
                        todo = DeadlineReminder(true, 15), todoSources = setOf(missing))))
                    showReminderSettings(it, vm.appearance, runtime) {}
                }
                Thread.sleep(1200)
                onView(withText("已选择 1 个待办来源 · 当前可读取 0")).perform(scrollTo()).check(matches(isDisplayed()))
                onView(withSubstring(TODO_UNAVAILABLE_WARNING)).perform(scrollTo()).check(matches(isDisplayed()))
                onView(withText("保存")).perform(click())
                onView(withText("返回检查")).perform(click())
                assertEquals(setOf(missing), runtime.settings().todoSources)
                onView(withText("选择待办提醒来源")).perform(scrollTo(), click())
                val option = "本机待办 · ${missing.takeLast(8)} · 本机待办记录已不存在"
                onView(withText(option)).perform(scrollTo(), click())
                onView(withText("待办提醒")).perform(scrollTo(), click())
                onView(withText("保存")).perform(click())
                scenario.onActivity {
                    assertTrue(runtime.settings().todoSources.isEmpty())
                    assertFalse(runtime.settings().todo.enabled)
                }
            }
        } finally {
            instrumentation.runOnMainSync { runtime.update(old) }
        }
    }

    @Test fun prepareColdProcessAlarmProbe() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coldProbe") == "true")
        requireIsolated()
        val runtime = ReminderRuntime.get(context)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor(scenario) { vm.schedule.ready }
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                val start = Instant.now().plusSeconds(350)
                val title = InstrumentationRegistry.getArguments().getString("coldProbeTitle") ?: "PR117 cold process probe"
                assertTrue(vm.schedule.saveEvent(title, start.toEpochMilli(),
                    start.plusSeconds(900).toEpochMilli()))
            }
            Thread.sleep(1200)
            scenario.onActivity { assertTrue(runtime.update(ReminderSettings(true, courseLead = null, calendarLead = 5))) }
            Thread.sleep(1400)
        }
    }

    private fun verifyPortalRestore(scenario: ActivityScenario<MainActivity>, vm: DashboardViewModel,
        bytes: ByteArray, id: String) {
        val confirmed = CompletableFuture<Boolean>()
        val cleared = CompletableFuture<Boolean>()
        scenario.onActivity {
            val card = vm.stateHolder.state.cards.first { it.id == id }
            vm.stateHolder.updateVisibilityRule(id, card.visibilityRuleJson, null, cleared::complete)
        }
        assertTrue(cleared.get(8, TimeUnit.SECONDS))
        scenario.onActivity {
            val portal = com.dormpanel.app.lan.LayoutFilePortal(vm.layoutBackup)
            assertTrue(portal.upload("layout-test", bytes))
            portal.prepareRestore("layout-test").invoke { result ->
                val review = result.getOrThrow()
                assertTrue(review.impact.contains("1 张卡片包含显示条件"))
                review.execute { success, _ -> portal.close(); confirmed.complete(success == true) }
            }
        }
        assertTrue(confirmed.get(8, TimeUnit.SECONDS))
        waitFor(scenario) { cardContainer(it, id)?.visibility == View.INVISIBLE }
    }

    private fun requireIsolated() {
        check(context.packageName in setOf("com.dormpanel.app.pr117verify", "com.dormpanel.app.pr118verify",
            "com.dormpanel.app.pr118review", "com.dormpanel.app.pr119verify") || context.packageName.endsWith(".testbed")) {
            "This test needs an isolated X08E test package"
        }
    }

    private fun cardContainer(activity: MainActivity, card: String) =
        activity.window.decorView.findViewWithTag<View>(card)?.parent as? View

    private fun findText(view: View, text: String): Boolean =
        if (view is TextView) view.text.contains(text)
        else view is android.view.ViewGroup && (0 until view.childCount).any { findText(view.getChildAt(it), text) }

    private fun waitFor(scenario: ActivityScenario<MainActivity>, check: (MainActivity) -> Boolean) {
        repeat(100) {
            var ready = false
            scenario.onActivity { ready = check(it) }
            if (ready) return
            Thread.sleep(50)
        }
        fail("X08E did not reach the expected state")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(550)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        requireNotNull(bitmap)
        File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
