package com.dormpanel.app.calendar

import android.content.res.Configuration
import android.graphics.drawable.BitmapDrawable
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.widget.ImageView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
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
import com.dormpanel.app.schedule.scheduleText
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.endsWith
import org.hamcrest.Matchers.startsWith
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WebcalUiAndroidTest {
    @get:Rule val isolation: RuleChain = RuleChain.outerRule(CalendarUiTestRule()).around(IsolatedDashboardRule())

    @CalendarUiTest
    @Test fun qrSubmissionPreviewManagementMonthAgendaCardAndExport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val modes = PreferencesScheduleModeStore(context)
        val previousMode = modes.read()
        val nonce = UUID.randomUUID()
        val keepForRestart = InstrumentationRegistry.getArguments().getString("webcalRetainFixture") == "true"
        lateinit var remoteDb: WebcalDatabase
        if (keepForRestart) check(context.packageName.endsWith(".webcaltest"))
        else ImportedCalendars.overrideFactory = {
            remoteDb = WebcalDatabase.open(it, "webcal-ui-remote-$nonce.db")
            ImportedCalendars(ImportedCalendarDatabase.open(it, "webcal-ui-file-$nonce.db"), it, remoteDb)
        }
        val date = LocalDate.now()
        val title = "网络日历横屏验收"
        fun fixture(name: String) = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//DormPanel//Verification//EN
            X-WR-CALNAME:扫码测试订阅
            BEGIN:VEVENT
            UID:webcal-ui
            DTSTAMP:20260101T000000Z
            DTSTART;VALUE=DATE:${date.format(DateTimeFormatter.BASIC_ISO_DATE)}
            SUMMARY:$name
            LOCATION:测试地点
            DESCRIPTION:测试日程说明
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        try {
            modes.write(ScheduleMode.CALENDAR)
            MockWebServer().use { server ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    lateinit var theme: ThemeMode
                    var originalConfiguration: Configuration? = null
                    var ready = false
                    val deadline = SystemClock.uptimeMillis() + 10_000
                    while (!ready && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity { activity ->
                            val vm = ViewModelProvider(activity)[DashboardViewModel::class.java]
                            if (vm.stateHolder.state.loaded) {
                                if (InstrumentationRegistry.getArguments().getString("webcalLargeFont") == "true") {
                                    val resources = activity.resources
                                    originalConfiguration = Configuration(resources.configuration)
                                    resources.updateConfiguration(Configuration(resources.configuration).apply { fontScale = 1.3f },
                                        resources.displayMetrics)
                                    assertEquals(1.3f, resources.configuration.fontScale, 0.01f)
                                }
                                theme = vm.appearance.state.themeMode
                                vm.appearance.setTheme(ThemeMode.DARK)
                                vm.stateHolder.state.cards.toList().forEach { vm.stateHolder.delete(it.id) }
                                vm.stateHolder.add(vm.catalog.candidates.first { it.providerType == "calendar" })
                                vm.stateHolder.resize(vm.stateHolder.state.cards.single().id, CardSize(3, 2))
                                ready = true
                            }
                        }
                        if (!ready) Thread.sleep(40)
                    }
                    assertTrue(ready)
                    try {
                        onView(withId(R.id.page_container)).perform(swipeLeft())
                        clickText("ICS 来源")
                        clickText("网络订阅")
                        clickText("添加订阅")
                        onView(withContentDescription("订阅链接")).perform(click())
                        onView(withContentDescription("订阅链接")).check(matches(hasFocus()))
                        if (InstrumentationRegistry.getArguments().getString("webcalVerifyIme") == "true") {
                            val limit = SystemClock.uptimeMillis() + 5_000
                            fun imeShown() = ParcelFileDescriptor.AutoCloseInputStream(
                                instrumentation.uiAutomation.executeShellCommand("dumpsys input_method")
                            ).bufferedReader().use { it.readText().contains("mInputShown=true") }
                            while (!imeShown() && SystemClock.uptimeMillis() < limit) Thread.sleep(100)
                            assertTrue("The on-screen keyboard was not shown", imeShown())
                        }
                        androidx.test.espresso.Espresso.closeSoftKeyboard()
                        clickText("手机扫码输入")
                        onView(withContentDescription("配置门户二维码")).check(matches(isDisplayed()))
                        val endpoint = portalUrl()
                        val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
                        client.newCall(Request.Builder().url(endpoint).build()).execute().use {
                            assertTrue(it.body!!.string().contains("输入网络日历链接"))
                        }
                        val path = "/feed?private=" + "long-token".repeat(150)
                        val body = FormBody.Builder().add("link", server.url(path).toString().replaceFirst("http:", "webcal:")).build()
                        client.newCall(Request.Builder().url(endpoint).header("Origin", "http://foreign.invalid").post(body).build())
                            .execute().use { assertEquals(403, it.code) }
                        client.newCall(Request.Builder().url(endpoint).post(body).build()).execute().use { assertEquals(200, it.code) }
                        awaitVisible("已收到手机提交")
                        assertEquals(0, server.requestCount)
                        clickText("检查链接")
                        awaitVisible("允许 HTTP 明文连接")
                        assertEquals(0, server.requestCount)
                        server.enqueue(MockResponse().setBody(fixture(title)).setHeader("ETag", "v1"))
                        clickText("允许并检查")
                        awaitVisible("确认添加订阅")
                        assertEquals(path, checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).path)
                        clickText("确认保存")
                        awaitVisible("扫码测试订阅")
                        clickText("返回")
                        clickText("关闭")
                        awaitVisible(title)
                        onView(withContentDescription("Select $date")).check(matches(withText("${date.dayOfMonth} •")))
                        val requestCount = server.requestCount
                        clickText(context.scheduleText("周视图", "Week view"))
                        onView(withContentDescription(endsWith(" · $title"))).perform(click())
                        awaitVisible("网络订阅 · 扫码测试订阅 · 只读")
                        awaitVisible("测试地点")
                        clickText("关闭")
                        clickText(context.scheduleText("月视图", "Month view"))
                        assertEquals(requestCount, server.requestCount)
                        onView(withId(R.id.page_container)).perform(swipeRight())
                        awaitVisible(title)

                        scenario.onActivity { ViewModelProvider(it)[DashboardViewModel::class.java].appearance.setTheme(ThemeMode.LIGHT) }
                        onView(withId(R.id.page_container)).perform(swipeLeft())
                        clickText("ICS 来源")
                        clickText("网络订阅")
                        onView(withText(startsWith("扫码测试订阅 · 显示"))).perform(click())
                        awaitVisible("HTTP · 允许明文传输")
                        server.enqueue(MockResponse().setBody(fixture("$title 已刷新")).setHeader("ETag", "v2"))
                        clickText("立即刷新")
                        assertEquals("v1", checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).getHeader("If-None-Match"))
                        clickText("返回")
                        clickText("返回")
                        clickText("关闭")
                        awaitVisible("$title 已刷新")

                        clickText("导出 ICS")
                        clickText("扫码测试订阅 · 网络订阅")
                        clickText("预览")
                        awaitVisible("1 个日程")
                        clickText("取消")
                        if (!keepForRestart) reviewNoticesAndRetry(scenario, remoteDb, "$title 已刷新")
                    } finally {
                        scenario.onActivity {
                            originalConfiguration?.let { config -> it.resources.updateConfiguration(config, it.resources.displayMetrics) }
                            ViewModelProvider(it)[DashboardViewModel::class.java].appearance.setTheme(theme)
                        }
                    }
                }
            }
        } finally {
            if (!keepForRestart) modes.write(previousMode)
            ImportedCalendars.overrideFactory = null
        }
    }

    private fun reviewNoticesAndRetry(scenario: ActivityScenario<MainActivity>, db: WebcalDatabase, title: String) {
        fun runOnRepository(action: () -> Unit, started: CountDownLatch? = null): CountDownLatch {
            val finished = CountDownLatch(1)
            scenario.onActivity {
                val repo = ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars
                repo.run({ started?.countDown(); action() }) { result ->
                    result.getOrThrow()
                    finished.countDown()
                }
            }
            return finished
        }
        fun reload() {
            scenario.onActivity { ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars.reload() }
            assertTrue(runOnRepository({}).await(5, TimeUnit.SECONDS))
        }
        fun sql(statement: String) {
            assertTrue(runOnRepository({ db.openHelper.writableDatabase.execSQL(statement) }).await(5, TimeUnit.SECONDS))
        }
        fun openSubscriptions() {
            clickText("ICS 来源")
            clickText("网络订阅")
        }

        sql("UPDATE webcal_sources SET error = 'fixture failure', failures = 1")
        reload()
        awaitVisible("部分订阅刷新失败，已保留有效缓存")
        awaitVisible(title)
        scenario.onActivity {
            val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
            vm.appearance.setTheme(ThemeMode.DARK)
            vm.stateHolder.resize(vm.stateHolder.state.cards.single().id, CardSize(2, 1))
        }
        onView(withId(R.id.page_container)).perform(swipeRight())
        awaitVisible("订阅刷新失败")
        awaitVisible(title)
        onView(withId(R.id.page_container)).perform(swipeLeft())

        val oldSuccess = System.currentTimeMillis() - 2 * 60 * 60_000
        sql("UPDATE webcal_sources SET error = NULL, failures = 0, successAt = $oldSuccess")
        reload()
        awaitVisible("部分订阅缓存可能过期")
        sql("UPDATE webcal_sources SET automatic = 0")
        reload()
        onView(withText("部分订阅缓存可能过期")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        awaitVisible(title)
        sql("UPDATE webcal_sources SET visible = 0, error = 'hidden failure'")
        reload()
        onView(withText("部分订阅刷新失败，已保留有效缓存")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withText(containsString(title))).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        sql("UPDATE webcal_sources SET visible = 1")
        reload()

        sql("ALTER TABLE webcal_sources RENAME TO unavailable_webcal")
        reload()
        openSubscriptions()
        awaitVisible("无法读取网络日历订阅")
        fun retry(dismiss: Boolean) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = runOnRepository({ assertTrue(release.await(10, TimeUnit.SECONDS)) }, started)
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                clickText("重试")
                awaitVisible("正在重新读取网络日历订阅")
                if (dismiss) androidx.test.espresso.Espresso.pressBack()
            } finally {
                release.countDown()
            }
            assertTrue(worker.await(5, TimeUnit.SECONDS))
            assertTrue(runOnRepository({}).await(5, TimeUnit.SECONDS))
        }
        retry(dismiss = false)
        awaitVisible("无法读取网络日历订阅")
        retry(dismiss = true)
        onView(withText("网络日历订阅")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        openSubscriptions()
        awaitVisible("无法读取网络日历订阅")
        sql("ALTER TABLE unavailable_webcal RENAME TO webcal_sources")
        retry(dismiss = false)
        awaitVisible("扫码测试订阅 · 显示")
    }

    private fun portalUrl(): String {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            var decoded: String? = null
            onView(withContentDescription("配置门户二维码")).check { view, missing ->
                if (missing != null) throw missing
                val bitmap = ((view as ImageView).drawable as? BitmapDrawable)?.bitmap ?: return@check
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val luminance = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
                decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(luminance))).text
            }
            decoded?.let { return it }
            Thread.sleep(40)
        }
        error("No QR image was rendered")
    }

    private fun clickText(text: String) = onView(withText(text)).perform(click())

    private fun awaitVisible(text: String) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var failure: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                onView(withText(containsString(text))).check(matches(isDisplayed()))
                return
            } catch (error: AssertionError) {
                failure = error
            } catch (error: NoMatchingViewException) {
                failure = error
            }
            Thread.sleep(40)
        }
        throw AssertionError("Missing visible text: $text", failure)
    }
}
