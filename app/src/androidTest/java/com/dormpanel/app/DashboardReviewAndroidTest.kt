package com.dormpanel.app

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.dashboard.DashboardBackupService
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.diagnostics.Health
import com.dormpanel.app.diagnostics.qWeatherDiagnostic
import com.dormpanel.app.productivity.ProductivityCardView
import com.dormpanel.app.schedule.*
import com.dormpanel.app.schedule.testing.V3UiFixture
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
                val local = await(store::loadProductivity)
                assertEquals(listOf(list), local.content.lists)
                assertEquals(listOf(memo), local.content.memos)
                assertFalse(local.pending)
            }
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
