package com.dormpanel.app

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.agent.core.AgentEndpoint
import com.dormpanel.app.agent.AgentCenterView
import com.dormpanel.app.agent.AgentHostConfig
import com.dormpanel.app.agent.AgentNoticeTarget
import com.dormpanel.app.agent.AgentTaskRef
import com.dormpanel.app.appearance.PreferencesAppearanceStore
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.apps.AppsPageView
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.ui.DashboardPageView
import com.dormpanel.app.home.HomeControlView
import com.dormpanel.app.navigation.*
import com.dormpanel.app.schedule.SchedulePageView
import com.dormpanel.app.schedule.X08eSchedulePreferences
import com.dormpanel.app.today.ReminderCard
import com.dormpanel.app.today.ReminderEvent
import com.dormpanel.app.today.ReminderKind
import com.dormpanel.app.ui.ControlCenterView
import com.dormpanel.app.ui.pageName
import com.dormpanel.app.weather.WeatherCenterSelection
import com.dormpanel.app.weather.WeatherCenterView
import java.io.File
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.equalTo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class SpatialNavigationAndroidTest {
    @get:Rule val dashboard = IsolatedDashboardRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val file get() = File(context.filesDir, "horizontal-page-layout")
    private var original: ByteArray? = null
    private val pages = linkedMapOf(
        PanelPage.HOME_CONTROL to HomeControlView::class.java,
        PanelPage.CALENDAR to SchedulePageView::class.java,
        PanelPage.WEATHER to WeatherCenterView::class.java,
        PanelPage.AI_CENTER to AgentCenterView::class.java,
    )

    @Before fun resetLayout() {
        original = file.takeIf(File::isFile)?.readBytes()
        file.delete()
    }

    @After fun restoreLayout() {
        val previous = original
        if (previous == null) file.delete() else file.writeBytes(previous)
    }

    private fun model(activity: MainActivity) = ViewModelProvider(activity)[DashboardViewModel::class.java]
    private fun container(activity: MainActivity) = activity.findViewById<ViewGroup>(R.id.page_container)
    private fun page(activity: MainActivity): View = container(activity).let { it.getChildAt(it.childCount - 1) }

    // Send a complete stream through Activity dispatch so both the page and the global detector see real MotionEvents.
    private fun drag(activity: MainActivity, x: Float, y: Float, dx: Float, dy: Float, finish: Int = MotionEvent.ACTION_UP) {
        val start = SystemClock.uptimeMillis() - 100
        repeat(6) { index ->
            val action = when (index) { 0 -> MotionEvent.ACTION_DOWN; 5 -> finish; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(start, start + index * 20, action, x + dx * index / 5, y + dy * index / 5, 0)
            try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun homeSwipe(activity: MainActivity, direction: SwipeDirection) {
        val w = container(activity).width.toFloat()
        val h = container(activity).height.toFloat()
        when (direction) {
            SwipeDirection.RIGHT -> drag(activity, w * .22f, 46f, w * .50f, 0f)
            SwipeDirection.LEFT -> drag(activity, w * .78f, 46f, -w * .50f, 0f)
            SwipeDirection.DOWN -> drag(activity, w * .50f, h * .18f, 0f, h * .56f)
            SwipeDirection.UP -> drag(activity, w * .50f, h * .82f, 0f, -h * .56f)
        }
    }

    private fun headerSwipe(activity: MainActivity, direction: SwipeDirection, useSystemEdge: Boolean = false) {
        val hit = Rect()
        assertTrue(page(activity).findViewById<View>(R.id.page_return_header).getGlobalVisibleRect(hit))
        val x = hit.exactCenterX()
        val edge = activity.resources.getDimension(R.dimen.system_top_edge_gesture_zone)
        val y = if (useSystemEdge) edge - 1 else (maxOf(hit.top.toFloat(), edge) + hit.bottom) / 2
        val distance = 142 * activity.resources.displayMetrics.density
        when (direction) {
            SwipeDirection.LEFT -> drag(activity, x, y, -distance, 0f)
            SwipeDirection.RIGHT -> drag(activity, x, y, distance, 0f)
            SwipeDirection.DOWN -> drag(activity, x, y, 0f, distance)
            SwipeDirection.UP -> error("Control Center has its own return region")
        }
    }

    private fun settle() {
        SystemClock.sleep(240)
        instrumentation.waitForIdleSync()
    }

    private fun openLayout(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { homeSwipe(it, SwipeDirection.DOWN) }
        settle()
        onView(withId(R.id.open_page_layout)).perform(click())
    }

    private fun homeFromControls() {
        onView(withContentDescription(R.string.control_center_home_description)).perform(click())
        settle()
    }

    private fun hint(activity: MainActivity, id: Int, page: PanelPage?) {
        val view = activity.findViewById<TextView>(id)
        assertEquals(if (page == null) View.GONE else View.VISIBLE, view.visibility)
        page?.let { assertEquals(activity.getString(it.pageName()), view.text.toString()) }
    }

    @Test fun everyHorizontalPageUsesItsActualSideForEntryReturnAndAnimation() {
        for ((target, viewType) in pages) for (position in HorizontalPagePosition.entries) {
            val layout = HorizontalPageLayout(null, null).select(position, target)
            assertTrue(PageLayoutStore(context).save(layout))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val entry = position.enterGesture
                val correctReturn = entry.opposite()
                scenario.onActivity { activity ->
                    hint(activity, R.id.page_top_hint, PanelPage.CONTROL_CENTER)
                    hint(activity, R.id.page_bottom_hint, PanelPage.APPS)
                    hint(activity, R.id.page_left_hint, layout.leftPage)
                    hint(activity, R.id.page_right_hint, layout.rightPage)
                    homeSwipe(activity, correctReturn) // This slot is disabled.
                    assertTrue(page(activity) is DashboardPageView)
                    homeSwipe(activity, entry)
                    assertTrue("$target at $position", viewType.isInstance(page(activity)))
                    assertEquals(if (position == HorizontalPagePosition.LEFT) -1f else 1f,
                        kotlin.math.sign(page(activity).translationX), 0f)
                }
                settle()
                if (target == PanelPage.AI_CENTER || target == PanelPage.WEATHER) scenario.recreate()
                scenario.onActivity { activity ->
                    assertTrue(viewType.isInstance(page(activity)))
                    headerSwipe(activity, correctReturn, useSystemEdge = true)
                    headerSwipe(activity, entry)
                    assertTrue(viewType.isInstance(page(activity)))
                    headerSwipe(activity, correctReturn)
                    assertTrue(page(activity) is DashboardPageView)
                    assertEquals(if (position == HorizontalPagePosition.LEFT) 1f else -1f,
                        kotlin.math.sign(page(activity).translationX), 0f)
                }
                settle()
            }
        }
    }

    @Test fun layoutDialogSaveCancelSwapResetAndRestartMatchHome() {
        val oldLocale = AppCompatDelegate.getApplicationLocales()
        val appearance = PreferencesAppearanceStore(context)
        val originalAppearance = appearance.read()
        appearance.write(originalAppearance.copy(themeMode = ThemeMode.DARK))
        instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en")) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                capture("home-default-dark")
                openLayout(scenario)
                checkImmersiveWindow(R.id.page_layout_left)
                capture("layout-immersive-dark")
                onView(withId(R.id.page_layout_left)).perform(click())
                checkImmersiveWindow(android.R.id.button2)
                capture("chooser-immersive-dark")
                pressBack()
                checkImmersiveWindow(R.id.page_layout_left)
                onView(withId(R.id.page_layout_swap)).perform(click())
                onView(withId(android.R.id.button2)).perform(click())
                checkImmersiveWindow(R.id.open_page_layout)
                capture("layout-closed-dark")
                homeFromControls()
                scenario.onActivity { hint(it, R.id.page_left_hint, PanelPage.HOME_CONTROL) }

                openLayout(scenario)
                onView(withId(R.id.page_layout_swap)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                assertEquals(HorizontalPageLayout().swapped(), PageLayoutStore(context).read())
                homeFromControls()
                scenario.onActivity { activity ->
                    hint(activity, R.id.page_left_hint, PanelPage.CALENDAR)
                    hint(activity, R.id.page_right_hint, PanelPage.HOME_CONTROL)
                }
                capture("home-swapped-dark")
                onView(withId(R.id.dashboard_edit)).perform(click())
                scenario.onActivity { activity ->
                    listOf(R.id.page_top_hint, R.id.page_bottom_hint, R.id.page_left_hint, R.id.page_right_hint)
                        .forEach { hint(activity, it, null) }
                }
                onView(withId(R.id.dashboard_done)).perform(click())
                scenario.onActivity { hint(it, R.id.page_left_hint, PanelPage.CALENDAR) }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { hint(it, R.id.page_left_hint, PanelPage.CALENDAR) }
                openLayout(scenario)
                // Selecting the occupied side swaps immediately in the draft.
                onView(withId(R.id.page_layout_left)).perform(click())
                onView(withText(R.string.home_control_title)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                assertEquals(HorizontalPageLayout(), PageLayoutStore(context).read())
                homeFromControls()
                openLayout(scenario)
                for (side in listOf(R.id.page_layout_left, R.id.page_layout_right)) {
                    onView(withId(side)).perform(click())
                    onView(withText(R.string.page_layout_disabled)).perform(click())
                }
                onView(withId(android.R.id.button1)).perform(click())
                assertEquals(HorizontalPageLayout(null, null), PageLayoutStore(context).read())
                homeFromControls()
                scenario.onActivity { hint(it, R.id.page_left_hint, null); hint(it, R.id.page_right_hint, null) }
                openLayout(scenario)
                onView(withId(R.id.page_layout_reset)).perform(click())
                pressBack()
                assertEquals(HorizontalPageLayout(null, null), PageLayoutStore(context).read())
                onView(withId(R.id.open_page_layout)).perform(click())
                onView(withId(R.id.page_layout_reset)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                assertEquals(HorizontalPageLayout(), PageLayoutStore(context).read())
            }
        } finally {
            instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocale) }
            appearance.write(originalAppearance)
        }
    }

    @Test fun invalidFileUsesDefaultsAndFailedWritePreservesStoredLayout() {
        file.writeText("ai_center,ai_center")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { hint(it, R.id.page_left_hint, PanelPage.HOME_CONTROL) }
        }
        val inaccessible = object : ContextWrapper(context) {
            override fun getFilesDir(): File = File(file, "subdirectory")
        }
        assertFalse(PageLayoutStore(inaccessible).save(HorizontalPageLayout(null, null)))
        assertEquals("ai_center,ai_center", file.readText())
    }

    @Test fun controlCenterEntriesAndNestedAgentReturnKeepTheCorrectSource() {
        assertTrue(PageLayoutStore(context).save(HorizontalPageLayout(PanelPage.WEATHER, PanelPage.AI_CENTER)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { homeSwipe(it, SwipeDirection.DOWN) }
            settle()
            val entries = listOf(R.id.open_home_control_page, R.id.open_calendar_page, R.id.open_weather_page, R.id.open_agent_page)
            for ((id, type) in entries.zip(pages.values)) {
                onView(withId(id)).perform(click())
                scenario.onActivity { activity ->
                    assertTrue(type.isInstance(page(activity)))
                    headerSwipe(activity, SwipeDirection.LEFT)
                    headerSwipe(activity, SwipeDirection.RIGHT)
                    assertTrue(type.isInstance(page(activity)))
                }
                if (id == R.id.open_home_control_page || id == R.id.open_calendar_page) {
                    onView(withText(R.string.page_back_to_controls)).perform(click())
                } else pressBack()
                scenario.onActivity { assertTrue(page(it) is ControlCenterView) }
            }
            homeFromControls()
            scenario.onActivity { homeSwipe(it, SwipeDirection.RIGHT) }
            settle()
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = model(it) }
            val endpoint = AgentEndpoint("spatial-binding", "https://127.0.0.1:1", "0".repeat(64), "spatial-host")
            val task = AgentTaskRef(endpoint.hostId, "fixture-task")
            val previous = runBlocking(Dispatchers.Main) {
                var saved = vm.agent.settings.value
                vm.agent.configure {
                    saved = it
                    it.copy(enabled = true, hosts = listOf(AgentHostConfig(endpoint, "Fixture", scopes = setOf("observe"))))
                }
                saved
            }
            try {
                scenario.onActivity { activity ->
                    val weather = page(activity) as WeatherCenterView
                    assertEquals(WeatherCenterSelection().resolve(vm.dataSource.weatherRepository.places), weather.selection)
                    val notice = AgentNoticeTarget(endpoint.endpointId, endpoint.hostId, task, "fixture-notice")
                    val launch = activity.intent
                    MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
                        .invoke(activity, Intent(Intent.ACTION_VIEW, notice.uri()))
                    activity.intent = launch
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue(page(activity) is AgentCenterView)
                    assertEquals(task, vm.agentCenter.selected)
                }
                scenario.recreate()
                pressBack()
                scenario.onActivity { activity ->
                    assertTrue(page(activity) is WeatherCenterView)
                    headerSwipe(activity, SwipeDirection.LEFT)
                    assertTrue(page(activity) is DashboardPageView)
                }
                settle()
            } finally {
                runBlocking(Dispatchers.Main) { vm.agent.configure { previous } }
            }
        }
    }

    @Test fun timetableBodyAndTitleRemainSeparateWithWeekSwipingOnAndOff() {
        val settings = X08eSchedulePreferences(context)
        val previous = settings.read()
        try {
            for (enabled in listOf(true, false)) {
                assertTrue(settings.write(previous.copy(swipeWeeks = enabled)))
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val today = LocalDate.of(2026, 11, 2)
                    scenario.onActivity { activity ->
                        model(activity).scheduleSession.openTimetableDate(today)
                        homeSwipe(activity, SwipeDirection.LEFT)
                    }
                    settle()
                    val body = onView(withTagValue(equalTo<Any>("timetable-swipe")))
                    body.perform(androidx.test.espresso.action.ViewActions.swipeLeft())
                    SystemClock.sleep(400)
                    scenario.onActivity { assertEquals(today.plusWeeks(if (enabled) 1 else 0), model(it).scheduleSession.weekStart) }
                    body.perform(androidx.test.espresso.action.ViewActions.swipeRight())
                    SystemClock.sleep(400)
                    scenario.onActivity { activity ->
                        assertEquals(today, model(activity).scheduleSession.weekStart)
                        assertTrue(page(activity) is SchedulePageView)
                        headerSwipe(activity, SwipeDirection.RIGHT)
                        assertTrue(page(activity) is DashboardPageView)
                        assertEquals(today, model(activity).scheduleSession.weekStart)
                    }
                    settle()
                }
            }
        } finally {
            settings.write(previous)
        }
    }

    @Test fun blackoutWakeAndShortDiagonalOrCancelledDragsDoNotNavigate() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                drag(activity, 320f, 44f, 40f, 0f)
                drag(activity, 320f, 44f, 250f, 235f)
                drag(activity, 320f, 44f, 330f, 0f, MotionEvent.ACTION_CANCEL)
                assertTrue(page(activity) is DashboardPageView)
                model(activity).deviceControls.enterBlackout()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                homeSwipe(activity, SwipeDirection.LEFT)
                assertFalse(model(activity).deviceControls.state.blackout)
                assertTrue(page(activity) is DashboardPageView)
                homeSwipe(activity, SwipeDirection.UP)
                assertTrue(page(activity) is AppsPageView)
            }
            settle()
            scenario.onActivity { activity ->
                headerSwipe(activity, SwipeDirection.DOWN)
                assertTrue(page(activity) is DashboardPageView)
            }
            settle()
        }
    }

    @Test fun reminderOverlayAndMultiplePointersKeepOwnershipUntilTheStreamEnds() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var reminder: ReminderCard
            scenario.onActivity { activity ->
                reminder = MainActivity::class.java.getDeclaredField("reminderCard").apply { isAccessible = true }
                    .get(activity) as ReminderCard
                val now = Instant.now()
                assertTrue(reminder.show(listOf(ReminderEvent("spatial-test", ReminderKind.COURSE, "Fixture reminder",
                    "", LocalDate.now(), now, now, now, false, null, null, null)), preview = true))
            }
            settle()
            scenario.onActivity { activity ->
                val bounds = Rect()
                assertTrue(activity.findViewById<View>(R.id.reminder_card).getGlobalVisibleRect(bounds))
                drag(activity, bounds.exactCenterX(), bounds.exactCenterY(), -420f, 0f)
                assertTrue(page(activity) is DashboardPageView)
                assertTrue(reminder.showing)
                reminder.hide()

                val start = SystemClock.uptimeMillis() - 100
                fun send(action: Int, index: Int, vararg xs: Float) {
                    val props = Array(xs.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                    val coords = Array(xs.size) { MotionEvent.PointerCoords().apply { x = xs[it]; y = 46f; pressure = 1f; size = 1f } }
                    val event = MotionEvent.obtain(start, start + index * 20, action, xs.size, props, coords,
                        0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                send(MotionEvent.ACTION_DOWN, 0, 250f)
                send(MotionEvent.ACTION_POINTER_DOWN or second, 1, 250f, 300f)
                send(MotionEvent.ACTION_POINTER_UP or second, 2, 250f, 300f)
                send(MotionEvent.ACTION_MOVE, 3, 500f)
                send(MotionEvent.ACTION_UP, 4, 700f)
                assertTrue(page(activity) is DashboardPageView)
                homeSwipe(activity, SwipeDirection.RIGHT)
                assertTrue(page(activity) is HomeControlView)
            }
            settle()
        }
    }

    @Test fun lightThemeAndChineseLabelsAtBothHorizontalDestinations() {
        val oldLocale = AppCompatDelegate.getApplicationLocales()
        val appearance = PreferencesAppearanceStore(context)
        val originalAppearance = appearance.read()
        appearance.write(originalAppearance.copy(themeMode = ThemeMode.LIGHT))
        instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-CN")) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                openLayout(scenario)
                onView(withId(R.id.page_layout_left)).perform(click())
                onView(withText(R.string.page_weather)).perform(click())
                onView(withId(R.id.page_layout_right)).perform(click())
                onView(withText(R.string.page_ai)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                homeFromControls()
                scenario.onActivity { activity ->
                    hint(activity, R.id.page_left_hint, PanelPage.WEATHER)
                    hint(activity, R.id.page_right_hint, PanelPage.AI_CENTER)
                    assertEquals("天气中心", activity.findViewById<TextView>(R.id.page_left_hint).text.toString())
                }
                capture("home-custom-light-zh")
                openLayout(scenario)
                checkImmersiveWindow(R.id.page_layout_right)
                capture("layout-immersive-light-zh")
                onView(withId(R.id.page_layout_right)).perform(click())
                checkImmersiveWindow(android.R.id.button2)
                capture("chooser-immersive-light-zh")
                pressBack()
                checkImmersiveWindow(R.id.page_layout_right)
                pressBack()
                checkImmersiveWindow(R.id.open_page_layout)
                homeFromControls()
                scenario.onActivity { homeSwipe(it, SwipeDirection.RIGHT) }
                settle()
                onView(withText(R.string.page_return_swipe_left)).check(matches(isDisplayed()))
                capture("weather-return-light-zh")
                scenario.onActivity { headerSwipe(it, SwipeDirection.LEFT) }
                settle()
                scenario.onActivity { homeSwipe(it, SwipeDirection.LEFT) }
                settle()
                onView(withText(R.string.page_return_swipe_right)).check(matches(isDisplayed()))
                capture("ai-return-light-zh")
                scenario.onActivity { headerSwipe(it, SwipeDirection.RIGHT); assertTrue(page(it) is DashboardPageView) }
                settle()
            }
        } finally {
            instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocale) }
            appearance.write(originalAppearance)
        }
    }

    @Suppress("DEPRECATION")
    private fun checkImmersiveWindow(viewId: Int) {
        onView(withId(viewId)).check { view, error ->
            if (error != null) throw error
            assertTrue(view.isShown)
            if (android.os.Build.VERSION.SDK_INT < 30) {
                val flags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                assertEquals(flags, view.rootView.systemUiVisibility and flags)
            }
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("spatialEvidence") != "true") return
        settle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            assertEquals(1280, bitmap.width)
            assertEquals(800, bitmap.height)
            File(context.getExternalFilesDir(null), "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            bitmap.recycle()
        }
    }
}
