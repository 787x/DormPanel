package com.dormpanel.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.AtomicFile
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.today.*
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderFeedbackAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val runtime by lazy { ReminderRuntime.get(context) }
    private val zone = ZoneId.systemDefault()
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val day = LocalDate.of(2026, 12, 1)
    private val notices get() = context.getSystemService(NotificationManager::class.java)

    @Before fun isolated() {
        check(BuildConfig.BUILD_TYPE == "x08eTest" &&
            (context.packageName == "com.dormpanel.app.pr119verify" || context.packageName.endsWith(".testbed")))
    }

    @Test fun durableReceiptsSurviveLegacyPinningAcknowledgementAndClear() {
        val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val file = AtomicFile(File(folder, "test.json"))
            fun journal() = ReminderJournal(file) { mapOf("legacy" to 8L) }
            val first = journal()
            assertTrue(first.delivered("sibling-one", "legacy"))
            assertFalse(journal().delivered("sibling-two", "legacy"))
            val events = (1..105).map {
                ReminderEvent("test-$it", ReminderKind.COURSE, "长标题", "", day, now, now, now,
                    false, null, null, null)
            }
            assertEquals(events, journal().append(events))
            assertEquals(100, journal().records().size)
            assertTrue(journal().append(events).isEmpty())
            journal().update(setOf(events.last().id)) { it.copy(read = true) }
            assertTrue(journal().records().first().read)
            journal().update(journal().records().mapTo(hashSetOf()) { it.id }) { null }
            assertTrue(journal().records().isEmpty())
            assertTrue(journal().append(events).isEmpty())
            val blocked = File(folder, "blocked").apply { writeText("test") }
            val retryFile = AtomicFile(File(blocked, "test.json"))
            val retry = ReminderJournal(retryFile) { emptyMap() }
            assertTrue(runCatching { retry.append(events.take(1)) }.isFailure)
            assertTrue(blocked.delete() && blocked.mkdir())
            assertEquals(events.take(1), retry.append(events.take(1)))
            assertTrue(ReminderJournal(retryFile) { emptyMap() }.delivered(events.first().id, null))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun foregroundAggregatesAcrossKindsAndKeepsRecordsWhenOutputsFail() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val items = ReminderKind.entries.mapIndexed { index, kind ->
                candidate(kind).let { if (index < 3) it else it.copy(trigger = now.plusSeconds(2)) }
            }
            var audioCalls = 0
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                assertTrue(runtime.deliver(items.take(3), now, zone,
                    postNotice = { _, _, _ -> error("通知服务故障") },
                    playSound = { _, _, _ -> audioCalls++; error("播放初始化失败") }))
                assertTrue(runtime.deliver(items.drop(3), now, zone, postNotice = { _, _, _ -> false },
                    playSound = { _, _, done -> audioCalls++; done(ReminderAudioResult.COMPLETED) }))
                assertEquals(2, audioCalls)
                val records = matching(items)
                assertEquals(5, records.size)
                assertTrue(records.all { it.visual && !it.read && !it.notification })
                assertEquals(3, records.count { it.audio == ReminderAudioResult.FAILED.name })
                assertEquals(2, records.count { it.audio == ReminderAudioResult.COMPLETED.name })
            }
            onView(withText("你有 5 项新提醒")).check(matches(isDisplayed()))
            if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
                val screenshot = instrumentation.uiAutomation.takeScreenshot()
                File(context.cacheDir, "reminder-card.png").outputStream().use {
                    screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                screenshot.recycle()
            }
            onView(withText("查看记录")).perform(click())
            onView(withText(org.hamcrest.Matchers.containsString("项 · 最近"))).check(matches(isDisplayed()))
            onView(withText("关闭")).perform(click())
            scenario.recreate()
            scenario.onActivity {
                assertTrue(runtime.deliver(items, now, zone,
                    postNotice = { _, _, _ -> fail("duplicate notification"); false },
                    playSound = { _, _, _ -> fail("duplicate audio") }))
                assertNull(it.findViewById<View>(R.id.reminder_card))
                assertTrue(runtime.acknowledge(matching(items).mapTo(hashSetOf()) { it.id }))
                assertTrue(matching(items).all { it.read })
            }
        }
    }

    @Test fun notificationSoundFollowsTheActualPlaybackResult() {
        val settings = ReminderSettings()
        val options = ReminderPresentation()
        instrumentation.runOnMainSync {
            val sent = mutableListOf<Boolean>()
            var attempts = 0
            var offset = 0L
            fun batch(size: Int = 1, sameTrigger: Boolean = false, result: ReminderAudioResult? = null,
                permission: Boolean = true, safe: Boolean = true): List<ReminderEvent> {
                if (!sameTrigger) offset++
                val items = List(size) { candidate(ReminderKind.CALENDAR).copy(trigger = now.plusSeconds(offset)) }
                sent.clear()
                assertTrue(runtime.deliver(items, now, zone,
                    postNotice = { _, _, silent -> sent.add(silent); permission },
                    playSound = { _, started, done ->
                        attempts++
                        if (result == ReminderAudioResult.COMPLETED) started()
                        done(checkNotNull(result))
                    }, safeToAlert = { safe }, channelCanAlert = { true }))
                return matching(items)
            }

            assertTrue(runtime.update(settings, options))
            val failed = batch(size = 3, result = ReminderAudioResult.FAILED)
            assertEquals(listOf(false, true, true), sent)
            assertTrue(failed.all { it.audio == "FAILED" && it.notification })
            assertEquals(1, attempts)

            assertEquals("GROUPED", batch(sameTrigger = true).single().audio)
            assertEquals(listOf(true), sent)
            assertEquals(1, attempts)

            val timeout = batch(result = ReminderAudioResult.TIMED_OUT, permission = false).single()
            assertEquals(listOf(false), sent)
            assertEquals("TIMED_OUT", timeout.audio)
            assertFalse(timeout.notification)

            for (result in listOf(ReminderAudioResult.NO_FOCUS, ReminderAudioResult.OCCUPIED,
                ReminderAudioResult.STOPPED, ReminderAudioResult.FAILED)) {
                assertEquals(result.name, batch(result = result, safe = result != ReminderAudioResult.FAILED).single().audio)
                assertEquals(listOf(true), sent)
            }
            assertEquals("COMPLETED", batch(result = ReminderAudioResult.COMPLETED).single().audio)
            assertEquals(listOf(true), sent)
            assertEquals("GROUPED", batch().single().audio)
            assertEquals(7, attempts)

            assertTrue(runtime.update(settings, options.copy(sound = false)))
            assertEquals("MUTED", batch().single().audio)
            assertEquals(listOf(true), sent)
            assertTrue(runtime.update(settings, options))
            runtime.setBlackout(true)
            try {
                assertEquals("BLACKOUT", batch().single().audio)
                assertEquals(listOf(true), sent)
            } finally { runtime.setBlackout(false) }
            val time = now.atZone(zone).toLocalTime()
            assertTrue(runtime.update(settings.copy(
                quiet = TimeWindow(java.time.DayOfWeek.entries.toSet(), time.minusMinutes(1), time.plusMinutes(1))), options))
            try {
                assertTrue(batch().isEmpty())
                assertTrue(sent.isEmpty())
                assertEquals(7, attempts)
            } finally { runtime.update(settings, options) }
        }
    }

    @Test fun olderAudioCallbacksCannotOverrideANewerAttempt() {
        instrumentation.runOnMainSync {
            assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
            val items = (0L..2L).map { candidate(ReminderKind.CALENDAR).copy(trigger = now.plusSeconds(it)) }
            lateinit var old: (ReminderAudioResult) -> Unit
            lateinit var new: (ReminderAudioResult) -> Unit
            val sent = mutableListOf<Pair<String, Boolean>>()
            val post: (ReminderEvent, ZoneId, Boolean) -> Boolean = { item, _, silent ->
                sent.add(item.title to silent)
                false
            }
            assertTrue(runtime.deliver(listOf(items[0]), now, zone, post, { _, _, done -> old = done }, { true }, { true }))
            assertEquals("PREPARING", matching(listOf(items[0])).single().audio)
            assertTrue(runtime.deliver(listOf(items[1]), now, zone, post, { _, _, _ -> fail("overlapping audio") }))
            assertEquals("GROUPED", matching(listOf(items[1])).single().audio)
            old(ReminderAudioResult.FAILED)
            assertTrue(runtime.deliver(listOf(items[2]), now, zone, post, { _, started, done ->
                new = done
                started()
            }))
            old(ReminderAudioResult.COMPLETED)
            assertEquals("PLAYING", matching(listOf(items[2])).single().audio)
            new(ReminderAudioResult.COMPLETED)
            assertEquals(listOf(items[1].title to true, items[0].title to false, items[2].title to true), sent)
        }
    }

    @Test fun atomicBackupAndCorruptRecordsRecoverWithoutResettingReceipts() {
        val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val base = File(folder, "journal.json")
            val backup = File(folder, "journal.json.bak")
            val journal = ReminderJournal(AtomicFile(base)) { emptyMap() }
            val event = ReminderEvent("existing", ReminderKind.CALENDAR, "事件", "", day, now, now, now,
                false, null, null, null)
            assertEquals(listOf(event), journal.append(listOf(event)))
            val good = base.readText()
            backup.writeText(good)
            base.writeText("[")
            journal.verify()
            assertTrue(journal.delivered(event.id, null))
            assertEquals(good, base.readText())
            backup.writeText("[")
            assertTrue(runCatching { journal.verify() }.exceptionOrNull() is ReminderJournal.ReadFailure)
            assertEquals(good, base.readText())
            assertEquals("[", backup.readText())
            assertTrue(backup.delete())
            for (malformed in listOf("[", """[["existing","1",null]]""", """[["existing",1,{}]]""",
                """[["existing",1,["existing"]]]""", "[] trailing")) {
                base.writeText(malformed)
                assertTrue(runCatching { journal.verify() }.exceptionOrNull() is ReminderJournal.ReadFailure)
                assertTrue(runCatching { journal.append(listOf(event)) }.isFailure)
                assertEquals(malformed, base.readText())
            }
            assertTrue(base.delete())
            assertTrue(runCatching { journal.verify() }.isFailure)
            base.writeText(good)
            journal.verify()
            journal.update(setOf(event.id)) { null }
            assertTrue(journal.records().isEmpty())
            assertTrue(journal.append(listOf(event)).isEmpty())
            val orphan = File(folder, "orphan.json")
            val staged = File(folder, "orphan.json.new").apply { writeText(good) }
            assertTrue(runCatching { ReminderJournal(AtomicFile(orphan)) { emptyMap() }.verify() }
                .exceptionOrNull() is ReminderJournal.ReadFailure)
            assertEquals(good, staged.readText())
        } finally { folder.deleteRecursively() }
    }

    @Test fun failedReadActionsKeepHistoryAndRetryUntilTheCommitSucceeds() {
        val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        var failWrites = false
        val base = File(folder, "journal.json")
        val fixture = ReminderRuntime(context, object : AtomicFile(base) {
            override fun startWrite(): java.io.FileOutputStream {
                if (failWrites) throw java.io.IOException("Injected write failure")
                return super.startWrite()
            }
        })
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val item = candidate(ReminderKind.CALENDAR)
                var opened = false
                scenario.onActivity {
                    assertTrue(fixture.update(ReminderSettings(), ReminderPresentation(sound = false)))
                    assertTrue(fixture.deliver(listOf(item), now, zone, postNotice = { _, _, _ -> false }))
                    failWrites = true
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    showReminderRecords(it, vm.appearance, fixture) { opened = true }
                }
                onView(withText("标为已读")).perform(click())
                onView(withText("操作保存失败，请重试")).check(matches(isDisplayed()))
                onView(withText("未读 1 项 · 最近 1 项")).check(matches(isDisplayed()))
                onView(withText("查看事项")).perform(click())
                onView(withText("操作保存失败，请重试")).check(matches(isDisplayed()))
                scenario.onActivity {
                    assertFalse(opened)
                    assertFalse(fixture.records()!!.single().read)
                    assertEquals(ReminderRecordState.WRITE_FAILED, fixture.diagnosticStatus().records)
                    assertTrue(fixture.diagnosticStatus().recordsReadable)
                    failWrites = false
                }
                onView(withText("标为已读")).perform(click())
                onView(withText("未读 0 项 · 最近 1 项")).check(matches(isDisplayed()))
                onView(withText("查看事项")).perform(click())
                scenario.onActivity {
                    assertTrue(opened)
                    assertTrue(ReminderJournal(AtomicFile(base)) { emptyMap() }.records().single().read)
                    assertNull(fixture.journalWarning())
                    assertEquals(ReminderRecordState.READABLE, fixture.diagnosticStatus().records)
                }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun corruptStoreIsVisibleAndRequiresVerifiedRecovery() {
        val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        val base = File(folder, "journal.json")
        val saved = ReminderEvent("saved", ReminderKind.CALENDAR, "仍在的提醒", "", day, now, now, now,
            false, null, null, null)
        ReminderJournal(AtomicFile(base)) { emptyMap() }.append(listOf(saved))
        val good = base.readText()
        base.writeText("[")
        val fixture = ReminderRuntime(context, AtomicFile(base))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    showReminderRecords(it, vm.appearance, fixture) {}
                    assertNull(fixture.records())
                    assertEquals(ReminderRecordState.READ_FAILED, fixture.diagnosticStatus().records)
                    assertFalse(fixture.diagnosticStatus().recordsReadable)
                    assertTrue(fixture.diagnosticStatus().recordsCheckedAt > 0)
                    assertFalse(fixture.deliver(listOf(candidate(ReminderKind.CALENDAR)), now, zone))
                    assertEquals("[", base.readText())
                }
                onView(withText("提醒记录读取失败，提醒暂不可用。")).check(matches(isDisplayed()))
                onView(withText("重试提醒存储")).perform(click())
                onView(withText("提醒记录读取失败，提醒暂不可用。")).check(matches(isDisplayed()))
                base.writeText(good)
                onView(withText("重试提醒存储")).perform(click())
                onView(withText("未读 1 项 · 最近 1 项")).check(matches(isDisplayed()))
                scenario.onActivity {
                    assertNull(fixture.journalWarning())
                    assertEquals(ReminderRecordState.READABLE, fixture.diagnosticStatus().records)
                    assertTrue(fixture.diagnosticStatus().recordsReadable)
                    val fresh = candidate(ReminderKind.CALENDAR)
                    assertTrue(fixture.deliver(listOf(fresh), now, zone,
                        postNotice = { _, _, _ -> false }, playSound = { _, _, done -> done(ReminderAudioResult.NO_FOCUS) }))
                    assertEquals(setOf(saved.title, fresh.title), fixture.records()!!.map { it.title }.toSet())
                }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun configuredChannelPostsAnAlertOnlyForPlaybackFailure() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("notificationMode") == "fallback")
        val sound = android.net.Uri.parse("android.resource://${context.packageName}/${R.raw.reminder_standard}")
        val channel = NotificationChannel("schedule-reminders-exam", "考试提醒", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(sound, android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION).build())
        notices.createNotificationChannel(channel)
        assertEquals(sound, notices.getNotificationChannel(channel.id).sound)
        val items = listOf(candidate(ReminderKind.EXAM), candidate(ReminderKind.EXAM).copy(trigger = now.plusSeconds(2)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                assertTrue(runtime.deliver(listOf(items.first()), now, zone,
                    playSound = { _, _, done -> done(ReminderAudioResult.FAILED) }))
                assertTrue(runtime.deliver(listOf(items.last()), now, zone,
                    playSound = { _, started, done -> started(); done(ReminderAudioResult.COMPLETED) }))
                val active = notices.activeNotifications.associateBy { it.notification.extras.getString("android.title") }
                assertEquals(android.app.Notification.GROUP_ALERT_ALL, active.getValue(items.first().title).notification.groupAlertBehavior)
                assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, active.getValue(items.last().title).notification.groupAlertBehavior)
                assertEquals(sound, notices.getNotificationChannel(channel.id).sound)
            }
        }
    }

    @Test fun disabledTodoNotificationChannelStillAllowsPopupAndSound() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("notificationMode") == "channel")
        val channel = NotificationChannel("schedule-reminders-todo", "待办提醒", NotificationManager.IMPORTANCE_NONE)
        notices.createNotificationChannel(channel)
        assertEquals(NotificationManager.IMPORTANCE_NONE, notices.getNotificationChannel(channel.id).importance)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val item = candidate(ReminderKind.TODO)
            var audio = 0
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                assertTrue(runtime.deliver(listOf(item), now, zone,
                    playSound = { _, _, done -> audio++; done(ReminderAudioResult.COMPLETED) }))
                assertEquals(1, audio)
                assertFalse(matching(listOf(item)).single().notification)
            }
            onView(withText(item.title)).check(matches(isDisplayed()))
            onView(withText("知道了")).perform(click())
            scenario.onActivity { assertTrue(matching(listOf(item)).single().read) }
        }
    }

    @Test fun globallyDisabledNotificationsStillAllowPopupAndDevicePlayback() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("notificationMode") == "global")
        assertFalse("Disable system notifications for the isolated package before running this probe",
            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val item = candidate(ReminderKind.CALENDAR)
            scenario.onActivity {
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                assertTrue(runtime.deliver(listOf(item), now, zone))
            }
            onView(withText(item.title)).check(matches(isDisplayed()))
            waitForAudio(item, ReminderAudioResult.COMPLETED)
            scenario.onActivity { assertFalse(matching(listOf(item)).single().notification) }
        }
    }

    @Test fun blackoutPreservesBrightnessAndBackgroundCanCompleteShortPlayback() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val blocked = candidate(ReminderKind.EXAM)
            val background = candidate(ReminderKind.CALENDAR)
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[DashboardViewModel::class.java]
                assertTrue(runtime.update(ReminderSettings(), ReminderPresentation()))
                vm.deviceControls.enterBlackout(remote = true)
                val brightness = activity.window.attributes.screenBrightness
                try {
                    assertTrue(runtime.deliver(listOf(blocked), now, zone, postNotice = { _, _, silent ->
                        assertTrue(silent)
                        false
                    }, playSound = { _, _, _ -> fail("blackout played sound") }))
                    assertTrue(vm.deviceControls.state.blackout)
                    assertEquals(brightness, activity.window.attributes.screenBrightness, 0f)
                    assertNull(activity.findViewById<View>(R.id.reminder_card))
                    assertEquals("BLACKOUT", matching(listOf(blocked)).single().audio)
                } finally { vm.deviceControls.exitBlackout(remote = true) }
                assertNull(activity.findViewById<View>(R.id.reminder_card))
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            instrumentation.runOnMainSync { assertTrue(runtime.deliver(listOf(background), now, zone)) }
            waitForAudio(background, ReminderAudioResult.COMPLETED)
            assertFalse(matching(listOf(background)).single().visual)
        }
    }

    @Test fun previewAndAuditionLeaveRecordsAndSettingsUntouched() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val before = runtime.records()
            val saved = runtime.settings()
            scenario.onActivity {
                showReminderSettings(it, ViewModelProvider(it)[DashboardViewModel::class.java].appearance, runtime) {}
            }
            onView(withText("预览提醒卡片")).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            onView(withText("预览 · 课程提醒")).check(matches(isDisplayed()))
            onView(withText("知道了")).perform(click())
            onView(withText("试听提示音")).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            onView(withText("取消")).perform(click())
            scenario.onActivity {
                assertEquals(before, runtime.records())
                assertEquals(saved, runtime.settings())
            }
        }
    }

    @Test fun busyMediaSkipsTheDefaultSoundAndReleasesPlayback() {
        val manager = context.getSystemService(android.media.AudioManager::class.java)
        val audio = ReminderAudio(context)
        val result = CompletableFuture<ReminderAudioResult>()
        val done = CompletableFuture<ReminderAudioResult>()
        lateinit var media: android.media.MediaPlayer
        instrumentation.runOnMainSync {
            media = android.media.MediaPlayer.create(context, R.raw.reminder_standard).apply {
                isLooping = true
                setVolume(0f, 0f)
                start()
            }
        }
        try {
            val deadline = android.os.SystemClock.elapsedRealtime() + 4000
            while (!manager.isMusicActive && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
            assertTrue(manager.isMusicActive)
            assertFalse(audio.canAlertSafely())
            instrumentation.runOnMainSync { audio.play(ReminderPresentation(), result::complete) }
            assertEquals(ReminderAudioResult.OCCUPIED, result.get(4, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { media.release() }
        }
        val idle = android.os.SystemClock.elapsedRealtime() + 4000
        while (manager.isMusicActive && android.os.SystemClock.elapsedRealtime() < idle) Thread.sleep(50)
        try {
            instrumentation.runOnMainSync { audio.play(ReminderPresentation(), done::complete) }
            assertEquals(ReminderAudioResult.COMPLETED, done.get(5, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { audio.stop() }
        }
    }

    @Test fun detachedTodoCanBeAcknowledgedAndOpenedWithoutCompletingIt() {
        val title = "已保存待办 " + UUID.randomUUID()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            awaitActivity(scenario) { vm.productivity.ready && vm.stateHolder.state.loaded }
            lateinit var owner: String
            fun event(taskId: String): ReminderCandidate {
                val probe = candidate(ReminderKind.TODO)
                return probe.copy(key = listOf("probe", "TODO", "local:$owner", taskId, probe.key.last()),
                    title = title, target = "local:$owner")
            }
            scenario.onActivity {
                val card = vm.catalog.candidates.first { it.providerType == "todo" }
                assertTrue(vm.stateHolder.add(card) is LayoutMutationResult.Success)
                owner = vm.stateHolder.state.cards.last().id
                vm.productivity.addTodo(owner, title)
            }
            awaitActivity(scenario) { vm.productivity.state(owner).todos.any { it.text == title } }
            scenario.onActivity {
                assertTrue(vm.stateHolder.delete(owner) is LayoutMutationResult.Success)
                assertTrue(runtime.update(ReminderSettings(todoSources = setOf("local:$owner")), ReminderPresentation(sound = false)))
                val task = vm.productivity.state(owner).todos.single { task -> task.text == title }
                assertTrue(runtime.deliver(listOf(event(task.id)), now, zone, postNotice = { _, _, _ -> false }))
            }
            onView(withText("知道了")).perform(click())
            scenario.onActivity {
                val task = vm.productivity.state(owner).todos.single { task -> task.text == title }
                assertFalse(task.completed)
                assertTrue(runtime.records().orEmpty().single { record -> record.title == title }.read)
                assertEquals(setOf("local:$owner"), runtime.settings().todoSources)
                assertTrue(runtime.deliver(listOf(event(task.id)), now, zone, postNotice = { _, _, _ -> false }))
            }
            onView(withText("查看")).perform(click())
            onView(withText("已保存的本机待办")).check(matches(isDisplayed()))
            onView(withText(org.hamcrest.Matchers.containsString(title))).check(matches(isDisplayed()))
            scenario.onActivity { assertTrue(runtime.records().orEmpty().filter { it.title == title }.all { it.read }) }
        }
    }

    @Test fun quietWindowSuppressesDueCalendarPresentation() {
        val title = "静默日程 " + UUID.randomUUID()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: DashboardViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[DashboardViewModel::class.java] }
            val ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!vm.schedule.ready && System.nanoTime() < ready) Thread.sleep(100)
            try {
                scenario.onActivity {
                    val time = LocalTime.now()
                    val start = Instant.now().plusSeconds(280)
                    assertTrue(vm.schedule.saveEvent(title, start.toEpochMilli(), start.plusSeconds(1800).toEpochMilli()))
                    assertTrue(runtime.update(ReminderSettings(true, courseLead = null, calendarLead = 5,
                        quiet = TimeWindow(java.time.DayOfWeek.entries.toSet(), time.minusMinutes(2), time.plusMinutes(2)))))
                }
                val saved = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var persisted = false
                while (!persisted && System.nanoTime() < saved) {
                    scenario.onActivity { persisted = vm.schedule.state.events.any { it.title == title } }
                    if (!persisted) Thread.sleep(100)
                }
                assertTrue(persisted)
                Thread.sleep(1000)
                scenario.onActivity {
                    assertNull(it.findViewById<View>(R.id.reminder_card))
                    assertTrue(runtime.records().orEmpty().none { record -> record.title == title })
                    assertTrue(notices.activeNotifications.none { notice -> notice.notification.extras.getString("android.title") == title })
                }
            } finally {
                scenario.onActivity { runtime.update(ReminderSettings()) }
            }
        }
    }

    @Test fun pr118PreferencesKeepLeadSourcesAndQuietWindow() {
        val prefs = context.getSharedPreferences("schedule-reminders", Context.MODE_PRIVATE)
        instrumentation.runOnMainSync {
            try {
                assertTrue(prefs.edit().clear().putInt("course", 30).putInt("calendar", 5)
                    .putStringSet("todo.sources", setOf("local:saved")).putBoolean("todo.enabled", true)
                    .putString("quietStart", "22:00").putString("quietEnd", "07:00").commit())
                val old = runtime.settings()
                assertEquals(30, old.courseLead)
                assertEquals(5, old.calendarLead)
                assertEquals(setOf("local:saved"), old.todoSources)
                assertTrue(old.todo.enabled)
                assertEquals(LocalTime.of(22, 0), old.quiet?.start)
                assertEquals(ReminderPresentation(), runtime.presentation())
                assertTrue(runtime.update(old, ReminderPresentation(blackoutSound = true)))
                assertEquals(old, runtime.settings())
                assertTrue(runtime.presentation().blackoutSound)
            } finally {
                runtime.update(ReminderSettings(), ReminderPresentation())
            }
        }
    }

    private fun candidate(kind: ReminderKind): ReminderCandidate {
        val id = UUID.randomUUID().toString()
        return ReminderCandidate(listOf("probe", kind.name, "source", id), kind, "提醒验证 $id", "", day,
            now.plusSeconds(300), now, target = null)
    }

    private fun matching(items: List<ReminderCandidate>): List<ReminderEvent> {
        val titles = items.mapTo(hashSetOf()) { it.title }
        return runtime.records().orEmpty().filter { it.title in titles }
    }

    private fun awaitActivity(scenario: ActivityScenario<MainActivity>, predicate: () -> Boolean) {
        repeat(100) {
            var ready = false
            scenario.onActivity { ready = predicate() }
            if (ready) return
            Thread.sleep(100)
        }
        fail("The test data did not load")
    }

    private fun waitForAudio(item: ReminderCandidate, expected: ReminderAudioResult) {
        val result = CompletableFuture<String>()
        val subscription = arrayOfNulls<AutoCloseable>(1)
        instrumentation.runOnMainSync {
            val check = {
                val status = matching(listOf(item)).single().audio
                if (status.isNotEmpty() && status != ReminderAudioResult.PREPARING.name &&
                    status != ReminderAudioResult.PLAYING.name) result.complete(status)
                Unit
            }
            subscription[0] = runtime.observeRecords(check)
            check()
        }
        try { assertEquals(expected.name, result.get(6, TimeUnit.SECONDS)) }
        finally { instrumentation.runOnMainSync { subscription[0]?.close() } }
    }
}
