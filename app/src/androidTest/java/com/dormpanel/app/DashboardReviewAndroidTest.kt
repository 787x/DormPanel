package com.dormpanel.app

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.*
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.startsWith
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.dashboard.DashboardBackupService
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.diagnostics.Health
import com.dormpanel.app.diagnostics.qWeatherDiagnostic
import com.dormpanel.app.productivity.ProductivityCardView
import com.dormpanel.app.schedule.*
import com.dormpanel.app.schedule.testing.V3UiFixture
import com.dormpanel.app.today.*
import com.dormpanel.app.weather.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DashboardReviewAndroidTest {
    @get:Rule val isolation = IsolatedDashboardRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun deferredTodoSourceReadsRespectTypeChangesLatestRequestAndReopenedEditor() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val vm = model(scenario)
            waitFor(scenario) { canExport(vm.layoutBackup) }
            val reads = mutableListOf<(List<Pair<String, String>>) -> Unit>()
            val initial = "local:original"
            val latest = "local:latest" to "新清单"
            val old = "local:old" to "旧清单"
            lateinit var ui: TodaySettingsUi
            lateinit var cardId: String
            fun saved() = vm.stateHolder.state.cards.first { it.id == cardId }
            scenario.onActivity {
                vm.stateHolder.state.cards.forEach { vm.stateHolder.delete(it.id) }
                vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == "clock" })
                cardId = vm.stateHolder.state.cards.single().id
                ui = TodaySettingsUi(it, vm.appearance, vm.stateHolder, vm.today, { done -> reads += done }) { "" }
            }
            waitFor(scenario) { canExport(vm.layoutBackup) }
            await<Unit> { done ->
                scenario.onActivity {
                    val rule = VisibilityRule(true, listOf(Condition.Deadline(DeadlineKind.TODO, DeadlineRange.THREE, initial)))
                    vm.stateHolder.updateVisibilityRule(cardId, null, rule) {
                        done(if (it) Result.success(Unit) else Result.failure(AssertionError("Fixture save failed")))
                    }
                }
            }
            fun tap(text: String) = onView(withText(text)).perform(click())
            fun openDeadline() = onView(withText(startsWith("未来 3 天（含逾期） · 待办"))).perform(click())
            fun openRule() {
                scenario.onActivity { ui.rules(saved()) }
                openDeadline()
            }
            fun read() = onView(withText(startsWith("待办来源 ·"))).perform(click())
            fun complete(index: Int, vararg options: Pair<String, String>) {
                scenario.onActivity { reads[index](options.toList()) }
            }
            fun noPicker() {
                onView(withText("选择待办来源")).check(doesNotExist())
                onView(withSubstring("没有可用清单")).check(doesNotExist())
            }
            fun switch(from: String, to: String) {
                tap("事项类型 · $from")
                tap(to)
            }

            openRule()
            read()
            switch("待办", "作业")
            complete(0, old)
            noPicker()
            tap("保存")
            onView(withText("未来 3 天（含逾期） · 作业")).check(matches(isDisplayed()))
            tap("取消")

            openRule()
            read()
            switch("待办", "作业")
            switch("作业", "待办")
            complete(1)
            noPicker()
            onView(withText("待办来源 · 请选择清单")).check(matches(isDisplayed()))

            read()
            read()
            complete(3, latest)
            tap(latest.second)
            complete(2, old)
            noPicker()
            // The selected synthetic source has no live list name.
            onView(withText("待办来源 · 原本机待办")).check(matches(isDisplayed()))
            scenario.onActivity { assertTrue(saved().visibilityRuleJson!!.contains(initial)) }
            tap("保存")
            tap("保存")
            waitFor(scenario) { saved().visibilityRuleJson?.contains(latest.first) == true }

            openRule()
            read()
            scenario.onActivity {
                ui.close()
                ui.rules(saved())
            }
            openDeadline()
            read()
            complete(4, old)
            noPicker()
            complete(5, old)
            tap(old.second)
            waitFor(scenario) { vm.today.snapshot?.todos?.keys == setOf(latest.first, old.first) }
            tap("取消")
            waitFor(scenario) { vm.today.snapshot?.todos?.keys == setOf(latest.first) }
            tap("取消")
            waitFor(scenario) { vm.today.snapshot?.todos?.keys == setOf(latest.first) }

            scenario.onActivity { ui.rules(saved()) }
            tap("添加显示条件")
            tap("今日有相关待办")
            complete(6, latest)
            tap(latest.second)
            onView(withText(startsWith("今日有待办 ·"))).check(matches(isDisplayed()))
            tap("取消")

            scenario.onActivity {
                vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == TodayCardProvider.TYPE })
                ui.overview(vm.stateHolder.state.cards.first { it.providerType == TodayCardProvider.TYPE })
            }
            tap("选择待办来源")
            complete(7, latest)
            tap("不选择待办来源")
            onView(withText("不选择待办来源")).check(matches(isDisplayed()))
            tap("取消")
        }
    }

    @Test fun deadlineEditorKeepsSharedIdentityWhileUnboundAndReadsRecoveredSource() {
        V3UiFixture(context).use { fixture ->
            val list = ProductivityRecord.TodoList(UUID.randomUUID().toString(), "清单 A")
            val other = ProductivityRecord.TodoList(UUID.randomUUID().toString(), "清单 B")
            val task = ProductivityRecord.Task(UUID.randomUUID().toString(), list.id, "隔离待办", false, 0)
            lateinit var source: String
            lateinit var descriptor: ByteArray
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val vm = model(scenario)
                val store = requireNotNull(vm.schedule.syncStore)
                store.prepareV3(fixture.account.baseUrl, sharedFormat = true)
                settle(store, fixture.account)
                val version = requireNotNull(await(store::loadProductivity).version)
                source = ProductivityTarget(version.datasetId, list.id).encode()
                await<Unit> { store.editProductivity(version, listOf(list, other, task).map(ProductivityEdit::Create), it) }
                val edited = requireNotNull(await(store::loadProductivity).version)
                await<Unit> {
                    val due = ProductivityDate(vm.schedule.clock.today().plusDays(4).toString())
                    store.editProductivity(edited, ProductivityEdit.EditTask(task.id, task.text, TodoPlan(due)), it)
                }
                settle(store, fixture.account)
                val path = requireNotNull(store.v3Control()).getJSONObject("binding").getString("descriptorPath")
                descriptor = requireNotNull(V3WebDavStore(fixture.account, fixture.account.baseUrl, V3Budget(),
                    sharedFormat = true).read(path))
            }
            fixture.nextWorkspace()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val vm = model(scenario)
                waitFor(scenario) { canExport(vm.layoutBackup) }
                lateinit var cardId: String
                scenario.onActivity {
                    vm.stateHolder.state.cards.forEach { vm.stateHolder.delete(it.id) }
                    vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == "clock" })
                    cardId = vm.stateHolder.state.cards.single().id
                }
                waitFor(scenario) { canExport(vm.layoutBackup) }
                val original = Condition.Deadline(DeadlineKind.TODO, DeadlineRange.THREE, source)
                await<Unit> { done ->
                    scenario.onActivity {
                        vm.stateHolder.updateVisibilityRule(cardId, null, VisibilityRule(true, listOf(original))) {
                            done(if (it) Result.success(Unit) else Result.failure(AssertionError("Fixture save failed")))
                        }
                    }
                }
                fun saved() = VisibilityRule.decode(JSONObject(vm.stateHolder.state.cards.single().visibilityRuleJson!!))
                    .conditions.single()
                onView(withId(R.id.dashboard_edit)).perform(click())
                onView(withContentDescription("显示条件 · 无法判断 · 保持显示")).perform(click())
                onView(withText(startsWith("未来 3 天（含逾期） · 待办"))).perform(click())
                onView(withText("待办来源 · 原共享清单")).check(matches(isDisplayed()))
                onView(withText("无法判断 · 所选共享清单不可用")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
                    .check(matches(isDisplayed()))
                onView(withText("截止范围 · 未来 3 天（含逾期）")).perform(click())
                onView(withText("未来 7 天（含逾期）")).perform(click())
                scenario.onActivity { assertEquals(original, saved()) }
                onView(withText("保存")).perform(click())
                scenario.onActivity {
                    isolation.interceptNextSave = { it(Result.failure(java.io.IOException("隔离写入失败"))) }
                }
                onView(withText("保存")).perform(click())
                onView(withText("保存失败，原设置已保留")).check(matches(isDisplayed()))
                scenario.onActivity { assertEquals(original, saved()) }
                onView(withText("保存")).perform(click())
                val updated = original.copy(range = DeadlineRange.WEEK)
                waitFor(scenario) { saved() == updated && vm.today.snapshot?.evaluate(updated) == Match.UNKNOWN }

                val store = requireNotNull(vm.schedule.syncStore)
                store.prepareV3(fixture.account.baseUrl, descriptor)
                settle(store, fixture.account)
                waitFor(scenario) { vm.today.snapshot?.evaluate(updated) == Match.YES }
                onView(withContentDescription("显示条件 · 成立")).perform(click())
                onView(withText("未来 7 天（含逾期） · 待办 · 共享 · 清单 A")).perform(click())
                onView(withText("待办来源 · 共享 · 清单 A")).perform(click())
                val option = onView(withText("共享 · 清单 B"))
                    .inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
                val chooserTimeout = android.os.SystemClock.elapsedRealtime() + 5000
                while (true) {
                    try {
                        option.perform(click())
                        break
                    } catch (missing: androidx.test.espresso.NoMatchingViewException) {
                        if (android.os.SystemClock.elapsedRealtime() >= chooserTimeout) throw missing
                        android.os.SystemClock.sleep(50)
                    }
                }
                onView(withText("当前判断 · 不成立")).check(matches(isDisplayed()))
                onView(withText("事项类型 · 待办")).perform(click())
                onView(withText("作业")).perform(click())
                onView(withText("事项类型 · 作业")).perform(click())
                onView(withText("考试")).perform(click())
                onView(withText("截止范围 · 未来 7 天")).check(matches(isDisplayed()))
                onView(withSubstring("仅日期的考试保留至当天结束")).check(matches(isDisplayed()))
                onView(withText("事项类型 · 考试")).perform(click())
                onView(withText("待办")).perform(click())
                onView(withText("待办来源 · 请选择清单")).check(matches(isDisplayed()))
                onView(withText("保存")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
                    .check(matches(org.hamcrest.Matchers.not(isEnabled())))
                onView(withText("取消")).perform(click())
                onView(withText("取消")).perform(click())
                waitFor(scenario) { saved() == updated && vm.today.snapshot?.todos?.keys == setOf(source) }
            }
        }
    }

    @Test fun productivityBackupRestoresOnPeerWithMatchingDatasetAndNeverUsesOldBinding() {
        V3UiFixture(context).use { fixture ->
            val list = ProductivityRecord.TodoList(UUID.randomUUID().toString(), "备份测试共享清单")
            val memo = ProductivityRecord.Memo(UUID.randomUUID().toString(), "备份测试共享备忘", "备份测试私密正文")
            val task = ProductivityRecord.Task(UUID.randomUUID().toString(), list.id, "备份测试私密任务", false, 0)
            lateinit var bytes: ByteArray
            lateinit var ids: List<String>
            lateinit var descriptor: ByteArray
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val vm = model(scenario)
                val store = requireNotNull(vm.schedule.syncStore)
                val account = fixture.account
                store.prepareV3(account.baseUrl, sharedFormat = true)
                settle(store, account)
                val version = requireNotNull(await(store::loadProductivity).version)
                await<Unit> { store.editProductivity(version, listOf(list, memo, task).map(ProductivityEdit::Create), it) }
                val editedVersion = requireNotNull(await(store::loadProductivity).version)
                val plan = TodoPlan(ProductivityDate("2026-01-15"), TodoPriority.HIGH)
                await<Unit> { store.editProductivity(editedVersion, listOf(ProductivityEdit.EditTask(task.id, task.text, plan)), it) }
                settle(store, account)
                val path = requireNotNull(store.v3Control()).getJSONObject("binding").getString("descriptorPath")
                descriptor = requireNotNull(V3WebDavStore(account, account.baseUrl, V3Budget(), sharedFormat = true).read(path))

                waitFor(scenario) { canExport(vm.layoutBackup) }
                scenario.onActivity {
                    vm.stateHolder.state.cards.forEach { card -> vm.stateHolder.delete(card.id) }
                    ids = listOf("todo", "memo").zip(listOf(list.id, memo.id)).map { (kind, recordId) ->
                        vm.stateHolder.add(vm.catalog.candidates.first { candidate -> candidate.providerType == kind })
                        vm.stateHolder.state.cards.last().id.also { id ->
                            vm.productivityBindings.set(id, ProductivityTarget(version.datasetId, recordId).encode())
                        }
                    }
                }
                waitFor(scenario) { canExport(vm.layoutBackup) }
                scenario.onActivity { bytes = vm.layoutBackup.export() }
                assertFalse(bytes.decodeToString().contains("备份测试"))
            }
            fixture.nextWorkspace()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val vm = model(scenario)
                waitFor(scenario) { canExport(vm.layoutBackup) }
                val wrong = ProductivityTarget(UUID.randomUUID().toString(), UUID.randomUUID().toString()).encode()
                scenario.onActivity { ids.forEach { vm.productivityBindings.set(it, wrong) } }
                val unavailable = preview(scenario, vm.layoutBackup, bytes)
                assertEquals(2, unavailable.bindingWarnings.count { it.contains("需要重新绑定") })
                await<Unit> { done -> scenario.onActivity { vm.layoutBackup.restore(unavailable, done) } }
                waitFor(scenario) {
                    ids.all { id -> it.window.decorView.findViewWithTag<ProductivityCardView>(id)
                        ?.contentDescription?.contains("需要重新绑定") == true }
                }
                scenario.onActivity {
                    ids.forEach { assertEquals(wrong, vm.productivityBindings.get(it)) }
                }
                val store = requireNotNull(vm.schedule.syncStore)
                store.prepareV3(fixture.account.baseUrl, descriptor)
                settle(store, fixture.account)
                val available = preview(scenario, vm.layoutBackup, bytes)
                assertEquals(2, available.bindingWarnings.count { it.contains("已验证，可以恢复") })
                await<Unit> { done -> scenario.onActivity { vm.layoutBackup.restore(available, done) } }
                waitFor(scenario) {
                    val todo = it.window.decorView.findViewWithTag<ProductivityCardView>(ids[0])?.contentDescription
                    val note = it.window.decorView.findViewWithTag<ProductivityCardView>(ids[1])?.contentDescription
                    todo?.contains(task.text) == true && note?.contains(memo.body) == true
                }
                onView(withTagValue(equalTo<Any>(ids[0]))).perform(click())
                onView(allOf(withSubstring(task.text), withSubstring("高优先级"), withSubstring("2026-01-15")))
                    .check(matches(isDisplayed()))
                pressBack()
                val local = await(store::loadProductivity)
                assertEquals(listOf(list), local.content.lists)
                assertEquals(listOf(memo), local.content.memos)
                assertFalse(local.pending)
            }
        }
    }

    @Test fun layoutExportPreservesLocalRebindAndOfflineSharedReferences() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val vm = model(scenario)
            waitFor(scenario) { canExport(vm.layoutBackup) }
            val shared = ProductivityTarget(UUID.randomUUID().toString(), UUID.randomUUID().toString()).encode()
            val sources = listOf(null, "local", "rebind", shared)
            lateinit var ids: List<String>
            lateinit var bytes: ByteArray
            scenario.onActivity {
                vm.stateHolder.state.cards.forEach { card -> vm.stateHolder.delete(card.id) }
                ids = sources.mapIndexed { index, source ->
                    val kind = if (index % 2 == 0) "todo" else "memo"
                    vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == kind })
                    vm.stateHolder.state.cards.last().id.also { vm.productivityBindings.set(it, source) }
                }
            }
            waitFor(scenario) { canExport(vm.layoutBackup) }
            assertNull(await(requireNotNull(vm.schedule.syncStore)::loadProductivity).version)
            scenario.onActivity { bytes = vm.layoutBackup.export() }
            val portable = vm.layoutBackup.decode(bytes).cards.associate { it.id to
                JSONObject(it.configurationJson).getString("productivitySource")
            }
            assertEquals(listOf("local", "local", "rebind", shared), ids.map { portable[it] })
            val preview = preview(scenario, vm.layoutBackup, bytes)
            assertEquals(2, preview.bindingWarnings.count { it.contains("需要重新绑定") })
            await<Unit> { done -> scenario.onActivity { vm.layoutBackup.restore(preview, done) } }
            scenario.onActivity {
                val binding = com.dormpanel.app.productivity.ProductivityLayoutSource
                val restored = vm.stateHolder.state.cards.associate { it.id to binding.binding(it).read(vm.productivityBindings) }
                assertEquals(listOf(null, null, "rebind", shared), ids.map { restored[it] })
                assertEquals(portable, vm.layoutBackup.decode(vm.layoutBackup.export()).cards.associate { card ->
                    card.id to JSONObject(card.configurationJson).getString("productivitySource")
                })
            }
            await<Unit> { done ->
                scenario.onActivity {
                    val corrupted = vm.stateHolder.state.cards.map { card ->
                        if (card.id == ids.last()) card.copy(configurationJson = "{} unexpected-trailer") else card
                    }
                    val layout = com.dormpanel.app.dashboard.DashboardBackup.Layout(corrupted, emptyList(), emptyList())
                    val restored = vm.stateHolder.previewRestore(layout, emptyList())
                    vm.stateHolder.restore(restored, done)
                }
            }
            scenario.onActivity {
                val failure = runCatching { vm.layoutBackup.export() }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("备忘 卡片的来源配置无法读取或格式无效"))
                assertFalse(failure?.message.orEmpty().contains("unexpected-trailer"))
            }
        }
    }

    @Test fun layoutExportRejectsCachedBindingsMissingOrChangedOnDisk() {
        org.junit.Assume.assumeTrue("test requires an isolated applicationId", context.packageName.endsWith(".testbed"))
        val file = context.getFileStreamPath("dashboard-productivity-bindings")
        val original = if (file.exists()) file.readBytes() else null
        try {
            if (file.exists()) check(file.delete())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val vm = model(scenario)
                waitFor(scenario) { canExport(vm.layoutBackup) }
                lateinit var memoId: String
                scenario.onActivity {
                    vm.stateHolder.state.cards.forEach { vm.stateHolder.delete(it.id) }
                    listOf("todo", "memo").forEach { kind ->
                        vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == kind })
                    }
                    memoId = vm.stateHolder.state.cards.last().id
                }
                waitFor(scenario) { canExport(vm.layoutBackup) }

                fun exportedSource(beforeRead: () -> Unit = {}): String {
                    var source = ""
                    scenario.onActivity {
                        beforeRead()
                        val cards = vm.layoutBackup.decode(vm.layoutBackup.export()).cards
                        assertEquals(listOf("todo", "memo"), cards.map { it.providerType })
                        source = JSONObject(cards.single { it.id == memoId }.configurationJson)
                            .getString("productivitySource")
                    }
                    return source
                }

                assertFalse(file.exists())
                assertEquals("local", exportedSource())
                val shared = ProductivityTarget(UUID.randomUUID().toString(), UUID.randomUUID().toString()).encode()
                val other = ProductivityTarget(UUID.randomUUID().toString(), UUID.randomUUID().toString()).encode()
                val bindings = vm.productivityBindings
                bindings.setIf(memoId, null, shared)
                assertEquals(shared, exportedSource())
                val stored = file.readBytes()
                check(file.delete())
                for (replacement in listOf(null, "{}", JSONObject().put(memoId, other).toString())) {
                    if (replacement != null) file.writeText(replacement)
                    assertEquals(shared, bindings.get(memoId))
                    scenario.onActivity {
                        val failure = runCatching { vm.layoutBackup.export() }.exceptionOrNull()
                        assertTrue(failure?.message.orEmpty().contains("请检查卡片绑定后重新导出"))
                        assertFalse(failure?.message.orEmpty().contains(shared))
                        assertFalse(failure?.message.orEmpty().contains(other))
                    }
                }
                file.writeBytes(stored)
                bindings.setIf(memoId, shared, null)
                assertEquals("local", exportedSource())
                file.writeText(JSONObject().put(memoId, "local").toString())
                assertEquals("local", exportedSource())

                val saving = java.util.concurrent.CountDownLatch(1)
                val exporting = java.util.concurrent.CountDownLatch(1)
                val write = CompletableFuture.runAsync {
                    synchronized(bindings) {
                        saving.countDown()
                        check(exporting.await(10, TimeUnit.SECONDS))
                        bindings.setIf(memoId, null, shared)
                    }
                }
                assertTrue(saving.await(10, TimeUnit.SECONDS))
                assertEquals(shared, exportedSource { exporting.countDown() })
                write.get(10, TimeUnit.SECONDS)
            }
        } finally {
            if (original == null) file.delete() else file.writeBytes(original)
        }
    }

    @Test fun qWeatherBudgetKeepsHistoryButReportsTheLatestRequestAndQuota() {
        val name = "layout-review-weather-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val budget = QWeatherBudget(prefs) { Instant.parse("2026-11-01T00:00:00Z") }
        val account = "fixture"
        val error = "fixture-history-error"
        val failed = WeatherResult.Failed(WeatherFailure(WeatherState.ERROR, error))
        val success = WeatherResult.Data(JSONObject(), ParsedWeather(WeatherData.Current(WeatherConditions(temperature = 20.0))))
        fun request(result: WeatherResult) {
            assertNull(budget.acquire(account, core = true))
            budget.record(account, result, explicitTest = false)
        }
        fun row() = qWeatherDiagnostic(budget.stats(), configured = true, hasPayload = true)
        try {
            budget.setLimit(4)
            budget.accountChanged(account)
            request(failed)
            assertEquals(Health.ERROR, row().health)
            request(success)
            assertEquals(error, budget.stats().lastError)
            assertEquals(Health.OK, row().health)
            request(failed)
            assertEquals(Health.ERROR, row().health)
            request(success)
            assertEquals(Health.NOTICE, row().health)
            assertTrue(row().detail.contains("达到本机请求上限"))
            assertFalse(row().render().contains(error))
        } finally { context.deleteSharedPreferences(name) }
    }

    private fun canExport(backup: DashboardBackupService) = runCatching { backup.export() }.isSuccess

    private fun model(scenario: ActivityScenario<MainActivity>): DashboardViewModel {
        lateinit var vm: DashboardViewModel
        scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
        return vm
    }

    private fun settle(store: RoomScheduleStore, account: WebDavAccount) {
        repeat(12) { if (store.synchronizeV3(account) == "OBSERVED") return }
        error("隔离同步未完成")
    }

    private fun preview(scenario: ActivityScenario<MainActivity>, backup: DashboardBackupService, bytes: ByteArray) =
        await<DashboardStateHolder.RestorePreview> { done ->
            scenario.onActivity { backup.preview(backup.decode(bytes), done) }
        }

    private fun <T> await(start: ((Result<T>) -> Unit) -> Unit): T =
        CompletableFuture<Result<T>>().also { result -> start { result.complete(it) } }
            .get(20, TimeUnit.SECONDS).getOrThrow()

    private fun waitFor(scenario: ActivityScenario<MainActivity>, condition: (MainActivity) -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
        do {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            if (ready) return
            android.os.SystemClock.sleep(50)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        error("设备界面未达到预期状态")
    }
}
