package com.dormpanel.app.icloud

import android.os.SystemClock
import android.widget.Button
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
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
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.schedule.PreferencesScheduleModeStore
import com.dormpanel.app.schedule.ScheduleMode
import com.dormpanel.app.schedule.scheduleText
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.hamcrest.Matchers.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CloudCalendarAndroidTest {
    @get:Rule val persistence: RuleChain = RuleChain.outerRule(CalendarUiTestRule()).around(IsolatedDashboardRule())
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val day = LocalDate.now()
    private val zone = ZoneId.systemDefault()

    @CalendarUiTest
    @Test fun twoCalendarsMergeLocallyAndCardOverrideAndOfflineCacheSurviveRelaunch() {
        val mode = PreferencesScheduleModeStore(context)
        val priorMode = mode.read()
        val namespace = "test-caldav-${UUID.randomUUID()}"
        val store = CloudCalendarStore(context, namespace)
        val fixture = Fixture(day, zone)
        mode.write(ScheduleMode.CALENDAR)
        CloudCalendarService.overrideFactory = { context ->
            CloudCalendarService(context, fixture::open, { fixture.online }, CloudCalendarStore(context, namespace))
        }
        try {
            var cardId = ""
            var dayLabel = ""
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.schedule.ready && it.schedule.editable && it.stateHolder.state.loaded && !it.cloudCalendar.isBusy }
                scenario.onActivity {
                    val model = model(it)
                    model.stateHolder.state.cards.toList().forEach { card -> model.stateHolder.delete(card.id) }
                    model.stateHolder.add(model.catalog.candidates.first { card -> card.providerType == "calendar" })
                    cardId = model.stateHolder.state.cards.single().id
                    model.stateHolder.resize(cardId, CardSize(3, 2))
                    val start = day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
                    assertTrue(model.schedule.saveEvent("Local fixture", start, start + 3_600_000))
                }

                openCalendar()
                onView(allOf(withText("iCloud 日历"), isAssignableFrom(Button::class.java))).perform(click())
                onView(withText("连接 iCloud")).perform(click())
                onView(withHint("Apple Account 邮箱")).perform(replaceText(FIXTURE_EMAIL))
                onView(withHint("专用 App 密码")).perform(replaceText(FIXTURE_PASSWORD), closeSoftKeyboard())
                onView(withText("连接")).perform(click())
                await(scenario) { model ->
                    val service = model.cloudCalendar
                    service.calendars.size == 2 && service.eventsOn(day, zone).count { it.event.title == "Shared fixture" } == 2
                }
                onView(withText("关闭")).perform(click())
                dayLabel = context.scheduleText("全天", "All day")
                onView(withText(allOf(containsString(dayLabel), containsString("Main"), containsString("Shared fixture")))).check(matches(isDisplayed()))
                onView(withText(allOf(containsString(dayLabel), containsString("Family"), containsString("Shared fixture")))).check(matches(isDisplayed()))
                onView(withText(containsString("Cross-night fixture"))).check(matches(isDisplayed()))
                onView(withText(containsString("Local fixture"))).check(matches(isDisplayed()))
                onView(withContentDescription("Select $day")).check(matches(withText(containsString("•"))))
                screenshot("calendar")

                onView(withText(context.scheduleText("周视图", "Week view"))).perform(click())
                onView(withText(allOf(containsString(dayLabel), containsString("Family"), containsString("Shared fixture"))))
                    .check(matches(isDisplayed()))
                onView(withText(context.scheduleText("月视图", "Month view"))).perform(click())
                onView(withText(allOf(containsString("Family"), containsString("Shared fixture")))).perform(click())
                onView(withText("iCloud · Family · 账户只读")).check(matches(isDisplayed()))
                onView(withText("Remote description")).check(matches(isDisplayed()))
                onView(withHint("Event title")).check(doesNotExist())
                onView(withText("关闭")).perform(click())

                onView(allOf(withText("iCloud 日历"), isAssignableFrom(Button::class.java))).perform(click())
                onView(withText("显示的日历")).perform(click())
                onView(withText("Family · 账户只读")).perform(click())
                onView(withText("保存")).perform(click())
                await(scenario) { it.cloudCalendar.selected.size == 1 && !it.cloudCalendar.isBusy }
                onView(withText("自动刷新 · 每 30 分钟")).perform(click())
                onView(withText("15 分钟")).perform(click())
                await(scenario) { it.cloudCalendar.refreshMinutes == 15 && !it.cloudCalendar.isBusy }
                onView(withText("关闭")).perform(click())
                onView(withText(allOf(containsString("Family"), containsString("Shared fixture")))).check(doesNotExist())
                androidx.test.espresso.Espresso.pressBack()
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).any { event -> event.calendar.name == "Main" } }
                onView(withText(allOf(containsString("Main"), containsString("Shared fixture")))).check(matches(isDisplayed()))
                onView(withText(allOf(containsString("Family"), containsString("Shared fixture")))).check(doesNotExist())

                onView(withId(R.id.dashboard_edit)).perform(click())
                onView(withContentDescription("配置卡片显示的日历")).perform(click())
                onView(withText("为此卡片选择日历")).perform(click())
                onView(withText("Main · 账户可写")).check(matches(isChecked()))
                screenshot("calendar-picker")
                onView(withText("Main · 账户可写")).perform(click())
                onView(withText("Family · 账户只读")).check(matches(isNotChecked())).perform(click())
                onView(withText("保存")).perform(click())
                await(scenario) { model ->
                    val expected = model.cloudCalendar.calendars.single { it.name == "Family" }.id
                    CardCalendars.decode(model.stateHolder.state.cards.single().configurationJson).selected == setOf(expected) &&
                        model.stateHolder.state.configurationSaves.isEmpty()
                }
                onView(withId(R.id.dashboard_done)).perform(click())
                await(scenario) { it.cloudCalendar.eventsOn(day, zone, cardSelection(it)).isNotEmpty() }
                onView(withText(allOf(containsString("Shared fixture"), containsString("Family")))).check(matches(isDisplayed()))
                onView(withText(allOf(containsString("Shared fixture"), containsString("Main")))).check(doesNotExist())
                screenshot("card")
                scenario.onActivity { model(it).stateHolder.resize(cardId, CardSize(2, 1)) }
                onView(withText(allOf(containsString("Shared fixture"), containsString("Family")))).check(matches(isDisplayed()))
                screenshot("compact-card")
                scenario.onActivity { model(it).stateHolder.resize(cardId, CardSize(3, 2)) }

                fixture.code = 401
                scenario.onActivity { model(it).cloudCalendar.refresh() }
                await(scenario) { it.cloudCalendar.connectionLabel().contains("认证失败") }
                onView(withText(allOf(containsString("Shared fixture"), containsString("Family")))).check(matches(isDisplayed()))
                // The service publishes before the card paints on the next animation frame.
                val redrawDeadline = SystemClock.uptimeMillis() + 2_000
                while (true) {
                    try {
                        onView(withText(containsString("缓存可能过期"))).check(matches(isDisplayed()))
                        break
                    } catch (e: androidx.test.espresso.NoMatchingViewException) {
                        if (SystemClock.uptimeMillis() >= redrawDeadline) throw e
                        Thread.sleep(25)
                    }
                }
                fixture.online = false
                scenario.recreate()
                await(scenario) { it.stateHolder.state.loaded && it.cloudCalendar.eventsOn(day, zone, cardSelection(it)).isNotEmpty() }
                awaitView(allOf(containsString("Shared fixture"), containsString("Family")))
            }
            val restored = store.settings()
            assertEquals(15, restored.refreshMinutes)
            assertEquals(FIXTURE_EMAIL to FIXTURE_PASSWORD, store.login(restored))
            val raw = File(File(context.noBackupFilesDir, namespace), "account.json").readText()
            assertFalse(raw.contains(FIXTURE_PASSWORD))
            assertFalse(raw.contains(FIXTURE_EMAIL))

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.stateHolder.state.loaded && it.cloudCalendar.eventsOn(day, zone, cardSelection(it)).isNotEmpty() }
                scenario.onActivity { assertEquals(cardId, model(it).stateHolder.state.cards.single().id) }
                awaitView(allOf(containsString("Shared fixture"), containsString("Family")))
                openCalendar()
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).any { event -> event.calendar.name == "Main" } }
                onView(withText(containsString("离线 · 缓存可能过期"))).check(matches(isDisplayed()))
                onView(withText(allOf(containsString(dayLabel), containsString("Main"), containsString("Shared fixture")))).check(matches(isDisplayed()))
                onView(withText(allOf(containsString("Family"), containsString("Shared fixture")))).check(doesNotExist())
                onView(withText(containsString("Local fixture"))).check(matches(isDisplayed()))
                onView(withText(context.scheduleText("+ 添加日程", "+ Add event"))).perform(click())
                onView(withText("本机日历")).perform(click())
                onView(withHint("Event title")).perform(replaceText("Offline local CRUD"), closeSoftKeyboard())
                onView(withText(context.scheduleText("保存", "Save"))).perform(click())
                onView(withText(containsString("Offline local CRUD"))).perform(click())
                onView(withHint("Event title")).perform(replaceText("Offline local edited"), closeSoftKeyboard())
                onView(withText(context.scheduleText("保存", "Save"))).perform(click())
                onView(withText(containsString("Offline local edited"))).perform(click())
                onView(withText(context.scheduleText("删除", "Delete"))).perform(click())
                onView(withText(containsString("Offline local edited"))).check(doesNotExist())
                scenario.onActivity {
                    val model = model(it)
                    assertEquals(listOf("Local fixture"), model.schedule.state.events.map { event -> event.title })
                    assertTrue(model.schedule.state.entries.isEmpty())
                    assertTrue(model.schedule.state.sources.isEmpty())
                }
                screenshot("offline")
            }
            // An explicit empty override survives a new ViewModel, unlike the default inheritance mode.
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.stateHolder.state.loaded && it.cloudCalendar.calendars.size == 2 }
                onView(withId(R.id.dashboard_edit)).perform(click())
                onView(withContentDescription("配置卡片显示的日历")).perform(click())
                onView(withText("Family · 账户只读")).check(matches(isChecked())).perform(click())
                onView(withText("保存")).perform(click())
                await(scenario) { cardSelection(it) == emptySet<String>() && it.stateHolder.state.configurationSaves.isEmpty() }
                scenario.recreate()
                await(scenario) { cardSelection(it) == emptySet<String>() }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.stateHolder.state.loaded && cardSelection(it) == emptySet<String>() }
                onView(withId(R.id.dashboard_edit)).perform(click())
                onView(withContentDescription("配置卡片显示的日历")).perform(click())
                onView(withText("Main · 账户可写")).check(matches(isNotChecked()))
                onView(withText("继承全局日历选择")).perform(click())
                onView(withText("保存")).perform(click())
                await(scenario) { cardSelection(it) == null && it.stateHolder.state.configurationSaves.isEmpty() }
            }
            store.clearCache(restored.account)
            assertEquals(restored, store.settings())
            assertNull(store.snapshot(restored.account, CalendarCacheKey(restored.calendars.first().id, CalendarWindow(java.time.YearMonth.from(day), zone))))
            store.disconnect()
            assertFalse(store.settings().connected)
            assertNull(store.login(restored))
        } finally {
            CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
            File(context.noBackupFilesDir, namespace).resolve("account.json").delete()
            File(context.noBackupFilesDir, namespace).delete()
            mode.write(priorMode)
        }
    }

    @Test fun stoppingActivityCancelsLongReportAndResumeRecoversInTheSameViewModel() {
        val namespace = "test-caldav-cancel-${UUID.randomUUID()}"
        val store = CloudCalendarStore(context, namespace)
        val fixture = Fixture(day, zone)
        val reportStarted = java.util.concurrent.CountDownLatch(1)
        fixture.reportStarted = reportStarted
        fixture.stallReport = true
        CloudCalendarService.overrideFactory = {
            CloudCalendarService(it, fixture::open, { fixture.online }, store)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.connect(FIXTURE_EMAIL, FIXTURE_PASSWORD) }
                assertTrue(reportStarted.await(12, java.util.concurrent.TimeUnit.SECONDS))
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                fixture.stallReport = false
                val resumed = SystemClock.uptimeMillis()
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).isNotEmpty() }
                assertTrue("resume waited for the cancelled REPORT", SystemClock.uptimeMillis() - resumed < 10_000)
                fixture.code = 429
                scenario.onActivity { model(it).cloudCalendar.refresh() }
                await(scenario) { it.cloudCalendar.connectionLabel().contains("服务器限流") }
                val afterLimit = fixture.requestCount.get()
                scenario.onActivity { activity -> repeat(3) { model(activity).cloudCalendar.refresh() } }
                Thread.sleep(1200)
                assertEquals(afterLimit, fixture.requestCount.get())
            }
        } finally {
            CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
            File(context.noBackupFilesDir, namespace).resolve("account.json").delete()
            File(context.noBackupFilesDir, namespace).delete()
        }
    }

    @Test fun editingWritesSurviveOfflineRelaunchAndConcurrentServerChanges() {
        val mode = PreferencesScheduleModeStore(context)
        val priorMode = mode.read()
        val namespace = "test-caldav-write-${UUID.randomUUID()}"
        val store = CloudCalendarStore(context, namespace)
        val fixture = Fixture(day, zone)
        mode.write(ScheduleMode.CALENDAR)
        CloudCalendarService.overrideFactory = { CloudCalendarService(it, fixture::open, { fixture.online }, store) }
        val title = "Queued create fixture"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.schedule.ready && !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.connect(FIXTURE_EMAIL, FIXTURE_PASSWORD) }
                await(scenario) { it.cloudCalendar.calendars.size == 2 && !it.cloudCalendar.isBusy }
                scenario.onActivity {
                    val service = model(it).cloudCalendar
                    service.setSelection(service.calendars.filter { cal -> cal.name == "Family" }.map { cal -> cal.id }.toSet())
                }
                await(scenario) { it.cloudCalendar.selected.size == 1 && !it.cloudCalendar.isBusy }
                scenario.onActivity {
                    val service = model(it).cloudCalendar
                    service.stop()
                    fixture.online = false
                    service.start()
                }
                openCalendar()
                onView(withText(context.scheduleText("+ 添加日程", "+ Add event"))).perform(click())
                onView(withText("本机日历")).check(matches(isDisplayed()))
                onView(withText("iCloud · Family")).check(doesNotExist())
                onView(withText("iCloud · Main")).perform(click())
                onView(withText("保存到 iCloud · Main")).check(matches(isDisplayed()))
                onView(withContentDescription(startsWith("开始时间 ·"))).perform(click())
                onView(isAssignableFrom(android.widget.TimePicker::class.java)).check(matches(isDisplayed()))
                androidx.test.espresso.Espresso.pressBack()
                onView(withText(startsWith("开始 ·"))).perform(click())
                onView(isAssignableFrom(android.widget.DatePicker::class.java)).check(matches(isDisplayed()))
                androidx.test.espresso.Espresso.pressBack()
                onView(withHint("日程标题")).perform(replaceText(title), closeSoftKeyboard())
                onView(withText("全天")).perform(click())
                onView(withText(startsWith("结束日（不包含）"))).check(matches(isDisplayed()))
                scenario.onActivity { model(it).appearance.setTheme(com.dormpanel.app.appearance.ThemeMode.DARK) }
                screenshot("write-editor-dark")
                scenario.onActivity { model(it).appearance.setTheme(com.dormpanel.app.appearance.ThemeMode.LIGHT) }
                onView(withText("保存到本机待写")).check(matches(isDisplayed()))
                screenshot("write-editor-light")
                scenario.onActivity { model(it).appearance.setTheme(com.dormpanel.app.appearance.ThemeMode.DARK) }
                onView(withText("保存到本机待写")).perform(click())
                await(scenario) { it.cloudCalendar.writes.singleOrNull()?.state == CalendarWriteState.QUEUED }
                onView(withText(containsString("等待写入 · 网络不可用"))).check(matches(isDisplayed()))
                val persisted = store.writes().single()
                scenario.onActivity { model(it).cloudCalendar.clearCache() }
                await(scenario) { !it.cloudCalendar.isBusy }
                assertEquals(persisted, store.writes().single())
                scenario.recreate()
                await(scenario) { it.cloudCalendar.writes.singleOrNull()?.id == persisted.id }
                assertEquals(0, fixture.mutations.get())
            }

            fixture.online = true
            fixture.dropNextWrite = true
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.cloudCalendar.writes.singleOrNull()?.state == CalendarWriteState.CHECKING }
                assertEquals(1, fixture.mutations.get())
                assertTrue(store.writes().single().attempted)
                openCalendar()
                onView(withText(containsString("结果待确认"))).check(matches(isDisplayed()))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.stateHolder.state.loaded && it.cloudCalendar.writes.singleOrNull()?.state == CalendarWriteState.CONFIRMED }
                assertEquals(1, fixture.mutations.get())
                scenario.onActivity {
                    val model = model(it)
                    val service = model.cloudCalendar
                    model.stateHolder.state.cards.toList().forEach { card -> model.stateHolder.delete(card.id) }
                    model.stateHolder.add(model.catalog.candidates.single { card -> card.providerType == "calendar" })
                    model.stateHolder.resize(model.stateHolder.state.cards.single().id, CardSize(3, 2))
                    service.setSelection(service.calendars.map { cal -> cal.id }.toSet())
                }
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).any { event -> event.event.title == title } }
                awaitView(containsString(title))
                openCalendar()
                onView(withText(allOf(containsString(title), containsString("Main")))).perform(click())
                awaitView("编辑 iCloud 日程")
                onView(withText("编辑 iCloud 日程")).perform(click())
                onView(withHint("日程标题")).perform(replaceText("Local edit fixture"), closeSoftKeyboard())
                fixture.changeTitle(title, "Concurrent remote fixture")
                onView(withText("保存到本机待写")).perform(click())
                await(scenario) { it.cloudCalendar.writes.any { write -> write.state == CalendarWriteState.CONFLICT } }
                assertEquals(1, fixture.mutations.get())
                onView(withText(startsWith("iCloud 写入记录 · 检测到远端冲突"))).perform(click())
                onView(withText(containsString("修改 · Main · Local edit fixture"))).perform(click())
                onView(withText("重新读取服务器版本")).perform(click())
                awaitView("用本机草稿重新编辑")
                screenshot("write-conflict")
                onView(withText("用本机草稿重新编辑")).perform(click())
                onView(withHint("日程标题")).check(matches(withText("Local edit fixture")))
                onView(withText("保存到本机待写")).perform(click())
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).any { event -> event.event.title == "Local edit fixture" } }
                onView(withText("关闭")).perform(click())
                onView(withText("关闭")).perform(click())
                onView(withText(allOf(containsString("Local edit fixture"), containsString("Main")))).perform(click())
                awaitView("删除此 iCloud 日程")
                onView(withText("删除此 iCloud 日程")).perform(click())
                onView(withText("删除此日程")).perform(click())
                await(scenario) { it.cloudCalendar.writes.any { write ->
                    write.kind == CalendarWriteKind.DELETE && write.state == CalendarWriteState.CONFIRMED
                } && it.cloudCalendar.eventsOn(day, zone).none { event -> event.event.title == "Local edit fixture" } }
                assertEquals(3, fixture.mutations.get())
                onView(withText(context.scheduleText("返回首页", "Home"))).perform(click())
                onView(withText(containsString("Local edit fixture"))).check(doesNotExist())

                var originalAccount = ""
                scenario.onActivity {
                    val service = model(it).cloudCalendar
                    originalAccount = service.accountId
                    service.stop()
                    fixture.online = false
                    service.start()
                    service.saveCreate(UUID.randomUUID(), originalAccount, service.createCalendars.single(),
                        CloudEventDraft("Detached draft", "", "", day.atTime(12, 0), day.atTime(13, 0), false, zone)) { error ->
                        assertNull(error)
                    }
                }
                await(scenario) { it.cloudCalendar.hasPendingWrites }
                scenario.onActivity { model(it).cloudCalendar.disconnect() }
                await(scenario) { !it.cloudCalendar.isBusy }
                assertEquals(originalAccount, store.settings().account)
                fixture.online = true
                scenario.onActivity { model(it).cloudCalendar.connect("second@example.invalid", FIXTURE_PASSWORD, keepPending = true) }
                await(scenario) { !it.cloudCalendar.isBusy && it.cloudCalendar.accountId != originalAccount }
                val detached = store.writes().single { it.draft.title == "Detached draft" }
                assertEquals(originalAccount, detached.ref.account)
                assertEquals(CalendarWriteState.QUEUED, detached.state)
                assertEquals(3, fixture.mutations.get())
            }
        } finally {
            CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
            File(context.noBackupFilesDir, namespace).resolve("pending-writes.json").delete()
            File(context.noBackupFilesDir, namespace).resolve("account.json").delete()
            File(context.noBackupFilesDir, namespace).delete()
            mode.write(priorMode)
        }
    }

    @Test fun retryTimerAndConfirmedCacheSurviveReportFailureAndRelaunch() {
        val namespace = "test-caldav-recovery-${UUID.randomUUID()}"
        val store = CloudCalendarStore(context, namespace)
        val fixture = Fixture(day, zone)
        CloudCalendarService.overrideFactory = { CloudCalendarService(it, fixture::open, { fixture.online }, store, 600) }
        val title = "Recovery fixture"
        val moved = day.plusMonths(1)
        val intent = UUID.randomUUID()
        val hrefName = "$intent.ics"
        val owner = Any()
        val range = CloudRange.between(day, moved.plusDays(1), zone)
        fun inspect(scenario: ActivityScenario<MainActivity>, date: LocalDate): CloudEditBase {
            val base = java.util.concurrent.CompletableFuture<CloudEditBase>()
            scenario.onActivity {
                val service = model(it).cloudCalendar
                val ref = service.eventsOn(date, zone).single { item -> item.event.title == title }.ref!!
                service.inspect(ref, zone) { value, error ->
                    if (value == null) base.completeExceptionally(AssertionError(error)) else base.complete(value)
                }
            }
            return base.get(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity {
                    val service = model(it).cloudCalendar
                    service.connect(FIXTURE_EMAIL, FIXTURE_PASSWORD)
                    service.watch(owner, range)
                }
                await(scenario) { it.cloudCalendar.eventsOn(day, zone).isNotEmpty() && it.cloudCalendar.calendars.size == 2 }
                fixture.reportError = true
                fixture.failGetOnce = hrefName
                fixture.failPutOnce = hrefName
                fixture.dropNextWrite = true
                scenario.onActivity {
                    val service = model(it).cloudCalendar
                    service.saveCreate(intent, service.accountId, service.createCalendars.single(),
                        CloudEventDraft(title, "", "", day.atTime(9, 0), day.atTime(10, 0), false, zone)) { assertNull(it) }
                }
                await(scenario) { it.cloudCalendar.writes.any { write -> write.id == intent.toString() && write.state == CalendarWriteState.CONFIRMED } &&
                    it.cloudCalendar.eventsOn(day, zone).count { event -> event.event.title == title } == 1 }
                await(scenario) { fixture.failedReports.get() > 0 }
                assertEquals(2, fixture.putAttempts.get()) // 429 followed by the committed PUT with a lost response.
                assertEquals(1, fixture.mutations.get())
                assertTrue(fixture.putTimes[1] - fixture.putTimes[0] >= 1600) // Retry-After: 2.
                val base = inspect(scenario, day)
                val draft = base.event.draft.copy(start = moved.atTime(23, 0), end = moved.plusDays(1).atTime(1, 0))
                fixture.delayNextUpdateReadback = true
                scenario.onActivity { model(it).cloudCalendar.saveEdit(base, draft) { assertNull(it) } }
                await(scenario) { it.cloudCalendar.writes.any { write ->
                    write.kind == CalendarWriteKind.UPDATE && write.state == CalendarWriteState.CHECKING &&
                        write.detail == CalDavProblem.AUTH.label && write.attempted && write.acknowledged && write.ref == base.ref
                } && it.cloudCalendar.eventsOn(day, zone).any { event -> event.event.title == title } }
                await(scenario) { it.cloudCalendar.writes.any { write -> write.kind == CalendarWriteKind.UPDATE &&
                    write.state == CalendarWriteState.CONFIRMED } &&
                    it.cloudCalendar.eventsOn(day, zone).none { event -> event.event.title == title } &&
                    it.cloudCalendar.eventsOn(moved, zone).count { event -> event.event.title == title } == 1 }
                assertEquals(3, fixture.putAttempts.get())
                assertEquals(2, fixture.delayedReadbacks.get())
            }
            fixture.online = false
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.watch(owner, range) }
                await(scenario) { it.cloudCalendar.eventsOn(moved, zone).count { event -> event.event.title == title } == 1 }
                scenario.recreate()
                await(scenario) { it.cloudCalendar.eventsOn(moved.plusDays(1), zone).count { event -> event.event.title == title } == 1 }
            }
            fixture.online = true
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.watch(owner, range) }
                await(scenario) { it.cloudCalendar.eventsOn(moved, zone).any { event -> event.event.title == title } }
                val base = inspect(scenario, moved)
                fixture.blockDeleteReadback = true
                scenario.onActivity { model(it).cloudCalendar.saveEdit(base, base.event.draft, delete = true) { assertNull(it) } }
                await(scenario) { it.cloudCalendar.writes.any { write ->
                    write.kind == CalendarWriteKind.DELETE && write.state == CalendarWriteState.CHECKING &&
                        write.detail == CalDavProblem.ACCESS.label && write.attempted && write.acknowledged
                } }
                assertEquals(1, fixture.deleteAttempts.get())
            }
            val durableDelete = store.writes().single { it.kind == CalendarWriteKind.DELETE }
            // Simulate the terminal label written by an earlier build with the same receipt.
            store.saveWrites(store.writes().map {
                if (it.id == durableDelete.id) it.copy(state = CalendarWriteState.FAILED) else it
            })
            fixture.online = false
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { model(it).cloudCalendar.watch(owner, range) }
                await(scenario) { it.cloudCalendar.writes.any { write ->
                    write.id == durableDelete.id && write.ref == durableDelete.ref && write.state == CalendarWriteState.CHECKING &&
                        write.attempted && write.acknowledged
                } && it.cloudCalendar.eventsOn(moved, zone).any { event -> event.event.title == title } }
                assertEquals(1, fixture.deleteAttempts.get())
            }
            fixture.blockDeleteReadback = false
            fixture.online = true
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.watch(owner, range) }
                await(scenario) { it.cloudCalendar.writes.any { write ->
                    write.id == durableDelete.id && write.state == CalendarWriteState.CONFIRMED
                } && it.cloudCalendar.eventsOn(moved, zone).none { event -> event.event.title == title } }
                assertEquals(1, fixture.deleteAttempts.get())
            }
            fixture.reportError = false
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.watch(owner, range) }
                await(scenario) { !it.cloudCalendar.hasStaleData(range) }
                scenario.onActivity { assertFalse(model(it).cloudCalendar.events(range).any { event -> event.event.title == title }) }
                assertEquals(3, fixture.putAttempts.get())
                assertEquals(1, fixture.deleteAttempts.get())
            }
        } finally {
            CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
        }
    }

    @Test fun sameEditorRecoversCreationAfterCommitAcknowledgmentFails() {
        val namespace = "test-caldav-create-fault-${UUID.randomUUID()}"
        val before = java.util.concurrent.atomic.AtomicBoolean()
        val after = java.util.concurrent.atomic.AtomicBoolean()
        val store = CloudCalendarStore(context, namespace,
            beforeQueueCommit = { if (before.getAndSet(false)) throw java.io.IOException() },
            afterQueueCommit = { if (after.getAndSet(false)) throw java.io.IOException() })
        val fixture = Fixture(day, zone)
        val mode = PreferencesScheduleModeStore(context)
        val previous = mode.read()
        mode.write(ScheduleMode.CALENDAR)
        CloudCalendarService.overrideFactory = { CloudCalendarService(it, fixture::open, { fixture.online }, store, 600) }
        try {
            var durable: CalendarWrite? = null
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.schedule.ready && !it.cloudCalendar.isBusy }
                scenario.onActivity { model(it).cloudCalendar.connect(FIXTURE_EMAIL, FIXTURE_PASSWORD) }
                await(scenario) { it.cloudCalendar.createCalendars.size == 1 }
                scenario.onActivity {
                    model(it).cloudCalendar.stop()
                    fixture.online = false
                    model(it).cloudCalendar.start()
                }
                openCalendar()
                onView(withText(context.scheduleText("+ 添加日程", "+ Add event"))).perform(click())
                onView(withText("iCloud · Main")).perform(click())
                onView(withHint("日程标题")).perform(replaceText("Stable identity fixture"), closeSoftKeyboard())
                before.set(true)
                onView(withText("保存到本机待写")).perform(click())
                awaitView(containsString("暂时无法确认本机保存"))
                assertTrue(store.writes().isEmpty())
                after.set(true)
                onView(withText("保存到本机待写")).perform(click())
                await(scenario) { it.cloudCalendar.writes.size == 1 }
                durable = store.writes().single()
                onView(withText("保存到本机待写")).perform(click())
                awaitView(containsString("等待写入 · 网络不可用"))
                assertEquals(durable, store.writes().single())
            }
            fixture.online = true
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { it.cloudCalendar.writes.singleOrNull()?.state == CalendarWriteState.CONFIRMED }
                assertEquals(durable!!.ref, store.writes().single().ref)
                assertEquals(1, fixture.putAttempts.get())
                assertEquals(1, fixture.mutations.get())
            }
        } finally {
            CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
            mode.write(previous)
        }
    }

    @Test fun reviewedRefreshRunsAfterLastWindowOfActivePassAndPreservesRetryAfter() {
        val store = CloudCalendarStore(context, "test-reviewed-refresh-${UUID.randomUUID()}")
        Fixture(day, ZoneId.systemDefault()).use { fixture ->
            CloudCalendarService.overrideFactory = {
                CloudCalendarService(it, fixture::open, { fixture.online }, store)
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    await(scenario) { !it.cloudCalendar.isBusy }
                    scenario.onActivity { model(it).cloudCalendar.connect("refresh@example.invalid", "fixture") }
                    await(scenario) { it.cloudCalendar.connected && it.cloudCalendar.cachedWindows > 0 && !it.cloudCalendar.isSyncing }
                    scenario.onActivity {
                        val cloud = model(it).cloudCalendar
                        cloud.setSelection(setOf(cloud.calendars.first().id))
                    }
                    await(scenario) { !it.cloudCalendar.isBusy && !it.cloudCalendar.isSyncing && it.cloudCalendar.cachedWindows == 1 }
                    val completions = mutableListOf<CalDavProblem?>()
                    var cancelledCallbacks = 0
                    val discoveries = fixture.discoveryRequests.get()
                    scenario.onActivity {
                        val cloud = model(it).cloudCalendar
                        val previousCheck = cloud.lastCacheCheck
                        val queueAfterWindow = object : () -> Unit {
                            override fun invoke() {
                                // Cache dispatch precedes the active pass's completion on the main queue.
                                if (!cloud.isSyncing || cloud.lastCacheCheck <= previousCheck) return
                                cloud.removeListener(this)
                                cloud.refreshReviewed { cancelledCallbacks++ }.invoke()
                                cloud.refreshReviewed { completions.add(it) }
                            }
                        }
                        cloud.addListener(queueAfterWindow)
                        cloud.refresh()
                    }
                    await(scenario) { completions.isNotEmpty() && !it.cloudCalendar.isSyncing }
                    scenario.onActivity {
                        assertEquals(listOf<CalDavProblem?>(null), completions)
                        assertEquals(0, cancelledCallbacks)
                        assertEquals(2, fixture.discoveryRequests.get() - discoveries)
                        fixture.code = 429
                        model(it).cloudCalendar.refreshReviewed { completions.add(it) }
                    }
                    await(scenario) { completions.size == 2 }
                    scenario.onActivity {
                        val cloud = model(it).cloudCalendar
                        val requestCount = fixture.requestCount.get()
                        assertEquals(CalDavProblem.LIMITED, completions.last())
                        cloud.refreshReviewed { completions.add(it) }
                        assertEquals(listOf(null, CalDavProblem.LIMITED, CalDavProblem.LIMITED), completions)
                        assertEquals(requestCount, fixture.requestCount.get())
                        fixture.online = false
                        cloud.stop()
                        cloud.start()
                        cloud.refreshReviewed { completions.add(it) }
                        assertEquals(CalDavProblem.NETWORK, completions.last())
                        assertEquals(4, completions.size)
                        assertEquals(requestCount, fixture.requestCount.get())
                    }
                }
            } finally {
                CloudCalendarService.overrideFactory = null
                store.disconnect()
            }
        }
    }

    private fun awaitView(label: String) = awaitView(equalTo(label))

    private fun awaitView(label: org.hamcrest.Matcher<String>) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (true) {
            try {
                onView(withText(label)).check(matches(isDisplayed()))
                return
            } catch (e: androidx.test.espresso.NoMatchingViewException) {
                if (SystemClock.uptimeMillis() >= deadline) throw e
                Thread.sleep(40)
            }
        }
    }

    private fun model(activity: MainActivity) = ViewModelProvider(activity)[DashboardViewModel::class.java]
    private fun cardSelection(model: DashboardViewModel) =
        model.stateHolder.state.cards.firstOrNull()?.let { CardCalendars.decode(it.configurationJson).selected }

    private fun await(scenario: ActivityScenario<MainActivity>, check: (DashboardViewModel) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            var ready = false
            scenario.onActivity { ready = check(model(it)) }
            if (ready) return
            Thread.sleep(35)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Calendar did not reach the expected state")
    }

    private fun openCalendar() {
        onView(withId(R.id.page_container)).perform(swipeLeft())
        onView(withText(context.scheduleText("+ 添加日程", "+ Add event"))).check(matches(isDisplayed()))
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(context.getExternalFilesDir(null), "pr101-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    internal class Fixture(private val day: LocalDate, private val zone: ZoneId) : AutoCloseable {
        private val server = MockWebServer()
        private val transport: OkHttpClient
        @Volatile var online = true
        @Volatile var code = 0
        @Volatile var reportStarted: java.util.concurrent.CountDownLatch? = null
        @Volatile var stallReport = false
        val requestCount = java.util.concurrent.atomic.AtomicInteger()
        val discoveryRequests = java.util.concurrent.atomic.AtomicInteger()
        val mutations = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var dropNextWrite = false
        @Volatile var reportError = false
        @Volatile var failGetOnce: String? = null
        @Volatile var failPutOnce: String? = null
        @Volatile var delayNextUpdateReadback = false
        @Volatile var blockDeleteReadback = false
        @Volatile private var deletedPath: String? = null
        val putAttempts = java.util.concurrent.atomic.AtomicInteger()
        val deleteAttempts = java.util.concurrent.atomic.AtomicInteger()
        val failedReports = java.util.concurrent.atomic.AtomicInteger()
        val delayedReadbacks = java.util.concurrent.atomic.AtomicInteger()
        private val delayed = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
        val putTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()
        private val resources = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
        private val fmt = DateTimeFormatter.BASIC_ISO_DATE
        private val utc = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(java.time.ZoneOffset.UTC)
        private val home = "/fixture/"
        private val collection = "<D:resourcetype><D:collection/></D:resourcetype>"
        private val calendar = "<D:resourcetype><D:collection/><C:calendar/></D:resourcetype>"
        private val access = "<D:current-user-privilege-set><D:privilege><D:read/></D:privilege>"
        private val writable = "$access<D:privilege><D:write/></D:privilege></D:current-user-privilege-set>"

        init {
            val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("127.0.0.1").build()
            val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            transport = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
            server.useHttps(serverTls.sslSocketFactory(), false)
            val shared = event("UID:shared\nDTSTART;VALUE=DATE:${fmt.format(day)}\n" +
                "DTEND;VALUE=DATE:${fmt.format(day.plusDays(2))}\nSUMMARY:Shared fixture\nDESCRIPTION:Remote description")
            resources["${home}main/shared.ics"] = "\"one\"" to shared
            resources["${home}family/shared.ics"] = "\"one\"" to shared
            val start = utc.format(day.atTime(23, 0).atZone(zone).toInstant())
            val end = utc.format(day.plusDays(1).atTime(2, 0).atZone(zone).toInstant())
            resources["${home}main/night.ics"] = "\"one\"" to event("UID:night\nDTSTART:$start\nDTEND:$end\nSUMMARY:Cross-night fixture")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestCount.incrementAndGet()
                    if (!online) return MockResponse().setResponseCode(503)
                    if (code != 0) return MockResponse().setResponseCode(code).setHeader("Retry-After", "60")
                    val path = request.path.orEmpty()
                    val xml = request.body.readUtf8()
                    return when (path) {
                        "/.well-known/caldav" -> {
                            discoveryRequests.incrementAndGet()
                            dav(item(path, "<C:calendar-home-set><D:href>$home</D:href></C:calendar-home-set>"))
                        }
                        home -> dav(item(home, collection) +
                            item("${home}main/", calendar + "<D:displayname>Main</D:displayname><A:calendar-color>#1976D2</A:calendar-color>" +
                                writable) +
                            item("${home}family/", calendar + "<D:displayname>Family</D:displayname><A:calendar-color>#FF9800</A:calendar-color>" +
                                "$access</D:current-user-privilege-set>"))
                        "${home}main/", "${home}family/" -> if (request.method == "PROPFIND") {
                            if ("resourcetype" in xml) dav(item(path, calendar +
                                if (path.endsWith("/main/")) writable else "$access</D:current-user-privilege-set>"))
                            else dav(item(path, "<D:sync-token/>", 404))
                        } else {
                            val payload = resources.filter { (file, _) ->
                                file.startsWith(path) && ("calendar-query" in xml || "$file</D:href>" in xml)
                            }.entries.joinToString("") { (file, data) ->
                                    item(file, "<D:getetag>${data.first}</D:getetag>" +
                                        if ("calendar-multiget" in xml) "<C:calendar-data><![CDATA[${data.second}]]></C:calendar-data>" else "")
                                }
                            reportStarted?.countDown()
                            if (reportError) {
                                failedReports.incrementAndGet()
                                MockResponse().setResponseCode(503)
                            }
                            else if (stallReport) MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
                            else dav(payload)
                        }
                        else -> if (path.startsWith(home) && path.endsWith(".ics")) objectResponse(request, path, xml)
                        else MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }

        fun open(email: String, password: String): CalDavClient = CalDavClient(email, password,
            server.url("/").newBuilder().host("127.0.0.1").build(), { it == "127.0.0.1" }, transport)

        fun changeTitle(old: String, next: String) {
            val (path, value) = resources.entries.single { "SUMMARY:$old" in it.value.second }
            resources[path] = "\"external\"" to value.second.replace("SUMMARY:$old", "SUMMARY:$next")
        }

        private fun objectResponse(request: RecordedRequest, path: String, body: String): MockResponse {
            val existing = resources[path]
            fun response(code: Int) = MockResponse().setResponseCode(code)
            return when (request.method) {
                "GET" -> if (path.substringAfterLast('/') == failGetOnce) {
                    failGetOnce = null
                    response(503)
                } else {
                    val stale = delayed[path]
                    when {
                        path == deletedPath && blockDeleteReadback -> response(403).setHeader("Retry-After", "2")
                        stale != null && delayedReadbacks.incrementAndGet() == 1 -> response(401)
                        stale != null -> {
                            delayed.remove(path)
                            response(200).setHeader("ETag", stale.first).setBody(stale.second)
                        }
                        existing != null -> response(200).setHeader("ETag", existing.first).setBody(existing.second)
                        else -> response(404)
                    }
                }
                "PROPFIND" -> if (existing == null) response(404) else dav(item(path,
                    if (path.startsWith("${home}main/")) writable else "$access</D:current-user-privilege-set>"))
                "PUT", "DELETE" -> {
                    if (request.method == "PUT") {
                        putAttempts.incrementAndGet()
                        putTimes.add(SystemClock.elapsedRealtime())
                        if (path.substringAfterLast('/') == failPutOnce) {
                            failPutOnce = null
                            return response(429).setHeader("Retry-After", "2")
                        }
                    } else deleteAttempts.incrementAndGet()
                    if (!path.startsWith("${home}main/")) return response(403)
                    val creating = request.getHeader("If-None-Match") == "*"
                    if (creating && existing != null || !creating &&
                        (existing == null || existing.first != request.getHeader("If-Match"))) return response(412)
                    val version = mutations.incrementAndGet()
                    if (request.method == "DELETE") {
                        deletedPath = path
                        resources.remove(path)
                    } else resources[path] = "\"write-$version\"" to body
                    if (request.method == "PUT" && existing != null && delayNextUpdateReadback) {
                        delayNextUpdateReadback = false
                        delayed[path] = existing
                    }
                    if (dropNextWrite) {
                        dropNextWrite = false
                        response(503).setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    } else response(if (creating) 201 else 204)
                }
                else -> response(405)
            }
        }

        private fun item(path: String, props: String, status: Int = 200) = "<D:response><D:href>$path</D:href>" +
            "<D:propstat><D:prop>$props</D:prop><D:status>HTTP/1.1 $status Fixture</D:status></D:propstat></D:response>"
        private fun dav(body: String) = MockResponse().setResponseCode(207).setBody(
            "<D:multistatus xmlns:D=\"DAV:\" xmlns:C=\"urn:ietf:params:xml:ns:caldav\" xmlns:A=\"http://apple.com/ns/ical/\">$body</D:multistatus>",
        )
        private fun event(body: String) = ("BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:-//DormPanel//Fixture//EN\nBEGIN:VEVENT\n" +
            "$body\nEND:VEVENT\nEND:VCALENDAR\n").replace("\n", "\r\n")

        override fun close() { server.shutdown() }
    }

    private companion object {
        const val FIXTURE_EMAIL = "fixture@example.invalid"
        const val FIXTURE_PASSWORD = "fixture-app-password"
    }
}
