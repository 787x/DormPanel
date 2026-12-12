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

    @Test fun spoilerGateProtectsAggregatesAcrossCacheAndRoundChanges() {
        val a = gp("australian", 1)
        val b = gp("chinese", 2)
        val season = F1Season(F1Feed.JOLPICA, at, listOf(a, b))
        val snapshot = F1Snapshot(at, listOf(F1Row(2025, 2, b.name, "shanghai", null, JSONObject())))
        val exact = F1Query(F1Kind.RESULTS, 2025, 2)
        val aggregate = F1Query(F1Kind.DRIVERS_TABLE, 2025)
        val prefs = F1Preferences(spoilers = true, revealed = setOf("2025/chinese"))
        val restored = decodeF1Settings(encodeF1Settings(F1Settings(center = prefs))).center
        assertEquals(prefs, restored)
        assertTrue(restored.gate(exact, snapshot, season))
        assertFalse(restored.gate(aggregate, snapshot, season))
        assertFalse(restored.gate(aggregate.copy(round = 2), snapshot, season))
        assertFalse(restored.gate(F1Query(F1Kind.TEAMS_TABLE, 2025, 2), snapshot, season))
        assertFalse(restored.gate(exact, snapshot, season.copy(rounds = listOf(a.copy(round = 2), b.copy(round = 1)))))
        assertFalse(restored.gate(F1Query(F1Kind.RESULTS), snapshot, season))
        assertTrue(restored.copy(revealed = prefs.revealed + "2025/australian").gate(aggregate, snapshot, season))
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
