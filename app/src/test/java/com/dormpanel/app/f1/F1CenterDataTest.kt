package com.dormpanel.app.f1

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class F1CenterDataTest {
    private val at = Instant.parse("2025-03-25T00:00:00Z")
    private val query = F1Query(F1Kind.LAPS, 2025, 2)

    @Test fun lapPaginationCountsTimingsAndReassemblesLapAcrossPages() {
        val requested = mutableListOf<Int>()
        val result = fetchF1Snapshot(query, F1PageSource { _, offset, limit ->
            assertEquals(100, limit)
            requested += offset
            when (offset) {
                0 -> laps(offset, 3, 2, listOf("1" to "norris", "1" to "leclerc"))
                2 -> laps(offset, 3, 2, listOf("1" to "russell"))
                else -> error("Unexpected page")
            }
        }, { at }, { true })
        assertEquals(listOf(0, 2), requested)
        assertEquals(listOf(1, 1, 1), result.rows.map { it.lap })
        assertEquals(listOf("norris", "leclerc", "russell"), result.rows.map { it.driverId() })
        assertEquals(result.encode(), decodeF1Snapshot(result.encode(), query).encode())
    }

    @Test fun inconsistentDuplicateAndIncompletePagesFailAsWhole() {
        val first = laps(0, 3, 2, listOf("1" to "norris", "1" to "leclerc"))
        val invalid = listOf(
            laps(0, 3, 2, listOf("2" to "russell")),
            laps(2, 4, 2, listOf("2" to "russell", "2" to "alonso")),
            laps(2, 3, 2, listOf("1" to "norris")),
            laps(2, 3, 2, emptyList()),
        )
        invalid.forEach { second ->
            assertThrows(IllegalArgumentException::class.java) {
                fetchF1Snapshot(query, F1PageSource { _, offset, _ -> if (offset == 0) first else second }, { at }, { true })
            }
        }
        assertThrows(F1HttpException::class.java) {
            fetchF1Snapshot(query, F1PageSource { _, offset, _ ->
                if (offset == 0) first else throw F1HttpException(503, java.time.Duration.ofHours(1))
            }, { at }, { true })
        }
    }

    @Test fun spoilerAuthorizationIsPerSessionAndRequiresProvenStandingScope() {
        val a = gp("australian", 1).let { it.copy(sessions = it.sessions + it.race.copy(type = F1SessionType.FP3)) }
        val b = gp("chinese", 3).copy(sprintWeekend = true)
        val calendar = F1Season(F1Feed.JOLPICA, at, listOf(a, b), setOf("cancelled"), mapOf(2 to "cancelled"))
        val data = F1Snapshot(at, listOf(F1Row(2025, 3, b.name, "shanghai", null, JSONObject())))
        val board = F1Query(F1Kind.DRIVERS_TABLE, 2025, 3)
        val scope = checkNotNull(calendar.boardScope(3))
        val prefs = F1Preferences(spoilers = true, revealed = setOf(
            a.publicationKey(F1Kind.RESULTS), b.publicationKey(F1Kind.QUALIFYING), b.publicationKey(F1Kind.SPRINT)))
        val restored = decodeF1Settings(encodeF1Settings(F1Settings(center = prefs))).center
        assertEquals(prefs, restored)
        assertTrue(restored.gate(F1Query(F1Kind.QUALIFYING, 2025, 3), data) { calendar })
        assertFalse(restored.gate(F1Query(F1Kind.RESULTS, 2025, 3), data) { calendar })
        assertFalse(restored.gate(F1Query(F1Kind.LAPS, 2025, 3), data) { calendar })
        assertFalse(restored.gate(board, data.copy(scoringScope = scope)) { calendar })
        val revealed = restored.copy(revealed = restored.revealed + b.publicationKey(F1Kind.RESULTS))
        assertTrue(revealed.gate(F1Query(F1Kind.PIT, 2025, 3), data) { calendar })
        assertTrue(revealed.gate(board, data.copy(scoringScope = scope)) { calendar })
        assertTrue(revealed.gate(F1Query(F1Kind.RESULTS, filters = mapOf(F1Filter.DRIVER to "norris")), data) { null })
        assertFalse(revealed.gate(board, data) { calendar })
        assertFalse(revealed.gate(board, data.copy(scoringScope = scope)) { calendar.copy(cancelledRounds = emptyMap()) })
        assertTrue(decodeF1Settings("""{"center":{"spoilers":true,"revealed":["2025/chinese"]}}""").center.revealed.isEmpty())
    }

    @Test fun legacyAbsenceOfSprintCannotAuthorizeUnknownWeekendAndPositiveEvidenceInvalidatesCachedProof() {
        val unknown = gp("chinese", 1)
        val normal = unknown.copy(sessions = unknown.sessions + unknown.race.copy(type = F1SessionType.FP3))
        val season = F1Season(F1Feed.JOLPICA, at, listOf(unknown))
        val reliableNormal = season.copy(rounds = listOf(normal))
        val board = F1Query(F1Kind.DRIVERS_TABLE, 2025)
        val row = F1Row(2025, 1, null, null, null, JSONObject())
        val race = unknown.publicationKey(F1Kind.RESULTS)
        val sprint = unknown.publicationKey(F1Kind.SPRINT)
        val prefs = F1Preferences(spoilers = true, revealed = setOf(race))
        val legacy = F1Snapshot(at, listOf(row), setOf(race, unknown.formatEvidenceKey()))
        assertFalse(prefs.gate(board, legacy) { season })
        val ordinary = legacy.copy(scoringScope = reliableNormal.boardScope(1))
        assertTrue(prefs.gate(board, ordinary) { reliableNormal })
        assertFalse(prefs.gate(board, ordinary, setOf(sprint)) { reliableNormal })
        val revised = ordinary.copy(scoringScope = season.boardScope(1, setOf(sprint)))
        assertFalse(prefs.gate(board, revised, setOf(sprint)) { season })
        assertTrue(prefs.copy(revealed = setOf(sprint, race)).gate(board, revised, setOf(sprint)) { season })
        assertNull(season.copy(rounds = listOf(unknown.copy(round = 2))).boardScope(2))
    }

    @Test fun scoringLedgerPersistsAttemptsAndRejectsOldChecksAndStaleFilteredResults() {
        val result = F1Query(F1Kind.RESULTS, 2025, 2)
        val sprint = result.copy(kind = F1Kind.SPRINT)
        val board = F1Query(F1Kind.DRIVERS_TABLE, 2025)
        fun row(id: String, points: String, rank: Int, number: Int) =
            F1Row(2025, 2, "Chinese Grand Prix", "shanghai", null, JSONObject()
                .put("position", rank).put("positionText", rank).put("points", points).put("number", number)
                .put("Driver", JSONObject().put("driverId", id)))
        val first = row("norris", "25", 1, 4)
        val second = row("leclerc", "18", 2, 16)
        val firstVersion = F1ScoringLedger().observe(sprint, F1Snapshot(at, listOf(first, second)), 0, 2025)
        val check = checkNotNull(firstVersion.check(board))
        val firstAttempt = firstVersion.finish(board, check.revision, at, success = true, currentYear = 2025)
        assertEquals(firstAttempt, F1ScoringLedger.decode(firstAttempt.encode()))
        assertEquals(1, firstAttempt.check(board)?.attempts)
        assertNull(firstAttempt.check(board.copy(round = 1)))
        assertEquals(firstAttempt, firstAttempt.observe(sprint,
            F1Snapshot(at.plusSeconds(20), listOf(row("leclerc", "18.0", 2, 41), first)), firstAttempt.sequence, 2025))
        val newRace = firstAttempt.observe(result, F1Snapshot(at, listOf(first, second)), firstAttempt.sequence, 2025)
        assertEquals(0, newRace.check(board)?.attempts)
        assertEquals(newRace, newRace.finish(board, check.revision, at, success = false, currentYear = 2025))
        val revision = checkNotNull(newRace.check(board)).revision
        val filtered = result.copy(filters = mapOf(F1Filter.DRIVER to "norris"))
        val fullKey = checkNotNull(first.publicationKey(F1Kind.RESULTS))
        val report = F1Snapshot(at.plusSeconds(1), listOf(row("norris", "23", 1, 4)))
        assertEquals(newRace, newRace.observe(filtered, report, revision, 2025) { false })
        val partial = newRace.observe(filtered, report, revision, 2025)
        assertEquals(newRace.observations, partial.observations)
        assertEquals(revision, partial.check(board)?.revision)
        assertTrue(partial.conflicts.getValue(fullKey).pending)
        assertEquals(partial, F1ScoringLedger.decode(partial.encode()))
        assertThrows(org.json.JSONException::class.java) {
            F1ScoringLedger.decode(JSONObject(partial.encode()).put("conflicts", "invalid").toString())
        }
        assertEquals(partial, partial.observe(filtered, report, partial.sequence, 2025))

        val unchanged = F1Snapshot(at.plusSeconds(2), listOf(first, second))
        val inconclusive = partial.observe(result, unchanged, partial.sequence, 2025)
        assertEquals(revision, inconclusive.check(board)?.revision)
        assertFalse(inconclusive.conflicts.getValue(fullKey).pending)
        assertEquals(inconclusive, inconclusive.observe(filtered, report, inconclusive.sequence, 2025))
        val newReport = F1Snapshot(at.plusSeconds(3), listOf(row("norris", "22", 1, 4)))
        val newConflict = inconclusive.observe(filtered, newReport, inconclusive.sequence, 2025)
        assertEquals(newConflict, newConflict.observe(filtered, report.copy(at = at.plusSeconds(4)), newConflict.sequence, 2025))
        val late = newConflict.observe(result, unchanged.copy(at = at.plusSeconds(5)), partial.sequence, 2025)
        assertEquals(newConflict, late)
        val backoffAt = at.plusSeconds(900)
        val failed = late.failedValidation(fullKey, late.sequence, backoffAt)
        assertEquals(backoffAt, failed.conflicts.getValue(fullKey).nextAt)
        assertEquals(1, failed.conflicts.getValue(fullKey).attempts)
        assertEquals(failed, failed.failedValidation(fullKey, partial.sequence, backoffAt))
        val exhausted = failed.failedValidation(fullKey, failed.sequence, backoffAt.plusSeconds(900))
        assertFalse(exhausted.conflicts.getValue(fullKey).pending)
        assertEquals(exhausted, exhausted.failedValidation(fullKey, exhausted.sequence, backoffAt.plusSeconds(1_800)))
        assertEquals(newRace.observations, exhausted.observations)
        val correction = failed.observe(result, newReport.copy(rows = newReport.rows + second), failed.sequence, 2025)
        assertTrue(correction.check(board)!!.revision > revision)
        assertTrue(correction.conflicts.isEmpty())
        assertTrue(correction.observations.getValue(fullKey).full)
        assertEquals(2, correction.observations.getValue(fullKey).scores.size)
        assertEquals(0, correction.check(board)?.attempts)
    }

    @Test fun scoringVersionsAdvanceWithCoverageAndRecoverOnlyOutstandingChecks() {
        val race = F1Query(F1Kind.SPRINT, 2025, 2)
        val board = F1Query(F1Kind.DRIVERS_TABLE, 2025)
        val teamBoard = F1Query(F1Kind.TEAMS_TABLE, 2025)
        fun row(id: String, points: String, position: String) =
            F1Row(2025, 2, "Chinese Grand Prix", "shanghai", null, JSONObject()
                .put("position", position).put("positionText", position).put("points", points)
                .put("Driver", JSONObject().put("driverId", id)))
        fun driver(id: String) = race.copy(filters = mapOf(F1Filter.DRIVER to id))
        fun F1ScoringLedger.observe(query: F1Query, vararg rows: F1Row) =
            observe(query, F1Snapshot(at, rows.toList()), sequence, 2025)
        val a = row("norris", "8", "1")
        val b = row("leclerc", "7", "2")
        val c = row("russell", "6", "3")
        val v1 = F1ScoringLedger().observe(driver("norris"), a)
        val done = listOf(board, teamBoard).fold(v1) { ledger, q ->
            (1..F1_SCORING_ATTEMPTS).fold(ledger) { result, _ ->
                result.finish(q, 1, at, success = true, currentYear = 2025)
            }
        }
        val v2 = done.observe(driver("leclerc"), F1Snapshot(at, listOf(b)), 0, 2025)
        assertEquals(2L, v2.sequence)
        assertEquals(0, v2.check(board)?.attempts)
        assertEquals(v2, v2.observe(driver("leclerc"), b))
        val v3 = v2.observe(race, F1Snapshot(at, listOf(a, b, c)), 1, 2025)
        val observations = v3.observations.values.single()
        assertEquals(3L, v3.sequence)
        assertTrue(observations.full)
        assertFalse(observations.corrected)
        assertEquals(0, v3.check(teamBoard)?.attempts)
        assertEquals(v3, v3.finish(board, 2, at, success = true, currentYear = 2025))
        assertEquals(v3, v3.observe(race, c, row("norris", "8.0", "01"), b))
        assertEquals(v3, v3.observe(driver("norris"), a))
        assertEquals(v3, v3.observe(driver("norris"), F1Snapshot(at, listOf(row("norris", "4", "1"))), 2, 2025))
        val conflicting = v3.observe(driver("norris"), row("norris", "4", "1"))
        assertEquals(v3.observations, conflicting.observations)
        assertTrue(conflicting.conflicts.values.single().pending)
        val upgradeOnly = v2.observe(race, a, b)
        assertTrue(upgradeOnly.observations.values.single().full)
        assertEquals(v2.sequence, upgradeOnly.sequence)
        val corrected = v3.observe(race, a, b)
        assertEquals(4L, corrected.sequence)
        assertTrue(corrected.observations.values.single().corrected)
        val recovered = F1ScoringLedger.decode(v3.finish(board, 3, at, success = true, currentYear = 2025).encode())
        assertEquals(1, recovered.check(board)?.attempts)
        assertEquals(0, recovered.check(teamBoard)?.attempts)
        assertEquals(3L, recovered.check(teamBoard)?.revision)
        assertEquals(corrected, F1ScoringLedger.decode(corrected.encode()))
    }

    @Test fun pinnedRaceDoesNotFollowSameNameAcrossYearsAndProjectionSeparatesNextVenue() {
        val race = gp("chinese", 2)
        val next = gp("japanese", 3).let { gp ->
            gp.copy(sessions = listOf(gp.race.copy(date = LocalDate.parse("2025-04-06"),
                start = Instant.parse("2025-04-06T09:00:00Z"))), weekendStart = LocalDate.parse("2025-04-06"))
        }
        val time = checkNotNull(race.race.start)
        val before = f1RaceProjection(listOf(race, next), time.minusSeconds(1), F1Target.RACE, F1Settings())
        val after = f1RaceProjection(listOf(race, next), time, F1Target.RACE, F1Settings())
        assertEquals(race, before.next?.gp)
        assertEquals(race, after.featured)
        assertEquals(race, after.planned?.gp)
        assertEquals(next, after.next?.gp)
        val futureSprint = next.copy(sessions = next.sessions + next.race.copy(type = F1SessionType.SPRINT))
        val selected = f1RaceProjection(listOf(race, futureSprint), time, F1Target.SPRINT, F1Settings())
        assertEquals(race, selected.featured)
        assertEquals(F1SessionType.SPRINT, selected.next?.session?.type)
        val config = F1CardConfig(target = F1Target.FIXED).bindEvent(race)
        assertEquals(2025, config.year)
        assertNull(f1Next(listOf(race.copy(season = 2026)), time, F1Target.FIXED, F1Settings(),
            F1EventKey(race), config.session))
        assertTrue(F1CardConfig.read("""{"event":"chinese","target":"FIXED"}""").needsBindingYear)
        val season = F1Season(F1Feed.JOLPICA, at, listOf(race))
        val missingSprint = config.copy(session = F1SessionType.SPRINT)
        assertEquals("固定场次待公布", missingSprint.bindingProblem(season))
        val standard = race.copy(sessions = race.sessions + race.race.copy(type = F1SessionType.FP3))
        assertTrue(missingSprint.bindingProblem(season.copy(rounds = listOf(standard)))!!.contains("请重选"))
        assertEquals("固定分站已取消", config.bindingProblem(season.copy(rounds = emptyList(), cancelled = setOf(race.id))))
    }

    @Test fun coverageIgnoresRankCorrectionsButDetectsLostLapRecordsAndWrongCircuit() {
        val race = gp("chinese", 2)
        val schedule = mapOf(2025 to F1Season(F1Feed.JOLPICA, at, listOf(race)))
        val first = F1Row(2025, 2, "Chinese Grand Prix", "shanghai", 1,
            JSONObject().put("driverId", "norris").put("position", 1))
        val second = first.copy(lap = 2)
        val old = F1Snapshot(at, listOf(first, second))
        assertTrue(old.matchesSchedule(query, schedule))
        assertFalse(old.copy(rows = listOf(first.copy(circuitId = "suzuka"))).matchesSchedule(query, schedule))
        assertTrue(old.copy(rows = listOf(first)).losesCoverage(query, old))
        val corrected = first.copy(data = JSONObject().put("position", 4).put("driverId", "norris"))
        assertFalse(old.copy(rows = listOf(corrected, second)).losesCoverage(query, old))
        val reordered = first.copy(data = JSONObject().put("position", 1).put("driverId", "norris"))
        assertEquals(old.contentFingerprint(), old.copy(rows = listOf(second, reordered)).contentFingerprint())
    }

    @Test fun countdownUsesSelectedSessionsAndNeverSynthesizesMidnight() {
        val race = gp("chinese", 2)
        val dateOnly = race.copy(sessions = listOf(race.race.copy(start = null)))
        assertEquals("时间待定", f1Countdown(f1Next(listOf(dateOnly), at, F1Target.RACE, F1Settings())?.session?.start, at))
        val start = checkNotNull(race.race.start)
        assertNull(f1Next(listOf(race), start, F1Target.RACE, F1Settings()))
        val fixed = f1Next(listOf(race), start.plusSeconds(5), F1Target.FIXED, F1Settings(), "2025/chinese")
        assertEquals("计划时间已到", f1Countdown(fixed?.session?.start, start.plusSeconds(5)))
        assertEquals(race, f1Next(listOf(race), at, F1Target.CALENDAR, F1Settings())?.gp)
        assertNull(f1Next(listOf(race), at, F1Target.CALENDAR, F1Settings(selections = mapOf(2025 to emptySet()))))
        assertEquals(race.id, F1Event(race, race.race, F1Feed.JOLPICA).id.split('/')[1])
        assertEquals(86_052, f1Millis("1:26.052")?.toInt())
        assertNull(f1Millis("+0.170"))
        assertNotEquals(F1TimeMode.CIRCUIT.displayZone(race).zone, F1TimeMode.UTC.displayZone(race).zone)
    }

    @Test fun preferencesAndCardConfigsUseStableIdsAndPreserveOldDefaults() {
        val old = decodeF1Settings("""{"enabled":true,"types":["RACE"],"rounds":{"2025":[]}}""")
        assertEquals(setOf(F1SessionType.RACE), old.types)
        assertEquals(emptySet<String>(), old.selections[2025])
        assertEquals(F1ReminderMode.CALENDAR, old.reminders.mode)
        val settings = old.copy(reminders = F1ReminderOptions(F1ReminderMode.ENABLED, setOf(F1SessionType.SPRINT), 30))
        assertEquals(settings, decodeF1Settings(encodeF1Settings(settings)))
        val config = F1CardConfig(year = 2025, event = "chinese", objectId = "norris", target = F1Target.FIXED)
        assertEquals(config, F1CardConfig.validate(config.json()))
        assertEquals(9, F1CardCatalog.candidates.size)
        assertEquals(9, F1CardType.entries.map { it.type }.distinct().size)
        F1CardType.entries.forEach { assertTrue(it.sizes.all { size -> size.columnSpan <= 4 && size.rowSpan <= 4 }) }
    }

    private fun gp(id: String, round: Int) = F1GrandPrix(2025, id, id, "Shanghai", "China",
        listOf(F1Session(F1SessionType.RACE, LocalDate.parse("2025-03-30"), Instant.parse("2025-03-30T07:00:00Z"))),
        round = round, circuitId = "shanghai")

    private fun laps(offset: Int, total: Int, limit: Int, values: List<Pair<String, String>>): String {
        val laps = values.groupBy({ it.first }, { it.second }).map { (lap, ids) ->
            JSONObject().put("number", lap).put("Timings", JSONArray(ids.map {
                JSONObject().put("driverId", it).put("position", 1).put("time", "1:26.052")
            }))
        }
        val races = if (laps.isEmpty()) emptyList() else listOf(JSONObject().put("season", 2025).put("round", 2)
            .put("raceName", "Chinese Grand Prix").put("Circuit", JSONObject().put("circuitId", "shanghai"))
            .put("Laps", JSONArray(laps)))
        val table = JSONObject().put("season", 2025).put("round", 2).put("Races", JSONArray(races))
        return JSONObject().put("MRData", JSONObject().put("series", "f1").put("limit", limit).put("offset", offset)
            .put("total", total).put("RaceTable", table)).toString()
    }
}
