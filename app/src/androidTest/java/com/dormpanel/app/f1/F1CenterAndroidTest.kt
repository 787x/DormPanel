package com.dormpanel.app.f1

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click as tap
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.card.CardInteractionScope
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.lan.CalendarPortal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.SocketException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.FutureTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class F1CenterAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun consumersShareWorkAndRetainCompleteSnapshotAcrossFailureOfflineAndRestart() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val network = F1TestNetwork()
        val query = F1Query(F1Kind.RESULTS, year, 1)
        val service = F1CalendarService(context, fixture, network, fixture::now)
        val repository = main { service.repository }
        val stopA = main { repository.watch(query) {} }
        val stopB = main { repository.watch(query) {} }
        try {
            await("initial result") { repository.state(query).rows.size == F1Fixture.drivers.size }
            assertEquals(1, fixture.hits[query])
            val previous = main { repository.state(query).snapshot?.encode() }
            fixture.reject = true
            main { repository.refresh(setOf(query), emptySet()) }
            await("failed refresh preserves snapshot") { repository.state(query).availability == F1Availability.STALE }
            assertEquals(previous, main { repository.state(query).snapshot?.encode() })
            main { network.set(false) }
            await("offline cache") { repository.state(query).availability == F1Availability.OFFLINE }
            assertEquals(previous, main { repository.state(query).snapshot?.encode() })
        } finally {
            main { stopA.close(); stopB.close(); service.close() }
        }
        assertEquals(0, network.listeners.size)

        val reopened = F1CalendarService(context, fixture, network, fixture::now)
        val restored = main { reopened.repository }
        val stop = main { restored.watch(query) {} }
        try {
            await("disk restored") { restored.state(query).rows.size == F1Fixture.drivers.size }
            main {
                assertTrue(restored.update(restored.preferences.copy(spoilers = true)))
                assertEquals(F1Availability.HIDDEN, restored.state(query).availability)
                assertTrue(restored.state(query).rows.isEmpty())
            }
        } finally {
            main { stop.close(); reopened.close() }
        }
        assertTrue(F1Storage(context).settings().center.spoilers)
    }

    @Test fun reviewedPortalStoresF1PreferencesWithoutChangingCalendarOverlay() = isolated { context ->
        val fixture = F1Fixture(LocalDate.now().year)
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val portal = CalendarPortal(context, service, LocalDate.now())
        main {
            try {
                val state = portal.read().getJSONObject("f1")
                val values = mapOf("_action" to "calendar_submit", "_revision" to "0", "_operation" to "1".repeat(32),
                    "kind" to "f1_center", "version" to state.getJSONObject("center").getString("version"),
                    "f1_drivers" to "norris", "f1_teams" to "mclaren", "f1_favorites" to "chinese",
                    "f1_time" to "UTC", "f1_policy" to "MANUAL", "f1_target" to "SPRINT", "f1_spoilers" to "true",
                    "f1_remind_mode" to "ENABLED", "f1_remind_types" to "QUALIFYING,SPRINT", "f1_remind_lead" to "30")
                val operation = portal.prepare(values)
                assertFalse(service.settings.center.spoilers)
                operation.execute { ok, msg -> assertTrue(msg, ok == true) }
                assertFalse(service.settings.enabled)
                assertEquals(setOf("norris"), service.settings.center.drivers)
                assertEquals(F1TimeMode.UTC, service.settings.center.time)
                assertEquals(30, service.settings.reminders.lead)
                assertEquals(setOf(F1SessionType.QUALIFYING, F1SessionType.SPRINT), service.settings.reminders.types)
                assertThrows(com.dormpanel.app.lan.SettingsEntryError::class.java) { portal.prepare(values) }
            } finally { service.close() }
        }
        assertTrue(F1Storage(context).settings().center.spoilers)
    }

    @Test fun rendersCenterAndEveryCardSizeAtX08eResolution() = isolated { context ->
        assumeTrue("Use the dedicated F1 test APK", instrumentation.targetContext.packageName.endsWith(".f1center"))
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val network = F1TestNetwork()
        F1CalendarService.overrideFactory = { F1CalendarService(context, fixture, network, fixture::now) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: DashboardViewModel
                lateinit var root: ViewGroup
                scenario.onActivity {
                    model = ViewModelProvider(it)[DashboardViewModel::class.java]
                    root = it.findViewById(R.id.page_container)
                    model.appearance.setTheme(ThemeMode.DARK)
                    assertTrue(model.f1Calendar.repository.update(F1Preferences(drivers = setOf("norris"), teams = setOf("mclaren"))))
                }
                await("dashboard loaded") { model.stateHolder.editVersion != null }
                val linkId = "f1-test-link"
                scenario.onActivity {
                    model.stateHolder.state.cards.toList().forEach { card -> model.stateHolder.delete(card.id) }
                    val candidate = F1CardCatalog.candidates.single { candidate -> candidate.providerType == F1CardType.LINK.type }
                    assertTrue(model.stateHolder.add(candidate, linkId) is LayoutMutationResult.Success)
                    assertTrue(root.findViewWithTag<View>(linkId).performClick())
                }
                val center = main { root.getChildAt(root.childCount - 1) as F1CenterView }
                awaitText(center, "澳大利亚大奖赛")
                awaitText(center, "Lando Norris")
                capture("01-overview-dark")
                main { center.go(F1Destination(F1Section.SCHEDULE, year, "chinese")) }
                awaitText(center, "上海")
                capture("02-schedule")
                main { center.go(F1Destination(F1Section.RESULTS, year, "japanese", F1Kind.RESULTS)) }
                awaitText(center, "Finished")
                capture("03-race")
                click(center, "排位赛")
                awaitText(center, "1:26.032")
                capture("04-qualifying")
                click(center, "逐圈排名")
                awaitChart(center)
                main {
                    val chart = descendants(center).filterIsInstance<F1ChartView>().first()
                    val elapsed = SystemClock.uptimeMillis()
                    listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE,
                        android.view.MotionEvent.ACTION_UP).forEachIndexed { i, action ->
                        val event = android.view.MotionEvent.obtain(elapsed, elapsed + i * 16L, action,
                            chart.width * (.18f + i * .1f), chart.height * .6f, 0)
                        assertTrue(chart.dispatchTouchEvent(event))
                        event.recycle()
                    }
                    assertTrue(texts(center).any { it.startsWith("第 ") && it.contains(" 圈") })
                }
                capture("05-lap-positions")
                click(center, "圈速分析")
                awaitChart(center)
                awaitText(center, "中位数")
                capture("06-lap-times")
                click(center, "进站分析")
                awaitChart(center)
                capture("07-pit-stops")
                main { center.go(F1Destination(F1Section.STANDINGS, year)) }
                awaitText(center, "距榜首")
                capture("08-standings")
                main { center.go(F1Destination(F1Section.PEOPLE, year, kind = F1Kind.DRIVERS, objectId = "norris")) }
                awaitText(center, "正赛样本")
                capture("09-driver")
                main { center.go(F1Destination(F1Section.HISTORY, year - 1)) }
                awaitText(center, "历史赛季")
                awaitText(center, "Lando Norris")
                capture("10-history")
                main {
                    model.appearance.setTheme(ThemeMode.LIGHT)
                    center.go(F1Destination(F1Section.OVERVIEW, year))
                }
                awaitText(center, "Lando Norris")
                capture("11-overview-light")
                main { network.set(false) }
                awaitText(center, "离线 · 使用可用缓存")
                capture("12-offline")
                main {
                    network.set(true)
                    model.f1Calendar.repository.update(model.f1Calendar.repository.preferences.copy(spoilers = true))
                    center.go(F1Destination(F1Section.RESULTS, year, "japanese", F1Kind.RESULTS))
                    assertTrue(texts(center).any { it == "揭晓本分站成绩" })
                    assertFalse(texts(center).any { it.contains("Finished") || it.contains("Lando Norris") })
                    model.f1Calendar.repository.update(model.f1Calendar.repository.preferences.copy(spoilers = false))
                }

                scenario.onActivity {
                    // Return through the real page and rebuild an isolated dashboard for the card screenshots.
                    while (root.getChildAt(root.childCount - 1) is F1CenterView) it.onBackPressedDispatcher.onBackPressed()
                    model.appearance.setTheme(ThemeMode.DARK)
                    model.appearance.setCardOpacity(.76f)
                }
                onView(withId(R.id.page_container)).perform(swipeDown())
                onView(withText(instrumentation.targetContext.getString(R.string.page_f1_center))).perform(tap())
                await("control center launches F1") { root.getChildAt(root.childCount - 1) is F1CenterView }
                await("F1 foreground observes network") { network.listeners.isNotEmpty() }
                main { model.deviceControls.enterBlackout(remote = true) }
                try {
                    await("blackout releases F1 queries") { network.listeners.isEmpty() }
                } finally { main { model.deviceControls.exitBlackout(remote = true) } }
                scenario.onActivity {
                    it.onBackPressedDispatcher.onBackPressed()
                    assertTrue(root.getChildAt(root.childCount - 1) is com.dormpanel.app.ui.ControlCenterView)
                    it.onBackPressedDispatcher.onBackPressed()
                }
                await("returned to dashboard") { root.childCount == 1 && root.getChildAt(0) is com.dormpanel.app.dashboard.ui.DashboardPageView }
                val group = listOf(F1CardType.OVERVIEW, F1CardType.COUNTDOWN, F1CardType.WEEKEND,
                    F1CardType.DRIVERS, F1CardType.LINK)
                setupCards(scenario, model, group)
                awaitText(root, "F1 智能概览")
                awaitText(root, "Lando Norris", true)
                capture("13-dashboard-overview")
                setupCards(scenario, model, listOf(F1CardType.TEAMS, F1CardType.RESULTS, F1CardType.DRIVER, F1CardType.TEAM))
                awaitText(root, "F1 关注车队")
                awaitText(root, "McLaren", true)
                capture("14-dashboard-following")
                main { (root.getChildAt(0) as com.dormpanel.app.dashboard.ui.DashboardPageView).setTodayActive(false) }
                await("no F1 subscriptions after hiding dashboard") { network.listeners.isEmpty() }
                val idleSeconds = InstrumentationRegistry.getArguments().getString("f1IdleSeconds")?.toIntOrNull()
                    ?.coerceIn(1, 120)
                if (idleSeconds != null) {
                    val calls = fixture.hits.values.sum()
                    val pss = android.os.Debug.getPss()
                    SystemClock.sleep(idleSeconds * 1000L)
                    assertEquals(calls, fixture.hits.values.sum())
                    assertTrue(network.listeners.isEmpty())
                    android.util.Log.i("DormPanelF1Idle", "$idleSeconds s with F1 cards paused · requests $calls → $calls · PSS $pss → ${android.os.Debug.getPss()} KiB")
                }
                main {
                    val type = F1CardType.DRIVER
                    val id = "card-${type.type}"
                    val existing = model.stateHolder.state.cards.single { it.id == id }
                    val changed = F1CardConfig.read(existing.configurationJson).copy(objectId = "leclerc")
                    assertTrue(model.stateHolder.updateF1Config(id, existing.configurationJson, changed.json().toString()) { saved ->
                        assertTrue(saved)
                    })
                }
                await("F1 layout write receipt") { model.stateHolder.editVersion != null }
                main {
                    val id = "card-${F1CardType.DRIVER.type}"
                    val decoded = model.layoutBackup.decode(model.layoutBackup.export())
                    assertEquals("leclerc", F1CardConfig.read(decoded.cards.single { it.id == id }.configurationJson).objectId)
                    val repo = model.f1Calendar.repository
                    val before = fixture.hits.values.sum()
                    F1CardType.entries.forEach { entry -> entry.sizes.forEach { size ->
                        val provider = checkNotNull(model.registry.provider(entry.type))
                        val view = provider.createView(root.context) as ViewGroup
                        provider.bind(view, PlacedCard("preview", entry.type, 0, 0, size, fixtureConfig(entry)), CardInteractionScope(false) {})
                        val width = 145 * size.columnSpan + 10 * (size.columnSpan - 1)
                        val height = 106 * size.rowSpan + 10 * (size.rowSpan - 1)
                        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        view.layout(0, 0, width, height)
                        assertTrue("${entry.type} $size is empty", view.childCount > 0)
                        assertTrue("${entry.type} $size extends beyond height $height",
                            view.getChildAt(view.childCount - 1).bottom <= height)
                    } }
                    assertEquals(before, fixture.hits.values.sum())
                    assertFalse(repo.calendar.settings.enabled)
                }
            }
        } finally {
            F1CalendarService.overrideFactory = null
        }
    }

    private fun setupCards(scenario: ActivityScenario<MainActivity>, model: DashboardViewModel, types: List<F1CardType>) {
        scenario.onActivity {
            model.stateHolder.state.cards.toList().forEach { card -> model.stateHolder.delete(card.id) }
            types.forEach { type ->
                val candidate = F1CardCatalog.candidates.single { it.providerType == type.type }
                val id = "card-${type.type}"
                assertTrue("add $id", model.stateHolder.add(candidate.copy(configurationJson = fixtureConfig(type)), id) is LayoutMutationResult.Success)
                if (type == F1CardType.COUNTDOWN) assertTrue(model.stateHolder.resize(id, CardSize(2, 1)) is LayoutMutationResult.Success)
            }
        }
    }

    private fun fixtureConfig(type: F1CardType) = F1CardConfig(objectId = when (type) {
        F1CardType.DRIVER -> "norris"
        F1CardType.TEAM -> "mclaren"
        else -> null
    }).json().toString()

    private fun click(view: View, word: String) {
        awaitText(view, word)
        main { assertTrue(descendants(view).filterIsInstance<TextView>().first { it.text.toString() == word && it.isClickable }.performClick()) }
    }
    private fun awaitChart(view: View) = await("chart") { descendants(view).any { it is F1ChartView && it.width > 0 && it.height > 0 } }
    private fun awaitText(view: View, word: String, substring: Boolean = true) = await(word) {
        texts(view).any { if (substring) it.contains(word) else it == word }
    }
    private fun texts(view: View) = descendants(view).filterIsInstance<TextView>().map { it.text.toString() }.toList()
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun capture(name: String) {
        val frames = CountDownLatch(1)
        main {
            android.view.Choreographer.getInstance().postFrameCallback {
                android.view.Choreographer.getInstance().postFrameCallback { frames.countDown() }
            }
        }
        assertTrue("display frames", frames.await(4, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        SystemClock.sleep(350)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        assertEquals(1280, bitmap.width)
        assertEquals(800, bitmap.height)
        val directory = File(checkNotNull(instrumentation.targetContext.getExternalFilesDir(null)), "f1-center")
        directory.mkdirs()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun <T> main(action: () -> T): T {
        val task = FutureTask(action)
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun await(label: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 7_000
        while (SystemClock.elapsedRealtime() < end) {
            if (main(check)) return
            Thread.sleep(25)
        }
        fail("Timeout while waiting for $label")
    }

    private fun isolated(run: (Context) -> Unit) {
        val parent = instrumentation.targetContext
        val tag = "f1-evidence-${UUID.randomUUID()}"
        val space = File(parent.cacheDir, tag)
        val context = object : ContextWrapper(parent) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = space
            override fun getSharedPreferences(name: String, mode: Int) = parent.getSharedPreferences("$tag-$name", mode)
        }
        try { run(context) } finally {
            parent.deleteSharedPreferences("$tag-f1_calendar")
            space.deleteRecursively()
        }
    }
}

private class F1TestNetwork : F1Network {
    val listeners = CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var online = true
    override fun state() = if (online) F1NetworkState.VALIDATED else F1NetworkState.OFFLINE
    override fun observe(onChange: () -> Unit): () -> Unit {
        listeners += onChange
        return { listeners -= onChange }
    }
    fun set(value: Boolean) {
        online = value
        listeners.forEach { it() }
    }
}

private class F1Fixture(private val year: Int) : F1Api, F1PageSource {
    data class Driver(val id: String, val given: String, val family: String, val code: String, val team: String, val name: String)
    companion object {
        val drivers = listOf(
            Driver("norris", "Lando", "Norris", "NOR", "mclaren", "McLaren"),
            Driver("leclerc", "Charles", "Leclerc", "LEC", "ferrari", "Ferrari"),
            Driver("russell", "George", "Russell", "RUS", "mercedes", "Mercedes"),
            Driver("piastri", "Oscar", "Piastri", "PIA", "mclaren", "McLaren"),
            Driver("alonso", "Fernando", "Alonso", "ALO", "aston_martin", "Aston Martin"),
            Driver("albon", "Alexander", "Albon", "ALB", "williams", "Williams"),
        )
    }
    val hits = ConcurrentHashMap<F1Query, Int>()
    @Volatile var reject = false
    fun now() = Instant.parse("$year-05-25T08:00:00Z")

    override fun fetch(year: Int, previousFeed: F1Feed?): F1Payload {
        val races = (1..4).map { race(year, it) }
        return F1Payload(F1Feed.JOLPICA, envelope(100, 0, races.size, "RaceTable",
            JSONObject().put("season", year).put("Races", JSONArray(races))))
    }

    override fun fetch(query: F1Query, offset: Int, limit: Int): String {
        hits.merge(query, 1, Int::plus)
        if (reject) throw SocketException("fixture disconnected")
        val y = query.season ?: year
        val r = query.round ?: if (y < year && query.kind in f1BoardKinds) 4 else 1
        val table = JSONObject().put("season", query.season).put("round", query.round)
        val filtered = drivers.filter { (query.filters[F1Filter.DRIVER] ?: it.id) == it.id &&
            (query.filters[F1Filter.TEAM] ?: it.team) == it.team }
        fun paged(rows: List<JSONObject>) = rows.drop(offset).take(limit)
        var total = 0
        val groups = when (query.kind) {
            F1Kind.CIRCUITS -> (1..4).map { race(y, it).getJSONObject("Circuit") }
            F1Kind.RACES -> (1..4).map { race(y, it) }.filter { row -> query.filters[F1Filter.CIRCUIT]?.let {
                row.getJSONObject("Circuit").getString("circuitId") == it
            } ?: true }
            F1Kind.SEASONS -> (1950..year).map { JSONObject().put("season", it) }
            F1Kind.DRIVERS -> filtered.map(::person)
            F1Kind.TEAMS -> filtered.distinctBy(Driver::team).map(::team)
            F1Kind.STATUS -> listOf(JSONObject().put("statusId", 1).put("status", "Finished").put("count", 10))
            F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE -> {
                val byDriver = query.kind == F1Kind.DRIVERS_TABLE
                val entries = (if (byDriver) filtered else filtered.distinctBy(Driver::team)).mapIndexed { index, driver ->
                    JSONObject().put("position", index + 1).put("points", (26 - 3 * index) * r).put("wins", if (index == 0) r else 0).apply {
                        if (byDriver) put("Driver", person(driver)).put("Constructors", JSONArray().put(team(driver)))
                        else put("Constructor", team(driver))
                    }
                }
                total = entries.size
                listOf(JSONObject().put("season", y).put("round", r).put(checkNotNull(query.kind.nested), JSONArray(paged(entries))))
            }
            F1Kind.LAPS -> {
                val all = (1..52).flatMap { lap -> drivers.mapIndexed { index, d ->
                    lap to JSONObject().put("driverId", d.id)
                        .put("position", ((lap / 8 + index) % drivers.size) + 1)
                        .put("time", "1:${30 + (lap * 3 + index * 2) % 14}.${(lap * 27 + index * 13).toString().padStart(3, '0').takeLast(3)}")
                } }
                total = all.size
                val timings = all.drop(offset).take(limit).groupBy({ it.first }, { it.second }).map { (lap, values) ->
                    JSONObject().put("number", lap).put("Timings", JSONArray(values))
                }
                listOf(race(y, r).put("Laps", JSONArray(timings)))
            }
            F1Kind.PIT -> {
                val rows = drivers.flatMapIndexed { i, d -> (1..2).map { stop ->
                    JSONObject().put("driverId", d.id).put("stop", stop).put("lap", 2 + 3 * i + stop * 14)
                        .put("duration", "${19 + i}.${230 + i * 7}")
                } }
                total = rows.size
                listOf(race(y, r).put("PitStops", JSONArray(paged(rows))))
            }
            F1Kind.RESULTS, F1Kind.QUALIFYING, F1Kind.SPRINT -> {
                val finished = if (query.round != null && r > 1 && y == year) emptyList() else filtered.map { d ->
                    val i = drivers.indexOf(d)
                    val base = JSONObject().put("Driver", person(d)).put("Constructor", team(d)).put("number", i + 4)
                        .put("position", i + 1).put("positionText", (i + 1).toString())
                    if (query.kind == F1Kind.QUALIFYING) base.put("Q1", "1:28.03$i").put("Q2", "1:27.03$i")
                        .put("Q3", "1:26.03$i")
                    else base.put("grid", (i + 1) % 6 + 1).put("laps", 52).put("status", "Finished")
                        .put("points", 25 - 3 * i).put("Time", JSONObject().put("time", if (i == 0) "1:28:39.324" else "+${i * 4}.341"))
                        .put("FastestLap", JSONObject().put("rank", i + 1).put("Time", JSONObject().put("time", "1:31.25$i")))
                }
                total = finished.size
                if (finished.isEmpty()) emptyList() else listOf(race(y, r).put(checkNotNull(query.kind.nested), JSONArray(paged(finished))))
            }
        }
        val flat = query.kind.nested == null
        if (flat) total = groups.size
        return envelope(limit, offset, total, query.kind.table,
            table.put(query.kind.collection, JSONArray(if (flat) paged(groups) else groups)))
    }

    private fun race(year: Int, round: Int): JSONObject {
        val names = listOf("Japanese", "Australian", "Chinese", "British")
        val circuits = listOf("suzuka", "albert_park", "shanghai", "silverstone")
        val venues = listOf("Suzuka Circuit", "Albert Park Grand Prix Circuit", "上海国际赛车场", "Silverstone Circuit")
        val cities = listOf("Suzuka", "Melbourne", "Shanghai", "Silverstone")
        val countries = listOf("Japan", "Australia", "China", "UK")
        val days = listOf("05-11", "05-26", "06-15", "07-10")
        val i = round - 1
        val date = LocalDate.parse("$year-${days[i]}")
        fun session(day: LocalDate, time: String) = JSONObject().put("date", day.toString()).put("time", time)
        return session(date, "13:00:00Z").put("season", year).put("round", round)
            .put("raceName", "${names[i]} Grand Prix").put("Circuit",
                JSONObject().put("circuitId", circuits[i]).put("circuitName", venues[i]).put("Location",
                    JSONObject().put("locality", cities[i]).put("country", countries[i]).put("lat", 32).put("long", 114)))
            .put("FirstPractice", session(date.minusDays(1), "10:00:00Z"))
            .put("Qualifying", session(date.minusDays(1), "14:00:00Z"))
            .apply {
                if (round == 2) put("SprintQualifying", session(date.minusDays(1), "11:30:00Z"))
                    .put("Sprint", session(date, "09:00:00Z"))
                else put("SecondPractice", session(date.minusDays(1), "11:30:00Z"))
                    .put("ThirdPractice", session(date.minusDays(1), "13:00:00Z"))
            }
    }

    private fun person(d: Driver) = JSONObject().put("driverId", d.id).put("givenName", d.given)
        .put("familyName", d.family).put("code", d.code).put("dateOfBirth", "1999-11-13").put("nationality", "European")
    private fun team(d: Driver) = JSONObject().put("constructorId", d.team).put("name", d.name).put("nationality", "European")

    private fun envelope(limit: Int, offset: Int, total: Int, table: String, block: JSONObject) =
        JSONObject().put("MRData", JSONObject().put("series", "f1").put("limit", limit).put("offset", offset)
            .put("total", total).put(table, block)).toString()
}
