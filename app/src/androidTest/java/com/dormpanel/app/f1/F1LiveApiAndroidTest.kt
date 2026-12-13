package com.dormpanel.app.f1

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class F1LiveApiAndroidTest {
    @Test fun verifyPublishedErgastDataUsingTheAndroidTransport() {
        assumeTrue("Enable live checking explicitly with -e f1Live true",
            InstrumentationRegistry.getArguments().getString("f1Live") == "true")
        val api = F1HttpApi()
        val group = InstrumentationRegistry.getArguments().getString("f1LiveGroup") ?: "all"
        require(group in setOf("all", "races", "directory", "fallback"))
        if (group == "fallback") {
            val payload = api.fetch(2027, null)
            val rounds = payload.parse(2027)
            assertTrue(rounds.isNotEmpty())
            if (payload.feed == F1Feed.CALENDAR_F1) {
                assertTrue(rounds.all { it.round == null && it.circuitId == null })
                assertTrue(rounds.any { it.sprintWeekend })
            }
            Log.i("DormPanelF1Live", "2027 schedule · ${payload.feed.label} · ${rounds.size} rounds · ${rounds.count { it.race.start != null }} UTC race starts")
            return
        }
        if (group != "directory") {
            val schedule = api.fetch(2024, null).parse(2024)
            assertTrue(schedule.any { it.round == 1 && it.circuitId == "bahrain" })
            Log.i("DormPanelF1Live", "2024/races.json · ${schedule.size} rounds")
        }
        val races = listOf(
            F1Query(F1Kind.RESULTS, 1950, 1),
            F1Query(F1Kind.QUALIFYING, 2024, 1),
            F1Query(F1Kind.SPRINT, 2024, 5),
            F1Query(F1Kind.DRIVERS_TABLE, 2024, 1),
            F1Query(F1Kind.TEAMS_TABLE, 2024),
            F1Query(F1Kind.PIT, 2024, 1),
            F1Query(F1Kind.LAPS, 2024, 1),
        )
        val directory = listOf(
            F1Query(F1Kind.DRIVERS, 2024),
            F1Query(F1Kind.TEAMS, 2024),
            F1Query(F1Kind.CIRCUITS),
            F1Query(F1Kind.SEASONS),
            F1Query(F1Kind.STATUS, 2024, filters = mapOf(F1Filter.DRIVER to "norris")),
            F1Query(F1Kind.RACES, filters = mapOf(F1Filter.CIRCUIT to "monza")),
        )
        val queries = when (group) {
            "races" -> races
            "directory" -> directory
            else -> races + directory
        }
        queries.forEach { query ->
            val fetched = fetchF1Snapshot(query, api, Instant::now) { true }
            assertTrue(query.path, fetched.rows.isNotEmpty())
            if (query.kind == F1Kind.LAPS) assertTrue("multiple pages were assembled", fetched.rows.size > 1000)
            Log.i("DormPanelF1Live", "${query.path} · ${fetched.rows.size} rows")
        }
    }
}
