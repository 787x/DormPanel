package com.dormpanel.app

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.action.ViewActions.swipeLeft
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.calendar.CalendarFile
import com.dormpanel.app.calendar.ImportedCalendarDatabase
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.ha.*
import com.dormpanel.app.lan.SettingsPortal
import com.dormpanel.app.schedule.PreferencesScheduleModeStore
import com.dormpanel.app.schedule.ScheduleMode
import com.dormpanel.app.schedule.scheduleText
import com.dormpanel.app.schedule.WebDavBinding
import com.dormpanel.app.schedule.WebDavMode
import com.dormpanel.app.weather.*
import com.dormpanel.app.schedule.WebDavAccount
import com.dormpanel.app.schedule.WebDavSettings
import org.hamcrest.Matcher
import org.hamcrest.Matchers.startsWith
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicReference

class SettingsPhoneEntryAndroidTest {
    @get:Rule val isolation = IsolatedDashboardRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun networkSettingsLaunchHandlesMissingAndRejectedActivities() {
        val wifi = android.provider.Settings.ACTION_WIFI_SETTINGS
        val wireless = android.provider.Settings.ACTION_WIRELESS_SETTINGS
        val attempted = mutableListOf<String>()
        fun open(intent: android.content.Intent) {
            attempted += requireNotNull(intent.action)
            if (intent.action == wifi) throw SecurityException("拒绝启动")
        }
        assertFalse(com.dormpanel.app.diagnostics.openSystemNetworkSettings({ false }, ::open))
        assertTrue(attempted.isEmpty())
        assertTrue(com.dormpanel.app.diagnostics.openSystemNetworkSettings({ true }, ::open))
        assertEquals(listOf(wifi, wireless), attempted)
        assertFalse(com.dormpanel.app.diagnostics.openSystemNetworkSettings({ true }) {
            throw android.content.ActivityNotFoundException()
        })
    }

    @Test fun networkDiagnosticOpensSystemSettingsAndReturnsToScanEntry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.page_container)).perform(swipeDown())
            onView(withText("设备诊断")).perform(click())
            onView(withText(startsWith("网络与扫码配置 ·"))).perform(click())
            val launch = onView(withText("系统网络设置"))
            val scan = onView(withText("扫码配置")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
            scan.check(matches(isDisplayed()))
            launch.perform(click())
            val automation = instrumentation.uiAutomation
            val timeout = android.os.SystemClock.elapsedRealtime() + 5000
            while (automation.rootInActiveWindow?.packageName != "com.android.settings" &&
                android.os.SystemClock.elapsedRealtime() < timeout) android.os.SystemClock.sleep(50)
            assertEquals("com.android.settings", automation.rootInActiveWindow?.packageName?.toString())
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("input keyevent KEYCODE_BACK")
            ).use { it.readBytes() }
            scan.check(matches(isDisplayed()))
        }
    }

    private fun find(view: View, description: String): View? {
        if (view.contentDescription == description) return view
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), description)?.let { return it }
        }
        return null
    }

    private fun qrUrl(): String {
        val result = AtomicReference<String>()
        onView(withText(startsWith("http://"))).perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isAssignableFrom(TextView::class.java)
            override fun getDescription() = "Read displayed capability URL"
            override fun perform(uiController: UiController, view: View) { result.set((view as TextView).text.toString()) }
        })
        return result.get()
    }

    private fun request(url: String, body: String? = null, discardReply: Boolean = false): String {
        val uri = URI(url)
        val path = uri.rawPath
        return Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 5000
            val bytes = body?.toByteArray(Charsets.UTF_8)
            val header = if (bytes == null) "GET $path HTTP/1.1\r\nHost: ${uri.host}\r\nConnection: close\r\n\r\n" else
                "POST $path HTTP/1.1\r\nHost: ${uri.host}\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
            if (bytes != null) socket.getOutputStream().write(bytes)
            if (discardReply) "" else socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8")


    private fun jsonReply(url: String, body: String) =
        org.json.JSONObject(request(url, body).substringAfter("\r\n\r\n"))

    private fun operationId() = java.util.UUID.randomUUID().toString().replace("-", "")

    private fun configPayload(url: String, fields: String, id: String = operationId()): String {
        val state = jsonReply(url, "_action=status")
        return "_action=submit&_operation=$id&_revision=${state.getJSONObject("calendarOperation").getInt("revision")}" +
            "&configVersion=${state.getInt("configVersion")}&$fields"
    }

    private fun awaitReceipt(url: String, action: String, field: String, id: String): org.json.JSONObject {
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (true) {
            val receipt = jsonReply(url, "_action=$action&_operation=$id").getJSONObject(field)
            if (receipt.getString("state") !in setOf("checking", "pending", "running")) return receipt
            assertTrue(receipt.toString(), android.os.SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(40)
        }
    }

    @Test fun managementConfirmationTracksRoomCommitFailuresAndRepeatOccurrences() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: SettingsPortal
            lateinit var owner: String
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                val candidate = model.catalog.candidates.first { it.providerType == "todo" }
                val cards = (model.stateHolder.add(candidate) as
                    com.dormpanel.app.dashboard.layout.LayoutMutationResult.Success).cards
                owner = cards.last { it.providerType == "todo" }.id
                portal = SettingsPortal(activity, model.dataSource, model.webDav.settings, model.webDav,
                    localAddress = { "127.0.0.1" }, diagnosticSnapshot = { model.diagnostics.snapshot(true) },
                    management = com.dormpanel.app.lan.ManagementPortal(mapOf(
                        "todo" to com.dormpanel.app.lan.ProductivityManagement("todo", model.stateHolder, model.productivity,
                            model.productivityData, model.productivityBindings),
                        "reminders" to com.dormpanel.app.lan.ReminderManagement(model.reminders),
                        "dashboard" to com.dormpanel.app.lan.DashboardManagement(activity, model.stateHolder,
                            model.registry, model.catalog, model.today, model.dataSource, model.productivityData, model.productivityBindings),
                    )))
                portal.show()
            }
            val url = qrUrl()
            try {
                val target = "local:$owner"
                fun state(module: String, target: String? = null) = jsonReply(url,
                    "_action=management_state&module=$module" + (target?.let { "&target=${encoded(it)}" } ?: ""))
                fun submit(module: String, state: org.json.JSONObject, id: String, key: String, value: String, target: String = "") =
                    "_action=management_submit&module=$module&_operation=$id&_revision=${state.getJSONObject("calendarOperation").getInt("revision")}" +
                        "&version=${encoded(state.getString("version"))}&key=$key&value=${encoded(value)}&target=${encoded(target)}"
                fun finish(id: String) = awaitReceipt(url, "management_status", "receipt", id).getString("state")
                val initial = state("todo", target)
                val create = """{"id":"","text":"<待办测试>","plan":{"anchor":{"date":"2026-12-02","time":"","offset":""},"priority":"HIGH","repeat":"DAILY","interval":1,"weekdays":0,"monthEnd":false,"until":"","count":"3","zone":""}}"""
                val id = operationId()
                val add = submit("todo", initial, id, "save", create, target)
                assertTrue(request(url, add).contains("pending"))
                assertEquals(0, state("todo", target).getJSONArray("items").length())
                val reminders = state("reminders")
                assertTrue(request(url, submit("reminders", reminders, operationId(), "visual", "false")).startsWith("HTTP/1.1 422"))
                onView(withText("确认")).perform(click())
                assertEquals("success", finish(id))
                val added = state("todo", target)
                val item = added.getJSONArray("items").getJSONObject(0)
                assertEquals("<待办测试>", item.getString("text"))
                val action = org.json.JSONObject().put("id", item.getString("id")).put("occurrence", item.getString("occurrence"))
                val skipId = operationId()
                val skip = submit("todo", added, skipId, "skip", action.toString(), target)
                assertTrue(request(url, skip).contains("pending"))
                onView(withText("确认")).perform(click())
                assertEquals("success", finish(skipId))
                assertTrue(request(url, skip).contains("success"))
                val advanced = state("todo", target)
                assertEquals("1", advanced.getJSONArray("items").getJSONObject(0).getString("occurrence"))
                val staleId = operationId()
                request(url, submit("todo", advanced, staleId, "skip", action.toString(), target))
                assertEquals("failed", finish(staleId))
                assertEquals("1", state("todo", target).getJSONArray("items").getJSONObject(0).getString("occurrence"))

                val failure = operationId()
                scenario.onActivity {
                    isolation.interceptNextProductivityEdit = { _, callback ->
                        val source = ViewModelProvider(it)[DashboardViewModel::class.java].productivity
                        callback(com.dormpanel.app.productivity.ProductivityWrite(source.state(owner), java.io.IOException("fixture")))
                    }
                }
                assertTrue(request(url, submit("todo", state("todo", target), failure, "save", create, target)).contains("pending"))
                onView(withText("确认")).perform(click())
                assertEquals("failed", finish(failure))
                assertEquals(1, state("todo", target).getJSONArray("items").length())
                assertEquals("success", finish(id))

                val settings = state("reminders")
                val fields = settings.getJSONArray("fields")
                val visual = (0 until fields.length()).map(fields::getJSONObject).first { it.getString("key") == "visual" }
                val nextVisual = !visual.getString("value").toBoolean()
                val reminderId = operationId()
                assertTrue(request(url, submit("reminders", settings, reminderId, "visual", nextVisual.toString())).contains("pending"))
                onView(withText("确认")).perform(click())
                assertEquals("success", finish(reminderId))
                scenario.onActivity { assertEquals(nextVisual, ViewModelProvider(it)[DashboardViewModel::class.java].reminders.presentation().visual) }

                val deck = state("dashboard")
                val cards = deck.getJSONArray("cards")
                val row = (0 until cards.length()).map(cards::getJSONObject).first { it.getString("id") == owner }
                val rule = org.json.JSONObject("""{"v":1,"all":true,"conditions":[{"type":"deadline","kind":"TODO","days":7,"todo":"$target"}]}""")
                val layoutId = operationId()
                val edit = org.json.JSONObject().put("id", row.getString("id")).put("rule", rule)
                val accepted = request(url, submit("dashboard", deck, layoutId, "visibility", edit.toString()))
                assertTrue(accepted, accepted.contains("pending") || accepted.contains("checking"))
                val deadline = android.os.SystemClock.elapsedRealtime() + 5000
                while (true) {
                    val review = jsonReply(url, "_action=management_status&_operation=$layoutId").getJSONObject("receipt")
                    if (review.getString("state") == "pending") break
                    assertEquals(review.toString(), "checking", review.getString("state"))
                    assertTrue(android.os.SystemClock.elapsedRealtime() < deadline)
                    Thread.sleep(40)
                }
                onView(withText("确认")).perform(click())
                val layoutReceipt = awaitReceipt(url, "management_status", "receipt", layoutId)
                assertEquals(layoutReceipt.toString(), "success", layoutReceipt.getString("state"))
                scenario.onActivity {
                    val source = ViewModelProvider(it)[DashboardViewModel::class.java]
                    assertTrue(source.stateHolder.state.cards.first { it.id == owner }.visibilityRuleJson!!.contains("deadline"))
                }
                assertTrue(jsonReply(url, "_action=diagnostics").has("snapshot"))
                assertTrue(request(url, "_action=cancel").contains("已关闭扫码会话"))
                assertTrue(runCatching { request(url, "_action=status") }.isFailure)
            } finally {
                scenario.onActivity { portal.close() }
            }
        }
    }

    @Test fun reminderBulkConfirmationKeepsNewRecordsAndDeduplication() {
        val file = java.io.File.createTempFile("portal-reminders", ".json", context.cacheDir)
        assertTrue(file.delete())
        val atomic = android.util.AtomicFile(file)
        try {
            val journal = com.dormpanel.app.today.ReminderJournal(atomic) { emptyMap() }
            val now = java.time.Instant.parse("2026-12-02T05:00:00Z")
            fun event(id: String) = com.dormpanel.app.today.ReminderEvent(
                id, com.dormpanel.app.today.ReminderKind.COURSE, "隔离提醒", "",
                java.time.LocalDate.of(2026, 12, 2), now, now, now, false, null, null, null)
            val first = event("first")
            val second = event("second")
            journal.append(listOf(first))
            val review = com.dormpanel.app.lan.prepareReminderRecords("clearAll", "", journal::records) { ids, clear ->
                assertTrue(clear)
                journal.update(ids) { null }
            }
            assertTrue(review.impact.contains("1 条"))
            journal.append(listOf(second))
            var success: Boolean? = null
            review.execute { result, _ -> success = result }
            assertEquals(true, success)
            val reloaded = com.dormpanel.app.today.ReminderJournal(atomic) { emptyMap() }
            assertEquals(listOf(second), reloaded.records())
            assertTrue(reloaded.append(listOf(first)).isEmpty())
        } finally {
            atomic.delete()
        }
    }

    @Test fun f1CenterPreferencesUseReviewedQrSubmissionAndConfigurationBackup() {
        org.junit.Assume.assumeTrue(context.packageName.endsWith(".f1center"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: SettingsPortal
            lateinit var f1: com.dormpanel.app.f1.F1CalendarService
            lateinit var before: com.dormpanel.app.f1.F1Settings
            scenario.onActivity {
                val model = ViewModelProvider(it)[DashboardViewModel::class.java]
                f1 = model.f1Calendar
                before = f1.settings
                assertTrue(f1.repository.updateSettings(before.copy(center = before.center.copy(spoilers = false))))
                portal = SettingsPortal(it, model.dataSource, model.webDav.settings, model.webDav,
                    localAddress = { "127.0.0.1" }, f1Calendar = f1)
                portal.showCalendar(java.time.LocalDate.now())
            }
            val url = qrUrl()
            try {
                val client = SourcePortal(url)
                assertTrue(request(url).contains("id=\"f1_center_save\""))
                val record = client.read().getJSONObject("f1")
                val result = client.submit("f1_center", record.getJSONObject("center"),
                    "f1_drivers" to "norris", "f1_teams" to "mclaren", "f1_favorites" to "chinese",
                    "f1_time" to "UTC", "f1_policy" to "LOW", "f1_target" to "QUALIFYING", "f1_spoilers" to true,
                    "f1_remind_mode" to "DISABLED", "f1_remind_types" to "RACE", "f1_remind_lead" to 30)
                val id = client.id(result)
                assertEquals("pending", result.getJSONObject("calendarOperation").getString("state"))
                assertFalse(client.read().getJSONObject("f1").getJSONObject("center").getBoolean("spoilers"))
                client.click("确认")
                client.expect(id, "success")
                val saved = client.read().getJSONObject("f1")
                assertEquals(before.enabled, saved.getBoolean("enabled"))
                assertTrue(saved.getJSONObject("center").getBoolean("spoilers"))
                assertEquals("norris", saved.getJSONObject("center").getJSONArray("drivers").getString(0))
                assertEquals("DISABLED", saved.getJSONObject("center").getJSONObject("reminders").getString("mode"))

                val export = operationId()
                val revision = jsonReply(url, "_action=status").getJSONObject("calendarOperation").getInt("revision")
                assertTrue(request(url, "_action=transfer_submit&kind=config_export&_operation=$export&_revision=$revision")
                    .contains("pending"))
                client.click("确认")
                assertEquals("success", awaitReceipt(url, "transfer_status", "receipt", export).getString("state"))
                val backup = org.json.JSONObject(request(url + "config-download/$export").substringAfter("\r\n\r\n"))
                    .getJSONObject("sections").getJSONObject("f1")
                assertTrue(backup.getJSONObject("f1Center").getBoolean("spoilers"))
                assertFalse(backup.getJSONObject("f1Center").has("revealed"))
                assertEquals(before.enabled, backup.getJSONObject("f1Display").getBoolean("enabled"))
            } finally {
                scenario.onActivity {
                    portal.close()
                    f1.repository.updateSettings(before)
                }
            }
        }
    }

    @Test fun configurationBackupAndCourseUploadRequireReviewAndUseFormalSaves() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: SettingsPortal
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                portal = SettingsPortal(activity, model.dataSource, model.webDav.settings, model.webDav,
                    localAddress = { "127.0.0.1" }, incomingFiles = {
                        com.dormpanel.app.lan.IncomingManagementFiles(model.schedule, model.termProfiles, model.apkInstall)
                    })
                portal.show()
            }
            val url = qrUrl()
            try {
                fun transfer(kind: String, id: String, extra: String = ""): String {
                    val revision = jsonReply(url, "_action=status").getJSONObject("calendarOperation").getInt("revision")
                    return request(url, "_action=transfer_submit&kind=$kind&_operation=$id&_revision=$revision$extra")
                }
                val export = operationId()
                assertTrue(transfer("config_export", export).contains("pending"))
                assertTrue(request(url + "config-download/$export").startsWith("HTTP/1.1 404"))
                onView(withText("确认")).perform(click())
                assertEquals("success", awaitReceipt(url, "transfer_status", "receipt", export).getString("state"))
                val backup = org.json.JSONObject(request(url + "config-download/$export").substringAfter("\r\n\r\n"))
                assertEquals("dormpanel-preferences", backup.getString("format"))
                assertEquals(setOf("calendar", "weather"), backup.getJSONObject("sections").keys().asSequence().toSet())
                assertTrue(request(url + "config-download/$export").startsWith("HTTP/1.1 404"))

                val client = SourcePortal(url)
                val calendar = backup.getJSONObject("sections").getJSONObject("calendar")
                val previous = calendar.getBoolean("week")
                calendar.put("token", "forbidden-fixture")
                val rejected = client.upload(backup.toString().toByteArray(), route = "config")
                val rejection = request(url, "_action=transfer_preview&kind=config_restore&_operation=$rejected")
                assertTrue(rejection.startsWith("HTTP/1.1 422"))
                assertFalse(rejection.contains("forbidden-fixture"))
                calendar.remove("token")
                calendar.put("week", !previous)
                val restore = client.upload(backup.toString().toByteArray(), route = "config")
                val preview = jsonReply(url, "_action=transfer_preview&kind=config_restore&_operation=$restore").getJSONObject("preview")
                val change = (0 until preview.getJSONArray("sections").length())
                    .map(preview.getJSONArray("sections")::getJSONObject).first { it.getString("id") == "calendar" }
                    .getJSONArray("changes").getJSONObject(0)
                assertEquals("周视图", change.getString("label"))
                assertEquals(if (previous) "开启" else "关闭", change.getString("before"))
                val version = preview.getString("version")
                assertTrue(transfer("config_restore", restore, "&version=$version&selection=calendar").contains("pending"))
                onView(withText(org.hamcrest.Matchers.containsString(
                    "周视图：${change.getString("before")} → ${change.getString("after")}"))).check(matches(isDisplayed()))
                val display = com.dormpanel.app.calendar.CalendarDisplaySettings(context)
                val baseline = display.display()
                assertEquals(previous, baseline.week)
                scenario.onActivity { assertTrue(display.save(baseline.copy(courses = !baseline.courses))) }
                onView(withText("确认")).perform(click())
                assertEquals("failed", awaitReceipt(url, "transfer_status", "receipt", restore).getString("state"))
                assertEquals(baseline.copy(courses = !baseline.courses), display.display())
                val retry = client.upload(backup.toString().toByteArray(), route = "config")
                val retryVersion = jsonReply(url, "_action=transfer_preview&kind=config_restore&_operation=$retry")
                    .getJSONObject("preview").getString("version")
                assertTrue(transfer("config_restore", retry, "&version=$retryVersion&selection=calendar").contains("pending"))
                onView(withText("确认")).perform(click())
                assertEquals("success", awaitReceipt(url, "transfer_status", "receipt", retry).getString("state"))
                assertEquals(baseline.copy(week = !previous), display.display())

                val fixture = listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//DormPanel//PR121//EN",
                    "BEGIN:VEVENT", "UID:course-fixture", "DTSTAMP:20261201T000000Z", "DTSTART:20261202T000000Z",
                    "DTEND:20261202T010000Z", "SUMMARY:Portal Course Fixture", "END:VEVENT", "END:VCALENDAR", "").joinToString("\r\n")
                val course = client.upload(fixture.toByteArray(), route = "course")
                assertTrue(jsonReply(url, "_action=transfer_preview&kind=course&_operation=$course").getJSONObject("preview").getBoolean("ready"))
                assertTrue(transfer("course", course).contains("pending"))
                scenario.onActivity { assertTrue(ViewModelProvider(it)[DashboardViewModel::class.java].schedule.state.sources.isEmpty()) }
                onView(withText("确认")).perform(click())
                assertEquals("success", awaitReceipt(url, "transfer_status", "receipt", course).getString("state"))
                scenario.onActivity { assertEquals(1, ViewModelProvider(it)[DashboardViewModel::class.java].schedule.state.sources.size) }
            } finally {
                scenario.onActivity { portal.close() }
            }
        }
    }

    @Test fun advancedDefaultsCollapsedAndCollapsedSaveKeepsHelpers() {
        val store = HaSettingsStore(context)
        val before = store.read()
        val initial = HaConnectionSettings().copy(baseUrl = "https://ha.invalid", weatherEntity = "weather.old",
            themeEntity = "input_select.theme", opacityEntity = "input_number.opacity")
        store.write(initial)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val dialog = AtomicReference<AlertDialog>()
                scenario.onActivity { activity ->
                    dialog.set(HaSettingsDialog(activity, ViewModelProvider(activity)[DashboardViewModel::class.java].dataSource).show())
                }
                onView(withText("Home Assistant base URL")).check(matches(isDisplayed()))
                onView(withText("Access token (blank keeps saved token)")).check(matches(isDisplayed()))
                onView(withText("Preferred weather (blank = first discovered)")).check(matches(isDisplayed()))
                scenario.onActivity {
                    val root = dialog.get().window!!.decorView
                    val theme = find(root, "Theme helper (optional input_select: light / dark)") as Spinner
                    val weather = find(root, "Preferred weather (blank = first discovered)") as Spinner
                    assertFalse(theme.isShown)
                    assertTrue(weather.isShown)
                    assertEquals("input_select.theme", theme.selectedItem.toString())
                    assertEquals(initial, HaSettingsStore(it).read())
                    (find(root, "Advanced settings") as Button).performClick()
                    assertTrue(theme.isShown)
                    (find(root, "Advanced settings") as Button).performClick()
                    assertFalse(theme.isShown)
                    assertEquals("input_select.theme", theme.selectedItem.toString())
                    weather.setSelection(0)
                    dialog.get().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    assertEquals("input_select.theme", HaSettingsStore(it).read().themeEntity)
                    assertEquals("input_number.opacity", HaSettingsStore(it).read().opacityEntity)
                    assertEquals("", HaSettingsStore(it).read().weatherEntity)
                    dialog.get().dismiss()
                }
            }
        } finally { store.write(before) }
    }



    @Test fun multipleHaAddressesWaitForOneLocalApproval() {
        val prefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val saved = prefs.getString("fleet", null)
        val store = HaTokenStore(context)
        val original = com.dormpanel.app.ha.HaFleet.migrate(
            HaConnectionSettings(BackendMode.DEMO, "https://ha.invalid"), "approval-fixture-only")
        try {
            store.saveFleet(original)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var portal: SettingsPortal
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    portal = SettingsPortal(it, vm.dataSource, vm.webDav.settings, vm.webDav, localAddress = { "127.0.0.1" })
                    portal.show()
                }
                try {
                    val url = qrUrl()
                    val state = jsonReply(url,"_action=config_state").getJSONObject("config")
                    assertFalse(state.toString().contains("approval-fixture-only"))
                    val fleet = state.getJSONObject("ha").getJSONObject("fleet")
                    val addresses = fleet.getJSONArray("servers").getJSONObject(0).getJSONArray("addresses")
                    for (i in 1..2) addresses.put(org.json.JSONObject(addresses.getJSONObject(0).toString())
                        .put("id","addr$i").put("url","https://ha$i.invalid"))
                    fun submit(): String {
                        val id = operationId()
                        val body = configPayload(url, "ha_fleet=" + encoded(fleet.toString()), id)
                        assertTrue(request(url,body).contains("pending"))
                        assertEquals(original,store.loadFleet(HaConnectionSettings()))
                        return id
                    }
                    val cancel = submit()
                    onView(withText("取消")).perform(click())
                    assertEquals("cancelled",awaitReceipt(url,"config_status","configReceipt",cancel).getString("state"))
                    val accept = submit()
                    onView(withText("确认")).perform(click())
                    assertEquals("success",awaitReceipt(url,"config_status","configReceipt",accept).getString("state"))
                    val updated = store.loadFleet(HaConnectionSettings())
                    assertEquals(3,updated.routes.size)
                    assertTrue(updated.routes.all { updated.current!!.token(it) == "approval-fixture-only" })
                    assertFalse(request(url).contains("approval-fixture-only"))
                } finally { scenario.onActivity { portal.close() } }
            }
        } finally { prefs.edit().putString("fleet",saved).commit() }
    }

    @Test fun firstHaSetupWorksWithAdvancedCollapsed() {
        val store = HaSettingsStore(context)
        val before = store.read()
        val tokenPrefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val priorFleet = tokenPrefs.getString("fleet", null)
        tokenPrefs.edit().remove("fleet").commit()
        val oldPayload = tokenPrefs.getString("payload", null)
        val oldBinding = tokenPrefs.getString("endpoint", null)
        store.write(HaConnectionSettings())
        tokenPrefs.edit().remove("payload").commit()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val dialog = AtomicReference<AlertDialog>()
                scenario.onActivity { activity ->
                    dialog.set(HaSettingsDialog(activity, ViewModelProvider(activity)[DashboardViewModel::class.java].dataSource).show())
                }
                onView(withContentDescription("Home Assistant base URL")).perform(replaceText("https://first.invalid"))
                onView(withContentDescription("Access token (blank keeps saved token)")).perform(replaceText("first-test-token"))
                scenario.onActivity {
                    assertFalse((find(dialog.get().window!!.decorView, "Backend") as Spinner).isShown)
                    dialog.get().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    assertEquals(BackendMode.HOME_ASSISTANT, store.read().mode)
                    dialog.get().dismiss()
                }
            }
        } finally {
            store.write(before)
            tokenPrefs.edit().putString("fleet", priorFleet).putString("payload", oldPayload).putString("endpoint", oldBinding).commit()
        }
    }


    @Test fun controlCenterExposesUnifiedEntry() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.page_container)).perform(swipeDown())
            onView(withText("扫码配置")).check(matches(isDisplayed()))
        }
    }

    @Test fun threeSectionsStageIndependentlyAndKeepExistingSecrets() {
        val haStore = HaSettingsStore(context)
        val savedHa = haStore.read()
        val tokens = HaTokenStore(context)
        val tokenPrefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val priorFleet = tokenPrefs.getString("fleet", null)
        tokenPrefs.edit().remove("fleet").commit()
        val savedPayload = tokenPrefs.getString("payload", null)
        val savedBinding = tokenPrefs.getString("endpoint", null)
        val dav = WebDavSettings(context)
        val namespace = "portal-sections-" + java.util.UUID.randomUUID()
        val isolated = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$namespace-$name", mode)
            override fun getNoBackupFilesDir() = java.io.File(context.cacheDir, namespace)
        }
        val settings = QWeatherSettings(isolated, namespace)
        haStore.write(HaConnectionSettings(baseUrl = "http://old-ha.invalid", themeEntity = "input_select.keep"))
        tokens.write("saved-ha-fixture")
        dav.saveAccount(WebDavAccount("https://dav.invalid/old/", "fixture", "saved-dav-fixture"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var portal: SettingsPortal
                lateinit var weather: WeatherServices
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                    val backend = model.dataSource
                    weather = WeatherServices(isolated, MainHaScheduler(), backend.ha, { "" }, { null }, settings = settings)
                    weather.configure("mock.qweatherapi.com", QWeatherAuth.ApiKey("saved-api-fixture"))
                    settings.generateKey()
                    portal = SettingsPortal(activity, backend, dav, model.webDav,
                        localAddress = { "127.0.0.1" }, weather = weather)
                    portal.show()
                }
                try {
                    val url = qrUrl()
                    val html = request(url)
                    for (label in listOf("DormPanel 管理中心", "Home Assistant", "WebDAV", "和风天气", "天气地点", "BEGIN PUBLIC KEY")) {
                        assertTrue("Missing portal label $label", html.contains(label))
                    }
                    assertFalse(html.contains("saved-ha-fixture") || html.contains("saved-dav-fixture") || html.contains("saved-api-fixture"))
                    assertFalse(html.contains("PRIVATE KEY"))
                    lateinit var pendingId: String
                    scenario.onActivity {
                        pendingId = settings.pendingKey!!.spkiSha256
                        assertFalse(html.contains(settings.pendingKey!!.encode()))
                    }
                    val haFields = "ha_url=${encoded("ws://OLD-HA.invalid:80/api/websocket")}&ha_token=&ha_mode=DEMO&ha_weather=weather.home"
                    val haId = operationId()
                    val ha = configPayload(url, haFields, haId)
                    val changed = ha.replace(encoded("ws://OLD-HA.invalid:80/api/websocket"), encoded("http://new-ha.invalid:8123"))
                    val rejected = request(url, changed)
                    assertTrue(rejected.startsWith("HTTP/1.1 422"))
                    assertTrue(rejected.contains("ha_token") && rejected.contains("服务器地址已改变"))
                    assertTrue(request(url, "$ha&unexpected=x").startsWith("HTTP/1.1 422"))
                    assertTrue(request(url, ha).startsWith("HTTP/1.1 200"))
                    onView(withText("待保存配置")).check(matches(isDisplayed()))
                    assertEquals("http://old-ha.invalid", haStore.read().baseUrl)
                    onView(withText("取消")).perform(click())
                    assertEquals("http://old-ha.invalid", haStore.read().baseUrl)
                    assertEquals("cancelled", awaitReceipt(url, "config_status", "configReceipt", haId).getString("state"))
                    assertTrue(request(url, ha).contains("cancelled"))
                    assertTrue(request(url, ha.replace("weather.home", "weather.other")).startsWith("HTTP/1.1 422"))

                    val saveHa = operationId()
                    assertTrue(request(url, configPayload(url, haFields, saveHa)).contains("pending"))
                    onView(withText("确认")).perform(click())
                    assertEquals("success", awaitReceipt(url, "config_status", "configReceipt", saveHa).getString("state"))
                    assertEquals("http://old-ha.invalid", haStore.read().baseUrl)
                    assertEquals("weather.home", haStore.read().weatherEntity)
                    assertEquals("input_select.keep", haStore.read().themeEntity)
                    assertEquals("saved-ha-fixture", tokens.read())
                    assertEquals("https://dav.invalid/old/", dav.account()!!.baseUrl)

                    val staleHa = configPayload(url, haFields.replace("weather.home", "weather.stale")) +
                        "&bases=${encoded("""{"include_ha":0}""")}"
                    assertTrue(jsonReply(url, staleHa).getString("message").contains("所选配置已变化"))
                    assertEquals("weather.home", haStore.read().weatherEntity)

                    val davId = operationId()
                    val webdav = configPayload(url, "dav_url=${encoded("https://dav.invalid/new/")}&dav_username=fixture&dav_password=", davId) +
                        "&bases=${encoded("""{"include_dav":0}""")}"
                    assertTrue(request(url, webdav).contains("pending"))
                    assertEquals("https://dav.invalid/old/", dav.account()!!.baseUrl)
                    onView(withText("确认")).perform(click())
                    assertEquals("success", awaitReceipt(url, "config_status", "configReceipt", davId).getString("state"))
                    assertEquals("https://dav.invalid/new/", dav.account()!!.baseUrl)
                    assertEquals("saved-dav-fixture", dav.account()!!.password)

                    val place = """[{"id":"","name":"扫码地点","zone":"Asia/Shanghai","lat":"39.92","lon":"116.41","locationId":"","city":""}]"""
                    val authId = operationId()
                    val auth = configPayload(url,
                        "qw_host=mock.qweatherapi.com&qw_auth=jwt&qw_kid=testkid&qw_iss=testissuer&qw_sub=testproject&qw_key=$pendingId&qw_api=&places=${encoded(place)}", authId)
                    assertTrue(request(url, auth).contains("pending"))
                    scenario.onActivity {
                        assertTrue(settings.config?.auth is QWeatherAuth.ApiKey)
                        assertFalse(weather.places.places.any { it.name == "扫码地点" })
                    }
                    onView(withText("确认")).perform(click())
                    assertEquals("success", awaitReceipt(url, "config_status", "configReceipt", authId).getString("state"))
                    assertEquals("success", awaitReceipt(url, "config_status", "configReceipt", saveHa).getString("state"))
                    scenario.onActivity {
                        assertTrue(settings.config?.auth is QWeatherAuth.Jwt)
                        assertNull(settings.pendingKey)
                        val places = weather.places
                        places.delete(places.places.single { it.name == "扫码地点" }.id)
                    }
                    assertEquals("saved-ha-fixture", tokens.read())
                    assertEquals("saved-dav-fixture", dav.account()!!.password)
                } finally {
                    scenario.onActivity { portal.close(); weather.close() }
                }
            }
        } finally {
            settings.clear()
            listOf("weather_service", "weather_budget", "weather_places", "weather_refresh")
                .forEach { context.deleteSharedPreferences("$namespace-$it") }
            haStore.write(savedHa)
            tokenPrefs.edit().putString("fleet", priorFleet).putString("payload", savedPayload).putString("endpoint", savedBinding).commit()
        }
    }

    @Test fun firstWeatherSetupContinuesToSearchAndFavoriteInTheSameSession() {
        val namespace = "portal-" + java.util.UUID.randomUUID()
        val isolated = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$namespace-$name", mode)
            override fun getNoBackupFilesDir() = java.io.File(context.cacheDir, namespace)
        }
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        val mockBase = server.url("/")
        val settings = QWeatherSettings(isolated, namespace)
        val clock = AtomicReference(java.time.Instant.parse("2026-11-16T00:00:00Z"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var portal: SettingsPortal
                lateinit var weather: WeatherServices
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                    val backend = model.dataSource
                    weather = WeatherServices(isolated, MainHaScheduler(), backend.ha, { "" }, { null },
                        now = clock::get, settings = settings, apiFactory = { http, clock ->
                            QWeatherApi(http, clock) { _, endpoint -> mockBase.newBuilder().addPathSegments(endpoint.path).build() }
                        }, publicLocationUrl = mockBase.newBuilder().addPathSegment("directory").build())
                    portal = SettingsPortal(activity, backend, model.webDav.settings, model.webDav,
                        localAddress = { "127.0.0.1" }, weather = weather)
                    portal.show()
                }
                try {
                    val url = qrUrl()
                    val search = "_action=search&query=${encoded("北京")}"
                    assertTrue(request(url, search).contains("请先在和风分区保存凭据"))
                    assertEquals(0, server.requestCount)
                    fun weatherPayload(action: String, weatherVersion: Int, fields: String = ""): String {
                        val revision = jsonReply(url, "_action=status").getJSONObject("calendarOperation").getInt("revision")
                        return "_action=$action&_revision=$revision&_operation=${operationId()}&weatherVersion=$weatherVersion$fields"
                    }
                    val generation = weatherPayload("generate_key", 0)
                    assertTrue(request(url, generation).contains("pending"))
                    assertNull(settings.pendingKey)
                    onView(withText("生成和风待注册密钥？")).check(matches(isDisplayed()))
                    assertTrue(request(url, generation).startsWith("HTTP/1.1 200"))
                    onView(withText("确认生成")).perform(click())
                    val pending = settings.pendingKey!!
                    val resumed = request(url, "_action=status")
                    assertTrue(resumed.contains(pending.qWeatherPemSha256) && resumed.contains("BEGIN PUBLIC KEY"))
                    assertFalse(resumed.contains(pending.encode()))
                    assertTrue(request(url, generation).startsWith("HTTP/1.1 200"))
                    assertTrue(request(url, weatherPayload("generate_key", 1)).startsWith("HTTP/1.1 422"))
                    assertEquals(pending.spkiSha256, QWeatherSettings(isolated, namespace).pendingKey!!.spkiSha256)

                    val credentials = "&qw_host=fixture.qweatherapi.com&qw_auth=jwt&qw_kid=testKid&qw_iss=testIssuer&qw_sub=testProject&qw_key=${pending.spkiSha256}&qw_api="
                    assertTrue(request(url, weatherPayload("save_weather", 1, credentials)).contains("pending"))
                    assertNull(settings.config)
                    onView(withText("保存和风天气凭据？")).check(matches(isDisplayed()))
                    assertTrue(request(url, configPayload(url, "mode=SAVER&budget=100")).startsWith("HTTP/1.1 422"))
                    server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"temperature":{"value":22.5,"unit":"°C"}}"""))
                    onView(withText("保存并测试")).perform(click())
                    var status = ""
                    val deadline = android.os.SystemClock.uptimeMillis() + 6000
                    do {
                        status = request(url, "_action=status")
                        if (status.contains("认证成功")) break
                        Thread.sleep(80)
                    } while (android.os.SystemClock.uptimeMillis() < deadline)
                    assertTrue(status.contains("认证成功") && status.contains("已可用"))
                    fun step(response: String) = org.json.JSONObject(response.substringAfter("\r\n\r\n")).getJSONObject("step")
                    assertEquals("saved_verified", step(status).getString("state"))
                    assertTrue(step(status).getBoolean("saveApplied"))
                    assertEquals(pending.spkiSha256, settings.activeKey!!.spkiSha256)
                    assertNull(settings.pendingKey)
                    val testRequest = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!
                    assertTrue(testRequest.getHeader("Authorization")!!.startsWith("Bearer "))
                    assertFalse(status.contains(testRequest.getHeader("Authorization")!!))

                    server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"code":"200","location":[{"name":"北京","adm1":"北京","id":"101010100","lat":"39.92","lon":"116.41","tz":"Asia/Shanghai"}]}"""))
                    assertTrue(request(url, search).contains("101010100"))
                    server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503))
                    assertTrue(request(url, search).contains("天气服务请求失败"))
                    server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(401))
                    assertTrue(request(url, search).contains("认证失败"))
                    assertTrue(request(url, search).contains("认证已拒绝"))
                    scenario.onActivity { assertEquals(4, weather.budget.stats().requests) }

                    val saved = settings.config!!
                    val duplicate = weatherPayload("save_weather", 2, credentials)
                    assertTrue(request(url, duplicate).contains("pending"))
                    onView(withText("仅保存")).perform(click())
                    val savedOnly = step(request(url, "_action=status"))
                    assertEquals("saved_unverified", savedOnly.getString("state"))
                    assertTrue(savedOnly.getString("message").contains("凭据未变化"))
                    assertSame(saved, settings.config)
                    assertTrue(request(url, search).contains("认证已拒绝"))
                    assertEquals(4, server.requestCount)

                    clock.updateAndGet { it.plusSeconds(11) }
                    server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(403))
                    assertTrue(request(url, weatherPayload("save_weather", 3, credentials)).contains("pending"))
                    onView(withText("保存并测试")).perform(click())
                    fun awaitStep(expected: String): org.json.JSONObject {
                        val until = android.os.SystemClock.uptimeMillis() + 6000
                        var state: org.json.JSONObject
                        do {
                            state = step(request(url, "_action=status"))
                            if (state.getString("state") == expected) return state
                            Thread.sleep(50)
                        } while (android.os.SystemClock.uptimeMillis() < until)
                        fail("Expected portal step $expected, got ${state.getString("state")}")
                        return state
                    }
                    val denied = awaitStep("saved_test_failed")
                    assertTrue(denied.getBoolean("saveApplied"))
                    assertTrue(denied.getString("message").contains("无权访问接口"))
                    assertFalse(denied.getString("message").contains("认证成功"))
                    assertSame(saved, settings.config)

                    assertTrue(request(url, weatherPayload("save_weather", 4, credentials)).contains("pending"))
                    onView(withText("保存并测试")).perform(click())
                    val blocked = awaitStep("saved_test_not_run")
                    assertTrue(blocked.getString("message").contains("10 秒"))
                    assertEquals(5, server.requestCount)

                    assertTrue(request(url, weatherPayload("generate_key", 5)).contains("pending"))
                    onView(withText("取消")).perform(click())
                    assertTrue(request(url, "_action=status").contains("已在 X08E 取消"))
                    assertEquals(pending.spkiSha256, settings.activeKey!!.spkiSha256)
                    assertNull(settings.pendingKey)
                    assertTrue(request(url, weatherPayload("generate_key", 5)).startsWith("HTTP/1.1 422"))

                    server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("China-City-List fixture\nLocation_ID,Name\n101010100,Beijing\n"))
                    val place = """[{"id":"","name":"首次设置收藏","zone":"Asia/Shanghai","lat":"","lon":"","locationId":"","city":"101010100"}]"""
                    val placeId = operationId()
                    val fields = configPayload(url, "places=${encoded(place)}", placeId)
                    assertTrue(request(url, fields).startsWith("HTTP/1.1 200"))
                    onView(withText("确认")).perform(click())
                    assertEquals("success", awaitReceipt(url, "config_status", "configReceipt", placeId).getString("state"))
                    scenario.onActivity {
                        assertEquals(listOf(WeatherSourceRef.QWeatherCity("101010100")), weather.places.places.single().sources)
                    }
                    assertTrue(request(url, "_action=status").startsWith("HTTP/1.1 200"))
                } finally {
                    scenario.onActivity { portal.close(); weather.close() }
                }
            }
        } finally {
            settings.clear()
            listOf("weather_service", "weather_budget", "weather_places", "weather_refresh")
                .forEach { context.deleteSharedPreferences("$namespace-$it") }
            server.close()
        }
    }

    @Test fun calendarPageEntryAppliesDisplayToTheOpenViewAndReopenedActivity() {
        val display = com.dormpanel.app.calendar.CalendarDisplaySettings(context)
        val modes = PreferencesScheduleModeStore(context)
        val oldDisplay = display.display()
        val oldMode = modes.read()
        val phase = InstrumentationRegistry.getArguments().getString("calendarPortalPhase")
        if (phase != null) check(context.packageName.endsWith(".pr110calendar"))
        val expected = com.dormpanel.app.calendar.CalendarDisplaySettings.Display(true, true, emptySet())
        val week = context.scheduleText("周视图", "Week view")
        val courses = context.scheduleText("叠加课表", "Show classes")
        var passed = false
        try {
            modes.write(ScheduleMode.CALENDAR)
            if (phase != "verify") assertTrue(display.save(oldDisplay.copy(week = false, courses = false)))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun openCalendar() = onView(withId(R.id.page_container)).perform(swipeLeft())
                fun assertDisplay() {
                    assertEquals(expected, display.display())
                    onView(withText(week)).check(matches(isSelected()))
                    onView(withText(courses)).check(matches(isChecked()))
                    onView(withText("扫码管理日历")).check(matches(isDisplayed()))
                }
                openCalendar()
                if (phase != "verify") {
                    onView(withText("扫码管理日历")).perform(click())
                    val url = qrUrl()
                    assertTrue(request(url).contains("\"initialTab\":\"calendar\""))
                    val response = request(url, "_action=calendar_state").substringAfter("\r\n\r\n")
                    val version = org.json.JSONObject(response).getJSONObject("calendar").getJSONObject("display").getString("version")
                    assertTrue(request(url, "_action=calendar_submit&_revision=0&_operation=${"1".repeat(32)}&kind=display&version=$version" +
                        "&week=true&courses=true&chinaHolidays=false&chineseLunar=false&birthdays=false").startsWith("HTTP/1.1 200"))
                    onView(withText("确认")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                    onView(withText("关闭扫码会话")).perform(click())
                }
                assertDisplay()
                if (phase == null) {
                    scenario.recreate()
                    if (runCatching { assertDisplay() }.isFailure) openCalendar()
                    assertDisplay()
                }
            }
            passed = true
        } finally {
            if (phase != "seed" || !passed) {
                display.save(if (phase == "verify") oldDisplay.copy(week = false, courses = false,
                    options = com.dormpanel.app.calendar.CalendarDisplaySettings.Option.entries.toSet()) else oldDisplay)
            }
            modes.write(oldMode)
        }
    }

    @Test fun calendarPortalReviewsSequentialEditsAndPreservesDamagedRecords() {
        val prefs = context.getSharedPreferences("x08e_birthdays_v1", Context.MODE_PRIVATE)
        val displayPrefs = context.getSharedPreferences("x08e_calendar_display", Context.MODE_PRIVATE)
        val previous = com.dormpanel.app.calendar.CalendarDisplaySettings(context).display()
        val damaged = java.util.UUID.randomUUID().toString()
        assertTrue(prefs.edit().putString(damaged, "{broken").commit())
        val created = mutableSetOf<String>()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var portal: SettingsPortal
                scenario.onActivity {
                    val model = ViewModelProvider(it)[DashboardViewModel::class.java]
                    portal = SettingsPortal(it, model.dataSource, model.webDav.settings, model.webDav,
                        localAddress = { "127.0.0.1" })
                    portal.showCalendar(java.time.LocalDate.of(2020, 5, 23))
                }
                val url = qrUrl()
                assertTrue(request(url).contains("\"initialTab\":\"calendar\""))
                fun form(pairs: Array<out Pair<String, Any>>) =
                    pairs.joinToString("&") { (key, value) -> "$key=${encoded(value.toString())}" }
                fun send(pairs: Array<out Pair<String, Any>>) =
                    org.json.JSONObject(request(url, form(pairs)).substringAfter("\r\n\r\n"))
                fun post(vararg pairs: Pair<String, Any>) = send(pairs)
                fun read() = post("_action" to "calendar_state")
                fun org.json.JSONObject.data() = getJSONObject("calendar")
                fun org.json.JSONObject.op() = getJSONObject("calendarOperation")
                fun org.json.JSONObject.receipt() = getJSONObject("calendarReceipt")
                fun operationId() = java.util.UUID.randomUUID().toString().replace("-", "")
                fun submission(id: String, kind: String, version: String, vararg fields: Pair<String, Any>) =
                    arrayOf("_action" to "calendar_submit", "_operation" to id, "_revision" to read().op().getInt("revision"),
                        "kind" to kind, "version" to version, *fields)
                fun submit(kind: String, version: String, vararg fields: Pair<String, Any>) =
                    send(submission(operationId(), kind, version, *fields))
                fun receipt(id: String) = post("_action" to "calendar_status", "_operation" to id).receipt()
                fun clickReview(text: String) =
                    onView(withText(text)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                val state = read().data()
                assertTrue(state.getJSONObject("lunar").getBoolean("leap"))
                assertTrue(state.getString("warning").contains("无法读取"))
                val display = state.getJSONObject("display")
                val displayFields = arrayOf("week" to !previous.week, "courses" to !previous.courses,
                    "chinaHolidays" to false, "chineseLunar" to false, "birthdays" to false)
                assertEquals("pending", submit("display", display.getString("version"), *displayFields).op().getString("state"))
                assertEquals(display.getBoolean("week"), displayPrefs.getBoolean("week", false))
                assertTrue(jsonReply(url, configPayload(url, "mode=SAVER&budget=100")).getString("message").contains("正在处理"))
                clickReview("取消")
                val cancelled = read()
                assertEquals("cancelled", cancelled.op().getString("state"))
                assertTrue(post("_action" to "calendar_submit", "_operation" to operationId(), "_revision" to 0, "kind" to "display",
                    "version" to display.getString("version"), *displayFields).getString("message").contains("已变化"))
                submit("display", display.getString("version"), *displayFields)
                clickReview("确认")
                val saved = read()
                assertEquals("success", saved.op().getString("state"))
                for ((key, value) in displayFields) assertEquals(value, saved.data().getJSONObject("display").getBoolean(key))
                val name = "扫码验收 <生日>"
                val notes = "第一行\n第二行\t带制表"
                fun birthday(id: String, year: Int, lunar: Boolean, memo: String) = arrayOf(
                    "birthday_id" to id, "birthday_name" to name, "birthday_calendar" to if (lunar) "LUNAR" else "GREGORIAN",
                    "birthday_month" to if (lunar) 4 else 2, "birthday_day" to if (lunar) 1 else 29,
                    "birthday_year" to year, "birthday_leap" to lunar, "birthday_notes" to memo)
                assertEquals("birthday_year", submit("birthday_save", "", *birthday("", 2021, true, notes)).getString("field"))
                val fields = birthday("", 2020, true, notes)
                val missing = operationId()
                val undelivered = submission(missing, "birthday_save", "", *fields)
                assertEquals("missing", receipt(missing).getString("state"))
                assertTrue(send(undelivered).getString("message").contains("已结束"))

                val cancelledId = operationId()
                val cancelledBirth = submission(cancelledId, "birthday_save", "", *fields)
                assertEquals("pending", send(cancelledBirth).receipt().getString("state"))
                clickReview("取消")
                assertEquals("cancelled", send(cancelledBirth).receipt().getString("state"))

                val acceptedId = operationId()
                val lostReply = submission(acceptedId, "birthday_save", "", *fields)
                request(url, form(lostReply), discardReply = true)
                val deadline = android.os.SystemClock.elapsedRealtime() + 5000
                var pendingBirth = false
                while (!pendingBirth && android.os.SystemClock.elapsedRealtime() < deadline) {
                    val op = runCatching { post("_action" to "status").op() }.getOrNull()
                    pendingBirth = op?.optString("id") == acceptedId && op.optString("state") == "pending"
                    if (!pendingBirth) android.os.SystemClock.sleep(25)
                }
                assertTrue("The device must stage the request even after the response is discarded", pendingBirth)
                clickReview("确认")
                assertEquals("success", receipt(acceptedId).getString("state"))
                assertEquals("success", send(lostReply).receipt().getString("state"))
                fun records(): List<org.json.JSONObject> {
                    val rows = read().data().getJSONArray("birthdays")
                    return (0 until rows.length()).map(rows::getJSONObject).filter { it.getString("name") == name }
                }
                fun record() = records().single()
                val added = record()
                val id = added.getString("id")
                created += id

                val independent = operationId()
                send(submission(independent, "birthday_save", "", *fields))
                clickReview("确认")
                assertEquals("success", receipt(independent).getString("state"))
                val second = records().single { it.getString("id") != id }
                val secondId = second.getString("id")
                created += secondId
                assertEquals(2, records().size)
                assertEquals("success", receipt(acceptedId).getString("state"))
                submit("birthday_delete", second.getString("version"), "birthday_id" to secondId)
                clickReview("确认")
                assertEquals(id, record().getString("id"))

                val failed = operationId()
                val update = submission(failed, "birthday_save", added.getString("version"),
                    *birthday(id, 2000, false, notes + "\n追加"))
                send(update)
                scenario.onActivity {
                    val store = com.dormpanel.app.calendar.BirthdayStore(it)
                    val old = store.load().records.single { row -> row.id == id }
                    assertTrue(store.save(old.copy(name = "设备端修改")))
                }
                clickReview("确认")
                assertEquals("failed", receipt(failed).getString("state"))
                assertEquals("failed", send(update).receipt().getString("state"))
                scenario.onActivity {
                    val store = com.dormpanel.app.calendar.BirthdayStore(it)
                    val old = store.load().records.single { row -> row.id == id }
                    assertEquals("设备端修改", old.name)
                    assertTrue(store.save(old.copy(name = name)))
                }
                assertEquals(notes, added.getString("notes"))
                assertTrue(added.getBoolean("leap"))
                submit("birthday_save", added.getString("version"), *birthday(id, 2000, false, notes + "\n追加"))
                clickReview("确认")
                val edited = record()
                assertEquals(id, edited.getString("id"))
                assertEquals("GREGORIAN", edited.getString("calendar"))
                assertEquals(notes + "\n追加", edited.getString("notes"))
                assertTrue(submit("birthday_delete", added.getString("version"), "birthday_id" to id)
                    .getString("message").contains("已变化"))
                submit("birthday_delete", edited.getString("version"), "birthday_id" to id)
                clickReview("确认")
                assertFalse(prefs.contains(id))
                assertEquals("{broken", prefs.getString(damaged, null))
                val latest = read().data().getJSONObject("display")
                val pending = arrayOf("week" to latest.getBoolean("week"), "courses" to latest.getBoolean("courses"),
                    "chinaHolidays" to true, "chineseLunar" to true, "birthdays" to true)
                assertEquals("pending", submit("display", latest.getString("version"), *pending).op().getString("state"))
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                assertTrue(runCatching { request(url, "_action=calendar_state") }.isFailure)
                assertFalse(displayPrefs.getBoolean("birthdays", true))
            }
        } finally {
            val cleanup = prefs.edit().remove(damaged)
            created.forEach(cleanup::remove)
            cleanup.commit()
            com.dormpanel.app.calendar.CalendarDisplaySettings(context).save(previous)
        }
    }

    @Test fun calendarPortalManagesWebcalWithReviewedPreviewAndKeepsFailedCache() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        val day = java.time.LocalDate.now()
        val date = day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
        val token = "private-webcal-test-token"
        val original = server.url("/first.ics?access=$token").toString()
        val replacement = server.url("/second.ics?access=$token").toString()
        fun feed(name: String) = okhttp3.mockwebserver.MockResponse().setBody(
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nX-WR-CALNAME:$name\r\nBEGIN:VEVENT\r\nUID:fixture\r\n" +
                "DTSTART;VALUE=DATE:$date\r\nSUMMARY:Fixture meeting\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        )
        val suffix = java.util.UUID.randomUUID().toString()
        com.dormpanel.app.calendar.ImportedCalendars.overrideFactory = {
            com.dormpanel.app.calendar.ImportedCalendars(
                androidx.room.Room.inMemoryDatabaseBuilder(it, com.dormpanel.app.calendar.ImportedCalendarDatabase::class.java).build(),
                it.applicationContext,
                androidx.room.Room.inMemoryDatabaseBuilder(it, com.dormpanel.app.calendar.WebcalDatabase::class.java).build(),
            )
        }
        try {
            withSourcePortal { scenario, portal ->
                fun webcal() = portal.read().getJSONObject("webcal")
                fun row() = webcal().getJSONArray("sources").getJSONObject(0)
                fun link(url: String, target: org.json.JSONObject? = null) = portal.submit("webcal_link",
                    target ?: webcal(), "webcal_id" to target?.getString("id").orEmpty(), "webcal_url" to url)
                portal.await { !webcal().getBoolean("busy") }
                assertTrue(link("file:///test.ics").getString("message").contains("链接"))
                server.enqueue(feed("<img src=x> $token"))
                val submitted = link(original)
                val id = portal.id(submitted)
                assertEquals("pending", submitted.getJSONObject("calendarReceipt").getString("state"))
                onView(withText(org.hamcrest.Matchers.containsString("HTTP 明文连接"))).check(matches(isDisplayed()))
                assertEquals(0, server.requestCount)
                portal.click("确认")
                val preview = portal.untilReceipt(id) { it.optJSONObject("webcalPreview") != null }
                assertFalse(preview.toString().contains(token))
                assertTrue(preview.getJSONObject("webcalPreview").getString("name").contains("<img src=x>"))
                assertTrue(preview.getJSONObject("webcalPreview").getString("summary").contains("1 个事件"))
                assertEquals(0, webcal().getJSONArray("sources").length())
                portal.click("确认保存")
                portal.expect(id, "success")
                val added = row()
                val sourceId = added.getString("id")
                assertFalse(webcal().toString().contains(token))
                assertFalse(webcal().toString().contains(original))
                val modify = portal.submit("webcal_configure", added, "webcal_id" to sourceId,
                    "webcal_name" to "会议 $suffix", "webcal_color" to 0xff397d4b.toInt(), "webcal_visible" to true,
                    "webcal_automatic" to false, "webcal_minutes" to 30)
                portal.click("确认")
                portal.expect(portal.id(modify), "success")
                val configured = row()
                assertEquals("会议 $suffix", configured.getString("name"))
                assertFalse(configured.getBoolean("automatic"))
                val duplicate = link(original)
                portal.click("确认")
                assertTrue(portal.expect(portal.id(duplicate), "failed").contains("已保存"))
                assertEquals(1, server.requestCount)
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(404))
                val failedReplacement = link(replacement, configured)
                portal.click("确认")
                portal.expect(portal.id(failedReplacement), "failed")
                assertEquals(configured.getLong("successAt"), row().getLong("successAt"))
                server.enqueue(feed("Replacement"))
                val replaced = link(replacement, row())
                portal.click("确认")
                portal.untilReceipt(portal.id(replaced)) { it.optJSONObject("webcalPreview") != null }
                portal.click("确认保存")
                portal.expect(portal.id(replaced), "success")
                assertEquals(sourceId, row().getString("id"))
                assertEquals(configured.getString("name"), row().getString("name"))
                val exportSource = portal.read().getJSONObject("ics").getJSONArray("exportOptions")
                assertTrue((0 until exportSource.length()).map { exportSource.getJSONObject(it) }.any {
                    it.getString("id") == sourceId && it.getString("name").endsWith("网络订阅")
                })
                server.enqueue(feed("Refresh OK"))
                val refreshed = portal.submit("webcal_refresh", row(), "webcal_id" to sourceId)
                portal.click("确认")
                portal.expect(portal.id(refreshed), "success")
                val goodCheck = row().getLong("successAt")
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                val limited = portal.submit("webcal_refresh", row(), "webcal_id" to sourceId)
                portal.click("确认")
                assertTrue(portal.expect(portal.id(limited), "failed").contains("429"))
                assertEquals(goodCheck, row().getLong("successAt"))
                assertTrue(row().getLong("remaining") > 0)
                val rejected = portal.submit("webcal_refresh", row(), "webcal_id" to sourceId)
                portal.click("确认")
                assertTrue(portal.expect(portal.id(rejected), "failed").contains("冷却"))
                val pendingDelete = portal.submit("webcal_delete", row(), "webcal_id" to sourceId)
                scenario.onActivity {
                    val imported = ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars
                    imported.subscriptions!!.configure(imported.sources.single(), "设备端新名称", 7, true, false, 30) {}
                }
                portal.await { row().getString("name") == "设备端新名称" }
                portal.click("确认")
                assertTrue(portal.expect(portal.id(pendingDelete), "failed").contains("已变化"))
                val deleted = portal.submit("webcal_delete", row(), "webcal_id" to sourceId)
                portal.click("确认")
                portal.expect(portal.id(deleted), "success")
                assertEquals(0, webcal().getJSONArray("sources").length())

                server.enqueue(feed("Cancelled"))
                val cancelled = link(original)
                portal.click("确认")
                portal.untilReceipt(portal.id(cancelled)) { it.optJSONObject("webcalPreview") != null }
                portal.click("取消")
                portal.expect(portal.id(cancelled), "cancelled")
                assertEquals(0, webcal().getJSONArray("sources").length())

                server.enqueue(feed("Session closed before save"))
                val closed = link(original)
                portal.click("确认")
                portal.untilReceipt(portal.id(closed)) { it.optJSONObject("webcalPreview") != null }
                assertTrue(portal.closeSession().contains("已关闭扫码会话"))
                assertTrue(runCatching { webcal() }.isFailure)
                scenario.onActivity {
                    assertTrue(ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars.sources.isEmpty())
                }
            }
        } finally {
            com.dormpanel.app.calendar.ImportedCalendars.overrideFactory = null
            server.shutdown()
        }
    }

    @Test fun calendarPortalIcloudUsesHttpsAndPreservesAccountAndPendingWrites() {
        val day = java.time.LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        val namespace = "test-portal-caldav-${java.util.UUID.randomUUID()}"
        val store = com.dormpanel.app.icloud.CloudCalendarStore(context, namespace)
        val fixture = com.dormpanel.app.icloud.CloudCalendarAndroidTest.Fixture(day, zone)
        val secret = "test-app-password"
        com.dormpanel.app.icloud.CloudCalendarService.overrideFactory = {
            com.dormpanel.app.icloud.CloudCalendarService(it, fixture::open, { fixture.online }, store)
        }
        try {
            withSourcePortal { scenario, portal ->
                fun cloud() = portal.read().getJSONObject("icloud")
                fun connect(email: String) = portal.submit("icloud_connect", cloud(),
                    "icloud_email" to email, "icloud_password" to secret)
                fun perform(kind: String, vararg fields: Pair<String, Any>) =
                    portal.submit(kind, cloud(), *fields).also { portal.click("确认") }.let { portal.id(it) }
                portal.await { !cloud().getBoolean("busy") }
                val submitted = connect("first@example.invalid")
                assertFalse(submitted.toString().contains(secret))
                portal.click("确认")
                portal.expect(portal.id(submitted), "success")
                val account = store.settings().account
                assertEquals("f***@example.invalid", cloud().getString("account"))
                assertFalse(cloud().toString().contains("first@example.invalid"))
                assertEquals(2, cloud().getJSONArray("calendars").length())
                assertFalse(cloud().toString().contains(secret))
                assertEquals(2, cloud().getJSONArray("selected").length())
                portal.expect(perform("icloud_selection", "icloud_selected" to ""), "success")
                assertTrue(store.settings().selected.isEmpty())
                val primary = cloud().getJSONArray("calendars").getJSONObject(0).getString("id")
                portal.expect(perform("icloud_selection", "icloud_selected" to primary), "success")
                portal.expect(perform("icloud_interval", "icloud_minutes" to 15), "success")
                assertEquals(15, store.settings().refreshMinutes)
                portal.expect(perform("icloud_refresh"), "success")
                assertTrue(cloud().getInt("cachedWindows") > 0)
                fixture.code = 401
                val rejected = connect("other@example.invalid")
                portal.click("确认")
                assertTrue(portal.expect(portal.id(rejected), "failed").contains("认证失败"))
                assertEquals(account, store.settings().account)
                assertEquals("f***@example.invalid", cloud().getString("account"))
                assertEquals(setOf(primary), store.settings().selected)
                assertTrue(cloud().getInt("cachedWindows") > 0)
                fixture.code = 0
                portal.expect(perform("icloud_clear"), "success")

                fixture.online = false
                // Mark the native service offline while the HTTPS fixture is unavailable.
                scenario.onActivity {
                    val cloud = ViewModelProvider(it)[DashboardViewModel::class.java].cloudCalendar
                    cloud.stop()
                    cloud.start()
                    val target = cloud.calendars.first { calendar -> calendar.privileges.bind }
                    cloud.saveCreate(java.util.UUID.randomUUID(), account, target,
                        com.dormpanel.app.icloud.CloudEventDraft("Pending fixture", "", "",
                            day.atTime(10, 0), day.atTime(11, 0), false, zone)) {}
                }
                portal.await { cloud().getBoolean("pending") }
                val writeIds = store.writes().map { it.id }
                fixture.online = true
                val switched = connect("other@example.invalid")
                onView(withText(org.hamcrest.Matchers.containsString("待写记录保留在本机"))).check(matches(isDisplayed()))
                portal.click("确认")
                portal.expect(portal.id(switched), "success")
                assertNotEquals(account, store.settings().account)
                assertEquals("o***@example.invalid", cloud().getString("account"))
                assertFalse(cloud().toString().contains("other@example.invalid"))
                assertEquals(writeIds, store.writes().map { it.id })
                assertTrue(cloud().getBoolean("retained"))
                portal.expect(perform("icloud_disconnect"), "success")
                assertFalse(cloud().getBoolean("connected"))
                assertTrue(cloud().isNull("account"))
                assertNull(store.login(store.settings()))
                assertEquals(writeIds, store.writes().map { it.id })
            }
        } finally {
            com.dormpanel.app.icloud.CloudCalendarService.overrideFactory = null
            fixture.close()
            store.disconnect()
        }
    }

    @Test fun calendarPortalImportsManagesAndDownloadsIcs() {
        val database = "portal-ics-${java.util.UUID.randomUUID()}.db"
        ImportedCalendars.overrideFactory = { ImportedCalendars(ImportedCalendarDatabase.open(it, database)) }
        val original = buildString {
            append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//DormPanel//Fixture//EN\r\nX-WR-CALNAME:Fixture\r\n")
            repeat(160) { index ->
                append("BEGIN:VEVENT\r\nUID:fixture-$index\r\nDTSTAMP:20260101T000000Z\r\n" +
                    "DTSTART;VALUE=DATE:20261130\r\nSUMMARY:Private fixture event $index\r\n" +
                    "DESCRIPTION:Fixture description for testing the file transport.\r\n")
                if (index == 0) append("RRULE:FREQ=DAILY;COUNT=2\r\n")
                append("END:VEVENT\r\n")
            }
            append("END:VCALENDAR\r\n")
        }.toByteArray()
        assertTrue(original.size > 16 * 1024)
        val replacement = original.decodeToString().replace("Private fixture event", "Replaced fixture event").toByteArray()
        lateinit var sourceId: String
        try {
            withSourcePortal { scenario, portal ->
                fun state() = portal.read().getJSONObject("ics")
                fun count() = state().getJSONArray("sources").length()
                fun row() = state().getJSONArray("sources").getJSONObject(0)
                fun upload(bytes: ByteArray, filename: String, target: org.json.JSONObject? = null): String {
                    val uploadId = portal.upload(bytes)
                    return portal.id(portal.submit("ics_import", target ?: state(),
                        "ics_id" to target?.getString("id").orEmpty(), "ics_file" to filename, "upload_id" to uploadId))
                }
                portal.await { !state().getBoolean("loading") }
                val cancelled = upload(original, "cancelled.ics")
                portal.expect(cancelled, "pending")
                assertEquals(0, count())
                portal.click("取消")
                portal.expect(cancelled, "cancelled")
                assertEquals(0, count())

                val added = upload(original, "first.ics")
                portal.expect(added, "pending")
                onView(withText(org.hamcrest.Matchers.containsString("160 个事件"))).check(matches(isDisplayed()))
                portal.click("确认")
                portal.expect(added, "success")
                sourceId = row().getString("id")
                assertFalse(state().toString().contains("Private fixture event"))
                val duplicate = upload(original, "duplicate.ics")
                portal.expect(duplicate, "pending")
                portal.click("确认")
                assertTrue(portal.expect(duplicate, "success").contains("相同文件"))
                assertEquals(1, count())
                val damaged = upload("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n".toByteArray(), "bad.ics", row())
                portal.expect(damaged, "failed")
                assertEquals("first.ics", row().getString("filename"))

                val edit = portal.submit("ics_configure", row(), "ics_id" to sourceId, "ics_name" to "门户测试",
                    "ics_color" to "#409060", "ics_visible" to false)
                portal.expect(portal.id(edit), "pending")
                portal.click("确认")
                portal.expect(portal.id(edit), "success")
                val replace = upload(replacement, "replacement.ics", row())
                portal.expect(replace, "pending")
                scenario.onActivity {
                    val imported = ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars
                    val current = imported.sources.single()
                    imported.configure(current, "设备改名", current.color, current.visible) {}
                }
                // Confirm while the portal is holding the old preview.
                portal.click("确认")
                assertTrue(portal.expect(replace, "failed").contains("已变化"))
                assertEquals("first.ics", row().getString("filename"))
                val retry = upload(replacement, "replacement.ics", row())
                portal.expect(retry, "pending")
                portal.click("确认")
                portal.expect(retry, "success")
                assertEquals(sourceId, row().getString("id"))
                assertEquals("设备改名", row().getString("name"))
                assertEquals(0xff409060.toInt(), row().getInt("color"))
                assertFalse(row().getBoolean("visible"))

                val exportVersion = org.json.JSONObject().put("version", state().getString("exportVersion"))
                val export = portal.id(portal.submit("ics_export", exportVersion,
                    "ics_first" to "2026-11-30", "ics_last" to "2026-12-01", "ics_selected" to sourceId))
                portal.expect(export, "pending")
                assertTrue(portal.download(export).startsWith("HTTP/1.1 404"))
                assertTrue(state().isNull("download"))
                portal.click("确认")
                portal.expect(export, "success")
                val downloaded = portal.download(export)
                assertTrue(downloaded.contains("Content-Disposition: attachment; filename=\"DormPanel-2026-11-30-2026-12-01.ics\""))
                assertEquals(downloaded, portal.download(export))
                val body = downloaded.substringAfter("\r\n\r\n")
                val independent = biweekly.Biweekly.parse(body).all().single()
                assertEquals(161, independent.events.size)
                assertEquals(161, independent.events.map { it.uid.value }.toSet().size)
                val zone = java.time.ZoneOffset.UTC
                val parsed = CalendarFile.read(body.toByteArray(), zone)
                assertEquals(161, parsed.calendar.uniqueEvents)

                val abandoned = upload(original, "abandoned.ics", row())
                portal.expect(abandoned, "pending")
                portal.closeSession()
                assertTrue(runCatching { portal.download(export) }.isFailure)
            }
            withSourcePortal { scenario, portal ->
                fun files() = portal.read().getJSONObject("ics")
                portal.await { !files().getBoolean("loading") }
                val restored = files().getJSONArray("sources").getJSONObject(0)
                assertEquals("replacement.ics", restored.getString("filename"))
                assertEquals("设备改名", restored.getString("name"))
                assertEquals(0xff409060.toInt(), restored.getInt("color"))
                assertFalse(restored.getBoolean("visible"))
                assertTrue(files().isNull("download"))
                val configure = portal.id(portal.submit("ics_configure", restored, "ics_id" to sourceId,
                    "ics_name" to "确认后关闭", "ics_color" to "#409060", "ics_visible" to false))
                portal.expect(configure, "pending")
                val unblock = java.util.concurrent.CountDownLatch(1)
                val committed = java.util.concurrent.CountDownLatch(1)
                lateinit var imported: ImportedCalendars
                scenario.onActivity {
                    imported = ViewModelProvider(it)[DashboardViewModel::class.java].importedCalendars
                    imported.run({ check(unblock.await(10, java.util.concurrent.TimeUnit.SECONDS)) }) {}
                }
                try {
                    portal.click("确认")
                    portal.expect(configure, "running")
                    portal.closeSession()
                    scenario.onActivity { imported.run({ Unit }) { committed.countDown() } }
                } finally { unblock.countDown() }
                assertTrue(committed.await(10, java.util.concurrent.TimeUnit.SECONDS))
                scenario.onActivity { assertEquals("确认后关闭", imported.sources.single().name) }
            }
            withSourcePortal { _, portal ->
                fun files() = portal.read().getJSONObject("ics")
                portal.await { !files().getBoolean("loading") }
                val restored = files().getJSONArray("sources").getJSONObject(0)
                assertEquals("确认后关闭", restored.getString("name"))
                val delete = portal.id(portal.submit("ics_delete", restored, "ics_id" to sourceId))
                portal.expect(delete, "pending")
                portal.click("确认")
                portal.expect(delete, "success")
                assertEquals(0, files().getJSONArray("sources").length())
            }
        } finally {
            ImportedCalendars.overrideFactory = null
            context.deleteDatabase(database)
        }
    }


    @Test fun layoutPortalRequiresReviewAndReportsSanitizedState() {
        val savedHa = HaSettingsStore(context).read()
        val tokenPrefs = context.getSharedPreferences("ha_credentials", android.content.Context.MODE_PRIVATE)
        val priorFleet = tokenPrefs.getString("fleet", null)
        tokenPrefs.edit().remove("fleet").commit()
        val savedToken = tokenPrefs.getString("payload", null)
        val savedEndpoint = tokenPrefs.getString("endpoint", null)
        try {
            checkLayoutPortal()
        } finally {
            HaSettingsStore(context).write(savedHa)
            tokenPrefs.edit().putString("fleet", priorFleet).putString("payload", savedToken).putString("endpoint", savedEndpoint).commit()
        }
    }

    private fun checkLayoutPortal() {
        withSourcePortal { scenario, portal ->
            lateinit var model: DashboardViewModel
            portal.await {
                var ready = false
                scenario.onActivity {
                    model = ViewModelProvider(it)[DashboardViewModel::class.java]
                    ready = runCatching { model.layoutBackup.export() }.isSuccess
                }
                ready
            }
            val id = portal.operationId()
            assertTrue(portal.layoutDownload(id).startsWith("HTTP/1.1 404"))
            val revision = portal.layoutRevision()
            assertEquals("pending", portal.layoutSubmit("export", id, revision).getString("state"))
            assertTrue(portal.layoutDownload(id).startsWith("HTTP/1.1 404"))
            portal.click("确认")
            assertEquals("success", portal.layoutReceipt(id).getString("state"))
            val response = portal.layoutDownload(id)
            assertTrue(response.contains("Content-Type: application/json"))
            val exported = response.substringAfter("\r\n\r\n").toByteArray()
            assertTrue(portal.layoutDownload(id).startsWith("HTTP/1.1 404"))
            val original = com.dormpanel.app.dashboard.DashboardBackup.decode(exported, model.registry).cards
            val replacement = original.first().copy(row = 1)
            val bytes = com.dormpanel.app.dashboard.DashboardBackup.encode(listOf(replacement))

            val cancelled = portal.upload(bytes, layout = true)
            assertEquals("pending", portal.layoutSubmit("restore", cancelled).getString("state"))
            portal.click("取消")
            assertEquals("cancelled", portal.layoutReceipt(cancelled).getString("state"))
            assertTrue(portal.diagnosticReport().contains("恢复已取消"))
            scenario.onActivity { assertEquals(original, model.stateHolder.state.cards) }

            val failing = portal.upload(bytes, layout = true)
            assertEquals("pending", portal.layoutSubmit("restore", failing).getString("state"))
            scenario.onActivity { isolation.failNextRestore = java.io.IOException("https://test.invalid/secret-path") }
            portal.click("确认")
            portal.await { portal.layoutReceipt(failing).getString("state") == "failed" }
            val failedReport = portal.diagnosticReport()
            assertTrue(failedReport.contains("桌面布局恢复 · 故障"))
            assertTrue(failedReport.contains("恢复事务写入失败"))
            assertFalse(failedReport.contains("secret-path"))
            scenario.onActivity {
                assertEquals(failedReport, model.diagnostics.snapshot(portalActive = true).report())
                assertTrue(model.diagnostics.report(false).contains("桌面布局恢复 · 故障"))
                assertTrue(failedReport.contains("提醒设置与应用内提示"))
                assertTrue(failedReport.contains("X08E 的系统通知可能不显示"))
                assertEquals(original, model.stateHolder.state.cards)
            }

            val restore = portal.upload(bytes, layout = true)
            val restoreRevision = portal.layoutRevision()
            assertEquals("pending", portal.layoutSubmit("restore", restore, restoreRevision).getString("state"))
            scenario.onActivity { assertEquals(original, model.stateHolder.state.cards) }
            portal.click("确认")
            portal.await { portal.layoutReceipt(restore).getString("state") == "success" }
            assertEquals("success", portal.layoutSubmit("restore", restore, restoreRevision).getString("state"))
            scenario.onActivity {
                assertEquals(listOf(replacement), model.stateHolder.state.cards)
                model.webDav.settings.saveAccount(WebDavAccount("https://fixture-dav.invalid/", "fixture-user", "fixture-dav-password"))
                model.dataSource.save(HaConnectionSettings(baseUrl = "https://fixture-ha.invalid"), "fixture-ha-token")
            }
            val report = portal.diagnosticReport()
            assertTrue(report.contains("DormPanel 脱敏诊断报告"))
            assertTrue(report.contains("扫码会话进行中"))
            assertTrue(report.contains("共享课表同步"))
            assertTrue(report.contains("最近一次桌面布局恢复成功"))
            for (secret in listOf("fixture-dav.invalid", "fixture-user", "fixture-dav-password", "fixture-ha-token", "fixture-ha.invalid")) {
                assertFalse(report.contains(secret))
            }
            val pending = portal.upload(exported, layout = true)
            assertEquals("pending", portal.layoutSubmit("restore", pending).getString("state"))
            portal.closeSession()
            scenario.onActivity { assertEquals(listOf(replacement), model.stateHolder.state.cards) }
        }
    }

    @Test fun corruptProductivityBindingBlocksEntireExportAtBothEntryPoints() {
        org.junit.Assume.assumeTrue("test requires an isolated applicationId", context.packageName.endsWith(".testbed"))
        val file = context.getFileStreamPath("dashboard-productivity-bindings")
        val original = if (file.exists()) file.readBytes() else null
        try {
            withSourcePortal { scenario, portal ->
                lateinit var model: DashboardViewModel
                portal.await {
                    var ready = false
                    scenario.onActivity {
                        model = ViewModelProvider(it)[DashboardViewModel::class.java]
                        ready = runCatching { model.layoutBackup.export() }.isSuccess
                    }
                    ready
                }
                lateinit var memoId: String
                scenario.onActivity {
                    model.stateHolder.state.cards.forEach { model.stateHolder.delete(it.id) }
                    listOf("todo", "memo").forEach { kind ->
                        model.stateHolder.add(model.catalog.candidates.first { it.providerType == kind })
                    }
                    memoId = model.stateHolder.state.cards.last().id
                    model.productivityBindings.set(memoId, "local")
                    assertEquals("local", model.productivityBindings.get(memoId))
                }
                portal.await {
                    var ready = false
                    scenario.onActivity { ready = runCatching { model.layoutBackup.export() }.isSuccess }
                    ready
                }
                val invalid = listOf("", "private-fixture", org.json.JSONObject.NULL, 123)
                    .map { org.json.JSONObject().put(memoId, it).toString() } + "{} unexpected-trailer"
                for ((index, malformed) in invalid.withIndex()) {
                    file.writeText(malformed)
                    scenario.onActivity {
                        val failure = runCatching { model.layoutBackup.export() }.exceptionOrNull()
                        val card = if (index == invalid.lastIndex) "Todo" else "备忘"
                        assertEquals("$card 卡片的来源配置无法读取或格式无效，请检查卡片绑定后重新导出。", failure?.message)
                    }
                }
                file.writeText(org.json.JSONObject().put(memoId, "private-fixture").toString())
                val id = portal.operationId()
                assertEquals("pending", portal.layoutSubmit("export", id).getString("state"))
                portal.click("确认")
                val receipt = portal.layoutReceipt(id)
                assertEquals("failed", receipt.getString("state"))
                assertTrue(receipt.getString("message").contains("请检查卡片绑定后重新导出"))
                assertTrue(portal.layoutDownload(id).startsWith("HTTP/1.1 404"))

                assertTrue(file.delete())
                assertTrue(file.mkdir())
                var created = false
                scenario.onActivity { activity ->
                    val backup = model.layoutBackup
                    val failure = runCatching { backup.export() }.exceptionOrNull()
                    assertTrue(failure?.message.orEmpty().contains("Todo 卡片的来源配置无法读取或格式无效"))
                    com.dormpanel.app.dashboard.DashboardBackupUi(activity, backup, {}, { created = true }).show()
                }
                portal.click("导出备份")
                scenario.onActivity {
                    assertFalse(created)
                    assertNull(model.layoutBackup.pendingExport)
                }
            }
        } finally {
            if (file.isDirectory) check(file.delete())
            if (original == null) file.delete() else file.writeBytes(original)
        }
    }

    @Test fun controlCenterOpensLayoutAndDiagnosticDialogsOnDevice() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                ViewModelProvider(it)[DashboardViewModel::class.java].appearance.setTheme(com.dormpanel.app.appearance.ThemeMode.DARK)
            }
            onView(withId(R.id.page_container)).perform(swipeDown())
            onView(withText("桌面备份与恢复")).check(matches(isDisplayed())).perform(click())
            onView(withText("选择备份文件")).check(matches(isDisplayed()))
            onView(withText("导出备份")).check(matches(isDisplayed()))
            onView(withText("关闭")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
            onView(withText("设备诊断")).check(matches(isDisplayed())).perform(click())
            onView(withText("设备状态与故障诊断")).check(matches(isDisplayed()))
            if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
                val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                java.io.File(context.cacheDir, "device-diagnostics.png").outputStream().use {
                    screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                screenshot.recycle()
            }
            onView(withText(org.hamcrest.Matchers.startsWith("X08E 提醒 ·"))).check(matches(isDisplayed())).perform(click())
            onView(withText(org.hamcrest.Matchers.startsWith("提醒记录 ·"))).check(matches(isDisplayed()))
            onView(withText("提醒设置")).check(matches(isDisplayed()))
            onView(withText("返回")).perform(click())
            onView(withText("刷新")).perform(click())
            onView(withText("复制脱敏报告")).perform(click())
            onView(withText("关闭")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
        }
    }

    @Test fun localBackupWritesFileAndRestoresOnlyAfterConfirmation() {
        val file = java.io.File.createTempFile("dashboard-backup-", ".json", context.cacheDir)
        val uri = android.net.Uri.fromFile(file)
        val expected = AtomicReference<com.dormpanel.app.dashboard.model.PlacedCard>()
        fun awaitPreview() {
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            while (true) {
                try {
                    onView(withText("确认替换桌面布局")).check(matches(isDisplayed()))
                    return
                } catch (missing: androidx.test.espresso.NoMatchingViewException) {
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) throw missing
                    android.os.SystemClock.sleep(50)
                }
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var ui: com.dormpanel.app.dashboard.DashboardBackupUi
                lateinit var model: DashboardViewModel
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (expected.get() == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { activity ->
                        model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                        runCatching { model.layoutBackup.export() }.onSuccess { bytes ->
                            expected.set(model.stateHolder.state.cards.first())
                            ui = com.dormpanel.app.dashboard.DashboardBackupUi(activity, model.layoutBackup, {}, {})
                            model.layoutBackup.pendingExport = bytes
                            ui.save(uri)
                        }
                    }
                    android.os.SystemClock.sleep(50)
                }
                assertNotNull(expected.get())
                while (file.length() == 0L && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(50)
                val backup = file.readBytes()
                val layout = model.layoutBackup.decode(backup)
                assertTrue(layout.cards.contains(expected.get()))

                scenario.onActivity {
                    model.stateHolder.delete(expected.get().id)
                }
                val saveDeadline = android.os.SystemClock.elapsedRealtime() + 10_000
                var persisted = false
                while (!persisted && android.os.SystemClock.elapsedRealtime() < saveDeadline) {
                    scenario.onActivity { persisted = runCatching { model.layoutBackup.export() }.isSuccess }
                    if (!persisted) android.os.SystemClock.sleep(50)
                }
                assertTrue(persisted)
                scenario.onActivity { ui.selected(uri) }
                awaitPreview()
                onView(withText("取消")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                scenario.onActivity {
                    assertFalse(model.stateHolder.state.cards.any { it.id == expected.get().id })
                    ui.selected(uri)
                }
                awaitPreview()
                onView(withText("确认恢复")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                val restoreDeadline = android.os.SystemClock.elapsedRealtime() + 10_000
                var restored = false
                while (!restored && android.os.SystemClock.elapsedRealtime() < restoreDeadline) {
                    scenario.onActivity { restored = model.stateHolder.state.cards == layout.cards }
                    if (!restored) android.os.SystemClock.sleep(50)
                }
                assertTrue(restored)
            }
        } finally { file.delete() }
    }

    private fun withSourcePortal(test: (ActivityScenario<MainActivity>, SourcePortal) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: SettingsPortal
            scenario.onActivity {
                val model = ViewModelProvider(it)[DashboardViewModel::class.java]
                portal = SettingsPortal(it, model.dataSource, model.webDav.settings, model.webDav,
                    localAddress = { "127.0.0.1" }, cloudCalendar = model.cloudCalendar, importedCalendars = model.importedCalendars,
                    localCalendar = model.schedule, backup = model.layoutBackup, diagnostics = model.diagnostics::report)
                portal.showCalendar(java.time.LocalDate.now())
            }
            try { test(scenario, SourcePortal(qrUrl())) }
            finally { scenario.onActivity { portal.close() } }
        }
    }

    private inner class SourcePortal(private val url: String) {
        private fun post(vararg fields: Pair<String, Any>): org.json.JSONObject {
            val form = fields.joinToString("&") { (key, value) -> "$key=${encoded(value.toString())}" }
            val raw = request(url, form)
            return org.json.JSONObject(raw.substringAfter("\r\n\r\n"))
        }

        fun read() = post("_action" to "calendar_state").getJSONObject("calendar")
        fun download(id: String) = request(url + "ics-download/$id")
        fun operationId() = java.util.UUID.randomUUID().toString().replace("-", "")
        fun layoutRevision() = post("_action" to "layout_state").getJSONObject("operation").getInt("revision")
        fun layoutSubmit(kind: String, id: String, revision: Int = layoutRevision()) =
            post("_action" to "layout_submit", "_operation" to id, "_revision" to revision, "kind" to kind).getJSONObject("receipt")
        fun layoutReceipt(id: String) = post("_action" to "layout_status", "_operation" to id).getJSONObject("receipt")
        fun layoutDownload(id: String) = request(url + "layout-download/$id")
        fun diagnosticReport() = post("_action" to "diagnostics").getString("report")

        fun upload(bytes: ByteArray, layout: Boolean = false, route: String = if (layout) "layout" else "ics"): String {
            val id = operationId()
            val uri = URI(url + "$route-upload/" + id)
            val mime = if (route == "layout" || route == "config") "application/json" else "application/octet-stream"
            val crc = java.util.zip.CRC32().apply { update(bytes) }.value.toString(16).padStart(8, '0')
            Socket(uri.host, uri.port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write(("POST ${uri.rawPath} HTTP/1.1\r\nHost: ${uri.host}\r\n" +
                    "Content-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
                    "X-DormPanel-CRC32: $crc\r\n\r\n").toByteArray())
                socket.getOutputStream().write(bytes)
                val reply = socket.getInputStream().readBytes().decodeToString()
                assertTrue(reply, reply.startsWith("HTTP/1.1 200"))
            }
            return id
        }
        fun closeSession(): String = post("_action" to "cancel").getString("message")
        fun submit(kind: String, current: org.json.JSONObject, vararg fields: Pair<String, Any>): org.json.JSONObject {
            val operation = post("_action" to "status").getJSONObject("calendarOperation")
            return post("_action" to "calendar_submit", "_revision" to operation.getInt("revision"),
                "_operation" to java.util.UUID.randomUUID().toString().replace("-", ""),
                "kind" to kind, "version" to current.getString("version"), *fields)
        }

        fun id(result: org.json.JSONObject): String = result.getJSONObject("calendarReceipt").getString("id")

        fun click(text: String) =
            onView(withText(text)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())

        fun await(ready: () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
            while (!ready()) {
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Portal did not reach the expected state" }
                android.os.SystemClock.sleep(75)
            }
        }

        fun untilReceipt(id: String, ready: (org.json.JSONObject) -> Boolean): org.json.JSONObject {
            lateinit var data: org.json.JSONObject
            await {
                data = post("_action" to "calendar_status", "_operation" to id)
                val state = data.getJSONObject("calendarReceipt").getString("state")
                ready(data) || state !in setOf("checking", "pending", "running")
            }
            assertTrue(data.toString(), ready(data))
            return data
        }

        fun expect(id: String, expected: String): String = untilReceipt(id) {
            it.getJSONObject("calendarReceipt").getString("state") == expected
        }.getJSONObject("calendarReceipt").getString("message")
    }

    @Test fun webDavOriginChangeStillRequiresBindingConfirmation() {
        val dav = WebDavSettings(context)
        dav.saveAccount(WebDavAccount("https://old.invalid", "fixture", "old-fixture"))
        val binding = WebDavBinding("fixture", WebDavMode.FILE, "test.ics")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var portal: SettingsPortal
            fun open() = scenario.onActivity {
                dav.saveBindings(listOf(binding))
                val model = ViewModelProvider(it)[DashboardViewModel::class.java]
                portal = SettingsPortal(it, model.dataSource, dav, model.webDav, localAddress = { "127.0.0.1" })
                portal.show()
            }
            val fields = "dav_url=${encoded("https://new.invalid")}&dav_username=fixture&dav_password=new-fixture"
            open()
            val firstUrl = qrUrl()
            val first = operationId()
            assertTrue(request(firstUrl, configPayload(firstUrl, fields, first)).contains("pending"))
            onView(withText("确认")).perform(click())
            onView(withText("WebDAV 服务器已改变")).check(matches(isDisplayed()))
            assertEquals("https://old.invalid", dav.account()?.baseUrl)
            assertEquals(listOf(binding), dav.bindings())
            onView(withText("保留当前账号")).perform(click())
            assertTrue(awaitReceipt(firstUrl, "config_status", "configReceipt", first).getString("message").contains("已取消账号更换"))
            assertEquals(listOf(binding), dav.bindings())
            val second = operationId()
            val payload = configPayload(firstUrl, fields, second)
            assertTrue(request(firstUrl, payload).contains("pending"))
            onView(withText("确认")).perform(click())
            onView(withText("移除导入绑定并保存")).perform(click())
            assertEquals("success", awaitReceipt(firstUrl, "config_status", "configReceipt", second).getString("state"))
            assertEquals("https://new.invalid", dav.account()?.baseUrl)
            assertTrue(dav.bindings().isEmpty())
            scenario.onActivity { portal.show() }
            val url = qrUrl()
            onView(withText("关闭扫码会话")).perform(click())
            assertTrue(runCatching { request(url, payload) }.isFailure)
            scenario.onActivity { portal.show() }
            val cancelled = qrUrl()
            assertTrue(request(cancelled, "_action=cancel").contains("已关闭扫码会话"))
            assertTrue(runCatching { request(cancelled, payload) }.isFailure)
        }
    }
}
