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
        val season = main { service.start(); service.observeSeason(year) }
        await("schedule identity available") { service.season(year) != null }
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
            main { stopA.close(); stopB.close(); season.close(); service.close() }
        }
        assertEquals(0, network.listeners.size)

        val reopened = F1CalendarService(context, fixture, network, fixture::now)
        val restored = main { reopened.repository }
        val lease = main { reopened.start(); reopened.observeSeason(year) }
        await("cached schedule identity") { reopened.season(year) != null }
        val stop = main { restored.watch(query) {} }
        try {
            await("disk restored") { restored.state(query).rows.size == F1Fixture.drivers.size }
            main {
                assertTrue(restored.update(restored.preferences.copy(spoilers = true)))
                assertEquals(F1Availability.HIDDEN, restored.state(query).availability)
                assertTrue(restored.state(query).rows.isEmpty())
            }
        } finally {
            main { stop.close(); lease.close(); reopened.close() }
        }
        assertTrue(F1Storage(context).settings().center.spoilers)
    }

    @Test fun budgetWakeupAndFirstManualIntentWithFakeClock() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val cooldown = fixture.now().plusSeconds(900)
        val scheduleHits = ConcurrentHashMap<Int, Int>()
        val network = F1TestNetwork()
        val api = object : F1Api, F1PageSource by fixture {
            override fun fetch(year: Int, previousFeed: F1Feed?): F1Payload {
                scheduleHits.merge(year, 1, Int::plus)
                return fixture.fetch(year, previousFeed)
            }
        }
        F1Storage(context).write(year, fixture.fetch(year, null), fixture.now())
        val service = F1CalendarService(context, api, network, fixture::now)
        val repository = main { service.repository }
        val directory = F1Query(F1Kind.DRIVERS, year)
        main {
            service.update(service.settings.copy(enabled = true))
            service.budget.hold(cooldown)
            service.start()
        }
        try {
            await("fresh current season loaded and missing next season due at budget deadline") {
                service.season(year) != null && !service.loading(year + 1) && service.nextWakeup == cooldown
            }
            assertTrue(scheduleHits.isEmpty())
            main { fixture.clock = cooldown.minusSeconds(1); service.refreshOnResume() }
            assertTrue(scheduleHits.isEmpty())
            main { fixture.clock = cooldown; service.refreshOnResume() }
            await("next season wakes without a network change") { service.season(year + 1) != null }
            assertEquals(mapOf(year + 1 to 1), scheduleHits)
            val stop = main {
                repository.update(F1Preferences(refresh = F1RefreshMode.MANUAL))
                service.update(service.settings.copy(enabled = false))
                val locked = fixture.now().plusSeconds(600)
                service.budget.hold(locked)
                val lease = service.observeSeason(year - 2)
                val watch = repository.watch(directory) {}
                assertTrue(service.refresh(year - 2))
                assertTrue(service.refresh(year - 2))
                assertEquals(F1RefreshStatus.READING, service.refreshStatus(year - 2))
                repeat(2) { repository.refresh(setOf(directory), emptySet()) }
                AutoCloseable { watch.close(); lease.close() }
            }
            try {
                await("both manual requests queued under shared budget") {
                    service.refreshStatus(year - 2) == F1RefreshStatus.BACKOFF &&
                        repository.state(directory).refresh == F1RefreshStatus.BACKOFF
                }
                assertEquals(0, fixture.hits[directory] ?: 0)
                main { fixture.clock = fixture.now().plusSeconds(600); service.refreshOnResume(); repository.reevaluate() }
                await("both manual refreshes complete") {
                    service.refreshStatus(year - 2) == F1RefreshStatus.SUCCESS &&
                        repository.state(directory).refresh == F1RefreshStatus.SUCCESS
                }
                assertEquals(1, fixture.hits[directory])
                assertEquals(1, scheduleHits[year - 2])
                main {
                    val abandoned = service.observeSeason(year - 3)
                    assertTrue(service.refresh(year - 3))
                    abandoned.close()
                    fixture.clock = fixture.now().plusSeconds(60)
                    service.refreshOnResume()
                }
                instrumentation.waitForIdleSync()
                assertFalse(scheduleHits.containsKey(year - 3))
            } finally { main { stop.close() } }
        } finally { main { service.close() } }
    }

    @Test fun specialtyRetryAfterReplansDistinctSeasonBackoffs() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val initial = fixture.now()
        val scheduleHits = ConcurrentHashMap<Int, Int>()
        val directory = F1Query(F1Kind.DRIVERS, year)
        val api = object : F1Api, F1PageSource by fixture {
            override fun fetch(requested: Int, previousFeed: F1Feed?): F1Payload {
                if (scheduleHits.merge(requested, 1, Int::plus) == 1) {
                    if (requested == year) throw java.io.IOException("transient calendar failure")
                    throw F1SeasonUnavailable()
                }
                return fixture.fetch(requested, previousFeed)
            }
        }
        fixture.transform = { query, body ->
            if (query == directory && fixture.hits[directory] == 1) {
                throw F1HttpException(503, java.time.Duration.ofMinutes(30))
            }
            body
        }
        val service = F1CalendarService(context, api, F1TestNetwork(), fixture::now)
        val repository = main { service.repository }
        main { service.update(service.settings.copy(enabled = true)); service.start() }
        try {
            await("distinct independent deadlines") {
                service.failed(year) && service.failed(year + 1) && service.nextWakeup == initial.plusSeconds(900)
            }
            val watch = main { repository.watch(directory) {} }
            try {
                await("specialty response extends calendar deadline") { service.nextWakeup == initial.plusSeconds(1800) }
                main { fixture.clock = initial.plusSeconds(900); service.refreshOnResume(); repository.reevaluate() }
                assertEquals(1, scheduleHits[year])
                main { fixture.clock = initial.plusSeconds(1800); service.refreshOnResume(); repository.reevaluate() }
                await("only the eligible year resumes") { service.season(year) != null }
                assertEquals(2, scheduleHits[year])
                assertEquals(1, scheduleHits[year + 1])
            } finally { main { watch.close() } }
        } finally { main { service.close() } }
    }

    @Test fun publishedQualifyingDoesNotAuthorizeSprintOrRaceAndBatchExcludesFuture() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { servedThrough = 2; resultsAvailable = false }
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repository = main { service.repository }
        val schedule = main { service.start(); service.observeSeason(year) }
        val round = 2
        val qualifying = F1Query(F1Kind.QUALIFYING, year, round)
        val sprint = F1Query(F1Kind.SPRINT, year, round)
        val race = F1Query(F1Kind.RESULTS, year, round)
        val lap = F1Query(F1Kind.LAPS, year, round)
        val pit = F1Query(F1Kind.PIT, year, round)
        val seasonResults = race.copy(round = null)
        await("schedule for result authorization") { service.season(year) != null }
        val gp = main { service.season(year)!!.rounds.single { it.round == round } }
        val watches = main {
            repository.update(F1Preferences(spoilers = true))
            listOf(qualifying, sprint, race, lap, pit, seasonResults).map { repository.watch(it) {} }
        }
        try {
            await("empty verified results") {
                listOf(qualifying, sprint, race, seasonResults).all {
                    repository.state(it, true).availability == F1Availability.WAITING
                }
            }
            main {
                assertFalse(repository.reveal(gp, F1Kind.QUALIFYING))
                fixture.resultsAvailable = true
                fixture.clock = Instant.parse("$year-05-25T15:00:00Z")
                repository.refresh(setOf(qualifying, sprint, race, seasonResults), emptySet())
            }
            await("qualifying published") { repository.state(qualifying).canReveal }
            main {
                assertTrue(repository.reveal(gp, F1Kind.QUALIFYING))
                assertFalse(repository.reveal(gp, F1Kind.SPRINT))
                assertFalse(repository.reveal(gp, F1Kind.RESULTS))
                assertTrue(repository.state(race).rows.isEmpty())
            }
            await("season response validated for batch") { repository.publishedSessions(year).any { it.second == F1Kind.RESULTS } }
            main {
                assertFalse(repository.revealPublished(year, setOf(gp.publicationKey(F1Kind.RESULTS)), null))
                val earlier = service.season(year)!!.rounds.first()
                assertTrue(repository.revealPublished(year, setOf(earlier.publicationKey(F1Kind.RESULTS)), gp.weekendStart
                    .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()))
                fixture.clock = Instant.parse("$year-05-26T10:00:00Z")
                assertTrue(repository.reveal(gp, F1Kind.SPRINT))
                assertFalse(repository.reveal(gp, F1Kind.RESULTS))
                fixture.clock = Instant.parse("$year-05-26T14:00:00Z")
                assertTrue(repository.reveal(gp, F1Kind.RESULTS))
            }
            await("race authorizes both analyses") {
                repository.state(lap).rows.isNotEmpty() && repository.state(pit).rows.isNotEmpty()
            }
        } finally { main { watches.forEach(AutoCloseable::close); schedule.close(); service.close() } }
        assertTrue(gp.publicationKey(F1Kind.RESULTS) in F1Storage(context).settings().center.revealed)
    }

    @Test fun sprintRaceAndScoringCorrectionsTriggerBoardsAndSuspiciousLapLossNeedsConfirmation() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { servedThrough = 2; clock = Instant.parse("$year-05-26T17:00:00Z") }
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repository = main { service.repository }
        val season = main { service.start(); service.observeSeason(year) }
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val sprint = F1Query(F1Kind.SPRINT, year, 2)
        val race = F1Query(F1Kind.RESULTS, year, 2)
        val laps = F1Query(F1Kind.LAPS, year, 2)
        val watches = mutableListOf<AutoCloseable>()
        fun watch(query: F1Query) = main { watches += repository.watch(query) {} }
        fun hits(query: F1Query) = fixture.hits[query] ?: 0
        try {
            await("schedule loaded before round queries") { service.season(year) != null }
            watch(board)
            await("board baseline") { repository.state(board).rows.isNotEmpty() }
            watch(sprint)
            await("sprint triggered standings") { hits(board) == 2 && repository.state(board).scoring?.execution == F1ScoringExecution.RESPONSE }
            watch(race)
            await("race at the same round triggered standings") { hits(board) == 3 }
            fixture.pointsCorrection = -2
            main { repository.refresh(setOf(race), emptySet()) }
            await("changed points triggered standings") { hits(board) == 4 }
            main { repository.refresh(setOf(race), emptySet()) }
            await("unchanged result retrieved") { hits(race) == 3 && repository.state(race).refresh == F1RefreshStatus.SUCCESS }
            assertEquals(4, hits(board))
            main { fixture.clock = fixture.now().plusSeconds(900); repository.reevaluate() }
            await("bounded follow-up check finishes without claiming confirmation") {
                val scoring = repository.state(board).scoring
                hits(board) == 5 && scoring?.execution == F1ScoringExecution.COMPLETE &&
                    scoring.confirmation == F1ScoringConfirmation.UNCONFIRMED && scoring.remaining == 0
            }
            main {
                repository.update(repository.preferences.copy(refresh = F1RefreshMode.MANUAL))
                fixture.pointsCorrection = -3
                repository.refresh(setOf(race), emptySet())
            }
            await("manual race correction saved") { repository.state(race).rows.any { it.points()?.toInt() == 22 } }
            assertEquals(5, hits(board))

            watch(laps)
            main { repository.refresh(setOf(laps), emptySet()) }
            await("complete laps") { repository.state(laps).rows.size == 52 * F1Fixture.drivers.size }
            fixture.lapCount = 40
            main { repository.refresh(setOf(laps), emptySet()) }
            await("suspect shortened download") { repository.state(laps).refresh == F1RefreshStatus.FAILED }
            assertEquals(52 * F1Fixture.drivers.size, main { repository.state(laps).rows.size })
            main { fixture.clock = fixture.now().plusSeconds(900); repository.refresh(setOf(laps), emptySet()) }
            await("second matching complete download confirms correction") {
                repository.state(laps).rows.size == 40 * F1Fixture.drivers.size
            }
            fixture.transform = { _, value -> value.replace("albert_park", "silverstone") }
            main { repository.refresh(setOf(laps), emptySet()) }
            await("wrong-circuit response rejected") { repository.state(laps).refresh == F1RefreshStatus.FAILED }
            assertEquals("albert_park", main { repository.state(laps).rows.first().circuitId })
        } finally { main { watches.forEach(AutoCloseable::close); season.close(); service.close() } }
    }

    @Test fun missingSprintNeverProvesOrdinaryWeekendAndSafeFallbackUsesSameScope() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply {
            servedThrough = 2
            latestBoardRound = 2
            clock = Instant.parse("$year-05-27T16:00:00Z")
            unknownSprintFormat = true
            missingSprint = true
        }
        val network = F1TestNetwork()
        val service = F1CalendarService(context, fixture, network, fixture::now)
        val repository = main { service.repository }
        val season = main {
            service.start()
            repository.update(F1Preferences(spoilers = true, refresh = F1RefreshMode.MANUAL))
            service.observeSeason(year).also { service.refresh(year) }
        }
        val leases = mutableListOf<AutoCloseable>()
        fun fetch(vararg queries: F1Query) = main {
            queries.forEach { leases += repository.watch(it) {} }
            repository.refresh(queries.toSet(), emptySet())
        }
        val latest = F1Query(F1Kind.DRIVERS_TABLE, year)
        val prior = latest.copy(round = 1)
        val race1 = F1Query(F1Kind.RESULTS, year, 1)
        val race2 = race1.copy(round = 2)
        val sprints = F1Query(F1Kind.SPRINT, year)
        val sprint = sprints.copy(round = 2)
        try {
            await("schedule with unknown second weekend") { service.season(year)?.rounds?.get(1)?.formatNeedsEvidence() == true }
            fetch(race1, race2, sprints)
            await("asynchronous Sprint endpoint gives a complete empty response") {
                repository.state(sprints).availability == F1Availability.EMPTY &&
                    repository.state(race1).canReveal && repository.state(race2).canReveal
            }
            main {
                val rounds = service.season(year)!!.rounds
                assertTrue(repository.reveal(rounds[0], F1Kind.RESULTS))
                assertTrue(repository.reveal(rounds[1], F1Kind.RESULTS))
            }
            fetch(latest)
            await("blocked latest standings including potentially unrevealed sprint points") {
                repository.state(latest).availability == F1Availability.HIDDEN &&
                    repository.fallbackBoard(latest) == prior
            }
            fetch(prior)
            await("ordinary R1 after explicit race authorization") { repository.state(prior).rowsAtRound(1).isNotEmpty() }
            fixture.missingSprint = false
            fetch(sprint, sprints)
            await("new positive Sprint evidence with separate reveal") { repository.state(sprint).canReveal }
            main { repository.refresh(setOf(latest), emptySet()) }
            await("new board after Sprint evidence stays protected") {
                fixture.hits[latest] == 2 && repository.state(latest).refresh == F1RefreshStatus.SUCCESS &&
                    repository.state(latest).availability == F1Availability.HIDDEN
            }
            main {
                assertEquals(prior, repository.fallbackBoard(latest))
                assertTrue(repository.reveal(service.season(year)!!.rounds[1], F1Kind.SPRINT))
                assertEquals(2, repository.state(latest).snapshot?.lastRound)
                network.set(false)
            }
            await("cached board remains independently marked offline") {
                repository.state(prior).availability == F1Availability.OFFLINE
            }
            main { network.set(true) }
            fetch(sprint.copy(round = 1))
            await("late positive evidence invalidates the cached R1 board and its fallback") {
                repository.state(prior).availability == F1Availability.HIDDEN &&
                    repository.state(latest).availability == F1Availability.HIDDEN &&
                    repository.fallbackBoard(latest) == null
            }
        } finally { main { leases.forEach(AutoCloseable::close); season.close(); service.close() } }
    }

    @Test fun scoringChecksResumeWithBoardLoadedFirstAndKeepCompletedAttemptsAcrossRestarts() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { servedThrough = 2; clock = Instant.parse("$year-05-27T17:00:00Z") }
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val sprint = F1Query(F1Kind.SPRINT, year, 2)
        fun reopen() = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val initial = reopen()
        val repo = main { initial.repository }
        val firstLease = main { initial.start(); initial.observeSeason(year) }
        try {
            await("schedule loaded") { initial.season(year) != null }
            val initialBoard = main { repo.watch(board) {} }
            await("board cached") { repo.state(board).rows.isNotEmpty() }
            main { initialBoard.close() }
            val sprintLease = main { repo.watch(sprint) {} }
            await("new Sprint saved while the board has no consumer") { repo.state(sprint).rows.isNotEmpty() }
            assertEquals(1, fixture.hits[board])
            main {
                sprintLease.close()
                initial.budget.hold(fixture.now().plusSeconds(120))
            }
        } finally { main { firstLease.close(); initial.close() } }

        val reopened = reopen()
        val restored = main { reopened.repository }
        val keep = main { reopened.start(); reopened.observeSeason(year) }
        val watch = main { restored.watch(board) {} }
        try {
            await("restored shared budget blocks the pending check") {
                restored.state(board).scoring?.execution == F1ScoringExecution.BACKOFF
            }
            assertEquals(1, fixture.hits[board])
            main {
                fixture.clock = fixture.now().plusSeconds(120)
                restored.reevaluate()
            }
            await("first check restored from journal without reading Sprint query") {
                fixture.hits[board] == 2 && restored.state(board).scoring?.execution == F1ScoringExecution.RESPONSE
            }
        } finally { main { watch.close(); keep.close(); reopened.close() } }

        fixture.clock = fixture.now().plusSeconds(900)
        val last = reopen()
        val lastRepo = main { last.repository }
        val lastLease = main { last.start(); last.observeSeason(year) }
        val watchLast = main { lastRepo.watch(board) {} }
        try {
            await("only remaining follow-up is resumed") {
                fixture.hits[board] == 3 && lastRepo.state(board).scoring?.execution == F1ScoringExecution.COMPLETE
            }
        } finally { main { watchLast.close(); lastLease.close(); last.close() } }

        val complete = reopen()
        val completed = main { complete.repository }
        val completedLease = main { complete.start(); complete.observeSeason(year) }
        val completedWatch = main { completed.watch(board) {} }
        try {
            await("completed check and board restored") {
                completed.state(board).rows.isNotEmpty() &&
                    completed.state(board).scoring?.execution == F1ScoringExecution.COMPLETE
            }
            assertEquals(3, fixture.hits[board])
        } finally { main { completedWatch.close(); completedLease.close(); complete.close() } }
    }

    @Test fun filteredResultTriggersVerifiedCorrectionWithOnlyFilteredAndBoardConsumers() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { clock = Instant.parse("$year-05-12T17:00:00Z") }
        val result = F1Query(F1Kind.RESULTS, year, 1)
        val filtered = result.copy(filters = mapOf(F1Filter.DRIVER to "norris"))
        val drivers = F1Query(F1Kind.DRIVERS_TABLE, year)
        val teams = F1Query(F1Kind.TEAMS_TABLE, year)
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repo = main { service.repository }
        val leases = main { service.start(); listOf(service.observeSeason(year), repo.watch(drivers) {}, repo.watch(teams) {}) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var subscription: F1Subscriptions? = null
        try {
            await("initial schedule and boards") {
                service.season(year) != null && repo.state(drivers).rows.isNotEmpty() && repo.state(teams).rows.isNotEmpty()
            }
            val complete = main { repo.watch(result) {} }
            try {
                await("complete result and first check") {
                    repo.state(result).rows.size == F1Fixture.drivers.size &&
                        repo.state(drivers).scoring?.remaining == 1 && repo.state(teams).scoring?.remaining == 1
                }
                main { fixture.clock = fixture.now().plusSeconds(900); repo.reevaluate() }
                await("old scoring version checks completed for both boards") {
                    repo.state(drivers).scoring?.execution == F1ScoringExecution.COMPLETE &&
                        repo.state(teams).scoring?.execution == F1ScoringExecution.COMPLETE
                }
            } finally { main { complete.close() } }

            fixture.pointsCorrection = -3
            fixture.transform = { query, response ->
                if (query == result && fixture.hits[result] == 2) {
                    entered.countDown()
                    release.await(15, TimeUnit.SECONDS)
                }
                response
            }
            main {
                val wanted = setOf(filtered, drivers, teams)
                subscription = F1Subscriptions(repo) { subscription!!.bind(setOf(year), wanted, filtered) }
                subscription!!.activate()
                subscription!!.bind(setOf(year), wanted, filtered)
            }
            assertTrue("active filtered consumer triggered exact full validation", entered.await(7, TimeUnit.SECONDS))
            main {
                assertTrue(repo.state(drivers).scoringConflict)
                assertTrue(repo.state(teams).scoringConflict)
                assertEquals(22, repo.state(filtered).rows.single().points()?.toInt())
                assertEquals(25, repo.state(result).rows.first().points()?.toInt())
                assertEquals(F1ScoringExecution.COMPLETE, repo.state(drivers).scoring?.execution)
            }
            release.countDown()
            await("verified change triggers new independent standings checks") {
                repo.state(result).rows.firstOrNull()?.points()?.toInt() == 22 &&
                    !repo.state(drivers).scoringConflict && !repo.state(teams).scoringConflict &&
                    repo.state(drivers).scoring?.remaining == 1 && repo.state(teams).scoring?.remaining == 1
            }
            assertEquals(2, fixture.hits[result])
        } finally {
            release.countDown()
            main {
                subscription?.release()
                leases.forEach(AutoCloseable::close)
                service.close()
            }
        }
    }

    @Test fun unresolvedFilteredConflictRecoversAndOneManualRefreshValidatesWithoutRepeating() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { clock = Instant.parse("$year-05-12T17:00:00Z") }
        val result = F1Query(F1Kind.RESULTS, year, 1)
        val filtered = result.copy(filters = mapOf(F1Filter.DRIVER to "norris"))
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        fun reopen() = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val service = reopen()
        val repo = main { service.repository }
        val leases = main {
            service.start()
            repo.update(F1Preferences(refresh = F1RefreshMode.MANUAL))
            listOf(service.observeSeason(year), repo.watch(result) {}, repo.watch(filtered) {}, repo.watch(board) {})
        }
        try {
            main { service.refresh(year) }
            await("schedule ready") { service.season(year) != null }
            main { repo.refresh(setOf(result, board), emptySet()) }
            await("full scoring baseline ready") { repo.state(result).rows.isNotEmpty() && repo.state(board).rows.isNotEmpty() }
            fixture.transform = { query, response ->
                if (query == filtered) response.replace("\"points\":25", "\"points\":22") else response
            }
            main { repo.refresh(setOf(filtered), emptySet()) }
            await("filtered conflict saved without authorizing a full request") {
                repo.state(filtered).rows.singleOrNull()?.points()?.toInt() == 22 && repo.state(board).scoringConflict
            }
            assertEquals(1, fixture.hits[result])
        } finally { main { leases.forEach(AutoCloseable::close); service.close() } }

        val renewed = reopen()
        val restored = main { renewed.repository }
        val wanted = setOf(filtered, board)
        lateinit var subscription: F1Subscriptions
        val returned = CountDownLatch(1)
        val release = CountDownLatch(1)
        val previousTransform = fixture.transform
        fixture.transform = { query, response ->
            if (query == result) {
                returned.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
            previousTransform(query, response)
        }
        try {
            main {
                renewed.start()
                subscription = F1Subscriptions(restored) { subscription.bind(setOf(year), wanted, filtered) }
                subscription.activate()
                subscription.bind(setOf(year), wanted, filtered)
            }
            await("schedule identity and pending conflict restored into a passive manual session") {
                renewed.season(year) != null && restored.state(filtered).rows.size == 1 && restored.state(board).scoringConflict
            }
            assertEquals(1, fixture.hits[result])
            main { assertTrue(subscription.refresh()) }
            assertTrue(returned.await(7, TimeUnit.SECONDS))
            main { assertNotEquals("当前内容已完成刷新", subscription.refreshSummary()) }
            release.countDown()
            try {
                await("unchanged full reply ends validation without resolving the discrepancy") {
                    subscription.refreshSummary() == "当前内容已完成刷新" && restored.state(board).scoringConflict
                }
            } catch (error: AssertionError) {
                val details = main {
                    "summary=${subscription.refreshSummary()}, schedule=${renewed.refreshStatus(year)}, " +
                        "board=${restored.state(board).availability}/${restored.refreshStatus(board)}, " +
                        "filtered=${restored.refreshStatus(filtered)}, full=${restored.refreshStatus(result)}, hits=${fixture.hits}"
                }
                throw AssertionError(details, error)
            }
            assertEquals(2, fixture.hits[result])
            val ledger = File(context.filesDir, "f1-center/scoring-ledger")
            val version = F1ScoringLedger.decode(ledger.readText()).check(board)?.revision
            main { assertTrue(subscription.refresh()) }
            await("same conflict is deduplicated on next manual action") { subscription.refreshSummary() == "当前内容已完成刷新" }
            assertEquals(2, fixture.hits[result])
            assertEquals(version, F1ScoringLedger.decode(ledger.readText()).check(board)?.revision)
            main { subscription.release() }
            main { fixture.clock = fixture.now().plusSeconds(900); restored.reevaluate() }
            assertEquals(2, fixture.hits[result])
        } finally {
            release.countDown()
            main { subscription.release(); renewed.close() }
        }
    }

    @Test fun completeSprintReopensCompletedChecksForPartialPublicationAcrossRestart() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply { servedThrough = 2 }
        val sprint = F1Query(F1Kind.SPRINT, year, 2)
        val partial = sprint.copy(filters = mapOf(F1Filter.DRIVER to "norris"))
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val teams = F1Query(F1Kind.TEAMS_TABLE, year)
        fun reopen() = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val service = reopen()
        val repo = main { service.repository }
        val leases = main {
            service.start()
            repo.update(F1Preferences(refresh = F1RefreshMode.MANUAL))
            listOf(service.observeSeason(year)) + listOf(board, teams, sprint, partial).map { repo.watch(it) {} }
        }
        try {
            main { service.refresh(year) }
            await("current schedule") { service.season(year) != null }
            main { repo.refresh(setOf(partial), emptySet()) }
            await("filtered Sprint contains one driver") { repo.state(partial).rows.size == 1 }
            repeat(2) { index ->
                main { repo.refresh(setOf(board, teams), emptySet()) }
                await("manual attempt ${index + 1} for the partial version") {
                    fixture.hits[board] == index + 1 && fixture.hits[teams] == index + 1 &&
                        repo.refreshStatus(board) == F1RefreshStatus.SUCCESS && repo.refreshStatus(teams) == F1RefreshStatus.SUCCESS
                }
            }
            assertEquals(F1ScoringExecution.COMPLETE, main { repo.state(board).scoring?.execution })
            main { repo.refresh(setOf(sprint), emptySet()) }
            await("newly known scorers invalidate the completed attempt for both boards") {
                repo.state(sprint).rows.size == F1Fixture.drivers.size &&
                    repo.state(board).scoring?.remaining == 2 && repo.state(teams).scoring?.remaining == 2
            }
            main { repo.refresh(setOf(board, teams), emptySet()) }
            await("one full-version attempt per board") {
                repo.state(board).scoring?.remaining == 1 && repo.state(teams).scoring?.remaining == 1
            }
            main { repo.refresh(setOf(sprint), emptySet()) }
            await("duplicate complete response") { fixture.hits[sprint] == 2 && repo.refreshStatus(sprint) == F1RefreshStatus.SUCCESS }
            assertEquals(1, main { repo.state(board).scoring?.remaining })
        } finally { main { leases.forEach(AutoCloseable::close); service.close() } }

        fixture.clock = fixture.now().plusSeconds(900)
        val restored = reopen()
        val restoredRepo = main { restored.repository }
        val restoredLeases = main {
            restored.start()
            listOf(restored.observeSeason(year), restoredRepo.watch(board) {}, restoredRepo.watch(teams) {})
        }
        try {
            await("full version and remaining attempt recover without re-reading Sprint or starting in manual mode") {
                restoredRepo.state(board).scoring?.remaining == 1 && restoredRepo.state(teams).scoring?.remaining == 1
            }
            assertEquals(3, fixture.hits[board])
            assertEquals(3, fixture.hits[teams])
            main { restoredRepo.update(restoredRepo.preferences.copy(refresh = F1RefreshMode.AUTO)) }
            await("only the outstanding check runs for each board") {
                fixture.hits[board] == 4 && fixture.hits[teams] == 4 &&
                    restoredRepo.state(board).scoring?.execution == F1ScoringExecution.COMPLETE &&
                    restoredRepo.state(teams).scoring?.execution == F1ScoringExecution.COMPLETE
            }
        } finally { main { restoredLeases.forEach(AutoCloseable::close); restored.close() } }
    }

    @Test fun manualSessionRechecksBoardAfterLateEvidenceAndKeepsOtherOwner() = isolated { context ->
        val current = LocalDate.now().year
        val year = current - 1
        val fixture = F1Fixture(current).apply { unknownSprintFormat = true }
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repository = main { service.repository }
        val initial = main { service.start(); service.observeSeason(year) }
        val board = F1Query(F1Kind.DRIVERS_TABLE, year, 2)
        val evidence = F1Query(F1Kind.SPRINT, year)
        val releaseEvidence = CountDownLatch(1)
        val revalidationStarted = CountDownLatch(1)
        val releaseRevalidation = CountDownLatch(1)
        lateinit var first: F1Subscriptions
        lateinit var second: F1Subscriptions
        val sessions = mutableListOf<F1Subscriptions>()
        val unrelated = board.copy(round = 3)
        fixture.transform = { query, response ->
            if (query == evidence) releaseEvidence.await(18, TimeUnit.SECONDS)
            if (query == board && fixture.hits[board] == 2) {
                revalidationStarted.countDown()
                releaseRevalidation.await(18, TimeUnit.SECONDS)
            }
            response
        }
        try {
            await("historical schedule loaded") { service.season(year) != null }
            main {
                val (gp1, gp2) = service.season(year)!!.rounds
                repository.update(F1Preferences(spoilers = true, refresh = F1RefreshMode.MANUAL, revealed = setOf(
                    gp1.publicationKey(F1Kind.RESULTS), gp2.publicationKey(F1Kind.RESULTS), gp2.publicationKey(F1Kind.SPRINT))))
                val wanted = repository.boardEvidence(board) + board
                first = F1Subscriptions(repository) { first.bind(setOf(year), wanted, board) }
                second = F1Subscriptions(repository) { second.bind(setOf(year), wanted, board) }
                sessions += listOf(first, second)
                first.activate()
                second.activate()
                first.bind(setOf(year), wanted, board)
                second.bind(setOf(year), wanted, board)
                assertTrue(first.refresh())
                assertTrue(second.refresh())
            }
            await("first board response stays hidden while evidence is pending") {
                repository.refreshStatus(board) == F1RefreshStatus.SUCCESS &&
                    repository.state(board).availability == F1Availability.HIDDEN &&
                    second.refreshSummary()?.contains("部分已取得") == true
            }
            main {
                assertTrue(repository.state(board).rows.isEmpty())
                first.bind(setOf(year), setOf(unrelated), unrelated)
                first.release()
                service.budget.hold(fixture.now().plusSeconds(120))
            }
            releaseEvidence.countDown()
            await("board revalidation waits for shared backoff") {
                second.refreshSummary()?.contains("等待退避结束") == true &&
                    repository.state(board).availability == F1Availability.HIDDEN
            }
            assertEquals(1, fixture.hits[board])
            assertNull(fixture.hits[unrelated])
            main { fixture.clock = fixture.now().plusSeconds(120); repository.reevaluate() }
            assertTrue(revalidationStarted.await(7, TimeUnit.SECONDS))
            main {
                assertTrue(repository.state(board).rows.isEmpty())
                assertNotEquals("当前内容已完成刷新", second.refreshSummary())
            }
            releaseRevalidation.countDown()
            await("remaining owner finishes one revalidation and displays the verified board") {
                repository.state(board).rowsAtRound(2).isNotEmpty() && second.refreshSummary() == "当前内容已完成刷新"
            }
            main {
                repeat(3) { second.bind(setOf(year), repository.boardEvidence(board) + board, board) }
            }
            assertEquals(2, fixture.hits[board])
            assertEquals(1, fixture.hits[evidence])

            val otherYear = year - 1
            val unverifiable = board.copy(season = otherYear)
            fixture.missingSprint = true
            main {
                second.release()
                val localKeys = repository.preferences.revealed.map { it.replaceFirst("$year/", "$otherYear/") }.toSet()
                repository.update(repository.preferences.copy(revealed = repository.preferences.revealed + localKeys))
                second = F1Subscriptions(repository) {
                    second.bind(setOf(otherYear), repository.boardEvidence(unverifiable) + unverifiable, unverifiable)
                }
                sessions += second
                second.activate()
                second.bind(setOf(otherYear), setOf(unverifiable), unverifiable)
                assertTrue(second.refresh())
            }
            await("missing Sprint remains protected and operation terminates") {
                repository.state(unverifiable).availability == F1Availability.HIDDEN &&
                    fixture.hits[evidence.copy(season = otherYear)] == 1 &&
                    second.refreshSummary() == "当前内容已完成刷新"
            }
            assertEquals(1, fixture.hits[unverifiable])
        } finally {
            releaseEvidence.countDown()
            releaseRevalidation.countDown()
            main {
                sessions.forEach(F1Subscriptions::release)
                initial.close()
                service.close()
            }
        }
    }

    @Test fun historicalFinalitySurvivesScoreDiscoveryAndRestartButWithholdsKnownCorrection() = isolated { context ->
        val current = LocalDate.now().year
        val year = current - 1
        val fixture = F1Fixture(current)
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val teamBoard = F1Query(F1Kind.TEAMS_TABLE, year)
        val race = F1Query(F1Kind.RESULTS, year, 4)
        val earlier = board.copy(round = 3)
        val earlierTeam = teamBoard.copy(round = 3)
        fun reopen() = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val first = reopen()
        val repo = main { first.repository }
        val leases = main {
            first.start()
            repo.update(F1Preferences(refresh = F1RefreshMode.MANUAL))
            listOf(first.observeSeason(year)) + listOf(board, teamBoard, earlier, earlierTeam).map { repo.watch(it) {} }
        }
        try {
            main { repo.refresh(setOf(board, teamBoard, earlier, earlierTeam), setOf(year)) }
            await("final standings and schedule") {
                repo.state(board).rows.isNotEmpty() && repo.state(teamBoard).rows.isNotEmpty() &&
                    repo.state(earlier).rows.isNotEmpty() && repo.state(earlierTeam).rows.isNotEmpty() && first.season(year) != null
            }
            val published = F1DataState(F1Availability.READY, fetchF1Snapshot(race, fixture, fixture::now) { true })
            main {
                assertNull(repo.state(board).scoring)
                assertNull(repo.seasonChampion(board, repo.state(board), repo::state))
                assertEquals("norris", repo.seasonChampion(board, repo.state(board)) { if (it == race) published else repo.state(it) }?.objectId())
                assertEquals("mclaren", repo.seasonChampion(teamBoard, repo.state(teamBoard)) { if (it == race) published else repo.state(it) }?.objectId())
                assertNull(repo.seasonChampion(board, repo.state(earlier)) { published })
                assertNull(repo.seasonChampion(board, repo.state(board).copy(safeHistory = true)) { published })
            }
            val raceLease = main { repo.watch(race, {}).also { repo.refresh(setOf(race), emptySet()) } }
            try {
                await("browsing finale creates a ledger without changing finality") {
                    repo.state(board).scoring?.confirmation == F1ScoringConfirmation.UNCONFIRMED &&
                        repo.seasonChampion(board, repo.state(board), repo::state)?.objectId() == "norris"
                }
            } finally { main { raceLease.close() } }
        } finally { main { leases.forEach(AutoCloseable::close); first.close() } }

        val reopened = reopen()
        val restored = main { reopened.repository }
        val restoredLeases = main {
            reopened.start()
            listOf(reopened.observeSeason(year), restored.watch(board) {}, restored.watch(race) {}, restored.watch(earlier) {})
        }
        try {
            await("same finality after both disk snapshots and scoring ledger are restored") {
                restored.state(board).scoring != null &&
                    restored.seasonChampion(board, restored.state(board), restored::state)?.objectId() == "norris"
            }
            main {
                fixture.pointsCorrection = -3
                restored.refresh(setOf(race), emptySet())
            }
            await("known correction withholds finality") {
                restored.state(race).rows.any { it.points()?.toInt() == 22 } &&
                    restored.seasonChampion(board, restored.state(board), restored::state) == null
            }
            main { restored.refresh(setOf(board), emptySet()) }
            await("fresh board response alone does not resolve known correction") {
                restored.refreshStatus(board) == F1RefreshStatus.SUCCESS &&
                    restored.seasonChampion(board, restored.state(board), restored::state) == null
            }
            main { restored.update(restored.preferences.copy(spoilers = true)) }
            assertTrue(main { restored.state(board).rows.isEmpty() })
        } finally { main { restoredLeases.forEach(AutoCloseable::close); reopened.close() } }
    }

    @Test fun sprintFinaleRejectsOldAndUncorroboratedStandingsAcrossRestart() = isolated { context ->
        val year = LocalDate.now().year - 1
        val beforeRace = Instant.parse("$year-07-10T11:00:00Z")
        val fixture = F1Fixture(year).apply {
            sprintRound = 4
            latestBoardRound = 4
            servedThrough = 4
            resultsAvailable = false
            clock = beforeRace
        }
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val previous = board.copy(round = 3)
        val result = F1Query(F1Kind.RESULTS, year, 4)
        val sprint = result.copy(kind = F1Kind.SPRINT)
        fun evidenceService() = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val initial = evidenceService()
        val repo = main { initial.repository }
        val watches = main {
            initial.start()
            repo.update(F1Preferences(refresh = F1RefreshMode.MANUAL))
            listOf(initial.observeSeason(year)) + listOf(board, previous, result, sprint).map { repo.watch(it) {} }
        }
        try {
            main { initial.refresh(year) }
            await("finale Sprint schedule") { initial.season(year)?.rounds?.lastOrNull()?.hasSprint() == true }
            // Model an already published Sprint, while the main-race endpoint is still empty.
            fixture.resultsAvailable = true
            main { repo.refresh(setOf(sprint), emptySet()) }
            await("Sprint published before the finale race") { repo.state(sprint).rows.isNotEmpty() }
            fixture.resultsAvailable = false
            main { repo.refresh(setOf(board, previous), emptySet()) }
            await("same-round standings cached before race") { repo.state(board).snapshot?.at == beforeRace }
            main {
                fixture.clock = Instant.parse("$year-07-10T16:00:00Z")
                repo.refresh(setOf(result), emptySet())
            }
            await("planned race time has passed and the race still has no published results") {
                repo.refreshStatus(result) == F1RefreshStatus.SUCCESS && repo.state(result).rows.isEmpty()
            }
            main {
                fixture.clock = Instant.parse("${year + 1}-01-12T11:00:00Z")
                fixture.resultsAvailable = true
                repo.refresh(setOf(result), emptySet())
            }
            await("final race published after rollover") { repo.state(result).rows.isNotEmpty() }
            assertNull(main { repo.seasonChampion(board, repo.state(board), repo::state) })
        } finally { main { watches.forEach(AutoCloseable::close); initial.close() } }

        val restoredService = evidenceService()
        val restored = main { restoredService.repository }
        val restoredWatches = main {
            restoredService.start()
            listOf(restoredService.observeSeason(year)) + listOf(result, previous, board).map { restored.watch(it) {} }
        }
        try {
            await("final race and the pre-race standings restored") {
                restored.state(result).rows.isNotEmpty() && restored.state(board).snapshot?.at == beforeRace &&
                    restored.state(previous).rows.isNotEmpty() && restoredService.season(year) != null
            }
            assertNull(main { restored.seasonChampion(board, restored.state(board), restored::state) })

            fixture.transform = { query, payload ->
                if (query == board) payload.replace("\"wins\":4", "\"wins\":3") else payload
            }
            main { restored.refresh(setOf(board), emptySet()) }
            await("fresh response still carries a Sprint-only race-win total") {
                restored.refreshStatus(board) == F1RefreshStatus.SUCCESS &&
                    restored.state(board).rows.firstOrNull()?.data?.f1Int("wins") == 3
            }
            assertNull(main { restored.seasonChampion(board, restored.state(board), restored::state) })

            fixture.transform = { query, payload ->
                if (query != board) payload else JSONObject(payload).apply {
                    val rows = getJSONObject("MRData").getJSONObject("StandingsTable")
                        .getJSONArray("StandingsLists").getJSONObject(0).getJSONArray("DriverStandings")
                    rows.getJSONObject(0).put("position", 2).put("points", 101)
                    rows.getJSONObject(1).put("position", 1).put("points", 104)
                }.toString()
            }
            main { restored.refresh(setOf(board), emptySet()) }
            await("confirmed win increment and authoritative new standings leader") {
                restored.seasonChampion(board, restored.state(board), restored::state)?.objectId() == "leclerc"
            }
            main { restored.update(restored.preferences.copy(spoilers = true)) }
            assertNull(main { restored.seasonChampion(board, restored.state(board), restored::state) })
        } finally { main { restoredWatches.forEach(AutoCloseable::close); restoredService.close() } }
    }

    @Test fun safePriorBoardSurvivesHiddenSprintWeekendAndClearingDiscardsLateResponse() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year).apply {
            servedThrough = 2
            latestBoardRound = 2
            clock = Instant.parse("$year-05-26T17:00:00Z")
        }
        val service = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repository = main { service.repository }
        val season = main { service.start(); service.observeSeason(year) }
        await("schedule") { service.season(year) != null }
        val (last, current) = main { service.season(year)!!.rounds.take(2) }
        val latest = F1Query(F1Kind.DRIVERS_TABLE, year)
        val race = checkNotNull(last.query(F1Kind.RESULTS))
        val sprint = checkNotNull(current.query(F1Kind.SPRINT))
        val watches = main { listOf(latest, race, sprint).map { repository.watch(it) {} }.toMutableList() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            await("race, sprint and board snapshots") {
                listOf(latest, race, sprint).all { repository.state(it).rows.isNotEmpty() }
            }
            val safe = main {
                repository.update(F1Preferences(spoilers = true))
                assertTrue(repository.reveal(last, F1Kind.RESULTS))
                assertTrue(repository.reveal(current, F1Kind.SPRINT))
                assertEquals(F1Availability.HIDDEN, repository.state(latest).availability)
                val previous = checkNotNull(repository.fallbackBoard(latest))
                assertEquals(1, previous.round)
                watches += repository.watch(previous) {}
                previous
            }
            await("verified safe standings R1") { repository.state(safe).rows.isNotEmpty() }
            assertTrue(main { repository.state(latest).rows.isEmpty() })
            val pit = checkNotNull(last.query(F1Kind.PIT))
            fixture.transform = { request, body ->
                if (request == pit) {
                    entered.countDown()
                    try { release.await(8, TimeUnit.SECONDS) } catch (_: InterruptedException) { /* late source */ }
                }
                body
            }
            main {
                repository.update(repository.preferences.copy(refresh = F1RefreshMode.MANUAL))
                watches += repository.watch(pit) {}
                repository.refresh(setOf(pit), emptySet())
            }
            assertTrue(entered.await(6, TimeUnit.SECONDS))
            val cleared = CountDownLatch(1)
            main { repository.clearCache { assertTrue(it); cleared.countDown() } }
            release.countDown()
            assertTrue(cleared.await(6, TimeUnit.SECONDS))
            assertTrue(main { repository.state(pit).rows.isEmpty() })
            assertTrue(File(context.filesDir, "f1-center").listFiles().orEmpty().none { it.name.endsWith(".json") })
        } finally {
            release.countDown()
            main { watches.forEach(AutoCloseable::close); season.close(); service.close() }
        }
    }

    @Test fun reviewedPortalStoresF1PreferencesWithoutChangingCalendarOverlay() = isolated { context ->
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val cutoff = fixture.now().minusSeconds(86_400)
        val revealed = setOf("$year/japanese/suzuka/RESULTS")
        assertTrue(F1Storage(context).save(F1Settings(center = F1Preferences(protectFrom = cutoff, revealed = revealed))))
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
                assertEquals(cutoff, service.settings.center.protectFrom)
                assertEquals(revealed, service.settings.center.revealed)
                assertEquals(30, service.settings.reminders.lead)
                assertEquals(setOf(F1SessionType.QUALIFYING, F1SessionType.SPRINT), service.settings.reminders.types)
                assertThrows(com.dormpanel.app.lan.SettingsEntryError::class.java) { portal.prepare(values) }
            } finally { service.close() }
        }
        val restored = F1Storage(context).settings().center
        assertTrue(restored.spoilers)
        assertEquals(cutoff, restored.protectFrom)
        assertEquals(revealed, restored.revealed)
    }

    @Test fun oneManualPageRefreshLoadsColdScheduleAndResultAndDoesNotAuthorizeNewTarget() = isolated { context ->
        assumeTrue("Use the dedicated F1 test APK", instrumentation.targetContext.packageName.endsWith(".f1center"))
        val year = LocalDate.now().year
        val historical = year - 4
        val race = F1Query(F1Kind.RESULTS, historical, 1)
        val other = F1Query(F1Kind.RESULTS, historical, 3)
        val lap = F1Query(F1Kind.LAPS, historical - 1, 4)
        val fixture = F1Fixture(year).apply { latestBoardRound = 2; unknownSprintFormat = true; missingSprint = true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val network = F1TestNetwork()
        fixture.transform = { query, response ->
            if (query == race) {
                entered.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
            response
        }
        assertTrue(F1Storage(context).save(F1Settings(center = F1Preferences(refresh = F1RefreshMode.MANUAL))))
        F1CalendarService.overrideFactory = { F1CalendarService(context, fixture, network, fixture::now) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: DashboardViewModel
                lateinit var root: ViewGroup
                scenario.onActivity {
                    model = ViewModelProvider(it)[DashboardViewModel::class.java]
                    root = it.findViewById(R.id.page_container)
                }
                await("dashboard available") { model.stateHolder.editVersion != null }
                setupCards(scenario, model, listOf(F1CardType.LINK))
                main { assertTrue(root.findViewWithTag<View>("card-f1_link").performClick()) }
                val center = main { root.getChildAt(root.childCount - 1) as F1CenterView }
                main {
                    assertEquals(F1RefreshMode.MANUAL, center.prefs.refresh)
                    model.f1Calendar.budget.hold(fixture.now().plusSeconds(120))
                    center.go(F1Destination(F1Section.RESULTS, historical, "japanese", F1Kind.RESULTS))
                }
                awaitText(center, "尚未加载")
                assertEquals(0, fixture.hits[race] ?: 0)
                click(center, "刷新")
                click(center, "刷新")
                awaitText(center, "等待退避结束")
                main {
                    fixture.clock = fixture.now().plusSeconds(120)
                    center.calendar.refreshOnResume()
                    center.repository.reevaluate()
                }
                assertTrue("current page result started after the schedule", entered.await(7, TimeUnit.SECONDS))
                awaitText(center, "部分已取得")
                main { assertFalse(texts(center).any { it.contains("当前内容已完成刷新") }) }
                capture("review-131-round2-01-manual-dependency")
                release.countDown()
                awaitText(center, "Finished")
                awaitText(center, "当前内容已完成刷新")
                assertEquals(1, fixture.hits[race])
                main {
                    model.f1Calendar.budget.hold(fixture.now().plusSeconds(120))
                    center.go(F1Destination(F1Section.RESULTS, historical, "japanese", F1Kind.RESULTS))
                }
                click(center, "刷新")
                awaitText(center, "等待退避结束")
                main {
                    center.go(F1Destination(F1Section.RESULTS, historical, "chinese", F1Kind.RESULTS))
                    fixture.clock = fixture.now().plusSeconds(120)
                    center.calendar.refreshOnResume()
                    center.repository.reevaluate()
                }
                awaitText(center, "尚未加载")
                assertEquals(0, fixture.hits[other] ?: 0)
                assertEquals(1, fixture.hits[race])
                main { center.go(F1Destination(F1Section.RESULTS, historical - 1, "british", F1Kind.LAPS)) }
                click(center, "刷新")
                awaitChart(center)
                awaitText(center, "当前内容已完成刷新")
                assertTrue((fixture.hits[lap] ?: 0) > 0)

                main {
                    center.repository.update(center.prefs.copy(spoilers = true))
                    center.go(F1Destination(F1Section.RESULTS, year, "japanese", F1Kind.RESULTS))
                }
                click(center, "刷新")
                click(center, "成绩已发布 · 揭晓正赛")
                onView(withText("揭晓")).perform(tap())
                awaitText(center, "Finished")
                main { center.go(F1Destination(F1Section.STANDINGS, year)) }
                click(center, "刷新")
                awaitText(center, "R1 后 · 防剧透")
                awaitText(center, "当前内容已完成刷新")
                assertEquals(1, fixture.hits[F1Query(F1Kind.DRIVERS_TABLE, year, 1)])
                assertEquals(1, fixture.hits[F1Query(F1Kind.SPRINT, year)])

                main { center.setActive(false) }
                await("no network lease after page stops") { network.listeners.isEmpty() }
            }
        } finally {
            release.countDown()
            F1CalendarService.overrideFactory = null
        }
    }

    @Test fun settingsDiagnoseCorruptLedgerAndClearItWithoutChangingSpoilerPreferences() = isolated { context ->
        assumeTrue("Use the dedicated F1 test APK", instrumentation.targetContext.packageName.endsWith(".f1center"))
        val year = LocalDate.now().year
        val fixture = F1Fixture(year)
        val board = F1Query(F1Kind.DRIVERS_TABLE, year)
        val race = F1Query(F1Kind.RESULTS, year, 1)
        val saved = F1Preferences(spoilers = true, refresh = F1RefreshMode.MANUAL, drivers = setOf("norris"),
            revealed = setOf("$year/japanese/suzuka/RESULTS"), protectFrom = fixture.now())
        val initial = F1CalendarService(context, fixture, F1TestNetwork(), fixture::now)
        val repo = main { initial.repository }
        val leases = mutableListOf(main { initial.start(); initial.observeSeason(year) })
        try {
            await("baseline schedule") { initial.season(year) != null }
            main { leases += repo.watch(board) {} }
            await("baseline board cache") { repo.state(board).snapshot?.scoringScope != null }
            main {
                repo.update(saved)
                assertTrue(repo.state(board).rows.isNotEmpty())
            }
        } finally { main { leases.forEach(AutoCloseable::close); initial.close() } }
        val ledger = File(context.filesDir, "f1-center/scoring-ledger")
        ledger.writeText("{invalid ledger")
        F1CalendarService.overrideFactory = { F1CalendarService(context, fixture, F1TestNetwork(), fixture::now) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: DashboardViewModel
                lateinit var root: ViewGroup
                scenario.onActivity {
                    model = ViewModelProvider(it)[DashboardViewModel::class.java]
                    root = it.findViewById(R.id.page_container)
                }
                await("dashboard available") { model.stateHolder.editVersion != null }
                setupCards(scenario, model, listOf(F1CardType.LINK))
                main { assertTrue(root.findViewWithTag<View>("card-f1_link").performClick()) }
                val center = main { root.getChildAt(root.childCount - 1) as F1CenterView }
                main { center.go(F1Destination(F1Section.SETTINGS)) }
                awaitText(center, "F1 计分记录损坏")
                awaitText(center, "可清理赛事数据缓存")
                capture("review-131-round3-01-corrupt-ledger")
                main {
                    assertEquals(saved, center.prefs)
                    center.go(F1Destination(F1Section.STANDINGS, year))
                }
                awaitText(center, "防剧透 · 内容已隐藏")
                main {
                    assertTrue(center.repository.state(board).rows.isEmpty())
                    assertTrue(center.repository.online)
                    center.go(F1Destination(F1Section.SETTINGS))
                }
                click(center, "清理赛事数据缓存")
                onView(withText("清理")).perform(tap())
                await("cleared cache and diagnostic without preference changes") {
                    !center.repository.scoringLedgerCorrupt && texts(center).none { it.contains("计分记录损坏") } &&
                        center.prefs == saved
                }
                main { center.go(F1Destination(F1Section.RESULTS, year, "japanese", F1Kind.RESULTS)) }
                click(center, "刷新")
                awaitText(center, "Finished")
                assertTrue(F1ScoringLedger.decode(ledger.readText()).observations.isNotEmpty())
                main {
                    assertTrue(center.repository.state(race).rows.isNotEmpty())
                    center.go(F1Destination(F1Section.SETTINGS))
                    assertFalse(texts(center).any { it.contains("计分记录损坏") })
                    assertEquals(saved, center.prefs)
                }
            }
        } finally { F1CalendarService.overrideFactory = null }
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
                awaitText(center, "车手 · 年度冠军")
                awaitText(center, "车队 · 年度冠军")
                capture("review-131-round3-02-season-champions")
                main { center.go(F1Destination(F1Section.OVERVIEW, year - 1)) }
                awaitText(center, "年度冠军 · Lando Norris")
                main { center.go(F1Destination(F1Section.HISTORY, year - 1)) }
                awaitText(center, "车手 · 年度冠军")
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
                    assertTrue(texts(center).any { it == "成绩已发布 · 揭晓正赛" })
                    assertFalse(texts(center).any { it.contains("Finished") || it.contains("Lando Norris") })
                }
                capture("review-131-01-hidden-race")
                main {
                    center.go(F1Destination(F1Section.SETTINGS, year))
                    center.spoilerReviewYear = year
                    center.render()
                }
                awaitText(center, "可批量确认")
                capture("review-131-02-spoiler-settings")
                main {
                    val last = model.f1Calendar.season(year)!!.rounds.first()
                    assertTrue(model.f1Calendar.repository.reveal(last, F1Kind.RESULTS))
                    fixture.latestBoardRound = 2
                    center.go(F1Destination(F1Section.STANDINGS, year))
                    center.requestRefresh()
                }
                awaitText(center, "R1 后 · 防剧透")
                capture("review-131-round2-02-safe-board")
                val beforeOffline = fixture.now()
                main {
                    network.set(false)
                    fixture.clock = beforeOffline.plusSeconds(31 * 24 * 3600)
                }
                awaitText(center, "R1 后 · 防剧透 · 离线 · 缓存过期")
                capture("review-131-round2-03-safe-board-offline")
                main {
                    fixture.clock = beforeOffline
                    network.set(true)
                    center.go(F1Destination(F1Section.SETTINGS, year))
                }
                click(center, "防剧透 · 已开启")
                onView(withText("从当前赛事开始 · 复核此前成绩")).perform(tap())
                onView(withText("保存并检查历史场次")).perform(tap())
                awaitText(center, "起点之前的成绩仍需确认")
                capture("review-131-round2-04-protection-start")
                main {
                    val before = center.prefs
                    assertNotNull(before.protectFrom)
                    val backup = com.dormpanel.app.lan.standardBackupSections(
                        context, model.dataSource.weatherServices, model.f1Calendar).getValue("f1")
                    val exported = backup.capture()
                    val savedCenter = exported.getJSONObject("f1Center")
                    assertFalse(savedCenter.has("protectFrom"))
                    assertFalse(savedCenter.has("revealedSessions"))
                    savedCenter.put("time", "UTC")
                    backup.validate(exported)
                    assertNull(backup.restore(exported))
                    assertEquals(F1TimeMode.UTC, center.prefs.time)
                    assertEquals(before.protectFrom, center.prefs.protectFrom)
                    assertEquals(before.revealed, center.prefs.revealed)
                }
                val earlierClock = fixture.clock
                main {
                    model.f1Calendar.repository.update(model.f1Calendar.repository.preferences.copy(spoilers = false))
                    fixture.clock = Instant.parse("$year-05-26T13:01:00Z")
                    center.go(F1Destination(F1Section.OVERVIEW, year))
                }
                awaitText(center, "下一目标 · 中国大奖赛")
                awaitText(center, "等待成绩发布")
                capture("review-131-03-weekend-and-next")
                main { fixture.clock = earlierClock }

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
                main {
                    fixture.sprintRound = 3
                    fixture.clock = Instant.parse("$year-05-11T11:45:00Z")
                    model.f1Calendar.repository.update(model.f1Calendar.repository.preferences.copy(target = F1Target.SPRINT))
                    model.f1Calendar.refresh(year)
                    assertTrue(model.stateHolder.resize("card-f1_overview", CardSize(3, 2)) is LayoutMutationResult.Success)
                }
                val overviewCard = main { root.findViewWithTag<View>("card-f1_overview") }
                awaitText(overviewCard, "中国大奖赛")
                awaitText(overviewCard, "冲刺赛 · 06-15")
                awaitText(overviewCard, "本周末 · 日本大奖赛")
                capture("review-131-round2-05-compact-target")
                main {
                    fixture.sprintRound = 2
                    fixture.clock = earlierClock
                    model.f1Calendar.repository.update(model.f1Calendar.repository.preferences.copy(target = F1Target.ANY))
                    model.f1Calendar.refresh(year)
                }
                await("default schedule restored") { model.f1Calendar.season(year)?.rounds?.get(1)?.hasSprint() == true }
                main { assertTrue(root.findViewWithTag<View>("card-f1_overview").performLongClick()) }
                onView(withText("目标 · 跟随 F1 设置 ▾")).perform(tap())
                onView(withText("指定分站及场次")).perform(tap())
                onView(withText("分站 · 跟随下一站 ▾")).perform(tap())
                onView(withText("澳大利亚大奖赛")).perform(tap())
                capture("review-131-05-fixed-binding")
                onView(withText("保存")).perform(tap())
                await("pinned season saved") {
                    model.stateHolder.state.cards.singleOrNull { it.id == "card-f1_overview" }?.let {
                        F1CardConfig.read(it.configurationJson).year == year
                    } == true
                }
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
    @Volatile var clock = Instant.parse("$year-05-25T08:00:00Z")
    @Volatile var lapCount = 52
    @Volatile var unknownSprintFormat = false
    @Volatile var missingSprint = false
    @Volatile var sprintRound = 2
    @Volatile var pointsCorrection = 0
    @Volatile var servedThrough = 1
    @Volatile var latestBoardRound = 1
    @Volatile var resultsAvailable = true
    @Volatile var transform: (F1Query, String) -> String = { _, response -> response }
    fun now() = clock

    override fun fetch(year: Int, previousFeed: F1Feed?): F1Payload {
        val races = (1..4).map { race(year, it) }
        return F1Payload(F1Feed.JOLPICA, envelope(100, 0, races.size, "RaceTable",
            JSONObject().put("season", year).put("Races", JSONArray(races))))
    }

    override fun fetch(query: F1Query, offset: Int, limit: Int): String {
        hits.merge(query, 1, Int::plus)
        if (reject) throw SocketException("fixture disconnected")
        val y = query.season ?: year
        val r = query.round ?: when {
            query.kind in f1BoardKinds && y < year -> 4
            query.kind in f1BoardKinds -> latestBoardRound
            query.kind == F1Kind.SPRINT -> sprintRound
            else -> 1
        }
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
                val all = (1..lapCount).flatMap { lap -> drivers.mapIndexed { index, d ->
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
                val finished = if (!resultsAvailable || query.kind == F1Kind.SPRINT && missingSprint || query.round != null && r > servedThrough && y == year) emptyList() else filtered.map { d ->
                    val i = drivers.indexOf(d)
                    val base = JSONObject().put("Driver", person(d)).put("Constructor", team(d)).put("number", i + 4)
                        .put("position", i + 1).put("positionText", (i + 1).toString())
                    if (query.kind == F1Kind.QUALIFYING) base.put("Q1", "1:28.03$i").put("Q2", "1:27.03$i")
                        .put("Q3", "1:26.03$i")
                    else base.put("grid", (i + 1) % 6 + 1).put("laps", 52).put("status", "Finished")
                        .put("points", 25 - 3 * i + pointsCorrection).put("Time", JSONObject().put("time", if (i == 0) "1:28:39.324" else "+${i * 4}.341"))
                        .put("FastestLap", JSONObject().put("rank", i + 1).put("Time", JSONObject().put("time", "1:31.25$i")))
                }
                total = finished.size
                if (finished.isEmpty()) emptyList() else listOf(race(y, r).put(checkNotNull(query.kind.nested), JSONArray(paged(finished))))
            }
        }
        val flat = query.kind.nested == null
        if (flat) total = groups.size
        return transform(query, envelope(limit, offset, total, query.kind.table,
            table.put(query.kind.collection, JSONArray(if (flat) paged(groups) else groups))))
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
                if (round == sprintRound && !unknownSprintFormat) put("SprintQualifying", session(date.minusDays(1), "11:30:00Z"))
                    .put("Sprint", session(date, "09:00:00Z"))
                else put("SecondPractice", session(date.minusDays(1), "11:30:00Z"))
                    .apply {
                        if (!(round == sprintRound && unknownSprintFormat)) {
                            put("ThirdPractice", session(date.minusDays(1), "13:00:00Z"))
                        }
                    }
            }
    }

    private fun person(d: Driver) = JSONObject().put("driverId", d.id).put("givenName", d.given)
        .put("familyName", d.family).put("code", d.code).put("dateOfBirth", "1999-11-13").put("nationality", "European")
    private fun team(d: Driver) = JSONObject().put("constructorId", d.team).put("name", d.name).put("nationality", "European")

    private fun envelope(limit: Int, offset: Int, total: Int, table: String, block: JSONObject) =
        JSONObject().put("MRData", JSONObject().put("series", "f1").put("limit", limit).put("offset", offset)
            .put("total", total).put(table, block)).toString()
}
