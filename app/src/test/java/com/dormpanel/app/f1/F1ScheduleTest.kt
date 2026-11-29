package com.dormpanel.app.f1

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class F1ScheduleTest {
    @Test fun readsPublishedSessionsAndHistoricalSprintField() {
        val gp = parseJolpica(2026, season(2026, race("Chinese Grand Prix", sprint = true)))!!.single()
        assertEquals("中国大奖赛", gp.label)
        assertEquals("Shanghai, China", gp.location)
        assertEquals(setOf(F1SessionType.RACE, F1SessionType.QUALIFYING, F1SessionType.SPRINT,
            F1SessionType.SPRINT_QUALIFYING, F1SessionType.FP1), gp.sessions.map { it.type }.toSet())
        assertNull(gp.sessions.first { it.type == F1SessionType.FP1 }.start)

        val modern = race("Chinese Grand Prix", sprint = true).apply {
            put("SprintQualifying", remove("SprintShootout"))
        }
        assertEquals(gp, parseJolpica(2026, season(2026, modern))!!.single())
        val standard = parseJolpica(2026, season(2026, race("Japanese Grand Prix").apply {
            put("SecondPractice", JSONObject().put("date", "2026-03-06"))
            put("ThirdPractice", JSONObject().put("date", "2026-03-07"))
        }))!!.single()
        assertEquals(setOf(F1SessionType.RACE, F1SessionType.FP2, F1SessionType.FP3),
            standard.sessions.map { it.type }.toSet())
    }

    @Test fun preferencesKeepEmptyAndSeasonSpecificSelectionsAndNewRounds() {
        val defaults = decodeF1Settings("{}")
        assertFalse(defaults.enabled)
        assertEquals(F1SessionType.defaults, defaults.types)
        val old = parseJolpica(2026, season(2026, race("Chinese Grand Prix", sprint = true)))!!.single()
        val extra = old.copy(id = "other")
        val snapshot = F1Season(F1Feed.JOLPICA, NOW, listOf(old, extra))
        val preferences = F1Settings(true, setOf(F1SessionType.SPRINT), mapOf(2026 to setOf(old.id), 2027 to emptySet()))
        val restored = decodeF1Settings(encodeF1Settings(preferences))
        assertEquals(preferences, restored)
        assertEquals(listOf("2026/chinese/SPRINT"), restored.events(snapshot).map { it.id })
        assertEquals(2, restored.copy(selections = emptyMap()).events(snapshot).size)
        assertTrue(restored.events(snapshot.copy(rounds = listOf(old.copy(season = 2027)))).isEmpty())
        assertTrue(restored.copy(types = emptySet()).events(snapshot).isEmpty())
        assertTrue(restored.copy(enabled = false).events(snapshot).isEmpty())
    }

    @Test fun movedRoundRetainsIdentityAndUsesDeviceDateAcrossNewYearAndDst() {
        val original = parseJolpica(2026, season(2026, race("Chinese Grand Prix")))!!.single()
        val changed = parseJolpica(2026, season(2026, race("Chinese Grand Prix", "2026-12-31", 7)))!!.single()
        val before = F1Event(original, original.race, F1Feed.JOLPICA)
        val after = F1Event(changed, changed.race, F1Feed.JOLPICA)
        assertEquals(before.id, after.id)
        assertEquals(LocalDate.parse("2027-01-01"), changed.race.day(ZoneId.of("Asia/Shanghai")))
        assertEquals(LocalDate.parse("2026-12-31"), changed.race.day(ZoneId.of("America/New_York")))
        val newYork = ZoneId.of("America/New_York")
        val daylightChange = Instant.parse("2026-03-08T07:30:00Z")
        assertEquals(3, daylightChange.atZone(newYork).hour)
        assertEquals(LocalDate.parse("2026-03-07"),
            F1Session(F1SessionType.RACE, LocalDate.parse("2026-03-08"), Instant.parse("2026-03-08T04:30:00Z")).day(newYork))
        assertEquals(LocalDate.parse("2026-03-08"), original.race.copy(start = null).day(newYork))
    }

    @Test fun validatedSnapshotsReplaceTimesAndRemoveCancelledRounds() {
        val races = arrayOf(race("Chinese Grand Prix", sprint = true), race("Japanese Grand Prix", round = 2))
        val before = F1Season(F1Feed.JOLPICA, NOW, parseJolpica(2026, season(2026, *races))!!)
        var writes = 0
        val next = refreshF1Season(2026, before,
            F1Api { _, _ -> F1Payload(F1Feed.JOLPICA, season(2026, race("Chinese Grand Prix", "2026-11-30", sprint = true))) },
            { NOW.plusSeconds(60) }) { _, _ -> writes++ }
        assertEquals(1, writes)
        assertEquals(listOf("chinese"), next.rounds.map { it.id })
        assertEquals(LocalDate.parse("2026-11-30"), next.rounds.single().race.date)
        assertEquals(NOW.plusSeconds(60), next.updatedAt)
    }

    @Test fun errorsAndPartialResponsesLeaveLastValidSnapshotOnDisk() {
        val good = season(2026, race("Chinese Grand Prix", sprint = true))
        val previous = F1Season(F1Feed.JOLPICA, NOW, parseJolpica(2026, good)!!)
        val wrongCount = JSONObject(good).apply { getJSONObject("MRData").put("total", 2) }.toString()
        var invalidWrites = 0
        listOf("{}", "{broken", season(2026), wrongCount,
            season(2026, race("Chinese Grand Prix"), race("Japanese Grand Prix")),
            season(2026, race("Chinese Grand Prix").put("date", "2026-99-99"))
        ).forEach { body ->
            assertTrue(runCatching {
                refreshF1Season(2026, previous, F1Api { _, _ -> F1Payload(F1Feed.JOLPICA, body) }, { NOW }) { _, _ ->
                    invalidWrites++
                }
            }.isFailure)
        }
        assertEquals(0, invalidWrites)
        MockWebServer().use { server ->
            val client = OkHttpClient.Builder().callTimeout(350, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
            val api = F1HttpApi(client, server.url("/ergast/f1").toString(), server.url("/").toString())
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1800"))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val causes = List(3) {
                runCatching {
                    refreshF1Season(2026, previous, api, { NOW }) { _, _ -> throw AssertionError("HTTP error overwrite") }
                }.exceptionOrNull()
            }
            assertEquals(429, (causes[0] as F1HttpException).status)
            assertEquals(Duration.ofMinutes(30), f1RetryDelay(1, causes[0] as F1HttpException))
            assertEquals(503, (causes[1] as F1HttpException).status)
            assertTrue(causes[2] is java.io.InterruptedIOException)
            assertEquals(Duration.ofMinutes(30), f1RetryDelay(2, causes[2] as java.io.InterruptedIOException))
        }
    }

    @Test fun earlySeasonUsesPublishedDatesAndCannotReplaceDetailedCacheWithEmpty() {
        MockWebServer().use { server ->
            val api = F1HttpApi(OkHttpClient(), server.url("/ergast/f1").toString(), server.url("/").toString().trimEnd('/'))
            server.enqueue(MockResponse().setBody(season(2027)))
            server.enqueue(MockResponse().setBody(FUTURE))
            val fallback = refreshF1Season(2027, null, api, { NOW }) { _, _ -> }
            assertEquals(F1Feed.CALENDAR_F1, fallback.feed)
            val gp = fallback.rounds.single()
            assertEquals("bahrain", gp.id)
            assertEquals("Bahrain International Circuit", gp.circuit)
            assertEquals(LocalDate.parse("2027-03-14"), gp.race.date)
            assertNull(gp.race.start)
            assertEquals(1, gp.sessions.size)
            assertEquals("/ergast/f1/2027/races.json?limit=100", server.takeRequest().path)
            assertEquals("/f1-calendar-2027.ics", server.takeRequest().path)
            server.enqueue(MockResponse().setBody(season(2027)))
            assertTrue(runCatching { api.fetch(2027, F1Feed.JOLPICA) }.isFailure)
            assertEquals(3, server.requestCount)
            server.enqueue(MockResponse().setBody(season(2028)))
            server.enqueue(MockResponse().setResponseCode(404))
            val unpublished = runCatching { api.fetch(2028, null) }.exceptionOrNull()
            assertTrue(unpublished is F1SeasonUnavailable)
            assertEquals(Duration.ofHours(24), f1RetryDelay(1, unpublished as F1SeasonUnavailable))
        }
    }

    companion object {
        private val NOW = Instant.parse("2026-11-29T00:00:00Z")
        private fun race(name: String, date: String = "2026-03-08", round: Int = 1, sprint: Boolean = false): JSONObject {
            val circuit = JSONObject().put("circuitId", "shanghai").put("circuitName", "Shanghai International Circuit")
                .put("Location", JSONObject().put("locality", "Shanghai").put("country", "China"))
            return JSONObject().put("raceName", name).put("season", "2026").put("round", round.toString())
                .put("date", date).put("time", "23:15:00Z").put("Circuit", circuit).apply {
                    if (sprint) {
                        val session = JSONObject().put("date", date).put("time", "13:00:00Z")
                        put("FirstPractice", JSONObject().put("date", date))
                        put("Qualifying", session)
                        put("Sprint", session)
                        put("SprintShootout", session)
                    }
                }
        }

        private fun season(year: Int, vararg rounds: JSONObject): String = JSONObject().put("MRData", JSONObject()
            .put("total", rounds.size.toString()).put("offset", "0").put("limit", "100")
            .put("RaceTable", JSONObject().put("season", year.toString()).put("Races", JSONArray(rounds.toList())))).toString()

        private val FUTURE = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//CalendarF1.com//F1 Calendar 2027//EN
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20270312
            DTEND;VALUE=DATE:20270315
            UID:f1-2027-round-1@calendarf1.com
            SUMMARY:F1 2027: Bahrain GP (Sprint)
            DESCRIPTION:Round 1 of 1 in the 2027 F1 season. Sprint weekend.
            LOCATION:Bahrain International Circuit\, Sakhir\, Bahrain
            STATUS:CONFIRMED
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
    }
}
