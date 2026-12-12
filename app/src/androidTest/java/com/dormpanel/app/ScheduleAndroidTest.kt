package com.dormpanel.app

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.appearance.*
import com.dormpanel.app.calendar.Birthday
import com.dormpanel.app.calendar.BirthdayCalendar
import com.dormpanel.app.calendar.BirthdayStore
import com.dormpanel.app.calendar.CalendarFile
import com.dormpanel.app.calendar.ImportedCalendarDatabase
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.card.CardInteractionScope
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.f1.F1Api
import com.dormpanel.app.f1.F1CalendarService
import com.dormpanel.app.f1.F1Feed
import com.dormpanel.app.f1.F1Payload
import com.dormpanel.app.f1.F1Settings
import com.dormpanel.app.f1.F1Storage
import com.dormpanel.app.schedule.*
import org.hamcrest.Matchers.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.RuleChain
import java.io.File
import java.time.*
import java.util.UUID

class ScheduleAndroidTest {
    @get:Rule val persistence: RuleChain = RuleChain.outerRule(CalendarUiTestRule()).around(IsolatedDashboardRule())
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var savedAppearance: AppearanceState
    private lateinit var savedMode: ScheduleMode
    @Before fun prepare() {
        val context = instrumentation.targetContext
        savedAppearance = PreferencesAppearanceStore(context).read()
        val modeStore = PreferencesScheduleModeStore(context)
        savedMode = modeStore.read()
        modeStore.write(ScheduleMode.CALENDAR)
    }
    @After fun restore() {
        val context = instrumentation.targetContext
        PreferencesAppearanceStore(context).write(savedAppearance)
        PreferencesScheduleModeStore(context).write(savedMode)
    }
    private fun model(activity: MainActivity) = ViewModelProvider(activity)[DashboardViewModel::class.java]
    private fun ready(scenario: ActivityScenario<MainActivity>) {
        var ready = false; val deadline = System.currentTimeMillis() + 8000
        while (!ready && System.currentTimeMillis() < deadline) { scenario.onActivity { ready = model(it).schedule.ready && model(it).stateHolder.state.loaded }; if (!ready) Thread.sleep(30) }
        assertTrue(ready)
    }
    private fun open() {
        onView(withId(R.id.page_container)).perform(androidx.test.espresso.action.GeneralSwipeAction(
            androidx.test.espresso.action.Swipe.FAST,
            { v -> val p = IntArray(2); v.getLocationOnScreen(p); floatArrayOf(p[0] + v.width * .8f, p[1] + v.height * .85f) },
            { v -> val p = IntArray(2); v.getLocationOnScreen(p); floatArrayOf(p[0] + v.width * .2f, p[1] + v.height * .85f) }, androidx.test.espresso.action.Press.FINGER))
        onView(withText(instrumentation.targetContext.scheduleText("+ 添加日程", "+ Add event"))).check(matches(isDisplayed()))
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync(); Thread.sleep(220)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "schedule-$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }

    private fun withFontScale(scenario: ActivityScenario<MainActivity>, scale: Float, verify: () -> Unit) {
        lateinit var original: Configuration
        scenario.onActivity {
            val resources = it.resources
            original = Configuration(resources.configuration)
            @Suppress("DEPRECATION")
            resources.updateConfiguration(Configuration(original).apply { fontScale = scale }, resources.displayMetrics)
            assertEquals(scale, resources.configuration.fontScale, .01f)
        }
        try {
            verify()
        } finally {
            scenario.onActivity {
                @Suppress("DEPRECATION")
                it.resources.updateConfiguration(original, it.resources.displayMetrics)
            }
        }
    }

    @CalendarUiTest
    @Test fun birthdaysFromCalendarAndCardCanBeManagedWithThePanelKeyboard() {
        val context = instrumentation.targetContext
        val store = com.dormpanel.app.calendar.BirthdayStore(context)
        val settings = com.dormpanel.app.calendar.CalendarDisplaySettings(context)
        val showBirthdays = com.dormpanel.app.calendar.CalendarDisplaySettings.Option.BIRTHDAYS
        val previousShow = settings.shows(showBirthdays)
        val birthdayName = "Birthday109Fixture"
        var id: String? = null
        fun shown(text: String) = onView(withText(containsString(text))).check(matches(isDisplayed()))
        fun tap(text: String) = onView(withText(text)).perform(click())
        assertTrue(settings.set(showBirthdays, true))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario)
                scenario.onActivity {
                    val vm = model(it)
                    vm.stateHolder.state.cards.toList().forEach { card -> vm.stateHolder.delete(card.id) }
                    vm.stateHolder.add(vm.catalog.candidates.first { candidate -> candidate.providerType == "calendar" })
                    vm.stateHolder.resize(vm.stateHolder.state.cards.single().id, CardSize(3, 2))
                    vm.appearance.setTheme(ThemeMode.LIGHT)
                }
                open()
                withFontScale(scenario, 1.35f) {
                    tap("日历显示")
                    tap("生日管理")
                    tap("添加生日")
                    val name = onView(withContentDescription("姓名")).inRoot(isDialog())
                    name.perform(click())
                    val imeDeadline = android.os.SystemClock.uptimeMillis() + 3500
                    var imeShown = false
                    do {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(
                            instrumentation.uiAutomation.executeShellCommand("dumpsys input_method")
                        ).bufferedReader().use { imeShown = it.readText().contains("mInputShown=true") }
                        if (!imeShown) Thread.sleep(80)
                    } while (!imeShown && android.os.SystemClock.uptimeMillis() < imeDeadline)
                    assertTrue("Birthday name editor must show the panel IME", imeShown)
                    name.perform(typeText(birthdayName), closeSoftKeyboard())
                    screenshot("birthday-editor-light-large")
                    tap("保存")
                    id = store.load().records.single { it.name == birthdayName }.id
                    tap("关闭")
                    val today = LocalDate.now()
                    onView(withContentDescription("Select $today")).check(matches(withText(containsString(" 生"))))
                    shown("${birthdayName}的生日")
                    screenshot("birthday-month-light-large")
                    tap("导出 ICS")
                    onView(withText("本机生日")).check(matches(isNotChecked())).perform(click())
                    tap("本机日程")
                    tap("预览")
                    shown("1 个日程")
                    tap("取消")
                    tap(context.scheduleText("周视图", "Week view"))
                    onView(withContentDescription(endsWith(" · ${birthdayName}的生日"))).check(matches(isDisplayed()))
                    scenario.onActivity { model(it).appearance.setTheme(ThemeMode.DARK) }
                    screenshot("birthday-week-black-large")
                    tap("日历显示")
                    tap("生日")
                    tap("关闭")
                    onView(withText(containsString(birthdayName))).check(doesNotExist())
                    assertEquals(id, store.load().records.single { it.name == birthdayName }.id)
                    tap("日历显示")
                    tap("生日")
                    tap("关闭")
                }
                androidx.test.espresso.Espresso.pressBack()
                onView(withId(R.id.dashboard_edit)).check(matches(isDisplayed()))
                shown("${birthdayName}的生日")
                onView(withText(containsString("${birthdayName}的生日"))).perform(click())
                tap("编辑")
                onView(withContentDescription("备注（可选）")).inRoot(isDialog()).perform(replaceText("编辑备注"))
                tap("保存")
                assertEquals("编辑备注", store.load().records.single { it.id == id }.notes)
                onView(withText(containsString("${birthdayName}的生日"))).perform(click())
                shown("编辑备注")
                tap("删除")
                tap("取消")
                tap("删除")
                tap("确认删除")
                assertTrue(store.load().records.none { it.id == id })
            }
        } finally {
            (id ?: store.load().records.firstOrNull { it.name == birthdayName }?.id)?.let { store.delete(it) }
            settings.set(showBirthdays, previousShow)
        }
    }


    @CalendarUiTest
    @Test fun birthdayCalendarSwitchConvertsDefaultsAndProtectsEditedDates() {
        val store = BirthdayStore(instrumentation.targetContext)
        val initial = Birthday("birthday-switch-test", "CalendarSwitchFixture", BirthdayCalendar.GREGORIAN, 2, 5, birthYear = 2027)
        val eve = LocalDate.parse("2027-02-05")
        val lunar = "采用农历（取消勾选为公历）"
        fun tap(text: String) = onView(withText(text)).perform(click())
        fun input(key: String) = onView(withContentDescription(key))
        fun verify(month: String, day: String, year: String) {
            input("月份").check(matches(withText(month)))
            input("日期").check(matches(withText(day)))
            input("出生年份（可选）").check(matches(withText(year)))
        }
        fun manager() {
            tap("日历显示")
            tap("生日管理")
        }
        val addedName = "LunarDefaultFixture"
        try {
            assertTrue(store.save(initial))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario)
                scenario.onActivity {
                    model(it).scheduleSession.select(eve)
                    model(it).appearance.setTheme(ThemeMode.LIGHT)
                }
                open()
                withFontScale(scenario, 1.35f) {
                    manager()
                    tap("添加生日")
                    verify("2", "5", "")
                    tap(lunar)
                    verify("12", "29", "")
                    onView(withHint("农历出生年（可选）")).check(matches(isDisplayed()))
                    onView(withText("闰月")).check(matches(isNotChecked()))
                    tap(lunar)
                    verify("2", "5", "")
                    input("月份").perform(replaceText("3"))
                    tap(lunar)
                    tap("取消")
                    verify("3", "5", "")
                    tap(lunar)
                    tap("切换并重填")
                    verify("", "", "")
                    onView(withText("闰月")).check(matches(isNotChecked()))
                    tap("取消")
                    tap("添加生日")
                    tap(lunar)
                    verify("12", "29", "")
                    input("姓名").perform(replaceText(addedName))
                    screenshot("birthday-switch-light-large")
                    tap("保存")
                    val added = store.load().records.single { it.name == addedName }
                    assertEquals(Triple(BirthdayCalendar.LUNAR, 12, 29), Triple(added.calendar, added.month, added.day))
                    assertNull(added.birthYear)
                    tap("${initial.name} · ${initial.dateLabel}")
                    tap("编辑")
                    verify("2", "5", "2027")
                    tap(lunar)
                    tap("切换并重填")
                    verify("", "", "")
                    input("月份").perform(replaceText("12"))
                    input("日期").perform(replaceText("29"))
                    input("出生年份（可选）").perform(replaceText("2026"))
                    tap("保存")
                    val updated = initial.copy(calendar = BirthdayCalendar.LUNAR, month = 12, day = 29, birthYear = 2026)
                    assertEquals(updated, store.load().records.single { it.id == updated.id })
                    assertEquals(eve, updated.occurrences(eve, eve).single().date)
                    tap("关闭")

                    onView(withContentDescription("Select $eve")).check(matches(isDisplayed()))
                    scenario.onActivity { model(it).appearance.setTheme(ThemeMode.DARK) }
                    val leap = updated.copy(month = 6, day = 1, leapMonth = true, birthYear = 2025)
                    assertTrue(store.save(leap))
                    manager()
                    tap("${leap.name} · ${leap.dateLabel}")
                    tap("编辑")
                    verify("6", "1", "2025")
                    onView(withText("闰月")).check(matches(isChecked()))
                    screenshot("birthday-switch-black-large")
                    tap(lunar)
                    tap("切换并重填")
                    verify("", "", "")
                    onView(withText("闰月")).check(matches(withEffectiveVisibility(Visibility.GONE)))
                    tap("取消")
                    tap("${leap.name} · ${leap.dateLabel}")
                    tap("编辑")
                    verify("6", "1", "2025")
                    onView(withText("闰月")).check(matches(isChecked()))
                    assertEquals(leap, store.load().records.single { it.id == leap.id })
                    tap(lunar)
                    tap("切换并重填")
                    tap("保存")
                    onView(withText("请填写有效的姓名、月份和日期。")).check(matches(isDisplayed()))
                    assertEquals(leap, store.load().records.single { it.id == leap.id })
                    input("月份").perform(replaceText("7"))
                    input("日期").perform(replaceText("25"))
                    tap("保存")
                    assertEquals(initial.copy(month = 7, day = 25, birthYear = null),
                        store.load().records.single { it.id == initial.id })
                }
            }
        } finally {
            store.delete(initial.id)
            store.load().records.firstOrNull { it.name == addedName }?.let { store.delete(it.id) }
        }
    }

    @CalendarUiTest
    @Test fun officialDatesAndLunarFestivalsHaveIndependentDisplayFlags() {
        val context = instrumentation.targetContext
        val settings = com.dormpanel.app.calendar.CalendarDisplaySettings(context)
        val holidays = com.dormpanel.app.calendar.CalendarDisplaySettings.Option.HOLIDAYS
        val lunar = com.dormpanel.app.calendar.CalendarDisplaySettings.Option.LUNAR
        val original = listOf(holidays, lunar).associateWith(settings::shows)
        assertTrue(settings.set(holidays, true))
        assertTrue(settings.set(lunar, true))
        val eve = LocalDate.parse("2027-02-05")
        val newYear = eve.plusDays(1)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario)
                scenario.onActivity { model(it).scheduleSession.select(eve) }
                open()
                onView(withContentDescription("Select $eve")).check(matches(withText(containsString("5 休"))))
                onView(withContentDescription("Select ${eve.minusDays(5)}")).check(matches(withText(containsString("31 班"))))
                onView(withText(containsString("春节 · 放假 · 农历 腊月廿九 · 除夕"))).check(matches(isDisplayed()))
                onView(withText("日历显示")).perform(click())
                onView(withText(holidays.label)).perform(click())
                onView(withText("关闭")).perform(click())
                onView(withContentDescription("Select $eve")).check(matches(withText(not(containsString("休")))))
                onView(withText("农历 腊月廿九 · 除夕")).check(matches(isDisplayed()))
                scenario.onActivity { assertTrue(model(it).schedule.state.events.isEmpty()) }
                onView(withText("日历显示")).perform(click())
                onView(withText(holidays.label)).perform(click())
                onView(withText(lunar.label)).perform(click())
                onView(withText("关闭")).perform(click())
                onView(withContentDescription("Select $newYear")).perform(click())
                onView(withText("春节 · 放假")).check(matches(isDisplayed()))
                onView(withText(containsString("农历"))).check(doesNotExist())
                onView(withText(context.scheduleText("周视图", "Week view"))).perform(click())
                onView(withContentDescription(scheduleDate(newYear))).check(matches(withText(containsString("休"))))
            }
        } finally {
            original.forEach { (option, show) -> settings.set(option, show) }
        }
    }

    @CalendarUiTest
    @Test fun localCrudAndCourseAdjustmentsRemainIndependentOfOfficialMakeupDays() {
        val context = instrumentation.targetContext
        val day = LocalDate.parse("2027-01-31")
        fun tap(label: String) = onView(withText(label)).perform(click())
        fun event(title: String) = onView(withText(containsString(title)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity {
                val vm = model(it)
                vm.scheduleSession.select(day)
                vm.scheduleSession.weekStart = day.minusDays(6)
                assertTrue(vm.schedule.saveEntry("Sunday fixture", DayOfWeek.SUNDAY.value, 600, 660, ""))
                assertTrue(vm.schedule.saveEntry("Monday fixture", DayOfWeek.MONDAY.value, 600, 660, ""))
            }
            open()
            tap(context.scheduleText("+ 添加日程", "+ Add event"))
            onView(withHint("Event title")).perform(replaceText("Calendar CRUD fixture"))
            tap(context.scheduleText("保存", "Save"))
            lateinit var id: String
            scenario.onActivity { id = model(it).schedule.state.events.single().id }
            event("Calendar CRUD fixture").perform(click())
            onView(withHint("Event title")).perform(replaceText("Calendar CRUD updated"))
            tap(context.scheduleText("保存", "Save"))
            scenario.onActivity { assertEquals(id, model(it).schedule.state.events.single().id) }
            event("Calendar CRUD updated").perform(click())
            tap(context.scheduleText("删除", "Delete"))
            scenario.onActivity { assertTrue(model(it).schedule.state.events.isEmpty()) }

            tap(context.scheduleText("叠加课表", "Show classes"))
            event("Sunday fixture").check(matches(isDisplayed()))
            event("Monday fixture").check(doesNotExist())
            tap(context.scheduleText("课表", "Timetable"))
            val adjustment = context.scheduleText("日期调整 $day", "Day adjustment $day")
            onView(withContentDescription(adjustment)).perform(click())
            val mode = context.scheduleText("日期调整方式", "Day adjustment mode")
            onView(withContentDescription(mode)).perform(chooseSpinner(1))
            tap(context.scheduleText("保存", "Save"))
            tap(context.scheduleText("日历", "Calendar"))
            event("Sunday fixture").check(doesNotExist())
            onView(withContentDescription("Select $day")).check(matches(withText(containsString("班"))))
            scenario.onActivity {
                val vm = model(it)
                assertEquals("none", vm.schedule.state.daysByDate.getValue(day.toString()).mode)
                assertEquals(2, vm.schedule.state.entries.size)
            }
        }
    }

    @CalendarUiTest
    @Test fun calendarUntimedEntriesRemainAccessibleAtNormalAndLargeFont() {
        val context = instrumentation.targetContext
        val year = LocalDate.now().year
        val zone = ZoneId.systemDefault()
        val first = ScheduleProjection.weekStart(LocalDate.of(year, 7, 8), java.util.Locale.getDefault())
        val singleDay = first.plusDays(1)
        val groupDay = first.plusDays(2)
        val raceDay = first.plusDays(3)
        val longTitle = "非常长的中文全天事件用于检查大字号下的日期和标题是否能够完整分行展示"
        val otherTitles = listOf("全天事件甲", "全天事件乙")
        val raceTitle = "Panel Fixture Grand Prix"
        val namespace = "calendar-untimed-${UUID.randomUUID()}"
        val cacheDir = File(context.cacheDir, namespace)
        val f1Context = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = cacheDir
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences(namespace, mode)
        }
        val f1 = F1Storage(f1Context)
        val database = Room.inMemoryDatabaseBuilder(context, ImportedCalendarDatabase::class.java).build()
        fun date(date: LocalDate) = date.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
        fun fixture(product: String, entries: List<Pair<LocalDate, String>>, extra: (LocalDate) -> String = { "" }) =
            buildString {
                appendLine("BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:$product")
                entries.forEachIndexed { index, (day, title) ->
                    appendLine("BEGIN:VEVENT\nUID:case-$index\nDTSTAMP:20260101T000000Z")
                    appendLine("DTSTART;VALUE=DATE:${date(day)}\nDTEND;VALUE=DATE:${date(day.plusDays(1))}")
                    appendLine("SUMMARY:$title")
                    append(extra(day))
                    appendLine("END:VEVENT")
                }
                appendLine("END:VCALENDAR")
            }
        try {
            val ics = fixture("-//DormPanel//Review//EN", listOf(singleDay to longTitle) + otherTitles.map { groupDay to it })
            database.calendars().save(CalendarFile.read(ics.toByteArray(), zone), "review.ics", null, 1)
            ImportedCalendars.overrideFactory = { ImportedCalendars(database) }
            (year..year + 1).forEach { season ->
                val payload = fixture("-//CalendarF1.com//F1 Calendar $season//EN",
                    listOf(raceDay.withYear(season) to "F1 $season: Panel Fixture GP")) {
                    "DESCRIPTION:Round 1 of 1 in the $season F1 season.\nLOCATION:Fixture Circuit\\, Fixture City\n"
                }
                f1.write(season, F1Payload(F1Feed.CALENDAR_F1, payload), Instant.now())
            }
            f1.save(F1Settings(enabled = true))
            F1CalendarService.overrideFactory = {
                F1CalendarService(f1Context, api = F1Api { _, _ -> error("日历测试只使用本地 F1 缓存") })
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario)
                scenario.onActivity {
                    val vm = model(it)
                    assertTrue(vm.schedule.state.events.isEmpty())
                    vm.scheduleSession.select(singleDay)
                    vm.appearance.setTheme(ThemeMode.LIGHT)
                    val start = singleDay.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
                    assertTrue(vm.schedule.saveEvent("普通定时事件", start, start + 3600000))
                }
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                var loaded = false
                while (!loaded && android.os.SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val vm = model(it)
                        loaded = vm.f1Calendar.events.any { it.gp.label == raceTitle } &&
                            vm.importedCalendars.window(first, first.plusDays(6), zone)?.events?.size == 3
                    }
                    if (!loaded) Thread.sleep(40)
                }
                assertTrue("Calendar fixtures did not load", loaded)
                open()
                val month = context.scheduleText("月视图", "Month view")
                val week = context.scheduleText("周视图", "Week view")
                onView(withText(week)).perform(click())
                val single = onView(withContentDescription(endsWith(" · $longTitle")))
                val pending = onView(withContentDescription(allOf(containsString("时间待定"), containsString(raceTitle))))
                val group = onView(withContentDescription("${scheduleDate(groupDay)} · ${context.scheduleText("2 项", "2 items")}"))
                fun checkUntimed(entry: androidx.test.espresso.ViewInteraction, status: String) {
                    entry.check(matches(isCompletelyDisplayed())).check { view, missing ->
                        if (missing != null) throw missing
                        val label = view as android.widget.TextView
                        val layout = label.layout
                        assertEquals(2, layout.lineCount)
                        assertEquals(status, label.text.subSequence(0, layout.getLineEnd(0)).toString().trim())
                        assertTrue(layout.height <= label.height - label.totalPaddingTop - label.totalPaddingBottom)
                        assertTrue(label.height <= context.dp(72))
                    }
                }
                for (scale in listOf(1f, 1.3f)) {
                    withFontScale(scenario, scale) {
                        onView(withText(month)).perform(click())
                        onView(withText(week)).perform(click())
                        screenshot("calendar-untimed-$scale")
                        checkUntimed(single, context.scheduleText("全天", "All day"))
                        checkUntimed(pending, "时间待定")
                        group.check(matches(isCompletelyDisplayed()))
                        onView(withText("普通定时事件")).check(matches(isCompletelyDisplayed()))
                        single.perform(click())
                        onView(withText(longTitle)).inRoot(isDialog()).check(matches(isDisplayed()))
                        onView(withText("关闭")).inRoot(isDialog()).perform(click())
                        pending.perform(click())
                        onView(withText("F1 · $raceTitle")).inRoot(isDialog()).check(matches(isDisplayed()))
                        onView(withText("关闭")).inRoot(isDialog()).perform(click())
                        otherTitles.forEach { title ->
                            group.perform(click())
                            onView(withText(endsWith("\n$title"))).inRoot(isDialog()).perform(click())
                            onView(withText(title)).inRoot(isDialog()).check(matches(isDisplayed()))
                            onView(withText("关闭")).inRoot(isDialog()).perform(click())
                        }
                        onView(withContentDescription(scheduleDate(singleDay))).perform(click())
                    }
                }
            }
        } finally {
            ImportedCalendars.overrideFactory = null
            F1CalendarService.overrideFactory = null
            database.close()
            val preferencesDeleted = context.deleteSharedPreferences(namespace)
            val cacheDeleted = cacheDir.deleteRecursively()
            assertTrue(preferencesDeleted)
            assertTrue(cacheDeleted)
        }
    }

    @CalendarUiTest
    @Test fun calendarMonthAndWeekNavigationKeepTheAgendaInSync() {
        val context = instrumentation.targetContext
        val week = context.scheduleText("周视图", "Week view")
        val month = context.scheduleText("月视图", "Month view")
        val january = LocalDate.of(2027, 1, 31)
        val december = LocalDate.of(2026, 12, 31)
        val february = LocalDate.of(2027, 2, 28)
        val march = LocalDate.of(2027, 3, 28)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            lateinit var today: LocalDate
            lateinit var locale: java.util.Locale
            fun title(date: LocalDate) = "日程边界 $date"
            scenario.onActivity {
                val vm = model(it)
                assertTrue(vm.schedule.state.events.isEmpty())
                locale = vm.schedule.clock.locale()
                today = vm.schedule.clock.today()
                listOf(december, january, february, march, december.plusWeeks(1), today).distinct().forEach { date ->
                    val start = date.atTime(9, 0).atZone(vm.schedule.clock.zone()).toInstant().toEpochMilli()
                    assertTrue(vm.schedule.saveEvent(title(date), start, start + 3600000))
                }
                vm.scheduleSession.select(january)
            }
            fun selected(date: LocalDate, weekly: Boolean) {
                scenario.onActivity { assertEquals(date, model(it).scheduleSession.selectedDate) }
                val label = if (weekly) {
                    val dates = calendarDays(CalendarViewMode.WEEK, date, locale)
                    "${scheduleDate(dates.first())} – ${scheduleDate(dates.last())}"
                } else YearMonth.from(date).format(java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy", locale))
                onView(withText(label)).check(matches(isDisplayed()))
                onView(withContentDescription(if (weekly) scheduleDate(date) else "Select $date")).check(matches(isSelected()))
                onView(withText(endsWith("\n${title(date)}"))).check(matches(isDisplayed()))
            }
            fun navigate(zh: String, en: String) =
                onView(withContentDescription(context.scheduleText(zh, en))).perform(click())
            open()
            selected(january, false)
            navigate("上个月", "Previous month")
            selected(december, false)
            onView(withText(week)).perform(click())
            selected(december, true)
            navigate("下一周", "Next week")
            selected(december.plusWeeks(1), true)
            onView(withText(endsWith("\n${title(december)}"))).check(doesNotExist())
            navigate("上一周", "Previous week")
            selected(december, true)
            onView(withText(month)).perform(click())
            selected(december, false)
            navigate("下个月", "Next month")
            selected(january, false)
            navigate("下个月", "Next month")
            selected(february, false)
            navigate("下个月", "Next month")
            selected(march, false)
            navigate("上个月", "Previous month")
            selected(february, false)
            onView(withText(week)).perform(click())
            selected(february, true)
            onView(withText(context.scheduleText("今天", "Today"))).perform(click())
            selected(today, true)
        }
    }

    @CalendarUiTest(supportsRestart = true)
    @Test fun calendarWeekNavigationOverlapAndCourseDisplayPreferences() {
        val context = instrumentation.targetContext
        val month = context.scheduleText("月视图", "Month view")
        val week = context.scheduleText("周视图", "Week view")
        val overlay = context.scheduleText("叠加课表", "Show classes")
        val courseTile = context.scheduleText("课程 · Physics overlay", "Class · Physics overlay")
        val phase = InstrumentationRegistry.getArguments().getString("calendarDisplayPhase")
        if (phase == "verify") {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario); open()
                onView(withText(week)).check(matches(isSelected()))
                onView(withText(overlay)).check(matches(isChecked()))
            }
            return
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity { activity ->
                val model = model(activity)
                model.appearance.setTheme(ThemeMode.LIGHT)
                val source = model.schedule
                assertTrue(source.state.events.isEmpty())
                assertTrue(source.state.entries.isEmpty())
                val today = source.clock.today()
                val start = today.atTime(9, 0).atZone(source.clock.zone()).toInstant().toEpochMilli()
                (1..3).forEach { assertTrue(source.saveEvent("Overlap $it", start, start + 3600000)) }
                assertTrue(source.saveEntry("Physics overlay", today.dayOfWeek.value, 660, 720))
            }
            open()
            onView(withText(month)).check(matches(isSelected()))
            onView(withText(overlay)).check(matches(isNotChecked()))
            onView(withText(containsString("Physics overlay"))).check(doesNotExist())
            onView(withText(overlay)).perform(click())
            onView(withText(containsString("Physics overlay"))).check(matches(isDisplayed()))
            screenshot("calendar-overlay-month")
            onView(withText(week)).perform(click())
            onView(withText(week)).check(matches(isSelected()))
            screenshot("calendar-week-light")
            onView(withText(endsWith(context.scheduleText("\n3 项", "\n3 items")))).perform(click())
            lateinit var chooser: android.widget.ListView
            val list = onView(isAssignableFrom(android.widget.ListView::class.java)).inRoot(isDialog())
            list.check { view, missing ->
                if (missing != null) throw missing
                chooser = view as android.widget.ListView
                assertEquals(3, chooser.count)
            }
            val close = context.scheduleText("关闭", "Close")
            for (theme in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
                scenario.onActivity { model(it).appearance.setTheme(theme) }
                val palette = PanelPalette.forMode(theme)
                list.check { view, missing ->
                    if (missing != null) throw missing
                    assertSame(chooser, view)
                    assertEquals(3, chooser.count)
                    assertEquals(palette.surface, (view.rootView.background as android.graphics.drawable.ColorDrawable).color)
                    assertEquals(palette.text, (chooser.getChildAt(1) as android.widget.TextView).currentTextColor)
                }
                onView(withText(close)).inRoot(isDialog()).check { view, missing ->
                    if (missing != null) throw missing
                    val button = view as android.widget.Button
                    assertEquals(palette.text, button.currentTextColor)
                    assertEquals(palette.surface, button.backgroundTintList!!.defaultColor)
                }
                screenshot("calendar-overlap-${theme.name.lowercase()}")
            }
            onView(withText(endsWith("\nOverlap 2"))).inRoot(isDialog()).perform(click())
            onView(withText("Edit event")).check(matches(isDisplayed()))
            onView(withText(context.scheduleText("取消", "Cancel"))).perform(click())
            onView(withText(endsWith(context.scheduleText("\n3 项", "\n3 items")))).perform(click())
            list.check { view, missing ->
                if (missing != null) throw missing
                chooser = view as android.widget.ListView
            }
            onView(withText(close)).inRoot(isDialog()).perform(click())
            scenario.onActivity {
                assertFalse(chooser.isAttachedToWindow)
                model(it).appearance.setTheme(ThemeMode.DARK)
            }
            onView(withText(week)).check(matches(isSelected()))
            onView(withText(endsWith(context.scheduleText("\n3 项", "\n3 items")))).perform(click())
            list.check { view, missing ->
                if (missing != null) throw missing
                chooser = view as android.widget.ListView
            }
            scenario.onActivity {
                val container = it.findViewById<android.view.ViewGroup>(R.id.page_container)
                container.getChildAt(0).visibility = View.INVISIBLE
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertFalse(chooser.isAttachedToWindow)
                val container = it.findViewById<android.view.ViewGroup>(R.id.page_container)
                container.getChildAt(0).visibility = View.VISIBLE
            }
            onView(withText(startsWith(courseTile))).perform(click())
            onView(withText("Physics overlay")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(context.scheduleText("关闭", "Close"))).perform(click())
            var today: LocalDate? = null
            scenario.onActivity { today = model(it).schedule.clock.today() }
            onView(withContentDescription(context.scheduleText("下一周", "Next week"))).perform(click())
            scenario.onActivity { assertEquals(today!!.plusWeeks(1), model(it).scheduleSession.selectedDate) }
            var otherDay: LocalDate? = null
            scenario.onActivity {
                val vm = model(it)
                val selected = vm.scheduleSession.selectedDate
                otherDay = calendarDays(CalendarViewMode.WEEK, selected, vm.schedule.clock.locale()).first { it != selected }
            }
            onView(withContentDescription(scheduleDate(otherDay!!))).perform(click()).check(matches(isSelected()))
            scenario.onActivity { assertEquals(otherDay, model(it).scheduleSession.selectedDate) }
            onView(withText(containsString("Overlap 1"))).check(doesNotExist())
            onView(withText(context.scheduleText("今天", "Today"))).perform(click())
            scenario.onActivity {
                assertEquals(today, model(it).scheduleSession.selectedDate)
                model(it).appearance.setTheme(ThemeMode.DARK)
            }
            withFontScale(scenario, 1.3f) {
                onView(withText(month)).perform(click())
                onView(withText(week)).perform(click())
                onView(withText(startsWith(courseTile))).check(matches(isDisplayed()))
                screenshot("calendar-week-dark-large-font")
            }
            onView(withText(overlay)).perform(click())
            onView(withText(containsString("Physics overlay"))).check(doesNotExist())
            onView(withText(overlay)).perform(click())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); open()
            onView(withText(week)).check(matches(isSelected()))
            onView(withText(overlay)).check(matches(isChecked()))
        }
    }

    private fun setTime(hour: Int, minute: Int) = object : androidx.test.espresso.ViewAction {
        override fun getConstraints() = isAssignableFrom(android.widget.TimePicker::class.java)
        override fun getDescription() = "Select native time"
        override fun perform(controller: androidx.test.espresso.UiController, view: View) {
            (view as android.widget.TimePicker).apply { this.hour = hour; this.minute = minute }
            controller.loopMainThreadUntilIdle()
        }
    }
    private fun chooseSpinner(index: Int) = object : androidx.test.espresso.ViewAction {
        override fun getConstraints() = isAssignableFrom(android.widget.Spinner::class.java)
        override fun getDescription() = "Select spinner item $index"
        override fun perform(controller: androidx.test.espresso.UiController, view: View) {
            (view as android.widget.Spinner).setSelection(index)
            controller.loopMainThreadUntilIdle()
        }
    }
    @Test fun pr64TimetableBodySwipesStayWithTheTimetableAndHomeButtonStillWorks() {
        val context=instrumentation.targetContext
        val prefs=X08eSchedulePreferences(context)
        val saved=prefs.read()
        try {
            prefs.write(X08eScheduleStyle(swipeWeeks=true))
            PreferencesScheduleModeStore(context).write(ScheduleMode.TIMETABLE)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ready(scenario)
                onView(withId(R.id.page_container)).perform(swipeLeft())
                onView(isAssignableFrom(SchedulePageView::class.java)).check(matches(isDisplayed()))
                var week=LocalDate.now()
                scenario.onActivity { week=model(it).scheduleSession.weekStart }
                val target=withTagValue(equalTo("timetable-swipe" as Any))
                onView(target).perform(com.dormpanel.app.schedule.testing.SwipeEvents.nativeDrag(.7f,.25f))
                Thread.sleep(500)
                scenario.onActivity { assertEquals(week.plusWeeks(1),model(it).scheduleSession.weekStart) }
                onView(isAssignableFrom(SchedulePageView::class.java)).check(matches(isDisplayed()))
                onView(withText(context.scheduleText("返回首页","Home"))).perform(click())
                onView(isAssignableFrom(SchedulePageView::class.java)).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
                onView(withId(R.id.page_container)).perform(swipeLeft())
                onView(isAssignableFrom(SchedulePageView::class.java)).check(matches(isDisplayed()))
                scenario.onActivity { assertEquals(week.plusWeeks(1),model(it).scheduleSession.weekStart) }
            }
        } finally { prefs.write(saved) }
    }
    @Test fun localClassDetailDayAdjustmentAndScopedEdit() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); open(); onView(withText("Timetable")).perform(click())
            var today = LocalDate.now()
            var id = ""
            scenario.onActivity { activity ->
                val schedule = model(activity).schedule
                today = schedule.clock.today()
                assertTrue(schedule.saveEntry("Override demo", today.dayOfWeek.value, 540, 600, "Source room"))
                id = schedule.state.entries.single { it.title == "Override demo" }.id
            }
            onView(withText(startsWith("Override demo"))).perform(click())
            onView(withText(containsString("Local recurring class"))).check(matches(isDisplayed()))
            onView(withText("Edit")).perform(click())
            onView(withText("This week")).perform(click())
            onView(withText("Date · $today")).check(matches(isDisplayed()))
            onView(withHint("Course name")).perform(replaceText("Edited demo"), closeSoftKeyboard())
            onView(withHint("Location")).perform(replaceText(""), closeSoftKeyboard())
            onView(withHint("Teacher")).perform(replaceText("Professor"), closeSoftKeyboard())
            onView(withHint("User note")).perform(replaceText("Bring notes"), closeSoftKeyboard())
            onView(withText("Save")).perform(click())
            scenario.onActivity { activity ->
                val schedule = model(activity).schedule
                assertEquals("Override demo", schedule.state.entries.single { it.id == id }.title)
                val effective = ScheduleProjection.week(schedule.state,
                    today.minusDays((today.dayOfWeek.value - 1).toLong()), schedule.clock.zone())
                    .single { it.seriesId == id }
                assertEquals("Edited demo", effective.entry.title)
                assertEquals("", effective.entry.location)
                assertEquals("Professor", effective.teacher)
                assertEquals("Bring notes", effective.note)
            }
            onView(withContentDescription("Day adjustment $today")).perform(click())
            onView(withContentDescription("Day adjustment mode")).perform(chooseSpinner(1))
            onView(withText("Save")).perform(click())
            onView(withText(startsWith("Edited demo"))).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
            scenario.onActivity { activity ->
                val schedule = model(activity).schedule
                assertTrue(ScheduleProjection.week(schedule.state,
                    today.minusDays((today.dayOfWeek.value - 1).toLong()), schedule.clock.zone()).none { it.seriesId == id })
            }
            onView(withContentDescription("Day adjustment $today")).perform(click())
            onView(withText("Reset day to normal")).perform(click())
            onView(withText(startsWith("Edited demo"))).check(matches(isDisplayed()))
        }
    }
    @Test fun scheduleModeSurvivesHomeAndAppExitInBothDirections() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); open()
            onView(withText("Timetable")).perform(click())
            onView(withText("+ Add class")).check(matches(isDisplayed()))
            onView(withText("Home")).perform(click())
            onView(withId(R.id.dashboard_edit)).check(matches(isDisplayed()))
            onView(withId(R.id.page_container)).perform(swipeLeft())
            onView(withText("+ Add class")).check(matches(isDisplayed()))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            onView(withId(R.id.page_container)).perform(swipeLeft())
            onView(withText("+ Add class")).check(matches(isDisplayed()))
            onView(allOf(withText("Calendar"), isAssignableFrom(android.widget.Button::class.java))).perform(click())
            onView(withText("+ Add event")).check(matches(isDisplayed()))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); open()
        }
    }
    @Test fun pageCrudSessionNavigationAndAppearance() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario); open()
            var originalMonth: YearMonth? = null
            scenario.onActivity { originalMonth = model(it).scheduleSession.month }
            onView(withContentDescription("Next month")).perform(click())
            scenario.onActivity { assertEquals(originalMonth!!.plusMonths(1), model(it).scheduleSession.month) }
            onView(withContentDescription("Previous month")).perform(click()); onView(withText("Today")).perform(click())
            onView(withText("+ Add event")).perform(click())
            onView(withText("Save")).perform(click())
            onView(withText(startsWith("Enter a title"))).check(matches(isDisplayed()))
            onView(withHint("Event title")).perform(replaceText("Study group"), closeSoftKeyboard())
            onView(withHint("Note (optional)")).perform(replaceText("Bring the lab notes"), closeSoftKeyboard())
            onView(withContentDescription("Event end time")).perform(click())
            onView(isAssignableFrom(android.widget.TimePicker::class.java)).perform(setTime(8, 0))
            screenshot("time-picker"); onView(withText(android.R.string.ok)).perform(click())
            onView(withText("Save")).perform(click()); onView(withText("End must be after start.")).check(matches(isDisplayed()))
            onView(withContentDescription("Event end time")).perform(click())
            onView(isAssignableFrom(android.widget.TimePicker::class.java)).perform(setTime(10, 0))
            onView(withText(android.R.string.ok)).perform(click())
            onView(withContentDescription("Event start date")).perform(click())
            screenshot("date-picker"); onView(withText(android.R.string.cancel)).perform(click())
            screenshot("event-editor"); onView(withText("Save")).perform(click())
            var id = ""
            scenario.onActivity { id = model(it).schedule.state.events.single().id }
            onView(withText(containsString("Study group"))).perform(click())
            onView(withHint("Event title")).perform(replaceText("Cancelled draft"), closeSoftKeyboard()); onView(withText("Cancel")).perform(click())
            scenario.onActivity { assertEquals("Study group", model(it).schedule.state.events.single().title) }
            onView(withText(containsString("Study group"))).perform(click())
            onView(withHint("Event title")).perform(replaceText("Updated event"), closeSoftKeyboard()); onView(withText("Save")).perform(click())
            scenario.onActivity { activity ->
                val vm = model(activity); assertEquals(id, vm.schedule.state.events.single().id)
                val start = vm.schedule.clock.today().atTime(9, 30).atZone(vm.schedule.clock.zone()).toInstant().toEpochMilli()
                vm.schedule.saveEvent("Overlapping appointment", start, start + 3600000)
                vm.schedule.saveEvent("Tomorrow", start + 86400000, start + 90000000)
            }
            screenshot("calendar-dark")
            var tomorrow: LocalDate? = null
            scenario.onActivity { tomorrow = model(it).schedule.clock.today().plusDays(1) }
            onView(withContentDescription("Select $tomorrow")).perform(click())
            onView(withText("+ Add event")).perform(click())
            onView(withHint("Event title")).perform(replaceText("Second date event"), closeSoftKeyboard())
            onView(withText("Save")).perform(click()); screenshot("selected-date")
            scenario.onActivity { assertEquals(tomorrow, model(it).scheduleSession.selectedDate) }
            onView(withText("Today")).perform(click())
            onView(withText(containsString("Updated event"))).perform(click()); onView(withText("Delete")).perform(click())
            scenario.onActivity { assertFalse(model(it).schedule.state.events.any { e -> e.id == id }) }
            onView(withContentDescription("Select $tomorrow")).perform(click())
            onView(withText("Timetable")).perform(click()); onView(withText("+ Add class")).perform(click())
            onView(withHint("Class title")).perform(replaceText("Mathematics"), closeSoftKeyboard())
            onView(withHint("Location (optional)")).perform(replaceText("Room 201"), closeSoftKeyboard())
            screenshot("class-editor"); onView(withText("Save")).perform(click())
            onView(withText(startsWith("Mathematics"))).perform(click())
            onView(withText("Edit")).perform(click()); onView(withText("All weeks for this timetable item")).perform(click())
            onView(withHint("Course name")).perform(replaceText("Cancelled class"), closeSoftKeyboard()); onView(withText("Cancel")).perform(click())
            onView(withText(startsWith("Mathematics"))).perform(click())
            onView(withText("Edit")).perform(click()); onView(withText("All weeks for this timetable item")).perform(click())
            onView(withHint("Course name")).perform(replaceText("Physics"), closeSoftKeyboard()); onView(withText("Save")).perform(click())
            scenario.onActivity { activity ->
                val source = model(activity).schedule
                for (day in 1..7) source.saveEntry("Lab $day", day, 780, 840, "West wing")
                source.saveEntry("English", source.clock.today().dayOfWeek.value, 660, 720)
            }
            screenshot("timetable-dark")
            onView(withText(startsWith("Physics"))).perform(click()); onView(withText("Delete recurring class")).perform(click())
            scenario.onActivity { model(it).appearance.setTheme(ThemeMode.LIGHT) }; screenshot("timetable-light")
            scenario.recreate(); ready(scenario)
            scenario.onActivity { assertEquals(tomorrow, model(it).scheduleSession.selectedDate); assertEquals(YearMonth.from(tomorrow), model(it).scheduleSession.month) }
            onView(withText("+ Add class")).check(matches(isDisplayed()))
            onView(withId(R.id.page_container)).perform(swipeRight())
            onView(withText("+ Add class")).check(matches(isDisplayed()))
            onView(withText("Home")).perform(click()); onView(withId(R.id.dashboard_edit)).check(matches(isDisplayed()))
            // Reconstructed page uses the same session mode and selected date.
            onView(withId(R.id.page_container)).perform(swipeLeft())
            onView(withText("+ Add class")).check(matches(isDisplayed()))
            onView(org.hamcrest.Matchers.allOf(withText("Calendar"), isAssignableFrom(android.widget.Button::class.java))).perform(click()); onView(withText("Today")).perform(click())
            screenshot("calendar-light")
            androidx.test.espresso.Espresso.pressBack(); onView(withId(R.id.dashboard_edit)).check(matches(isDisplayed()))
        }
    }
    @Test fun providersSizesSharedDataAndDisabledBusinessActions() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val ids = mutableListOf<String>()
            scenario.onActivity { activity ->
                val vm = model(activity); vm.appearance.setTheme(ThemeMode.DARK)
                val now = vm.schedule.clock.instant().toEpochMilli()
                repeat(4) { vm.schedule.saveEvent("Appointment ${it + 1}", now + it * 3600000, now + (it + 1) * 3600000) }
                val time = vm.schedule.clock.instant().atZone(vm.schedule.clock.zone()); val minute = time.hour * 60 + time.minute
                vm.schedule.saveEntry("Current lesson", time.dayOfWeek.value, (minute - 10).coerceAtLeast(0), (minute + 30).coerceAtMost(1439), "Room 201")
                vm.stateHolder.state.cards.toList().forEach { vm.stateHolder.delete(it.id) }
                listOf("calendar", "timetable").forEach { kind ->
                    val provider = vm.registry.provider(kind)!!; assertEquals(kind, provider.typeKey)
                    listOf(CardSize(2, 1), CardSize(2, 2), CardSize(3, 2)).forEach { size -> assertTrue(provider.sizePolicy.allows(size)) }
                    assertFalse(provider.sizePolicy.allows(CardSize(1, 1)))
                    val before = vm.schedule.state
                    val view = provider.createView(activity)
                    provider.bind(view, PlacedCard("disabled", kind, 0, 0, CardSize(2, 1)), CardInteractionScope(false) { fail() })
                    assertFalse(view.performClick()); assertEquals(before, vm.schedule.state)
                    vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == kind }); ids += vm.stateHolder.state.cards.last().id
                }
            }
            for (size in listOf(CardSize(2, 1), CardSize(2, 2), CardSize(3, 2))) {
                scenario.onActivity { activity ->
                    val vm = model(activity)
                    vm.stateHolder.move(ids[1], 4, 0)
                    ids.forEach { vm.stateHolder.resize(it, size) }
                }
                screenshot("cards-${size.columnSpan}x${size.rowSpan}")
            }
            onView(withId(R.id.dashboard_edit)).perform(click()); screenshot("cards-edit")
            scenario.onActivity { activity ->
                val vm = model(activity); val before = vm.schedule.state
                vm.stateHolder.move(ids[0], 0, 3); vm.stateHolder.resize(ids[0], CardSize(2, 1))
                assertEquals(before, vm.schedule.state)
            }
            onView(withId(R.id.dashboard_done)).perform(click())
            scenario.onActivity { model(it).appearance.setTheme(ThemeMode.LIGHT) }; screenshot("cards-light")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                model(activity).schedule.refresh()
                assertEquals(4, model(activity).schedule.state.events.size)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario -> ready(scenario); scenario.onActivity { assertEquals(4, model(it).schedule.state.events.size) } }
    }
    @Test fun visibleCardExpiresAtOneShotBoundaryWithoutMutatingStoredEvent() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            var before = ScheduleState()
            scenario.onActivity { activity ->
                val vm = model(activity)
                vm.stateHolder.state.cards.toList().forEach { vm.stateHolder.delete(it.id) }
                vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == "calendar" })
                val now = vm.schedule.clock.instant().toEpochMilli()
                vm.schedule.saveEvent("Short appointment", now - 1000, now + 3000)
                before = vm.schedule.state
            }
            onView(withText(containsString("Short appointment"))).check(matches(isDisplayed()))
            Thread.sleep(3300)
            onView(withText("No upcoming events")).check(matches(isDisplayed()))
            scenario.onActivity { assertEquals(before, model(it).schedule.state) }
        }
    }
    @Test fun timezoneChangeWhileEditingCannotReinterpretDraft() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            var zone: ZoneId = ZoneOffset.UTC
            var writes = 0
            val event = CalendarEvent("existing", "Keep instant", 1709197200000, 1709200800000)
            val clock = object : ScheduleClock {
                override fun instant() = Instant.ofEpochMilli(event.start)
                override fun zone() = zone
                override fun locale() = java.util.Locale.US
            }
            val store = object : ScheduleStore {
                override fun load(callback: (Result<ScheduleState>) -> Unit) = callback(Result.success(ScheduleState(events = listOf(event))))
                override fun put(event: CalendarEvent, callback: (Result<Unit>) -> Unit) { writes++; callback(Result.success(Unit)) }
                override fun put(entry: TimetableEntry, callback: (Result<Unit>) -> Unit) { writes++; callback(Result.success(Unit)) }
                override fun deleteEvent(id: String, callback: (Result<Unit>) -> Unit) { writes++; callback(Result.success(Unit)) }
                override fun deleteEntry(id: String, callback: (Result<Unit>) -> Unit) { writes++; callback(Result.success(Unit)) }
                override fun close() = Unit
            }
            lateinit var source: ScheduleSource
            lateinit var editor: ScheduleEditors
            try {
                scenario.onActivity { activity ->
                    source = ScheduleSource(store, clock)
                    editor = ScheduleEditors(activity, source, model(activity).appearance)
                    editor.event(clock.today(), event)
                    zone = ZoneId.of("Asia/Shanghai")
                }
                onView(withText("Save")).perform(click())
                onView(withText(startsWith("Timezone changed."))).check(matches(isDisplayed()))
                scenario.onActivity { assertEquals(0, writes); assertEquals(event, source.state.events.single()) }
            } finally { scenario.onActivity { editor.close(); source.close() } }
        }
    }
}
