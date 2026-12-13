package com.dormpanel.app.f1

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

internal enum class F1Availability(val label: String) {
    IDLE("尚未加载"), LOADING("正在加载"), READY("已更新"), STALE("缓存已过期"), OFFLINE("离线"),
    WAITING("等待成绩发布"), EMPTY("暂无数据"), UNSUPPORTED("无历史覆盖"), FAILED("获取失败"),
    THROTTLED("请求退避中"), HIDDEN("防剧透 · 内容已隐藏"),
}

internal data class F1DataState(
    val availability: F1Availability, val snapshot: F1Snapshot? = null, val retryAt: Instant? = null,
    val canReveal: Boolean = false, val refresh: F1RefreshStatus? = null, val scoring: F1ScoringState? = null,
    val safeHistory: Boolean = false, val stale: Boolean = false, val scoringConflict: Boolean = false,
) {
    val rows get() = snapshot?.rows.orEmpty()
    fun rowsAtRound(round: Int) = rows.takeIf { snapshot?.lastRound == round && !safeHistory }.orEmpty()
}

internal sealed interface F1RefreshEvidence
internal data class F1BoardProof(val round: Int, val scoringScope: Set<String>) : F1RefreshEvidence
internal data class F1ResultConflictProof(val generation: Long) : F1RefreshEvidence

internal data class F1Diagnostics(
    val lastSuccess: Instant? = null, val lastError: String? = null, val retryAt: Instant? = null,
    val cacheBytes: Long? = null,
)

internal class F1Repository(
    context: Context,
    val calendar: F1CalendarService,
    private val source: F1PageSource,
    private val network: F1Network,
    val now: () -> Instant = Instant::now,
) {
    private val disk = F1SnapshotCache(File(context.filesDir, "f1-center"))
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)
    private val entries = LinkedHashMap<F1Query, Entry>(16, 0.75f, true)
    private val tick = Runnable { due() }
    private var networkListener: (() -> Unit)? = null
    private var closed = false
    private var clearing = false
    private var wasOffline = false
    private var budgetObserver: AutoCloseable? = null
    private var watchingSchedule = false
    private var observedSchedule = emptyMap<Int, F1Season>()
    private val scheduleChanged: () -> Unit = {
        val evidence = calendar.scheduleEvidence
        if (evidence != observedSchedule) {
            observedSchedule = evidence
            main.removeCallbacks(tick)
            main.post(tick)
        }
    }
    var diagnostics = F1Diagnostics()
        private set
    val preferences get() = calendar.settings.center
    val online get() = network.state() != F1NetworkState.OFFLINE
    val scoringLedgerCorrupt get() = disk.scoringCorrupt

    private class Entry {
        val observers = mutableSetOf<() -> Unit>()
        var loaded = false
        var snapshot: F1Snapshot? = null
        var job: Future<*>? = null
        var generation = 0L
        var failures = 0
        var failure: F1Availability? = null
        var retry: Instant? = null
        var refresh = false
        var force = false
        var recoverable = false
        var recovered = false
        var permit = AtomicBoolean(false)
        var manualOutcome: F1RefreshStatus? = null
        val manualOwners = mutableSetOf<Any>()
        val manualRequest get() = manualOwners.isNotEmpty()
        var manualOnlyJob = false
        var candidate: ShrinkCandidate? = null
        var confirmationAt: Instant? = null
        var checkingRevision: Long? = null
        var fetchVersion: Long? = null
        var reviewedProof: F1BoardProof? = null
    }

    init {
        calendar.setCenterAuto(preferences.refresh != F1RefreshMode.MANUAL)
    }

    fun update(next: F1Preferences): Boolean = updateSettings(calendar.settings.copy(center = next))

    fun updateSettings(settings: F1Settings): Boolean {
        if (!calendar.update(settings)) return false
        calendar.setCenterAuto(settings.center.refresh != F1RefreshMode.MANUAL)
        entries.values.flatMap { it.observers }.toSet().forEach { it() }
        due()
        return true
    }

    private data class ShrinkCandidate(val fingerprint: String, val observedAt: Instant, val checks: Int)

    private fun publicationAvailable(gp: F1GrandPrix, kind: F1Kind, entry: Entry?): Boolean {
        val snapshot = entry?.snapshot ?: return false
        if (entry.failure != null || snapshot.rows.isEmpty() || !gp.pastPlan(kind, now())) return false
        val key = gp.publicationKey(kind)
        return snapshot.raceIdentities.all { it.publicationKey(kind) == key }
    }

    fun reveal(gp: F1GrandPrix, kind: F1Kind): Boolean {
        val result = kind.publicationKind ?: return false
        val current = calendar.season(gp.season)?.rounds?.singleOrNull { it.id == gp.id && it.circuitId == gp.circuitId }
            ?: return false
        val query = current.query(result) ?: return false
        if (!preferences.spoilers || !publicationAvailable(current, result, entries[query])) return false
        return update(preferences.copy(revealed = preferences.revealed + current.publicationKey(result)))
    }

    fun publishedSessions(year: Int, before: Instant? = null): List<Pair<F1GrandPrix, F1Kind>> {
        val schedule = calendar.season(year)?.takeIf { it.feed == F1Feed.JOLPICA } ?: return emptyList()
        return f1ResultKinds.flatMap { kind ->
            val entry = entries[F1Query(kind, year)]
            val snapshot = entry?.snapshot?.takeIf { entry.failure == null } ?: return@flatMap emptyList()
            val matching = snapshot.raceIdentities.mapNotNull { it.publicationKey(kind) }.toSet()
            schedule.rounds.filter { gp ->
                gp.circuitId != null && gp.publicationKey(kind) in matching && gp.pastPlan(kind, now()) &&
                    (before == null || gp.race.sortTime(java.time.ZoneOffset.UTC) < before)
            }.map { it to kind }
        }
    }

    fun revealPublished(year: Int, selection: Set<String>, before: Instant?): Boolean {
        if (!preferences.spoilers) return false
        val cutoff = listOfNotNull(before, preferences.protectFrom).minOrNull()
        val eligible = publishedSessions(year, cutoff).mapTo(mutableSetOf()) { (gp, kind) -> gp.publicationKey(kind) }
        if (selection.isEmpty() || !eligible.containsAll(selection)) return false
        return update(preferences.copy(revealed = preferences.revealed + selection))
    }

    fun fallbackBoard(query: F1Query): F1Query? {
        if (!preferences.spoilers || query.kind !in f1BoardKinds || query.filters.isNotEmpty()) return null
        val season = query.season?.let(calendar::season) ?: return null
        val through = query.round ?: entries[query]?.snapshot?.lastRound ?: return null
        val witnesses = boardWitnesses(query)
        return season.rounds.mapNotNull(F1GrandPrix::round).sortedDescending()
            .filter { it <= through && it != query.round }
            .map { query.copy(round = it) }
            .firstOrNull { candidate ->
                val verified = entries[candidate]?.snapshot
                (verified != null && boardPermitted(candidate, verified)) ||
                    scoringScope(season, candidate.round, witnesses)
                        ?.all { it.isScoringEvidence() || it in preferences.revealed } == true
            }
    }

    fun boardEvidence(query: F1Query): Set<F1Query> {
        val year = query.season ?: return emptySet()
        if (!preferences.spoilers || query.kind !in f1BoardKinds) return emptySet()
        val season = calendar.season(year) ?: return emptySet()
        val missing = season.cancelledRounds.isNotEmpty()
        return buildSet {
            if (missing) add(F1Query(F1Kind.RESULTS, year))
            if (missing || season.rounds.any(F1GrandPrix::formatNeedsEvidence)) {
                F1Query(F1Kind.SPRINT, year).takeIf(F1Query::supported)?.let(::add)
            }
        }
    }

    fun boardRevalidation(query: F1Query): F1BoardProof? {
        if (!preferences.spoilers || query.kind !in f1BoardKinds || query.filters.isNotEmpty()) return null
        val snapshot = entries[query]?.snapshot
        val round = snapshot?.lastRound ?: query.round ?: return null
        val year = query.season ?: return null
        val season = calendar.season(year) ?: return null
        if (year >= F1Kind.SPRINT.earliest && scoringLedgerCorrupt) return null
        val scope = scoringScope(season, round, boardWitnesses(query)) ?: return null
        return F1BoardProof(round, scope).takeIf {
            snapshot?.scoringScope != scope && scope.all { it.isScoringEvidence() || it in preferences.revealed }
        }
    }

    private fun boardWitnesses(query: F1Query) =
        boardEvidence(query).associateWith { entries[it]?.takeIf { data -> data.failure == null }?.snapshot }

    fun validationQueries(queries: Set<F1Query>, subscribed: Set<F1Query>): Set<F1Query> = buildSet {
        val ledger = disk.scoring
        queries.filter { it.season != null && it.filters.isNotEmpty() && it.kind in scoringResultKinds }.forEach { query ->
            val covered = entries[query]?.snapshot
                ?.takeIf { it.matchesSchedule(query, calendar.scheduleEvidence) }?.raceIdentities.orEmpty()
            covered.forEach coveredRace@ { race ->
                val round = race.round ?: return@coveredRace
                val key = race.publicationKey(query.kind) ?: return@coveredRace
                val target = F1Query(query.kind, query.season, round)
                // Disk may record the comparison just before the main thread
                // publishes the query result. Hold the lease through that reply.
                val completing = target in subscribed && entries[target]?.job != null
                val pending = ledger.conflicts[key]?.pending == true && ledger.observations[key]?.round == round
                if ((pending || completing) && validationKey(target) == key) add(target)
            }
        }
    }

    fun refreshEvidence(query: F1Query): F1RefreshEvidence? {
        boardRevalidation(query)?.let { return it }
        val conflict = validationKey(query)?.let(disk.scoring.conflicts::get)?.takeIf(F1ScoringConflict::pending) ?: return null
        val runningVersion = entries[query]?.takeIf { it.job != null }?.fetchVersion
        // A session can join an older request first, then authorize one check
        // for the conflict the old request could not have observed.
        return F1ResultConflictProof(conflict.generation).takeIf {
            runningVersion == null || runningVersion >= conflict.generation
        }
    }

    private fun validationKey(query: F1Query): String? {
        if (query.kind !in scoringResultKinds || query.filters.isNotEmpty() || query.round == null) return null
        val season = query.season?.let(calendar::season) ?: return null
        return season.rounds.singleOrNull { it.round == query.round && it.circuitId != null }?.publicationKey(query.kind)
    }

    fun seasonChampion(query: F1Query, board: F1DataState, evidence: (F1Query) -> F1DataState): F1Row? {
        val year = query.season ?: return null
        if (year >= calendar.currentYear || query.kind !in f1BoardKinds || query.round != null ||
            query.filters.isNotEmpty() || board.safeHistory || scoringLedgerCorrupt) return null
        val snapshot = board.snapshot ?: return null
        if (!boardPermitted(query, snapshot)) return null
        val season = calendar.season(year) ?: return null
        val finale = season.championshipFinale(year, snapshot.lastRound) ?: return null
        val round = finale.round ?: return null
        if (snapshot.at <= finale.race.sortTime(java.time.ZoneOffset.UTC)) return null
        val leader = snapshot.rows.singleOrNull { it.data.f1Int("position") == 1 && it.points() != null } ?: return null
        if (snapshot.rows.any { it.season != year || it.round != round || it.points() == null }) return null
        // The standings endpoint does not say which corrections it incorporates.
        val ledger = disk.scoring
        if (ledger.observations.values.any { it.year == year && (it.corrected || it.key in ledger.conflicts) }) return null
        if (snapshot.rows.raceWins(round) != round) return null
        val resultQuery = F1Query(F1Kind.RESULTS, year, round)
        val result = evidence(resultQuery).snapshot ?: return null
        val identity = result.raceIdentities.singleOrNull() ?: return null
        if (identity.year != year || identity.round != round || identity.id != finale.id ||
            identity.circuit != finale.circuitId || !finale.pastPlan(F1Kind.RESULTS, now()) ||
            !boardPermitted(resultQuery, result)) return null
        val winner = result.rows.singleOrNull { it.data.f1Int("position") == 1 && it.points() != null } ?: return null
        val winnerId = (if (query.kind == F1Kind.DRIVERS_TABLE) winner.driverId() else winner.teamId()) ?: return null
        val wins = snapshot.rows.singleOrNull { it.objectId() == winnerId }?.data?.f1Int("wins") ?: return null
        if (round == 1) return leader.takeIf { wins == 1 }
        val priorQuery = query.copy(round = round - 1)
        val prior = evidence(priorQuery)
        val priorSnapshot = prior.snapshot ?: return null
        if (prior.safeHistory || !boardPermitted(priorQuery, priorSnapshot) ||
            prior.rows.any { it.season != year || it.round != round - 1 } ||
            prior.rows.raceWins(round - 1) != round - 1) return null
        val priorWins = prior.rowsAtRound(round - 1).singleOrNull { it.objectId() == winnerId }
            ?.data?.f1Int("wins") ?: return null
        // Race wins count grands prix. A Sprint-only standings snapshot cannot
        // corroborate the finale winner's additional race win.
        return leader.takeIf { priorWins >= 0 && wins == priorWins + 1 }
    }

    private fun List<F1Row>.raceWins(round: Int): Int? = sumOf { row ->
        row.data.f1Int("wins")?.takeIf { it in 0..round } ?: return null
    }

    private fun scoringScope(
        season: F1Season?, round: Int?, witnesses: Map<F1Query, F1Snapshot?>, positive: Set<String> = disk.scoring.sprints,
    ): Set<String>? {
        if (season == null || round == null || cancellationConflict(season, round)) return null
        val scope = season.boardScope(round, positive) ?: return null
        for (marker in scope.filter { it.startsWith("cancelled/") }) {
            val parts = marker.split('/')
            val missingRound = parts[1].toInt()
            if (witnesses.isEmpty() || witnesses.values.any { witness ->
                witness == null || witness.at < season.updatedAt || witness.rows.any {
                    it.round == missingRound || it.race?.let(::grandPrixId) == parts[2]
                }
            }) return null
        }
        // Sprint results can establish presence. Empty or incomplete season coverage
        // cannot establish the absence of a Sprint at a weekend with unknown format.
        if (season.rounds.any { gp ->
            gp.formatEvidenceKey() in scope && gp.publicationKey(F1Kind.SPRINT) !in positive
        }) return null
        return scope
    }

    private fun boardPermitted(query: F1Query, snapshot: F1Snapshot): Boolean {
        if (!preferences.gate(query, snapshot, disk.scoring.sprints, calendar::season)) return false
        if (!preferences.spoilers || query.kind !in f1BoardKinds) return true
        val year = query.season ?: return false
        val season = calendar.season(year) ?: return false
        val through = snapshot.lastRound ?: return false
        if (year >= F1Kind.SPRINT.earliest && disk.scoringCorrupt) return false
        return !cancellationConflict(season, through)
    }

    private fun cancellationConflict(season: F1Season, through: Int): Boolean {
        if (season.cancelledRounds.isEmpty()) return false
        val year = season.rounds.firstOrNull()?.season ?: return false
        return disk.scoring.observations.values.any { observation ->
            observation.year == year && season.cancelledRounds.any { (round, id) ->
                round <= through && (observation.round == round || observation.key.split('/')[1] == id)
            }
        }
    }

    fun careerState(query: F1Query): F1DataState {
        val state = state(query)
        if (!preferences.spoilers || state.availability != F1Availability.HIDDEN ||
            query.kind != F1Kind.RESULTS || query.season != null) return state
        val snapshot = entries[query]?.snapshot ?: return state
        val visible = snapshot.rows.filter { row -> row.publicationKey(F1Kind.RESULTS) in preferences.revealed }
        return if (visible.isEmpty()) state else state.copy(snapshot = snapshot.copy(rows = visible))
    }

    fun watch(query: F1Query, observer: () -> Unit): AutoCloseable {
        val entry = entries.getOrPut(query, ::Entry)
        val callback = { observer() }
        entry.observers += callback
        due()
        return AutoCloseable {
            entry.observers -= callback
            if (entry.observers.isEmpty()) {
                entry.generation++
                entry.permit.set(false)
                entry.job?.cancel(true)
                entry.job = null
                entry.checkingRevision = null
                entry.force = false
                entry.manualOwners.clear()
                entry.manualOutcome = null
                entry.refresh = false
            }
            due()
        }
    }

    fun state(query: F1Query, waiting: Boolean = false): F1DataState {
        if (!query.supported) return F1DataState(F1Availability.UNSUPPORTED)
        val entry = entries[query]
        val raw = entry?.snapshot
        val snapshot = raw?.takeIf { it.matchesSchedule(query, calendar.scheduleEvidence) }
        val retry = maxOf(entry?.retry ?: Instant.MIN, calendar.budget.retryAt).takeIf { it > now() }
        val progress = refreshStatus(entry, retry)
        if (raw != null && snapshot == null) return F1DataState(F1Availability.FAILED, refresh = progress)
        if (snapshot?.rows?.isNotEmpty() == true && !boardPermitted(query, snapshot)) {
            val gp = query.round?.let { round -> query.season?.let(calendar::season)?.rounds?.singleOrNull { it.round == round } }
            val reveal = gp != null && query.kind in f1ResultKinds && publicationAvailable(gp, query.kind, entry)
            return F1DataState(F1Availability.HIDDEN, canReveal = reveal, refresh = progress)
        }
        val availability = when {
            !online && entry != null -> F1Availability.OFFLINE
            retry != null && (entry?.failure == F1Availability.THROTTLED || calendar.budget.retryAt > now()) ->
                F1Availability.THROTTLED
            entry?.job != null && snapshot == null -> F1Availability.LOADING
            entry?.failure != null && snapshot == null -> checkNotNull(entry.failure)
            snapshot == null -> F1Availability.IDLE
            entry?.failure != null || expiresAt(query, snapshot) <= now() -> F1Availability.STALE
            snapshot.rows.isEmpty() && waiting -> F1Availability.WAITING
            snapshot.rows.isEmpty() -> F1Availability.EMPTY
            else -> F1Availability.READY
        }
        return F1DataState(availability, snapshot, retry, refresh = progress, scoring = scoringState(query, entry),
            stale = snapshot != null && (entry.failure != null || expiresAt(query, snapshot) <= now()),
            scoringConflict = snapshot != null && scoringConflict(query, snapshot))
    }

    private fun scoringConflict(query: F1Query, snapshot: F1Snapshot): Boolean {
        val ledger = disk.scoring
        if (query.kind in f1BoardKinds) return ledger.conflicts.keys.any { key ->
            val race = ledger.observations[key]
            race?.year == query.season && race != null && race.round <= (snapshot.lastRound ?: 0)
        }
        return query.kind in scoringResultKinds && snapshot.raceIdentities.any {
            it.publicationKey(query.kind) in ledger.conflicts
        }
    }

    internal fun refreshStatus(query: F1Query): F1RefreshStatus? {
        val entry = entries[query] ?: return null
        val retry = maxOf(entry.retry ?: Instant.MIN, calendar.budget.retryAt).takeIf { it > now() }
        return refreshStatus(entry, retry)
    }

    private fun refreshStatus(entry: Entry?, retry: Instant?): F1RefreshStatus? = when {
            entry?.manualRequest == true && entry.loaded && entry.job != null -> F1RefreshStatus.RUNNING
            entry?.manualRequest == true && !entry.loaded -> F1RefreshStatus.READING
            entry?.manualRequest == true && !online -> F1RefreshStatus.NETWORK
            entry?.manualRequest == true && retry != null -> F1RefreshStatus.BACKOFF
            entry?.manualRequest == true -> F1RefreshStatus.QUEUED
            else -> entry?.manualOutcome
        }
    fun refresh(queries: Set<F1Query>, years: Set<Int>, owner: Any = this) {
        years.forEach { calendar.refresh(it, owner) }
        queries.forEach { query -> entries[query]?.takeIf { query.supported && it.observers.isNotEmpty() }?.let { entry ->
            entry.manualOwners += owner
            entry.manualOutcome = null
            if (entry.job == null || !entry.loaded) entry.force = true
        } }
        due()
    }

    fun cancelRefresh(owner: Any, queries: Set<F1Query>, years: Set<Int>) {
        if (queries.isEmpty() && years.isEmpty()) return
        years.forEach { calendar.cancelRefresh(it, owner) }
        queries.forEach { query ->
            val entry = entries[query] ?: return@forEach
            if (entry.manualOwners.remove(owner) && !entry.manualRequest) {
                entry.force = false
                entry.manualOutcome = F1RefreshStatus.CANCELLED
                if (entry.manualOnlyJob && preferences.refresh == F1RefreshMode.MANUAL && entry.job != null) {
                    entry.generation++
                    entry.permit.set(false)
                    entry.job?.cancel(true)
                    entry.job = null
                    entry.checkingRevision = null
                }
                entry.observers.toList().forEach { it() }
            }
        }
        due()
    }

    internal fun reevaluate() = due()

    private fun due() {
        main.removeCallbacks(tick)
        if (closed || clearing) return
        val active = entries.entries.filter { it.value.observers.isNotEmpty() }
        if (active.isEmpty()) {
            networkListener?.invoke()
            networkListener = null
            budgetObserver?.close()
            budgetObserver = null
            if (watchingSchedule) calendar.removeStatusListener(scheduleChanged)
            watchingSchedule = false
            observedSchedule = emptyMap()
        } else {
            if (!watchingSchedule) {
                observedSchedule = calendar.scheduleEvidence
                calendar.addStatusListener(scheduleChanged)
                watchingSchedule = true
            }
            if (networkListener == null) {
                networkListener = network.observe { main.post { networkChanged() } }
                wasOffline = !online
            }
            if (budgetObserver == null) budgetObserver = calendar.budget.observe { main.post { networkChanged() } }
        }
        val now = now()
        var next: Instant? = null
        active.forEach { (query, entry) ->
            if (!query.supported || entry.job != null) return@forEach
            val loadOnly = !entry.loaded
            val validation = validationKey(query)?.let(disk.scoring.conflicts::get)?.takeIf(F1ScoringConflict::pending)
            val blocked = maxOf(calendar.budget.retryAt, entry.retry ?: Instant.MIN, validation?.nextAt ?: Instant.MIN)
            val expires = entry.snapshot?.takeIf { it.matchesSchedule(query, calendar.scheduleEvidence) }
                ?.let { expiresAt(query, it) } ?: now
            val auto = preferences.refresh != F1RefreshMode.MANUAL
            if (auto && entry.snapshot != null) boardRevalidation(query)?.takeIf { it != entry.reviewedProof }?.let {
                entry.reviewedProof = it
                entry.refresh = true
            }
            val scoringAt = disk.scoring.check(query)?.takeIf { it.attempts < F1_SCORING_ATTEMPTS }?.nextAt
            val scheduled = listOfNotNull(scoringAt, entry.confirmationAt, validation?.nextAt).minOrNull()
            val target = maxOf(blocked, if (entry.force || entry.refresh) now else minOf(expires, scheduled ?: expires))
            if (loadOnly || online && (auto || entry.force) && target <= now) {
                start(query, entry, loadOnly)
            } else if (online && (auto || entry.force)) {
                next = minOf(next ?: target, target)
            }
        }
        var residentRows = entries.values.sumOf { it.snapshot?.rows?.size ?: 0 }
        while (entries.size > 28 || residentRows > 6_000) {
            val removable = entries.entries.firstOrNull { it.value.observers.isEmpty() } ?: break
            residentRows -= removable.value.snapshot?.rows?.size ?: 0
            entries.remove(removable.key)
        }
        next?.let { main.postDelayed(tick, Duration.between(now, it).seconds.coerceIn(1, 86400) * 1000) }
    }

    private fun networkChanged() {
        if (closed) return
        val offline = !online
        if (wasOffline && !offline) entries.values.filter { it.recoverable && !it.recovered }.forEach {
            it.retry = null
            it.recovered = true
            it.refresh = true
        }
        wasOffline = offline
        entries.values.flatMap { it.observers }.toSet().forEach { it() }
        due()
    }

    private fun start(query: F1Query, entry: Entry, loadOnly: Boolean) {
        val generation = ++entry.generation
        val permit = AtomicBoolean(true)
        entry.permit = permit
        val previous = entry.snapshot
        val suspicion = entry.candidate
        val evidence = calendar.scheduleEvidence
        val witnesses = boardWitnesses(query)
        val sprintEvidence = disk.scoring.sprints
        val check = if (!loadOnly) disk.scoring.check(query)?.takeIf { it.attempts < F1_SCORING_ATTEMPTS } else null
        entry.checkingRevision = check?.revision
        entry.manualOnlyJob = !loadOnly && preferences.refresh == F1RefreshMode.MANUAL
        if (!loadOnly) {
            entry.force = false
            entry.refresh = false
            entry.confirmationAt = null
        }
        val validationDelay = if (preferences.refresh == F1RefreshMode.LOW) Duration.ofDays(1) else correctionDelay
        val validationKey = validationKey(query)
        val startedAtVersion = disk.scoring.sequence
        entry.fetchVersion = startedAtVersion.takeUnless { loadOnly }
        val requestOrder = disk.requestOrder.incrementAndGet()
        entry.job = pool.submit {
            val result = runCatching {
                if (loadOnly) return@runCatching disk.read(query)
                if (!online) throw IOException("F1 offline")
                calendar.budget.requireAvailable(now())
                val next = fetchF1Snapshot(query, source, now) { permit.get() && !Thread.currentThread().isInterrupted }
                val schedule = calendar.scheduleEvidence
                if (!next.matchesSchedule(query, schedule) ||
                    query.round != null && query.kind.table == "RaceTable" &&
                    evidence[query.season]?.rounds?.singleOrNull { it.round == query.round }?.let { it.id to it.circuitId } !=
                    schedule[query.season]?.rounds?.singleOrNull { it.round == query.round }?.let { it.id to it.circuitId }) {
                    throw F1InvalidResponse("F1 result does not match schedule identity")
                }
                val comparable = previous?.takeIf { query.round == null || it.matchesSchedule(query, schedule) }
                if (comparable != null && comparable.rows.isNotEmpty() && next.rows.isEmpty()) {
                    throw F1InvalidResponse("Previously complete F1 data returned empty")
                }
                if (query.kind in setOf(F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE) &&
                    (next.lastRound ?: 0) < (previous?.lastRound ?: 0)) {
                    throw F1InvalidResponse("F1 standings round regressed")
                }
                if (comparable != null && next.losesCoverage(query, comparable)) {
                    val fingerprint = next.contentFingerprint()
                    if (suspicion?.fingerprint != fingerprint || next.at < suspicion.observedAt.plus(correctionDelay)) {
                        throw SuspiciousResponse(fingerprint, next.at)
                    }
                }
                val validated = if (query.kind in f1BoardKinds) {
                    val oldScope = scoringScope(evidence[query.season], next.lastRound, witnesses, sprintEvidence)
                    val scope = scoringScope(schedule[query.season], next.lastRound, witnesses)
                    next.copy(scoringScope = oldScope?.takeIf { it == scope })
                } else next
                disk.write(query, validated, permit, startedAtVersion, requestOrder, check?.revision, calendar.currentYear) {
                    val current = calendar.scheduleEvidence
                    validated.matchesSchedule(query, current) &&
                        (validated.scoringScope == null ||
                            validated.scoringScope == scoringScope(current[query.season], validated.lastRound, witnesses))
                }
                validated
            }.onFailure { calendar.budget.observeFailure(it, now()) }
            if (check != null && result.isFailure && online &&
                (result.exceptionOrNull() as? F1HttpException)?.holdRetry != true) {
                disk.failScoringCheck(query, check.revision, now(), permit, calendar.currentYear)
            }
            val failure = result.exceptionOrNull()
            if (!loadOnly && validationKey != null && failure != null && online &&
                (failure as? F1HttpException)?.budgetBlocked != true) {
                disk.failValidation(validationKey, startedAtVersion, now().plus(validationDelay), permit)
            }
            val bytes = disk.bytes
            main.post {
                if (closed || entry.generation != generation) return@post
                entry.job = null
                entry.checkingRevision = null
                entry.loaded = true
                diagnostics = diagnostics.copy(cacheBytes = bytes)
                result.onSuccess { snapshot ->
                    val safe = snapshot?.takeIf { it.matchesSchedule(query, calendar.scheduleEvidence) }
                    entry.snapshot = if (loadOnly) snapshot else safe
                    entry.failure = null
                    entry.candidate = null
                    if (!loadOnly && entry.manualRequest) {
                        entry.manualOwners.clear()
                        entry.manualOutcome = F1RefreshStatus.SUCCESS
                    }
                    entry.retry = null
                    entry.failures = 0
                    entry.recoverable = false
                    entry.recovered = false
                    if (snapshot != null) {
                        val last = maxOf(diagnostics.lastSuccess ?: Instant.MIN, snapshot.at)
                        diagnostics = diagnostics.copy(lastSuccess = last,
                            lastError = if (loadOnly) diagnostics.lastError else null)
                    }
                }.onFailure { error ->
                    val cause = error as? Exception ?: throw error
                    val retry = runCatching {
                        if (cause is F1HttpException && cause.budgetBlocked) calendar.budget.retryAt
                        else now().plus(f1RetryDelay(++entry.failures, cause))
                    }
                        .getOrDefault(Instant.MAX)
                    entry.retry = retry
                    if (error is SuspiciousResponse) {
                        val count = (entry.candidate?.checks ?: 0) + 1
                        entry.candidate = ShrinkCandidate(error.fingerprint, error.at, count)
                        if (count <= 2) entry.confirmationAt = retry
                        else if (previous != null) entry.retry = maxOf(retry, now().plus(ttl(query, previous)))
                    }
                    if (entry.manualRequest) {
                        if (error is F1HttpException && error.holdRetry || !online) {
                            entry.force = true
                        } else {
                            entry.manualOwners.clear()
                            entry.manualOutcome = F1RefreshStatus.FAILED
                        }
                    }
                    entry.failure = when {
                        error is F1HttpException && error.holdRetry -> F1Availability.THROTTLED
                        !online -> F1Availability.OFFLINE
                        else -> F1Availability.FAILED
                    }
                    entry.recoverable = entry.failure == F1Availability.OFFLINE || error is SocketException ||
                        error is UnknownHostException || error is InterruptedIOException
                    diagnostics = diagnostics.copy(lastError = if (error is F1HttpException) error.message else
                        entry.failure?.label, retryAt = retry.takeIf { entry.failure == F1Availability.THROTTLED })
                }
                due()
                val observers = if (query.kind in scoringResultKinds)
                    entries.filterKeys {
                        it == query || (it.kind in f1BoardKinds || it.kind == query.kind) &&
                            (query.season == null || it.season == query.season)
                    }
                        .values.flatMap { it.observers }.toSet() else entry.observers.toSet()
                observers.forEach { it() }
            }
        }
        entry.observers.toList().forEach { it() }
    }

    private fun scoringState(query: F1Query, entry: Entry?): F1ScoringState? {
        val check = disk.scoring.check(query) ?: return null
        val execution = when {
            entry?.checkingRevision == check.revision -> F1ScoringExecution.RUNNING
            check.attempts >= F1_SCORING_ATTEMPTS ->
                if (check.lastSuccess) F1ScoringExecution.COMPLETE else F1ScoringExecution.FAILED
            entry?.failure == F1Availability.THROTTLED || calendar.budget.retryAt > now() -> F1ScoringExecution.BACKOFF
            entry?.failure != null || (check.attempts > 0 && !check.lastSuccess) -> F1ScoringExecution.FAILED
            check.attempts > 0 -> F1ScoringExecution.RESPONSE
            preferences.refresh == F1RefreshMode.MANUAL && entry?.manualRequest != true -> F1ScoringExecution.MANUAL
            else -> F1ScoringExecution.QUEUED
        }
        return F1ScoringState(execution, F1ScoringConfirmation.UNCONFIRMED,
            remaining = F1_SCORING_ATTEMPTS - check.attempts)
    }

    private fun expiresAt(query: F1Query, snapshot: F1Snapshot): Instant {
        val usual = snapshot.at.plus(ttl(query, snapshot))
        if (preferences.refresh != F1RefreshMode.AUTO || query.kind !in f1ResultKinds ||
            snapshot.rows.isNotEmpty() || query.season == null || query.round == null) return usual
        val type = when (query.kind) {
            F1Kind.SPRINT -> F1SessionType.SPRINT
            F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
            else -> F1SessionType.RACE
        }
        val planned = calendar.season(query.season)?.rounds?.firstOrNull { it.round == query.round }
            ?.sessions?.firstOrNull { it.type == type }?.start?.plusSeconds(20 * 60)
        return planned?.takeIf { it > snapshot.at }?.let { minOf(it, usual) } ?: usual
    }

    private fun ttl(query: F1Query, snapshot: F1Snapshot): Duration {
        if (preferences.refresh == F1RefreshMode.LOW) return Duration.ofDays(2)
        val current = calendar.currentYear
        val recent = query.season == current && (query.round == null ||
            calendar.season(current)?.rounds?.any {
                it.round == query.round && it.race.start?.let { start ->
                    now() in start.minus(Duration.ofDays(3))..start.plus(Duration.ofDays(2))
                } == true
            } == true)
        return when (query.kind) {
            F1Kind.DRIVERS_TABLE, F1Kind.TEAMS_TABLE -> if (recent) Duration.ofHours(18) else Duration.ofDays(30)
            F1Kind.RESULTS, F1Kind.SPRINT, F1Kind.QUALIFYING ->
                if (recent) Duration.ofMinutes(if (snapshot.rows.isEmpty()) 20 else 180) else Duration.ofDays(30)
            F1Kind.RACES -> Duration.ofHours(24)
            F1Kind.LAPS, F1Kind.PIT -> Duration.ofDays(if (recent && snapshot.rows.isEmpty()) 1 else 30)
            else -> Duration.ofDays(if (recent || query.season == null) 7 else 60)
        }
    }

    fun inspectCache(done: () -> Unit) {
        if (closed || diagnostics.cacheBytes != null) return
        pool.submit {
            val info = disk.info()
            main.post {
                if (closed) return@post
                diagnostics = diagnostics.copy(cacheBytes = info.second,
                    lastSuccess = listOfNotNull(info.first, diagnostics.lastSuccess).maxOrNull())
                done()
            }
        }
    }

    fun clearCache(done: (Boolean) -> Unit) {
        if (closed || clearing) return
        clearing = true
        entries.values.forEach {
            it.generation++
            it.permit.set(false)
            if (it.manualRequest) it.manualOutcome = F1RefreshStatus.CANCELLED
            it.manualOwners.clear()
            it.force = false
            it.candidate = null
            it.confirmationAt = null
            it.reviewedProof = null
            it.job?.cancel(true)
            it.job = null
        }
        pool.submit {
            val ok = disk.clear()
            main.post {
                if (closed) return@post
                clearing = false
                if (ok) entries.values.forEach { it.snapshot = null; it.loaded = true }
                diagnostics = diagnostics.copy(cacheBytes = disk.bytes, lastSuccess = diagnostics.lastSuccess.takeUnless { ok })
                done(ok)
                entries.values.flatMap { it.observers }.toSet().forEach { it() }
                due()
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacks(tick)
        networkListener?.invoke()
        budgetObserver?.close()
        if (watchingSchedule) calendar.removeStatusListener(scheduleChanged)
        entries.values.forEach { it.permit.set(false); it.job?.cancel(true) }
        pool.shutdownNow()
    }
}

private class F1SnapshotCache(private val directory: File) {
    @Volatile var bytes: Long? = null
        private set

    @Volatile var scoring = F1ScoringLedger()
        private set
    @Volatile var scoringCorrupt = false
        private set
    private var scoringLoaded = false

    private fun loadScoring() {
        if (scoringLoaded) return
        val file = ledger()
        scoring = try {
            require(file.baseFile.length() <= maxFile)
            F1ScoringLedger.decode(file.readFully().toString(Charsets.UTF_8))
        } catch (error: Exception) {
            scoringCorrupt = error !is java.io.FileNotFoundException || file.baseFile.exists()
            F1ScoringLedger()
        }
        scoringLoaded = true
    }

    private fun saveScoring(next: F1ScoringLedger) {
        if (next == scoring || scoringCorrupt) return
        val file = ledger()
        val data = next.encode().toByteArray(Charsets.UTF_8)
        check(data.size <= maxFile)
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        scoring = next
    }

    fun failScoringCheck(query: F1Query, revision: Long, at: Instant, permit: AtomicBoolean, currentYear: Int) = synchronized(lock) {
        if (permit.get()) finishScoringCheck(query, revision, at, success = false, currentYear)
    }

    private fun finishScoringCheck(query: F1Query, revision: Long, at: Instant, success: Boolean, currentYear: Int) {
        val next = scoring.finish(query, revision, at, success, currentYear)
        // A storage error can require replay after restart. Bound the current process
        // even when the attempt counter cannot reach disk.
        runCatching { saveScoring(next) }.onFailure { scoring = next }
    }

    val requestOrder = java.util.concurrent.atomic.AtomicLong()
    private val lastFullRequest = LinkedHashMap<String, Long>(16, 0.75f, true)

    fun failValidation(key: String, startedAtVersion: Long, nextAt: Instant, permit: AtomicBoolean) = synchronized(lock) {
        if (permit.get()) {
            val next = scoring.failedValidation(key, startedAtVersion, nextAt)
            runCatching { saveScoring(next) }.onFailure { scoring = next }
        }
    }

    private fun ledger() = AtomicFile(File(directory, "scoring-ledger"))

    private fun file(query: F1Query): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(query.path.toByteArray(Charsets.UTF_8))
        return File(directory, hash.joinToString("") { "%02x".format(it) } + ".json")
    }

    fun read(query: F1Query): F1Snapshot? = synchronized(lock) {
        loadScoring()
        val base = file(query)
        bytes = records().sumOf(File::length) + ledger().baseFile.length()
        runCatching {
            require(base.length() <= maxFile)
            decodeF1Snapshot(AtomicFile(base).readFully().toString(Charsets.UTF_8), query).also {
                base.setLastModified(System.currentTimeMillis())
            }
        }.getOrNull()
    }

    fun write(
        query: F1Query, snapshot: F1Snapshot, permit: AtomicBoolean, startedAtVersion: Long,
        requestOrder: Long, checkedRevision: Long?, currentYear: Int, valid: () -> Boolean,
    ) = synchronized(lock) {
        if (!permit.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
        val data = snapshot.encode().toByteArray(Charsets.UTF_8)
        check(data.size <= maxFile)
        val base = file(query)
        val file = AtomicFile(base)
        val stream = file.startWrite()
        try {
            stream.write(data)
            if (!valid()) throw F1InvalidResponse("F1 schedule changed before cache commit")
            if (!permit.compareAndSet(true, false) || Thread.currentThread().isInterrupted) throw InterruptedException()
            // Persist the validated scoring version before publishing a result snapshot.
            // A crash between the two writes can leave an extra check, never a lost check.
            saveScoring(scoring.observe(query, snapshot, startedAtVersion, currentYear) { key ->
                requestOrder > (lastFullRequest[key] ?: 0L)
            })
            file.finishWrite(stream)
            if (query.kind in scoringResultKinds && query.filters.isEmpty()) {
                snapshot.raceIdentities.mapNotNull { it.publicationKey(query.kind) }.forEach { key ->
                    lastFullRequest[key] = maxOf(requestOrder, lastFullRequest[key] ?: 0L)
                }
                while (lastFullRequest.size > 256) lastFullRequest.remove(lastFullRequest.keys.first())
            }
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        if (checkedRevision != null) finishScoringCheck(query, checkedRevision, snapshot.at, success = true, currentYear)
        var size = ledger().baseFile.length()
        records().sortedByDescending(File::lastModified).forEachIndexed { index, old ->
            if (index >= 100 || size + old.length() > 16L * 1024 * 1024) AtomicFile(old).delete()
            else size += old.length()
        }
        bytes = size
        runCatching {
            val marker = AtomicFile(latest())
            val previous = runCatching { Instant.parse(marker.readFully().toString(Charsets.UTF_8)) }.getOrNull()
            if (previous == null || snapshot.at > previous) {
                val stream = marker.startWrite()
                try {
                    stream.write(snapshot.at.toString().toByteArray(Charsets.UTF_8))
                    marker.finishWrite(stream)
                } catch (error: Exception) {
                    marker.failWrite(stream)
                    throw error
                }
            }
        }
    }

    fun info(): Pair<Instant?, Long> = synchronized(lock) {
        loadScoring()
        val success = runCatching { Instant.parse(AtomicFile(latest()).readFully().toString(Charsets.UTF_8)) }.getOrNull()
        success to (records().sumOf(File::length) + ledger().baseFile.length()).also { bytes = it }
    }

    fun clear(): Boolean = synchronized(lock) {
        AtomicFile(latest()).delete()
        records().forEach { AtomicFile(it).delete() }
        val snapshotsCleared = records().isEmpty()
        val file = ledger()
        if (snapshotsCleared) file.delete()
        val cleared = snapshotsCleared && !file.baseFile.exists()
        if (cleared) {
            lastFullRequest.clear()
            scoring = F1ScoringLedger()
            scoringCorrupt = false
            scoringLoaded = true
        }
        bytes = records().sumOf(File::length) + file.baseFile.length()
        cleared
    }

    private fun latest() = File(directory, "last-success")

    private fun records() = directory.listFiles { file -> file.name.endsWith(".json") }.orEmpty()

    private companion object {
        val lock = Any()
        const val maxFile = 3 * 1024 * 1024
    }
}

private val correctionDelay = Duration.ofMinutes(15)
private class SuspiciousResponse(val fingerprint: String, val at: Instant) : IOException("F1 coverage regressed")

private val scoringResultKinds = setOf(F1Kind.RESULTS, F1Kind.SPRINT)
