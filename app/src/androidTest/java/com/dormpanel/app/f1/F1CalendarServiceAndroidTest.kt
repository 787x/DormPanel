package com.dormpanel.app.f1

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.MainActivity
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.PreferencesAppearanceStore
import com.dormpanel.app.schedule.F1CalendarDialogs
import org.hamcrest.Matchers.not
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class F1CalendarServiceAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun portalPreservesAllEmptyAndUnavailableSeasonSelections() = withStorage { context ->
        val year = LocalDate.now().year
        val unavailable = year - 1
        val fail = AtomicBoolean(false)
        val service = F1CalendarService(context, F1Api { season, _ ->
            if (fail.get()) throw java.io.IOException("fixture offline")
            F1Payload(F1Feed.JOLPICA, fixture(season))
        }, FakeNetwork(F1NetworkState.VALIDATED))
        val portal = com.dormpanel.app.lan.CalendarPortal(context, service, LocalDate.now())
        val header = mapOf("_action" to "calendar_submit", "_revision" to "0", "_operation" to "1".repeat(32))
        fun f1() = portal.read().getJSONObject("f1")
        fun season(year: Int): JSONObject {
            val seasons = f1().getJSONArray("seasons")
            return (0 until seasons.length()).map(seasons::getJSONObject).single { it.getInt("year") == year }
        }
        fun selection(year: Int, mode: String, ids: String) = header + mapOf(
            "kind" to "f1_rounds", "version" to season(year).getString("version"),
            "f1_year" to year.toString(), "f1_mode" to mode, "f1_rounds" to ids)
        fun apply(fields: Map<String, String>) {
            var completed = false
            portal.prepare(fields).execute { success, message -> assertTrue(message, success == true); completed = true }
            assertTrue(completed)
        }
        try {
            onMain {
                service.update(service.settings.copy(selections = mapOf(unavailable to emptySet())))
                service.start()
                apply(header + mapOf("kind" to "f1_settings", "version" to f1().getString("version"),
                    "f1_enabled" to "true", "f1_types" to F1SessionType.entries.joinToString(",") { it.name }))
                assertEquals(F1SessionType.entries.toSet(), service.settings.types)
            }
            await { service.season(year) != null }
            val completion = CountDownLatch(1)
            var stop: (() -> Unit)? = null
            try {
                onMain {
                    assertTrue(season(year).isNull("selected"))
                    assertThrows(com.dormpanel.app.lan.SettingsEntryError::class.java) {
                        portal.prepare(selection(unavailable, "all", ""))
                    }
                    assertEquals(emptySet<String>(), service.settings.selections[unavailable])
                    apply(selection(year, "custom", "chinese"))
                    assertEquals(setOf("chinese"), service.settings.selections[year])
                    apply(selection(year, "custom", ""))
                    assertEquals(0, season(year).getJSONArray("selected").length())
                    assertTrue(service.events.none { it.gp.season == year })
                    fail.set(true)
                    stop = portal.prepare(header + mapOf("kind" to "f1_refresh", "version" to f1().getString("version"),
                        "f1_year" to year.toString())).execute { success, message ->
                        assertFalse(success == true)
                        assertTrue(message.contains("已有缓存"))
                        completion.countDown()
                    }
                }
                assertTrue(completion.await(5, TimeUnit.SECONDS))
                onMain {
                    assertTrue(season(year).getBoolean("failed"))
                    assertEquals(1, season(year).getJSONArray("rounds").length())
                    assertEquals(emptySet<String>(), service.settings.selections[year])
                    apply(selection(year, "all", ""))
                    assertTrue(season(year).isNull("selected"))
                    assertTrue(service.events.any { it.gp.season == year })
                    assertEquals(emptySet<String>(), service.settings.selections[unavailable])
                }
            } finally { onMain { stop?.invoke() } }
        } finally { onMain { service.close() } }
    }

    @Test fun enableFetchFailureDisableAndNewServiceKeepUserStateAndCache() = withStorage { context ->
        val omitTime = AtomicBoolean(false)
        val count = AtomicInteger(0)
        val api = F1Api { year, _ ->
            count.incrementAndGet()
            F1Payload(F1Feed.JOLPICA, fixture(year, omitTime.get()))
        }
        val network = FakeNetwork(F1NetworkState.VALIDATED)
        lateinit var service: F1CalendarService
        val year = LocalDate.now().year
        val selection = mapOf(year to setOf("chinese"), year + 1 to emptySet())
        try {
            onMain {
                service = F1CalendarService(context, api, network)
                assertFalse(service.settings.enabled)
                service.start()
                assertEquals(0, count.get())
                assertTrue(service.events.isEmpty())
                service.update(F1Settings(true, setOf(F1SessionType.RACE), selection))
            }
            await { service.season(year) != null && service.season(year + 1) != null }
            val expected = listOf("$year/chinese/RACE")
            val disk = checkNotNull(F1Storage(context).read(year))
            val cacheFile = File(context.filesDir, "f1-calendar/$year.json")
            val originalBytes = cacheFile.readBytes()
            onMain {
                assertEquals(expected, service.events.map { it.id })
                omitTime.set(true)
                service.refresh(year)
            }
            await { service.stale(year) }
            assertEquals(disk, F1Storage(context).read(year))
            assertArrayEquals(originalBytes, cacheFile.readBytes())
            onMain {
                assertEquals(expected, service.events.map { it.id })
                service.update(service.settings.copy(enabled = false))
                assertTrue(service.events.isEmpty())
                service.close()
                service = F1CalendarService(context, api, network)
                assertFalse(service.settings.enabled)
                assertEquals(selection, service.settings.selections)
                assertEquals(setOf(F1SessionType.RACE), service.settings.types)
                service.start()
                service.update(service.settings.copy(enabled = true))
            }
            await { service.events.map { it.id } == expected }
            onMain {
                assertNotNull(service.season(year))
                assertTrue(service.settings.enabled)
            }
        } finally {
            onMain { service.close() }
        }
    }

    @Test fun offlineRecoveryAutomaticDeduplicatedAndInactiveDoesNotFetch() = withStorage { context ->
        val network = FakeNetwork(F1NetworkState.OFFLINE)
        val startedRequest = CountDownLatch(1)
        val releaseRequest = CountDownLatch(1)
        val requests = AtomicInteger()
        lateinit var service: F1CalendarService
        val year = LocalDate.now().year
        try {
            onMain {
                service = F1CalendarService(context, F1Api { requested, _ ->
                    requests.incrementAndGet()
                    startedRequest.countDown()
                    check(releaseRequest.await(10, TimeUnit.SECONDS))
                    F1Payload(F1Feed.JOLPICA, fixture(requested))
                }, network)
                service.start()
                service.update(F1Settings(enabled = true))
            }
            await { service.failed(year) && service.failed(year + 1) }
            assertEquals(0, requests.get())
            onMain { network.change(F1NetworkState.CONNECTED) }
            assertTrue(startedRequest.await(5, TimeUnit.SECONDS))
            onMain {
                repeat(3) { network.change(F1NetworkState.CONNECTED) }
                network.change(F1NetworkState.VALIDATED)
            }
            assertEquals(1, requests.get())
            releaseRequest.countDown()
            await { service.season(year) != null && service.season(year + 1) != null }
            assertEquals(2, requests.get())

            // Leave an otherwise eligible offline retry pending when the user switches F1 off.
            onMain {
                network.change(F1NetworkState.OFFLINE)
                service.refresh(year)
            }
            await { service.failed(year) }
            onMain {
                service.update(service.settings.copy(enabled = false))
                network.replay(F1NetworkState.VALIDATED)
            }
            instrumentation.waitForIdleSync()
            onMain { assertFalse(service.loading(year)) }
            assertEquals(2, requests.get())
        } finally {
            releaseRequest.countDown()
            onMain { service.close() }
        }
    }

    @Test fun reconnectAndManualRefreshRespectRetryAfter() = withStorage { context ->
        val network = FakeNetwork(F1NetworkState.VALIDATED)
        val requests = AtomicInteger()
        lateinit var service: F1CalendarService
        val year = LocalDate.now().year
        try {
            onMain {
                service = F1CalendarService(context, F1Api { _, _ ->
                    requests.incrementAndGet()
                    throw F1HttpException(429, Duration.ofHours(1))
                }, network)
                service.start()
                service.update(F1Settings(enabled = true))
            }
            await { service.failed(year) && service.budget.retryAt > Instant.now() }
            onMain { network.change(F1NetworkState.OFFLINE) }
            instrumentation.waitForIdleSync()
            onMain { network.change(F1NetworkState.VALIDATED) }
            instrumentation.waitForIdleSync()
            onMain {
                assertFalse(service.refreshAllowed(year))
                assertTrue(service.refresh(year))
                assertEquals(F1RefreshStatus.BACKOFF, service.refreshStatus(year))
                assertFalse(service.loading(year))
                assertFalse(service.loading(year + 1))
            }
            assertEquals(1, requests.get())
        } finally {
            onMain { service.close() }
        }
    }

    @Test fun dialogBlocksMissingRoundSelectionsAndRestoresExplicitChoices() = withStorage { context ->
        val year = LocalDate.now().year
        val network = FakeNetwork(F1NetworkState.VALIDATED)
        val firstRequest = CountDownLatch(1)
        val releaseRequest = CountDownLatch(1)
        val api = F1Api { requested, _ ->
            if (requested == year) {
                firstRequest.countDown()
                check(releaseRequest.await(15, TimeUnit.SECONDS))
                if (network.state() == F1NetworkState.OFFLINE) throw java.net.SocketException("Offline")
            }
            F1Payload(F1Feed.JOLPICA, fixture(requested))
        }
        val saved = mapOf(year + 1 to setOf("chinese"), year to setOf("chinese"))
        F1Storage(context).save(F1Settings(enabled = true, selections = saved))
        lateinit var service: F1CalendarService
        lateinit var dialog: F1CalendarDialogs
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    service = F1CalendarService(context, api, network)
                    service.start()
                    dialog = F1CalendarDialogs(activity, AppearanceController(PreferencesAppearanceStore(activity)))
                    dialog.settings(service, ZoneId.systemDefault())
                }
                assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
                onView(withText("只显示选中的分站")).check(matches(not(isEnabled())))
                onView(withText("全部分站")).check(matches(not(isEnabled())))
                onView(withText("正在获取赛程，暂不可选择分站")).check(matches(isDisplayed()))
                onMain {
                    assertFalse(service.selectAllRounds(year))
                    assertFalse(service.setRoundSelection(year, emptySet()))
                    network.change(F1NetworkState.OFFLINE)
                }
                releaseRequest.countDown()
                await { service.failed(year) && service.failed(year + 1) }
                onView(withText("赛程获取失败，暂不可选择分站")).check(matches(isDisplayed()))
                onView(withText("只显示选中的分站")).check(matches(isChecked()))
                onMain {
                    assertFalse(service.selectAllRounds(year))
                    assertFalse(service.setRoundSelection(year, null))
                    assertEquals(saved, service.settings.selections)
                    network.change(F1NetworkState.VALIDATED)
                }
                await { service.season(year) != null && service.season(year + 1) != null }
                onView(withText("只显示选中的分站")).check(matches(isEnabled())).check(matches(isChecked()))
                onView(withText("清空")).perform(scrollTo(), click())
                onMain {
                    assertEquals(emptySet<String>(), service.settings.selections[year])
                    assertEquals(setOf("chinese"), service.settings.selections[year + 1])
                }
                onView(withContentDescription("F1 赛季")).perform(scrollTo(), click())
                onView(withText("${year + 1} 赛季")).inRoot(isPlatformPopup()).perform(click())
                onView(withText("全部分站")).perform(scrollTo(), click())
                onMain {
                    dialog.close()
                    service.close()
                    service = F1CalendarService(context, api, network)
                    assertEquals(mapOf(year to emptySet<String>()), service.settings.selections)
                }
            }
        } finally {
            releaseRequest.countDown()
            onMain { service.close() }
        }
    }

    private class FakeNetwork(@Volatile private var current: F1NetworkState) : F1Network {
        private var listener: (() -> Unit)? = null
        private var lastListener: (() -> Unit)? = null

        override fun state() = current
        override fun observe(onChange: () -> Unit): () -> Unit {
            listener = onChange
            lastListener = onChange
            return { listener = null }
        }

        fun change(state: F1NetworkState) {
            current = state
            listener?.invoke()
        }

        fun replay(state: F1NetworkState) {
            current = state
            lastListener?.invoke()
        }
    }

    private fun withStorage(run: (Context) -> Unit) {
        val parent = instrumentation.targetContext
        val namespace = "f1-test-${UUID.randomUUID()}"
        val directory = File(parent.cacheDir, namespace)
        val context = object : ContextWrapper(parent) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = parent.getSharedPreferences(namespace, mode)
        }
        try {
            run(context)
        } finally {
            parent.deleteSharedPreferences(namespace)
            directory.deleteRecursively()
        }
    }

    private fun onMain(action: () -> Unit) {
        val task = FutureTask<Unit> { action() }
        instrumentation.runOnMainSync(task)
        task.get()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            onMain { ready = condition() }
            if (ready) return
            Thread.sleep(20)
        }
        throw AssertionError("F1 service state did not arrive")
    }

    private fun fixture(year: Int, omitTime: Boolean = false): String {
        val circuit = JSONObject().put("circuitId", "shanghai")
            .put("circuitName", "Shanghai International Circuit")
            .put("Location", JSONObject().put("locality", "Shanghai").put("country", "China"))
        val round = JSONObject().put("season", year).put("round", 1).put("raceName", "Chinese Grand Prix")
            .put("Circuit", circuit).put("date", "$year-04-05")
        if (!omitTime) round.put("time", "07:00:00Z")
        val table = JSONObject().put("season", year).put("Races", JSONArray().put(round))
        return JSONObject().put("MRData", JSONObject().put("limit", 100).put("offset", 0).put("total", 1)
            .put("RaceTable", table)).toString()
    }
}
