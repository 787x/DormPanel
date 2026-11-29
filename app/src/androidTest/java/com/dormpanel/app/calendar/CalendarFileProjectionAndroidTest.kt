package com.dormpanel.app.calendar

import android.content.res.Configuration
import android.os.SystemClock
import android.view.ContextThemeWrapper
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.swipeLeft
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.IsolatedDashboardRule
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.schedule.PreferencesScheduleModeStore
import com.dormpanel.app.schedule.ScheduleMode
import org.hamcrest.Matchers.containsString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CalendarFileProjectionAndroidTest {
    @get:Rule val persistence = IsolatedDashboardRule()

    @Test fun visibleImportsJoinMonthAgendaAndCalendarCard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "ics-projection-${UUID.randomUUID()}.db"
        val modes = PreferencesScheduleModeStore(context)
        val previous = modes.read()
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val end = today.plusDays(2)
        val title = "ICS 全天横屏验收"
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//DormPanel//Test//EN
            X-WR-CALNAME:独立测试来源
            BEGIN:VEVENT
            UID:fixture
            DTSTAMP:20260101T000000Z
            DTSTART;VALUE=DATE:${today.format(DateTimeFormatter.BASIC_ISO_DATE)}
            DTEND;VALUE=DATE:${end.format(DateTimeFormatter.BASIC_ISO_DATE)}
            SUMMARY:$title
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val database = ImportedCalendarDatabase.open(context, databaseName)
        try {
            database.calendars().save(CalendarFile.read(ics.toByteArray(), zone), "fixture.ics", null, 1)
            modes.write(ScheduleMode.CALENDAR)
            ImportedCalendars.overrideFactory = { ImportedCalendars(ImportedCalendarDatabase.open(it, databaseName)) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = SystemClock.uptimeMillis() + 10_000
                var prepared = false
                while (!prepared && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { activity ->
                        val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                        if (model.stateHolder.state.loaded && model.schedule.editable) {
                            model.stateHolder.state.cards.toList().forEach { model.stateHolder.delete(it.id) }
                            model.stateHolder.add(model.catalog.candidates.first { it.providerType == "calendar" })
                            model.stateHolder.resize(model.stateHolder.state.cards.single().id, CardSize(3, 2))
                            val start = today.atTime(23, 0).atZone(zone).toInstant().toEpochMilli()
                            assertTrue(model.schedule.saveEvent("本机日程验收", start, start + 60_000))
                            prepared = true
                        }
                    }
                    if (!prepared) Thread.sleep(50)
                }
                assertTrue("Dashboard did not become editable", prepared)
                assertVisible(title)
                onView(withId(R.id.page_container)).perform(swipeLeft())
                assertVisible(title)
                assertVisible("本机日程验收")
                onView(withContentDescription("Select $today")).check(matches(withText(containsString("•"))))
                onView(withText(containsString(title))).perform(click())
                assertVisible("ICS · 独立测试来源 · 只读")
                onView(withText("关闭")).perform(click())
                onView(withText("ICS 来源")).perform(click())
                onView(withText(containsString("独立测试来源 · 显示"))).perform(click())
                onView(withText("在月历和首页卡片显示")).perform(click())
                onView(withText("保存设置")).perform(click())
                assertVisible("独立测试来源 · 隐藏")
                onView(withText("关闭")).perform(click())
                onView(withText(containsString(title))).check(doesNotExist())
                assertVisible("本机日程验收")
                checkLargeFontExport(scenario, today)
            }
        } finally {
            ImportedCalendars.overrideFactory = null
            modes.write(previous)
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun checkLargeFontExport(scenario: ActivityScenario<MainActivity>, day: LocalDate) {
        for (theme in ThemeMode.entries) {
            lateinit var files: CalendarFileUi
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                model.appearance.setTheme(theme)
                val scaled = ContextThemeWrapper(activity, R.style.Theme_DormPanel).apply {
                    applyOverrideConfiguration(Configuration().apply { fontScale = 1.35f })
                }
                files = CalendarFileUi(scaled, model.schedule, model.importedCalendars, model.appearance, {}, {})
                files.export(day)
            }
            onView(withText("预览")).check(matches(isCompletelyDisplayed()))
            onView(withText(containsString("结束日期（含）"))).check(matches(isCompletelyDisplayed()))
            scenario.onActivity { files.close() }
        }
    }

    private fun assertVisible(value: String) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        val target = onView(withText(containsString(value)))
        while (true) {
            try {
                target.check(matches(isDisplayed()))
                return
            } catch (e: androidx.test.espresso.NoMatchingViewException) {
                if (SystemClock.uptimeMillis() >= deadline) throw e
                Thread.sleep(75)
            }
        }
    }
}
