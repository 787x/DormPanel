package com.dormpanel.app

import android.graphics.Bitmap
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.ui.CardPickerDialog
import com.dormpanel.app.home.HomeArea
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.data.HaActionState
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.data.HistoryRange
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.allOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class HaCardsAndroidTest {
    @get:Rule val isolation = IsolatedDashboardRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun roomMenuClosesWhenItsOptionsDisappear() {
        val catalog = object : CardCatalog {
            override var candidates = listOf(CardAddCandidate("a", CardCategory.HOME, "light", "Lamp", "", "{}",
                rooms = listOf(HomeArea("office", "Office"))))
            lateinit var publish: (List<CardAddCandidate>) -> Unit
            override fun addListener(listener: (List<CardAddCandidate>) -> Unit) {
                publish = listener
                listener(candidates)
            }
            override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var picker: CardPickerDialog
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                picker = CardPickerDialog(activity, catalog, model.appearance) { true }
                picker.show()
            }
            try {
                val label = context.getString(R.string.name_with_status, context.getString(R.string.picker_room),
                    context.getString(R.string.home_all))
                onView(withText(label)).perform(click())
                onView(withText("Office")).check(matches(isDisplayed()))
                scenario.onActivity {
                    catalog.candidates = listOf(catalog.candidates.single().copy(rooms = emptyList()))
                    catalog.publish(catalog.candidates)
                }
                onView(withText(label)).check(matches(isDisplayed()))
                onView(withText("Lamp")).check(matches(isDisplayed()))
            } finally {
                scenario.onActivity { picker.dismiss() }
            }
        }
    }

    @Test fun largeCatalogFiltersAcrossPagesAndAddsExactCandidate() {
        val office = HomeArea("office", "Office")
        val catalog = object : CardCatalog {
            override val candidates = (1..101).map { n ->
                CardAddCandidate("item$n", CardCategory.HOME, if (n % 2 == 0) "light" else "switch",
                    "Tile $n", "", "config$n", entityIds = listOf("test.id_$n"),
                    rooms = if (n > 50) listOf(office) else emptyList(), deviceName = "Unit $n")
            }
            override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
            override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
        }
        var added: CardAddCandidate? = null
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                CardPickerDialog(activity, catalog, model.appearance) { added = it; true }.show()
            }
            fun select(label: Int, choice: String) {
                onView(withText(context.getString(label) + " · " + context.getString(R.string.home_all))).perform(click())
                onView(withText(choice)).perform(click())
            }
            onView(withText(R.string.picker_next)).perform(click())
            onView(withText("Tile 33")).check(matches(isDisplayed()))
            select(R.string.picker_room, "Office")
            select(R.string.picker_type, context.getString(R.string.card_light))
            onView(withText(context.getString(R.string.picker_count, 25))).check(matches(isDisplayed()))
            val search = onView(withHint(R.string.picker_search))
            search.perform(replaceText("id_99"))
            onView(withText(R.string.picker_no_results)).check(matches(isDisplayed()))
            onView(withText(R.string.picker_reset)).perform(click())
            onView(withText(context.getString(R.string.picker_count, 101))).check(matches(isDisplayed()))
            search.perform(replaceText("UNIT  ID_99"), closeSoftKeyboard())
            onView(withText("Tile 99")).perform(click())
            assertSame(catalog.candidates[98], added)
        }
    }

    @Test fun pickerShortcutsHistoryAndBackupOnPanel() {
        org.junit.Assume.assumeTrue(context.packageName.endsWith(".testbed"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            waitFor { runCatching { vm.layoutBackup.export() }.isSuccess }
            scenario.onActivity {
                vm.stateHolder.state.cards.forEach { vm.stateHolder.delete(it.id) }
                vm.appearance.update(vm.appearance.state.copy(themeMode = ThemeMode.DARK))
            }
            onView(withId(R.id.dashboard_edit)).perform(click())
            add("晚安场景")
            add("开始学习")
            add("插座功率", screenshot = true)
            add("Room climate")
            val cards = linkedMapOf<String, String>()
            scenario.onActivity { activity ->
                vm.stateHolder.state.cards.forEach { cards[it.providerType] = it.id }
                val scene = cards.getValue(HaCardKind.SCENE.type)
                val script = cards.getValue(HaCardKind.SCRIPT.type)
                assertTrue(vm.stateHolder.resize(scene, CardSize(1, 1)) is LayoutMutationResult.Success)
                assertTrue(vm.stateHolder.resize(script, CardSize(2, 2)) is LayoutMutationResult.Success)
                assertFalse(activity.findViewById<View>(R.id.dashboard_grid).findViewWithTag<View>(scene).isClickable)
                assertEquals(HaActionState.READY, vm.dataSource.haCards.entity("scene.night")!!.action)
            }
            onView(withId(R.id.dashboard_done)).perform(click())
            capture("01-home-dark")
            card(cards.getValue(HaCardKind.SCENE.type)).perform(click())
            waitFor { vm.dataSource.haCards.entity("scene.night")?.action == HaActionState.ACCEPTED }
            capture("02-scene-accepted", 0)

            card(cards.getValue(HaCardKind.SCRIPT.type)).perform(click())
            onView(withText(context.getString(R.string.ha_confirm_script, "开始学习"))).check(matches(isDisplayed()))
            capture("03-script-confirmation")
            onView(withId(android.R.id.button1)).perform(click())
            waitFor { vm.dataSource.haCards.entity("script.study")?.action == HaActionState.ACCEPTED }
            waitFor { vm.dataSource.haCards.entity("script.study")?.running == true }
            capture("04-script-running", 0)

            card(cards.getValue(HaCardKind.HISTORY.type)).perform(click())
            onView(withText("7d")).perform(click())
            capture("05-history-7d")
            onView(withText(R.string.dashboard_done)).perform(click())
            card(cards.getValue("sensor")).perform(click())
            onView(withText("1h")).perform(click())
            onView(withSubstring("室内温度")).check(matches(isDisplayed()))
            onView(withSubstring("室内湿度")).check(matches(isDisplayed()))
            capture("06-temperature-humidity")
            onView(withText(R.string.dashboard_done)).perform(click())

            val scriptId = cards.getValue(HaCardKind.SCRIPT.type)
            onView(withId(R.id.dashboard_edit)).perform(click())
            onView(allOf(withContentDescription(R.string.ha_card_configure),
                isDescendantOfA(hasSibling(withTagValue(equalTo<Any>(scriptId)))))).perform(click())
            capture("07-script-configuration")
            onView(withText(R.string.ha_confirm_first)).perform(click())
            onView(withId(android.R.id.button1)).perform(click())
            onView(withId(R.id.dashboard_done)).perform(click())
            card(scriptId).perform(click())
            waitFor { vm.dataSource.haCards.entity("script.study")?.action == HaActionState.ACCEPTED }

            scenario.onActivity {
                val id = cards.getValue(HaCardKind.HISTORY.type)
                val config = HaCardConfiguration("demo", "sensor.power", range = HistoryRange.WEEK)
                assertTrue(vm.stateHolder.updateConfiguration(id, config.encode(HaCardKind.HISTORY)) is LayoutMutationResult.Success)
                vm.appearance.update(vm.appearance.state.copy(themeMode = ThemeMode.LIGHT))
            }
            waitFor { runCatching { vm.layoutBackup.export() }.isSuccess }
            scenario.onActivity {
                val cardsOnDisk = vm.layoutBackup.decode(vm.layoutBackup.export()).cards
                val saved = cardsOnDisk.single { it.providerType == HaCardKind.HISTORY.type }
                assertEquals(HistoryRange.WEEK, HaCardConfiguration.decode(HaCardKind.HISTORY, saved.configurationJson)?.range)
                val savedScript = cardsOnDisk.single { it.providerType == HaCardKind.SCRIPT.type }
                assertEquals(false, HaCardConfiguration.decode(HaCardKind.SCRIPT, savedScript.configurationJson)?.confirm)
            }
            capture("08-home-light")
            val historyId = cards.getValue(HaCardKind.HISTORY.type)
            scenario.onActivity {
                assertTrue(vm.stateHolder.move(historyId, 4, 3) is LayoutMutationResult.Success)
            }
            for ((index, size) in listOf(CardSize(2, 2), CardSize(4, 2), CardSize(4, 3)).withIndex()) {
                scenario.onActivity { assertTrue(vm.stateHolder.resize(historyId, size) is LayoutMutationResult.Success) }
                capture("09-history-size-$index")
            }
            scenario.onActivity {
                assertTrue(vm.stateHolder.updateConfiguration(historyId,
                    HaCardConfiguration("demo", "sensor.empty").encode(HaCardKind.HISTORY)) is LayoutMutationResult.Success)
            }
            Thread.sleep(400) // Demo delivers its asynchronous response after 300 ms.
            onView(withText("24h · ${context.getString(R.string.ha_history_empty)}")).check(matches(isDisplayed()))
            capture("10-empty-history")
        }
    }

    private fun card(id: String) = onView(withTagValue(equalTo<Any>(id)))

    private fun add(name: String, screenshot: Boolean = false) {
        onView(withId(R.id.dashboard_add)).perform(click())
        onView(withText(R.string.category_home)).perform(click())
        val tile = onView(withContentDescription(context.getString(R.string.picker_add_description, name)))
        tile.perform(scrollTo())
        if (screenshot) capture("00-picker")
        tile.perform(click())
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000
        do {
            var done = false
            instrumentation.runOnMainSync { done = condition() }
            if (done) return
            Thread.sleep(30)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for panel state")
    }

    private fun capture(name: String, settleMillis: Long = 450) {
        if (InstrumentationRegistry.getArguments().getString("reviewScreenshots") != "true") return
        instrumentation.waitForIdleSync()
        if (settleMillis > 0) Thread.sleep(settleMillis)
        val directory = File(context.getExternalFilesDir(null), "ha-card-review").apply { mkdirs() }
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        screenshot.recycle()
    }
}
