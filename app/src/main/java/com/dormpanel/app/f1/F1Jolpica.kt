package com.dormpanel.app.f1

import java.io.IOException
import java.time.Duration
import java.time.Instant

/** Also used by the calendar service, including its alarm receiver instance. */
internal val f1JolpicaBudget = F1RequestBudget()

internal class F1RequestBudget {
    private val calls = ArrayDeque<Instant>()
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    fun observe(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }
    @Volatile var retryAt: Instant = Instant.MIN
        private set

    @Synchronized fun acquire(now: Instant) {
        while (calls.isNotEmpty() && calls.first() <= now.minusSeconds(3600)) calls.removeFirst()
        val hour = if (calls.size >= 360) calls.first().plusSeconds(3600) else Instant.MIN
        val burst = calls.lastOrNull()?.plusMillis(350) ?: Instant.MIN
        if (hour > now) hold(hour)
        requireAvailable(now)
        // A short wait runs only on the HTTP worker and keeps all callers below the burst ceiling.
        if (now < burst) Thread.sleep(Duration.between(now, burst).toMillis().coerceAtLeast(1))
        calls.addLast(maxOf(now, burst))
    }

    fun requireAvailable(now: Instant) {
        val hold = retryAt
        if (now < hold) throw F1HttpException(429, Duration.between(now, hold), budgetBlocked = true)
    }

    fun observeFailure(error: Throwable, now: Instant) {
        if (error is F1HttpException && error.holdRetry && !error.budgetBlocked) {
            hold(runCatching { now.plus(f1RetryDelay(1, error)) }.getOrDefault(Instant.MAX))
        }
    }

    @Synchronized fun hold(until: Instant) {
        if (until > retryAt) {
            retryAt = until
            listeners.forEach { it() }
        }
    }
}

internal enum class F1Kind(
    val endpoint: String, val table: String, val collection: String, val nested: String? = null,
    val earliest: Int = 1950, val maxRows: Int = 6000,
) {
    RACES("races", "RaceTable", "Races", maxRows = 2000),
    RESULTS("results", "RaceTable", "Races", "Results"),
    QUALIFYING("qualifying", "RaceTable", "Races", "QualifyingResults"),
    SPRINT("sprint", "RaceTable", "Races", "SprintResults", 2021),
    DRIVERS_TABLE("driverstandings", "StandingsTable", "StandingsLists", "DriverStandings"),
    TEAMS_TABLE("constructorstandings", "StandingsTable", "StandingsLists", "ConstructorStandings", 1958),
    DRIVERS("drivers", "DriverTable", "Drivers", maxRows = 1200),
    TEAMS("constructors", "ConstructorTable", "Constructors", maxRows = 500),
    CIRCUITS("circuits", "CircuitTable", "Circuits", maxRows = 300),
    LAPS("laps", "RaceTable", "Races", "Laps", 1996, 3500),
    PIT("pitstops", "RaceTable", "Races", "PitStops", 2011, 500),
    SEASONS("seasons", "SeasonTable", "Seasons", maxRows = 150),
    STATUS("status", "StatusTable", "Status", maxRows = 300),
}

internal enum class F1Filter(val path: String) {
    DRIVER("drivers"), TEAM("constructors"), CIRCUIT("circuits"), FASTEST("fastest")
}

internal data class F1Query(
    val kind: F1Kind, val season: Int? = null, val round: Int? = null,
    val filters: Map<F1Filter, String> = emptyMap(),
) {
    init {
        require(season == null || season in 1950..2200)
        require(round == null || season != null && round in 1..100)
        require(filters.values.all { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) })
        require(kind !in setOf(F1Kind.LAPS, F1Kind.PIT) || round != null)
        require(kind !in setOf(F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE) || season != null)
    }
    val supported get() = season == null || season >= kind.earliest
    val path get() = (listOfNotNull(season, round).map { it.toString() } +
        filters.toSortedMap().flatMap { (filter, value) -> listOf(filter.path, value) } +
        "${kind.endpoint}.json").joinToString("/")
    val containsResults get() = kind in setOf(
        F1Kind.RESULTS, F1Kind.SPRINT, F1Kind.QUALIFYING, F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE,
        F1Kind.LAPS, F1Kind.PIT, F1Kind.STATUS,
    )
}

internal fun interface F1PageSource {
    fun fetch(query: F1Query, offset: Int, limit: Int): String
}

internal class F1InvalidResponse(message: String) : IOException(message)
