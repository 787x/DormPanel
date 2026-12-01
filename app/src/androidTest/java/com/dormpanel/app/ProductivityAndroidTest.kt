package com.dormpanel.app

import android.view.View
import android.widget.DatePicker
import android.widget.TimePicker
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.card.CardInteractionScope
import com.dormpanel.app.dashboard.card.ClockTiming
import com.dormpanel.app.dashboard.catalog.CardCategory
import com.dormpanel.app.dashboard.layout.*
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.dashboard.persistence.RawDashboardCard
import com.dormpanel.app.productivity.*
import com.dormpanel.app.schedule.*
import org.hamcrest.Matchers.*
import org.junit.*
import org.junit.Assert.*
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ProductivityAndroidTest {
    @get:Rule val persistence = IsolatedDashboardRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var savedAppearance: AppearanceState
    private lateinit var savedHa: com.dormpanel.app.ha.HaConnectionSettings
    @Before fun prepare() {
        val context = instrumentation.targetContext
        savedAppearance = PreferencesAppearanceStore(context).read()
        savedHa = com.dormpanel.app.ha.HaSettingsStore(context).read()
        com.dormpanel.app.ha.HaSettingsStore(context).write(savedHa.copy(mode = com.dormpanel.app.ha.BackendMode.DEMO))
    }
    @After fun restore() {
        PreferencesAppearanceStore(instrumentation.targetContext).write(savedAppearance)
        com.dormpanel.app.ha.HaSettingsStore(instrumentation.targetContext).write(savedHa)
    }
    private fun model(activity: MainActivity) = ViewModelProvider(activity)[DashboardViewModel::class.java]
    private fun ready(scenario: ActivityScenario<MainActivity>) {
        val deadline = System.currentTimeMillis() + 8000
        var ready = false
        while (!ready && System.currentTimeMillis() < deadline) {
            scenario.onActivity { ready = model(it).stateHolder.state.loaded && model(it).productivity.ready }
            if (!ready) Thread.sleep(30)
        }
        assertTrue(ready)
    }
    private fun awaitProductivity(scenario: ActivityScenario<MainActivity>, condition: (ProductivitySource) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        do {
            var received = false
            scenario.onActivity { received = condition(model(it).productivity) }
            if (received) return
            Thread.sleep(20)
        } while (System.nanoTime() < deadline)
        fail("Room 回执超时")
    }
    private fun card(id: String) = allOf(withTagValue(equalTo(id)), isAssignableFrom(ProductivityCardView::class.java))
    private fun add(scenario: ActivityScenario<MainActivity>, vararg types: String): List<String> {
        val ids = mutableListOf<String>()
        scenario.onActivity { activity ->
            val vm = model(activity)
            vm.stateHolder.state.cards.toList().forEach { vm.stateHolder.delete(it.id) }
            types.forEach { type ->
                assertTrue(vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == type }) is LayoutMutationResult.Success)
                ids += vm.stateHolder.state.cards.last().id
            }
        }
        return ids
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(300) // Wait for the compositor to present the frame after UI mutations.
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "productivity-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
    @Test fun todoCardAndListDistinguishTitlesDatesAndPriority() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            scenario.onActivity {
                val vm = model(it)
                vm.appearance.setTheme(ThemeMode.DARK)
                vm.stateHolder.resize(id, CardSize(3, 3))
                val date = java.time.LocalDate.now()
                vm.productivity.addTodo(id, "交实验报告", TodoPlan(ProductivityDate(date.minusDays(1).toString()), TodoPriority.HIGH))
                vm.productivity.addTodo(id, "预习本周习题", TodoPlan(ProductivityDate(date.plusDays(1).toString())))
                vm.productivity.addTodo(id, "整理资料", TodoPlan(priority = TodoPriority.LOW))
            }
            awaitProductivity(scenario) { it.state(id).todos.size == 3 }
            scenario.onActivity { activity ->
                val view = activity.window.decorView.findViewWithTag<ProductivityCardView>(id)
                val body = view.getChildAt(1) as android.widget.TextView
                val text = body.text as android.text.Spanned
                fun color(word: String): Int {
                    val start = text.indexOf(word)
                    assertTrue(start >= 0)
                    return text.getSpans(start, start + word.length, android.text.style.ForegroundColorSpan::class.java)
                        .single().foregroundColor
                }
                assertTrue(text.toString().startsWith("• 交实验报告\n"))
                assertNotEquals(color("逾期"), color("高优先级"))
                assertNotEquals(color("高优先级"), color("低优先级"))
                assertTrue(text.getSpans(0, text.length, android.text.style.RelativeSizeSpan::class.java)
                    .all { it.sizeChange < 1f })
            }
            screenshot("pr117-todo-card")
            onView(card(id)).perform(click())
            onView(allOf(withSubstring("交实验报告"), withSubstring("高优先级"))).check(matches(isDisplayed()))
            screenshot("pr117-todo-list")
        }
    }

    @Test fun compactTodoSeparatesTitleFromOneMetadataLine() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            scenario.onActivity { activity ->
                val vm = model(activity)
                val yesterday = java.time.LocalDate.now().minusDays(1).toString()
                repeat(9) { index ->
                    vm.productivity.addTodo(id, "任务${index + 1}需提交的实验报告与相关资料", TodoPlan(
                        ProductivityDate(yesterday, "16:30", java.time.ZonedDateTime.now().offset.id
                            .let { if (it == "Z") "+00:00" else it }), TodoPriority.HIGH))
                }
            }
            awaitProductivity(scenario) { it.state(id).todos.size == 9 }
            listOf(CardSize(2, 1) to 1, CardSize(2, 2) to 3).forEach { (size, minimum) ->
                scenario.onActivity {
                    assertTrue(model(it).stateHolder.resize(id, size) is LayoutMutationResult.Success)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val card = activity.window.decorView.findViewWithTag<ProductivityCardView>(id)
                    val body = card.getChildAt(1) as android.widget.TextView
                    val layout = requireNotNull(body.layout)
                    assertTrue("Expected at least $minimum complete tasks", layout.lineCount >= minimum * 2)
                    assertEquals("Every title must have its status line", 0, layout.lineCount % 2)
                    for (line in 0 until layout.lineCount step 2) {
                        fun textAt(index: Int) = body.text.subSequence(layout.getLineStart(index), layout.getLineEnd(index)).toString()
                        val title = textAt(line)
                        val metadata = textAt(line + 1)
                        assertTrue(title, title.startsWith("• "))
                        assertFalse(metadata, metadata.startsWith("• "))
                        assertTrue(title, title.contains("需提交的实验报告") && !title.contains("逾期"))
                        assertTrue(metadata, metadata.contains("逾期") && metadata.contains("16:30") && metadata.contains("高优先级"))
                        assertEquals("Task metadata must be visible", 0, layout.getEllipsisCount(line + 1))
                    }
                    assertTrue(card.getChildAt(2).bottom <= card.height - card.paddingBottom)
                }
                screenshot("pr117-todo-compact-${size.rowSpan}")
            }
        }
    }

    @Test fun todoTallSizesUseAvailableHeightAndSurviveRestore() {
        var id = ""
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            id = add(scenario, "todo").single()
            scenario.onActivity { activity ->
                val vm = model(activity)
                val policy = vm.registry.provider("todo")!!.sizePolicy
                assertEquals(CardSize(2, 3), policy.snap(CardSize(2, 3), CardSize(8, 6)))
                assertTrue(policy.allows(CardSize(2, 6)))
                assertTrue(policy.allows(CardSize(8, 6)))
                assertFalse(policy.allows(CardSize(1, 3)))
                repeat(30) { vm.productivity.addTodo(id, "Task ${it + 1}") }
                assertTrue(vm.stateHolder.resize(id, CardSize(2, 2)) is LayoutMutationResult.Success)
            }
            instrumentation.waitForIdleSync()
            var compactLines = 0
            fun checkPreview(activity: MainActivity): Int {
                val view = activity.window.decorView.findViewWithTag<ProductivityCardView>(id)
                val body = view.getChildAt(1) as android.widget.TextView
                val detail = view.getChildAt(2)
                assertTrue(body.lineCount > 0)
                assertTrue("Task count must fit inside the card", detail.bottom <= view.height - view.paddingBottom)
                assertTrue("Preview must not overlap the count", body.bottom <= detail.top)
                return body.maxLines
            }
            scenario.onActivity { activity ->
                compactLines = checkPreview(activity)
                assertTrue(model(activity).stateHolder.resize(id, CardSize(2, 3)) is LayoutMutationResult.Success)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertTrue("A taller Todo must show more lines", checkPreview(activity) > compactLines)
                val placed = model(activity).stateHolder.state.cards.single()
                val repaired = DashboardLayoutRepair(DashboardGridPolicy.definition, model(activity).registry)
                    .repair(listOf(RawDashboardCard.from(placed)))
                assertEquals(listOf(placed), repaired.cards)
                assertTrue(repaired.quarantine.isEmpty())
            }
            screenshot("todo-2x3")
            listOf(CardSize(2, 6), CardSize(3, 4), CardSize(8, 6), CardSize(2, 1), CardSize(2, 3)).forEach { size ->
                scenario.onActivity { activity ->
                    assertTrue(model(activity).stateHolder.resize(id, size) is LayoutMutationResult.Success)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { checkPreview(it) }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity { activity ->
                assertEquals(CardSize(2, 3), model(activity).stateHolder.state.cards.single { it.id == id }.size)
                assertEquals(30, model(activity).productivity.state(id).todos.size)
            }
        }
    }
    @Test fun catalogPickerIndependentOwnersRepairAndEditMode() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity { activity ->
                val vm = model(activity)
                assertEquals(setOf("todo", "memo", "timer", "calendar", "timetable"), vm.catalog.candidates.filter { it.category == CardCategory.PRODUCTIVITY }.map { it.providerType }.toSet())
                assertTrue(vm.catalog.candidates.any { it.providerType == "clock" })
                assertTrue(vm.catalog.candidates.any { it.providerType == "light" })
                vm.stateHolder.state.cards.toList().forEach { vm.stateHolder.delete(it.id) }
            }
            onView(withId(R.id.dashboard_edit)).perform(click())
            repeat(2) {
                onView(withId(R.id.dashboard_add)).perform(click())
                onView(withText("Productivity")).perform(click())
                onView(withContentDescription("Add Todo")).perform(click())
            }
            onView(withId(R.id.dashboard_done)).perform(click())
            scenario.onActivity { activity ->
                val vm = model(activity); val cards = vm.stateHolder.state.cards
                assertEquals(2, cards.map { it.id }.distinct().size)
                var layoutNotifications = 0
                val observe: (com.dormpanel.app.dashboard.DashboardUiState) -> Unit = { layoutNotifications++ }
                vm.stateHolder.addListener(observe)
                val initialNotifications = layoutNotifications
                vm.productivity.addTodo(cards[0].id, "Only first")
                assertEquals(initialNotifications, layoutNotifications)
                vm.stateHolder.removeListener(observe)
                assertTrue(vm.productivity.state(cards[1].id).todos.isEmpty())
                val repaired = DashboardLayoutRepair(DashboardGridPolicy.definition, vm.registry).repair(cards.map(RawDashboardCard::from))
                assertEquals(cards, repaired.cards); assertTrue(repaired.quarantine.isEmpty())
                val allTypes = listOf("todo", "memo", "timer").mapIndexed { index, type -> PlacedCard("repair-$type", type, index * 2, 0, CardSize(2, 2)) }
                val allRepaired = DashboardLayoutRepair(DashboardGridPolicy.definition, vm.registry).repair(allTypes.map(RawDashboardCard::from))
                assertEquals(allTypes, allRepaired.cards); assertTrue(allRepaired.quarantine.isEmpty())
                val before = vm.productivity.state(cards[0].id)
                assertTrue(vm.stateHolder.move(cards[0].id, 0, 3) is LayoutMutationResult.Success)
                assertTrue(vm.stateHolder.resize(cards[0].id, CardSize(3, 2)) is LayoutMutationResult.Success)
                assertEquals(before, vm.productivity.state(cards[0].id))
                vm.stateHolder.delete(cards[0].id)
                assertEquals(before, vm.productivity.state(cards[0].id))
                listOf("todo", "memo", "timer").forEach { type ->
                    val provider = vm.registry.provider(type)!!
                    val view = provider.createView(activity)
                    provider.bind(view, PlacedCard("edit-$type", type, 0, 0, CardSize(2, 2)), CardInteractionScope(false) { fail("claimed disabled interaction") })
                    assertFalse(view.performClick())
                    if (type == "timer") {
                        fun visit(v: View) {
                            if (v is android.widget.Button) { assertFalse(v.isEnabled); v.performClick() }
                            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i))
                        }
                        visit(view)
                        assertEquals(TimerStatus.READY, vm.productivity.state("edit-timer").timer.status)
                    }
                }
            }
        }
    }
    @Test fun todoAndMemoDialogsPersistAcrossActivityAndSourceRecreation() {
        var ids = emptyList<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); ids = add(scenario, "todo", "todo", "memo", "memo")
            onView(card(ids[0])).perform(click())
            onView(withHint(R.string.productivity_task_hint)).perform(replaceText("First task"), closeSoftKeyboard())
            onView(withText(R.string.productivity_add)).perform(click())
            onView(withText("First task")).perform(click())
            scenario.onActivity { assertTrue(model(it).productivity.state(ids[0]).todos.single().completed) }
            onView(withText("First task")).perform(click())
            onView(withText(R.string.productivity_edit)).perform(click())
            onView(withTagValue(equalTo("productivity-todo-text"))).perform(replaceText("Edited task"), closeSoftKeyboard())
            onView(withText(R.string.productivity_save)).perform(click())
            onView(withText(R.string.productivity_delete)).perform(click())
            onView(withHint(R.string.productivity_task_hint)).perform(replaceText("Retained task"), closeSoftKeyboard())
            onView(withText(R.string.productivity_add)).perform(click())
            screenshot("todo-editor")
            onView(withText(android.R.string.cancel)).perform(click())
            onView(card(ids[1])).perform(click())
            onView(withHint(R.string.productivity_task_hint)).perform(replaceText("Second list"), closeSoftKeyboard())
            onView(withText(R.string.productivity_add)).perform(click())
            onView(withText(android.R.string.cancel)).perform(click())
            onView(card(ids[2])).perform(click())
            onView(isAssignableFrom(android.widget.EditText::class.java)).perform(replaceText("Line one\nLine two"), closeSoftKeyboard())
            screenshot("memo-editor")
            onView(withText(R.string.productivity_save)).perform(click())
            onView(card(ids[2])).perform(click())
            onView(withText(R.string.productivity_clear)).perform(click())
            onView(withText(android.R.string.cancel)).perform(click())
            onView(card(ids[3])).perform(click())
            onView(isAssignableFrom(android.widget.EditText::class.java)).perform(replaceText("Other\nnote"), closeSoftKeyboard())
            onView(withText(R.string.productivity_save)).perform(click())
            scenario.recreate(); ready(scenario)
            scenario.onActivity { assertEquals("Line one\nLine two", model(it).productivity.state(ids[2]).memo) }
            screenshot("home-dark")
            scenario.onActivity { model(it).appearance.setTheme(ThemeMode.LIGHT) }
            screenshot("home-light")
            onView(card(ids[2])).perform(click())
            screenshot("memo-light")
            onView(withText(android.R.string.cancel)).perform(click())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity { activity ->
                val source = model(activity).productivity
                assertEquals("Retained task", source.state(ids[0]).todos.single().text)
                assertEquals("Second list", source.state(ids[1]).todos.single().text)
                assertEquals("Line one\nLine two", source.state(ids[2]).memo)
                assertEquals("Other\nnote", source.state(ids[3]).memo)
            }
            onView(card(ids[3])).perform(click())
            onView(withText(R.string.productivity_clear)).perform(click())
            onView(withText(R.string.productivity_save)).perform(click())
            scenario.onActivity { assertEquals("", model(it).productivity.state(ids[3]).memo) }
        }
    }

    private fun selectDeadlineDate(year: Int, month: Int, day: Int) {
        onView(withContentDescription(startsWith("截止日期"))).perform(scrollTo(), click())
        onView(isAssignableFrom(DatePicker::class.java)).perform(object : ViewAction {
            override fun getConstraints() = isAssignableFrom(DatePicker::class.java)
            override fun getDescription() = "select a date in the system picker"
            override fun perform(controller: UiController, view: View) {
                (view as DatePicker).updateDate(year, month - 1, day)
                controller.loopMainThreadUntilIdle()
            }
        })
        onView(withId(android.R.id.button1)).perform(click())
    }

    @Test fun todoDeadlineTimeUsesLocalPickerAndCanReturnToDateOnly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            onView(card(id)).perform(click())
            onView(withText("添加带日期或优先级的任务")).perform(click())
            onView(withTagValue(equalTo("productivity-todo-text"))).perform(replaceText("选时测试"), closeSoftKeyboard())
            selectDeadlineDate(2027, 1, 15)
            onView(withContentDescription(startsWith("截止时间"))).perform(scrollTo(), click())
            onView(isAssignableFrom(TimePicker::class.java)).perform(object : ViewAction {
                override fun getConstraints() = isAssignableFrom(TimePicker::class.java)
                override fun getDescription() = "select 19:30 in the system picker"
                override fun perform(controller: UiController, view: View) {
                    (view as TimePicker).apply { hour = 19; minute = 30 }
                    controller.loopMainThreadUntilIdle()
                }
            })
            onView(withId(android.R.id.button1)).perform(click())
            onView(withText("时间  19:30")).check(matches(isDisplayed()))
            screenshot("pr117-todo-deadline")
            onView(withText(R.string.productivity_save)).perform(click())
            val local = java.time.LocalDateTime.of(2027, 1, 15, 19, 30)
            val expected = local.atZone(ZoneId.systemDefault()).toInstant().plusMillis(1)
            awaitProductivity(scenario) {
                it.state(id).todos.singleOrNull()?.plan?.due()?.overdueBoundary(ZoneId.systemDefault()) == expected
            }
            onView(allOf(withText(R.string.productivity_edit), hasSibling(withSubstring("选时测试")))).perform(click())
            onView(withText("仅保留日期")).perform(scrollTo(), click())
            onView(withText(R.string.productivity_save)).perform(click())
            awaitProductivity(scenario) { it.state(id).todos.singleOrNull()?.plan?.due() == ProductivityDate("2027-01-15") }
        }
    }

    @Test fun todoPlanEditorAndAdvanceAt1280By800() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            onView(card(id)).perform(click())
            onView(withText("添加带日期或优先级的任务")).perform(click())
            onView(withTagValue(equalTo("productivity-todo-text")))
                .perform(replaceText("月底作业"), closeSoftKeyboard())
            selectDeadlineDate(2024, 1, 31)
            onView(withContentDescription("优先级")).perform(scrollTo(), click())
            onView(withText("高")).perform(click())
            onView(withContentDescription("重复")).perform(scrollTo(), click())
            onView(withText("每月")).perform(click())
            screenshot("pr116-plan")
            onView(withText(R.string.productivity_save)).perform(click())
            val before = allOf(withSubstring("月底作业"), withSubstring("2024-01-31"))
            onView(before).perform(click())
            onView(allOf(withSubstring("月底作业"), withSubstring("2024-02-29"))).check(matches(isDisplayed()))
            scenario.onActivity {
                val task = model(it).productivity.state(id).todos.single()
                assertFalse(task.completed)
                assertEquals(1, task.plan.occurrence)
                assertEquals("2024-01-31", task.plan.anchor?.date)
            }
            screenshot("pr116-advanced")
        }
    }

    @Test fun visibleTodoCardRefreshesAtCivilAndTimedBoundaries() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            scenario.onActivity {
                val source = model(it).productivity
                source.addTodo(id, "日期", TodoPlan(ProductivityDate("2026-04-01")))
                source.addTodo(id, "定时", TodoPlan(ProductivityDate("2026-04-02", "08:01", "+08:00")))
            }
            awaitProductivity(scenario) { it.state(id).todos.size == 2 }
            scenario.onActivity { activity ->
                val source = model(activity).productivity
                val original = source.state(id)
                val view = activity.window.decorView.findViewWithTag<ProductivityCardView>(id)
                val body = view.getChildAt(1) as android.widget.TextView
                var now = Instant.parse("2026-04-01T23:59:59.500Z").toEpochMilli()
                val pending = linkedMapOf<Runnable, Long>()
                view.replaceTodoTimingForTest(object : ClockTiming {
                    override fun nowMillis() = now
                    override fun schedule(view: View, callback: Runnable, delayMillis: Long) { pending[callback] = delayMillis }
                    override fun cancel(view: View, callback: Runnable) { pending.remove(callback) }
                }) { ZoneId.of("UTC") }
                fun step(expectedDelay: Long) {
                    val (callback, delay) = pending.entries.single()
                    assertEquals(expectedDelay, delay)
                    pending.remove(callback)
                    now += delay
                    callback.run()
                }
                assertFalse(body.text.contains("逾期"))
                step(500)
                assertTrue(body.text.lineSequence().filter { "截止" in it }.first().contains("逾期"))
                assertFalse(body.text.lineSequence().filter { "截止" in it }.last().contains("逾期"))
                step(60_001)
                assertTrue(body.text.lineSequence().filter { "截止" in it }.all { it.contains("逾期") })
                assertTrue(pending.isEmpty())
                assertEquals(original, source.state(id))
            }
        }
    }

    @Test fun todoDraftsWaitForReceiptsAndStayAfterFailureOrConflict() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            val receipts = LinkedBlockingQueue<() -> Unit>()
            fun hold() = scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt -> receipts.add { deliver(receipt) } }
                }
            }
            fun reject() = scenario.onActivity { activity ->
                val snapshot = model(activity).productivity.state(id)
                persistence.interceptNextProductivityEdit = { _, deliver ->
                    receipts.add { deliver(ProductivityWrite(snapshot, IllegalStateException("test disk rejection"))) }
                }
            }
            fun release() {
                val deliver = requireNotNull(receipts.poll(8, TimeUnit.SECONDS))
                instrumentation.runOnMainSync(deliver)
            }
            val quick = onView(withHint(R.string.productivity_task_hint))
            val draft = onView(withTagValue(equalTo("productivity-todo-text")))
            val day = onView(withContentDescription(startsWith("截止日期")))
            val save = onView(withText(R.string.productivity_save))
            val status = onView(withTagValue(equalTo("productivity-todo-save-status")))
            fun advanced() = onView(withText("添加带日期或优先级的任务")).perform(click())

            onView(card(id)).perform(click())
            quick.perform(replaceText("快速提交"), closeSoftKeyboard())
            reject()
            onView(withText(R.string.productivity_add)).perform(click())
            release()
            quick.check(matches(withText("快速提交")))
            status.check(matches(withSubstring("保存失败")))
            hold()
            onView(withText(R.string.productivity_add)).perform(click())
            quick.check(matches(withText("快速提交")))
            onView(withText("正在保存…")).check(matches(not(isEnabled())))
            release()
            quick.check(matches(withText("")))
            awaitProductivity(scenario) { it.state(id).todos.size == 1 }

            advanced()
            draft.perform(replaceText("日期草稿"), closeSoftKeyboard())
            selectDeadlineDate(2026, 12, 31)
            onView(withContentDescription("优先级")).perform(scrollTo(), click())
            onView(withText("高")).perform(click())
            onView(withContentDescription("重复")).perform(scrollTo(), click())
            onView(withText("每月")).perform(click())
            reject()
            save.perform(click())
            draft.check(matches(withText("日期草稿")))
            release()
            status.check(matches(withSubstring("保存失败")))
            day.check(matches(withSubstring("2026-12-31")))
            save.check(matches(isEnabled()))
            hold()
            save.perform(click())
            draft.check(matches(withText("日期草稿")))
            release()
            awaitProductivity(scenario) {
                it.state(id).todos.any { task -> task.text == "日期草稿" &&
                    task.plan.priority == TodoPriority.HIGH && task.plan.repeat == TodoRepeat.MONTHLY }
            }
            draft.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())

            onView(allOf(withText(R.string.productivity_edit), hasSibling(withSubstring("日期草稿")))).perform(click())
            draft.perform(replaceText("日期修改"), closeSoftKeyboard())
            hold()
            save.perform(click())
            draft.check(matches(withText("日期修改")))
            day.check(matches(withSubstring("2026-12-31")))
            release()
            awaitProductivity(scenario) { it.state(id).todos.any { task -> task.text == "日期修改" } }
            draft.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())

            val editQuick = allOf(withText(R.string.productivity_edit), hasSibling(withText("快速提交")))
            onView(editQuick).perform(click())
            draft.perform(replaceText("冲突草稿"), closeSoftKeyboard())
            scenario.onActivity { activity ->
                val source = model(activity).productivity
                val first = source.state(id).todos.first()
                source.editTodo(id, first.id, "另一次修改", expected = first)
            }
            awaitProductivity(scenario) { it.state(id).todos.first().text == "另一次修改" }
            save.perform(click())
            awaitProductivity(scenario) { it.writeFailed(id) }
            status.check(matches(withSubstring("任务已变化")))
            draft.check(matches(withText("冲突草稿")))
        }
    }

    @Test fun todoUnknownSaveChecksIdentityAndLateReceiptLeavesNewEditorOpen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "todo").single()
            val receipts = LinkedBlockingQueue<() -> Unit>()
            val draft = onView(withTagValue(equalTo("productivity-todo-text")))
            val save = onView(withText(R.string.productivity_save))
            fun advanced() = onView(withText("添加带日期或优先级的任务")).perform(click())
            onView(card(id)).perform(click())
            advanced()
            draft.perform(replaceText("一次新增"), closeSoftKeyboard())
            scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt ->
                        assertNull(receipt.failure)
                        deliver(ProductivityWrite(null, IllegalStateException("test lost receipt")))
                    }
                }
            }
            save.perform(click())
            awaitProductivity(scenario) { !it.writable(id) }
            draft.check(matches(withText("一次新增")))
            onView(withText("核对保存结果")).perform(click())
            awaitProductivity(scenario) { it.state(id).todos.singleOrNull()?.text == "一次新增" }
            draft.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())

            advanced()
            draft.perform(replaceText("已经入队"), closeSoftKeyboard())
            scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt -> receipts.add { deliver(receipt) } }
                }
            }
            save.perform(click())
            onView(withText(android.R.string.cancel)).perform(click())
            advanced()
            draft.perform(replaceText("新的草稿"), closeSoftKeyboard())
            val deliver = requireNotNull(receipts.poll(8, TimeUnit.SECONDS))
            instrumentation.runOnMainSync(deliver)
            draft.check(matches(withText("新的草稿")))
            awaitProductivity(scenario) { it.state(id).todos.map { task -> task.text } == listOf("一次新增", "已经入队") }
        }
    }

    @Test fun memoDraftAndClearAwaitTheirOwnSaveReceipts() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "memo").single()
            val receipts = LinkedBlockingQueue<() -> Unit>()
            val edit = onView(isAssignableFrom(android.widget.EditText::class.java))
            val save = onView(withText(R.string.productivity_save))
            fun hold() = scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt -> receipts.add { deliver(receipt) } }
                }
            }
            fun release() {
                val deliver = requireNotNull(receipts.poll(8, TimeUnit.SECONDS))
                instrumentation.runOnMainSync(deliver)
            }
            onView(card(id)).perform(click())
            edit.perform(replaceText("原始备忘\n第二行"), closeSoftKeyboard())
            hold()
            save.perform(click())
            edit.check(matches(withText("原始备忘\n第二行")))
            onView(withText("正在保存…")).check(matches(not(isEnabled())))
            onView(withText(R.string.productivity_clear)).check(matches(not(isEnabled())))
            release()
            awaitProductivity(scenario) { it.state(id).memo == "原始备忘\n第二行" }
            edit.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())

            onView(card(id)).perform(click())
            onView(withText(R.string.productivity_clear)).perform(click())
            scenario.onActivity { activity ->
                val state = model(activity).productivity.state(id)
                persistence.interceptNextProductivityEdit = { _, deliver ->
                    receipts.add { deliver(ProductivityWrite(state, IllegalStateException("test write rejection"))) }
                }
            }
            save.perform(click())
            release()
            onView(withTagValue(equalTo("productivity-memo-save-status"))).check(matches(withSubstring("保存失败")))
            edit.check(matches(withText("")))
            scenario.onActivity { assertEquals("原始备忘\n第二行", model(it).productivity.state(id).memo) }
            hold()
            save.perform(click())
            edit.check(matches(withText("")))
            release()
            awaitProductivity(scenario) { it.state(id).memo.isEmpty() }
            edit.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        }
    }

    @Test fun memoUntrustedSaveSurvivesRenderAndLateReceiptLeavesNewDraftUntouched() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val id = add(scenario, "memo").single()
            val receipts = LinkedBlockingQueue<() -> Unit>()
            val edit = onView(isAssignableFrom(android.widget.EditText::class.java))
            val save = onView(withText(R.string.productivity_save))
            onView(card(id)).perform(click())
            edit.perform(replaceText("已提交待核对\n原样保留"), closeSoftKeyboard())
            scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt ->
                        assertNull(receipt.failure)
                        deliver(ProductivityWrite(null, IllegalStateException("test lost receipt")))
                    }
                }
            }
            save.perform(click())
            awaitProductivity(scenario) { !it.writable(id) }
            edit.check(matches(withText("已提交待核对\n原样保留")))
            onView(withText("核对保存结果")).perform(click())
            awaitProductivity(scenario) { it.state(id).memo == "已提交待核对\n原样保留" }
            edit.check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())

            onView(card(id)).perform(click())
            edit.perform(replaceText("旧编辑器提交"), closeSoftKeyboard())
            scenario.onActivity {
                persistence.interceptNextProductivityEdit = { write, deliver ->
                    write { receipt -> receipts.add { deliver(receipt) } }
                }
            }
            save.perform(click())
            onView(withText(android.R.string.cancel)).perform(click())
            onView(card(id)).perform(click())
            edit.perform(replaceText("新编辑器草稿"), closeSoftKeyboard())
            val deliver = requireNotNull(receipts.poll(8, TimeUnit.SECONDS))
            instrumentation.runOnMainSync(deliver)
            edit.check(matches(withText("新编辑器草稿")))
            awaitProductivity(scenario) { it.state(id).memo == "旧编辑器提交" }
            save.perform(click())
            awaitProductivity(scenario) { it.writeFailed(id) }
            onView(withTagValue(equalTo("productivity-memo-save-status"))).check(matches(withSubstring("其他操作修改")))
            edit.check(matches(withText("新编辑器草稿")))
        }
    }

    @Test fun timetableShowsAndCompletesLinkedHomework() {
        val url = InstrumentationRegistry.getArguments().getString("pr116AcademicUrl")
        Assume.assumeNotNull(url)
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".pr116verify"))
        check(Regex("http://127[.]0[.]0[.]1:[0-9]+/pr116-[0-9a-f-]{36}/").matches(requireNotNull(url)))
        val name = "pr116-academics-${UUID.randomUUID()}.db"
        val store = RoomScheduleStore(Room.databaseBuilder(context, ScheduleDatabase::class.java, name).build(),
            profiles = TermScheduleProfileStore(context))
        fun <T> await(call: ((Result<T>) -> Unit) -> Unit): T {
            val queue = LinkedBlockingQueue<Result<T>>()
            call { queue.add(it) }
            return requireNotNull(queue.poll(15, TimeUnit.SECONDS)).getOrThrow()
        }
        val course = TimetableEntry("pr116-x08e-course", "实验课", 1, 480, 540)
        val item = ProductivityRecord.Academic(AndroidProductivity.id(), AcademicKind.HOMEWORK, "实验报告", null,
            ProductivityDate("2024-03-15"), AcademicCourse(null, course.id))
        try {
            store.prepareV3(url, sharedFormat = true)
            val account = WebDavAccount(url, "fixture", "fixture")
            assertTrue((1..4).any { store.synchronizeV3(account) == "OBSERVED" })
            await<Unit> { store.put(course, it) }
            val view = await(store::loadProductivity)
            await<Unit> { store.editProductivity(view.version!!, ProductivityEdit.Create(item), it) }
            lateinit var source: ScheduleSource
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    source = ScheduleSource(store)
                    val session = ScheduleSession(source.clock).apply { mode = ScheduleMode.TIMETABLE }
                    activity.setContentView(SchedulePageView(activity, source, session, model(activity).appearance, {}))
                }
                onView(withText("作业／考试")).perform(click())
                await(store::loadProductivity)
                instrumentation.waitForIdleSync()
                onView(withText("全部课程")).perform(scrollTo(), click())
                onView(withText("实验课 · 人工课程 pr116-x08e-course")).perform(click())
                onView(withText("作业 · 实验报告")).check(matches(isDisplayed()))
                screenshot("pr116-academics")
                onView(withText("标为完成")).perform(scrollTo(), click())
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!await(store::loadProductivity).content.academics.single().completed && System.nanoTime() < until) {
                    instrumentation.waitForIdleSync()
                }
                assertTrue(await(store::loadProductivity).content.academics.single().completed)
            }
            instrumentation.runOnMainSync { source.close() }
        } finally { store.close() }
    }
    @Test fun timerControlsExpiryVisibilityAndSourceRecovery() {
        var ids = emptyList<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); ids = add(scenario, "timer", "timer")
            onView(card(ids[0])).perform(click())
            onView(withHint(R.string.productivity_seconds)).perform(replaceText("30"), closeSoftKeyboard())
            onView(withText(R.string.productivity_set_duration)).perform(click())
            onView(withText(R.string.productivity_start)).perform(click())
            screenshot("timer-dialog")
            onView(withText(android.R.string.cancel)).perform(click())
            scenario.onActivity { model(it).productivity.configureTimer(ids[1], 2000); model(it).productivity.startTimer(ids[1]) }
            onView(allOf(withText(R.string.productivity_pause), isDescendantOfA(card(ids[0])))).perform(click())
            var paused = 0L
            scenario.onActivity { paused = model(it).productivity.state(ids[0]).timer.remaining }
            onView(withId(R.id.page_container)).perform(androidx.test.espresso.action.GeneralSwipeAction(
                androidx.test.espresso.action.Swipe.FAST,
                { view -> val location = IntArray(2); view.getLocationOnScreen(location); floatArrayOf(location[0] + view.width * .5f, location[1] + view.height * .8f) },
                { view -> val location = IntArray(2); view.getLocationOnScreen(location); floatArrayOf(location[0] + view.width * .5f, location[1] + view.height * .2f) },
                androidx.test.espresso.action.Press.FINGER))
            onView(withId(R.id.apps_home)).perform(click())
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Thread.sleep(2200)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity {
                assertEquals(paused, model(it).productivity.state(ids[0]).timer.remaining)
                assertEquals(TimerStatus.FINISHED, model(it).productivity.state(ids[1]).timer.status)
            }
            onView(allOf(withText(R.string.productivity_resume), isDescendantOfA(card(ids[0])))).perform(click())
            onView(allOf(withText(R.string.productivity_reset), isDescendantOfA(card(ids[1])))).perform(click())
            scenario.onActivity {
                assertEquals(TimerStatus.RUNNING, model(it).productivity.state(ids[0]).timer.status)
                assertEquals(TimerStatus.READY, model(it).productivity.state(ids[1]).timer.status)
                assertTrue(model(it).stateHolder.resize(ids[0], CardSize(2, 1)) is LayoutMutationResult.Success)
                assertTrue(model(it).stateHolder.resize(ids[1], CardSize(3, 2)) is LayoutMutationResult.Success)
            }
            screenshot("timer-sizes")
            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(allOf(withText(R.string.productivity_reset), isDescendantOfA(card(ids[1])))).check(matches(not(isEnabled())))
            onView(withId(R.id.dashboard_done)).perform(click())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity {
                assertEquals(TimerStatus.RUNNING, model(it).productivity.state(ids[0]).timer.status)
                assertTrue(model(it).productivity.state(ids[0]).timer.remaining < 30000)
                assertEquals(TimerStatus.READY, model(it).productivity.state(ids[1]).timer.status)
            }
        }
    }
}
