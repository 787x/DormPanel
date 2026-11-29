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
import com.dormpanel.app.CalendarUiTest
import com.dormpanel.app.CalendarUiTestRule
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.schedule.PreferencesScheduleModeStore
import com.dormpanel.app.schedule.ScheduleMode
import com.dormpanel.app.schedule.scheduleDate
import com.dormpanel.app.schedule.scheduleText
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.endsWith
import org.hamcrest.Matchers.startsWith
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.RuleChain
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CalendarFileProjectionAndroidTest {
    @get:Rule val persistence: RuleChain = RuleChain.outerRule(CalendarUiTestRule()).around(IsolatedDashboardRule())

    @CalendarUiTest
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
                            val start = today.atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
                            val finish = today.plusDays(1).atTime(1, 0).atZone(zone).toInstant().toEpochMilli()
                            assertTrue(model.schedule.saveEvent("本机日程验收", start, finish))
                            prepared = true
                        }
                    }
                    if (!prepared) Thread.sleep(50)
                }
                assertTrue("Dashboard did not become editable", prepared)
                lateinit var localId: String
                lateinit var copy: CalendarFile
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                    val local = model.schedule.state.events.single { it.title == "本机日程验收" }
                    localId = local.id
                    copy = CalendarFile.read(CalendarExport.build(listOf(ExportEvent.local(local)), Instant.EPOCH).bytes, zone)
                    model.importedCalendars.save(copy, "local-copy.ics", null) { assertTrue(it.getOrThrow()) }
                }
                awaitModel(scenario, "Round-trip file was not projected") {
                    it.importedCalendars.window(today, today.plusDays(13), zone)
                        ?.events?.any { item -> item.event.originalIdentity?.uid == localId } == true
                }
                val standaloneUid = exportCopyUid(scenario, today, zone)
                scenario.onActivity { activity ->
                    val schedule = ViewModelProvider(activity)[DashboardViewModel::class.java].schedule
                    val local = schedule.state.events.single { it.id == localId }
                    assertTrue(schedule.saveEvent("仅编辑本机", local.start, local.end, id = localId))
                }
                assertEquals(standaloneUid, exportCopyUid(scenario, today, zone))
                scenario.onActivity { activity ->
                    val schedule = ViewModelProvider(activity)[DashboardViewModel::class.java].schedule
                    val local = schedule.state.events.single { it.id == localId }
                    assertTrue(schedule.saveEvent("本机日程验收", local.start, local.end, id = localId))
                }
                val initialFingerprint = copy.fingerprint
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                    val target = model.importedCalendars.sources.single { it.filename == "local-copy.ics" }
                    model.importedCalendars.export(today, today, zone, setOf("local", target.id), model.schedule.state.events) { result ->
                        val output = result.getOrThrow()
                        assertEquals(1, output.count)
                        val roundTrip = CalendarFile.read(output.bytes, zone)
                        assertEquals(copy.events(today, today, zone).single().uid,
                            roundTrip.events(today, today, zone).single().uid)
                        copy = roundTrip
                        model.importedCalendars.save(copy, target.filename, target) { assertTrue(it.getOrThrow()) }
                    }
                }
                awaitModel(scenario, "Combined export was not re-imported") {
                    it.importedCalendars.sources.any { entry ->
                        entry.filename == "local-copy.ics" && entry.fingerprint != initialFingerprint
                    }
                }
                assertVisible("本机日程验收")
                assertVisible(title)
                onView(withId(R.id.page_container)).perform(swipeLeft())
                assertVisible(title)
                assertVisible("本机日程验收")
                onView(withContentDescription("Select $today")).check(matches(withText(allOf(startsWith("${today.dayOfMonth}"), containsString("•")))))
                onView(withText(context.scheduleText("周视图", "Week view"))).perform(click())
                onView(allOf(withText(endsWith("\n$title")),
                    withContentDescription(startsWith("${scheduleDate(today)} · ")))).check(matches(isDisplayed()))
                onView(withText(context.scheduleText("月视图", "Month view"))).perform(click())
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
                // Manage the persisted copy independently of the event it matches.
                onView(withText("ICS 来源")).perform(click())
                onView(withText(containsString("local-copy · 显示"))).perform(click())
                onView(withText("在月历和首页卡片显示")).perform(click())
                onView(withText("保存设置")).perform(click())
                assertVisible("local-copy · 隐藏")
                onView(withText("关闭")).perform(click())
                assertVisible("本机日程验收")
                assertArrayEquals(copy.bytes, database.calendars().sources().single { it.filename == "local-copy.ics" }.payload)
                onView(withText("ICS 来源")).perform(click())
                onView(withText(containsString("local-copy · 隐藏"))).perform(click())
                onView(withText("在月历和首页卡片显示")).perform(click())
                onView(withText("保存设置")).perform(click())
                assertVisible("local-copy · 显示")
                onView(withText("关闭")).perform(click())
                assertEquals(standaloneUid, exportCopyUid(scenario, today, zone))
                scenario.onActivity { activity ->
                    ViewModelProvider(activity)[DashboardViewModel::class.java].schedule.deleteEvent(localId)
                }
                assertVisible("· local-copy")
                assertEquals(standaloneUid, exportCopyUid(scenario, today, zone))
                onView(withText("ICS 来源")).perform(click())
                onView(withText(containsString("local-copy · 显示"))).perform(click())
                onView(withText("删除此来源")).perform(click())
                onView(withText("删除")).perform(click())
                awaitModel(scenario, "Imported copy was not deleted") {
                    it.importedCalendars.sources.none { source -> source.filename == "local-copy.ics" }
                }
                onView(withText(containsString("本机日程验收"))).check(doesNotExist())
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

    private fun exportCopyUid(scenario: ActivityScenario<MainActivity>, day: LocalDate, zone: ZoneId): String {
        val result = java.util.concurrent.CompletableFuture<Result<PreparedExport>>()
        scenario.onActivity { activity ->
            val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
            val id = model.importedCalendars.sources.single { it.filename == "local-copy.ics" }.id
            model.importedCalendars.export(day, day, zone, setOf(id), model.schedule.state.events) { result.complete(it) }
        }
        val file = CalendarFile.read(result.get(10, java.util.concurrent.TimeUnit.SECONDS).getOrThrow().bytes, zone)
        return file.events(day, day, zone).single().uid
    }

    private fun awaitModel(
        scenario: ActivityScenario<MainActivity>, message: String, condition: (DashboardViewModel) -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var ready = false
            scenario.onActivity { ready = condition(ViewModelProvider(it)[DashboardViewModel::class.java]) }
            if (ready) return
            Thread.sleep(75)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(message)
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
