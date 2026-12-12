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

    @Test fun credibleRescheduleAndWeekendFormatChangeKeepRoundIdentity() {
        val old = completeSeason()
        val sprint = race("Round 1 Grand Prix", "2026-11-30", sprint = true).apply {
            getJSONObject("FirstPractice").put("time", "12:00:00Z")
        }
        val changed = old.copyOf().apply { this[0] = sprint }
        val before = snapshot(season(2026, *old))
        val next = refreshF1Season(2026, before, F1Api { _, _ ->
            F1Payload(F1Feed.JOLPICA, season(2026, *changed))
        }, { NOW.plusSeconds(60) }) { _, _ -> }
        val moved = next.rounds.single { it.id == "round-1" }
        assertEquals(Instant.parse("2026-11-30T23:15:00Z"), moved.race.start)
        assertEquals(setOf(F1SessionType.RACE, F1SessionType.FP1, F1SessionType.QUALIFYING,
            F1SessionType.SPRINT, F1SessionType.SPRINT_QUALIFYING), moved.sessions.map { it.type }.toSet())
        val selected = F1Settings(true, setOf(F1SessionType.RACE), mapOf(2026 to setOf("round-1")))
        assertEquals(selected.events(before).single().id, selected.events(next).single().id)
        assertEquals(NOW.plusSeconds(60), next.updatedAt)
    }

    @Test fun consistentlyTruncatedOrDegradedSnapshotsCannotChangeTheSavedSeason() {
        val old = completeSeason()
        val originalBody = season(2026, *old)
        val before = snapshot(originalBody)
        val mostlyMissingSessions = completeSeason().apply {
            drop(1).forEach { it.remove("Qualifying"); it.remove("FirstPractice") }
        }
        val mostlyMissingTimes = completeSeason().apply {
            drop(1).forEach { it.remove("time"); it.getJSONObject("Qualifying").remove("time") }
        }
        val partlyMissingFormats = completeSeason().apply {
            drop(1).forEach { it.remove("SecondPractice"); it.remove("ThirdPractice") }
        }
        val sameSizeDifferentRound = old.copyOf().apply { this[23] = race("Replacement Grand Prix", round = 24) }
        for (replacement in listOf(old.take(12).toTypedArray(), mostlyMissingSessions,
            mostlyMissingTimes, partlyMissingFormats, sameSizeDifferentRound)) {
            assertRejected(before, F1Api { _, _ -> F1Payload(F1Feed.JOLPICA, season(2026, *replacement)) })
        }
        assertEquals(24, before.rounds.size)
        assertEquals(NOW, before.updatedAt)
        assertEquals(before, snapshot(originalBody))
    }

    @Test fun dateOnlyCacheUpgradesOnlyWhenDetailedFeedCoversKnownRounds() {
        val dateOnly = F1Payload(F1Feed.CALENDAR_F1, ics())
        val previous = F1Season(dateOnly.feed, NOW, dateOnly.parse(2026))
        val rounds = completeSeason()
        assertRejected(previous, F1Api { _, _ ->
            F1Payload(F1Feed.JOLPICA, season(2026, *rounds.take(12).toTypedArray()))
        })
        val updated = refreshF1Season(2026, previous, F1Api { _, _ ->
            F1Payload(F1Feed.JOLPICA, season(2026, *rounds))
        }, { NOW.plusSeconds(60) }) { _, _ -> }
        assertEquals(previous.rounds.map { it.id }.toSet(), updated.rounds.map { it.id }.toSet())
        assertEquals(F1Feed.JOLPICA, updated.feed)
        assertTrue(updated.rounds.all { it.race.start != null })
    }

    @Test fun absenceRequiresExplicitCancellationForTheSameRound() {
        val all = completeSeason()
        val before = snapshot(season(2026, *all))
        val shortened = F1Payload(F1Feed.JOLPICA, season(2026, *all.dropLast(1).toTypedArray()))
        MockWebServer().use { server ->
            val api = F1HttpApi(OkHttpClient(), server.url("/ergast/f1").toString(),
                server.url("/").toString().trimEnd('/'))
            for (confirmation in listOf(ics(), ics(cancel = 23), ics(cancel = 24).replace("Round 1 of 24", "Round 2 of 24"))) {
                server.enqueue(MockResponse().setBody(shortened.body))
                server.enqueue(MockResponse().setBody(confirmation))
                assertRejected(before, api)
            }
            server.enqueue(MockResponse().setBody(shortened.body))
            server.enqueue(MockResponse().setBody(ics(cancel = 24)))
            var writes = 0
            val next = refreshF1Season(2026, before, api, { NOW.plusSeconds(60) }) { _, _ -> writes++ }
            assertEquals(1, writes)
            assertEquals(before.rounds.map { it.id }.toSet() - "round-24", next.rounds.map { it.id }.toSet())
            assertEquals(NOW.plusSeconds(60), next.updatedAt)
        }

        val previousDates = F1Season(F1Feed.CALENDAR_F1, NOW, F1Payload(F1Feed.CALENDAR_F1, ics()).parse(2026))
        val nextDates = refreshF1Season(2026, previousDates,
            F1Api { _, _ -> F1Payload(F1Feed.CALENDAR_F1, ics(cancel = 24)) }, { NOW }) { _, _ -> }
        assertEquals(23, nextDates.rounds.size)
        assertFalse(nextDates.rounds.any { it.id == "round-24" })
    }

    @Test fun calendarF1RecognizesKnownAncillaryEntriesWithoutTreatingThemAsRounds() {
        val extras = """
            BEGIN:VEVENT
            UID:preseason@calendarf1.com
            SUMMARY:F1 2026: Pre-season testing
            DESCRIPTION:Pre-season testing ahead of the 2026 F1 season (4 days).
            DTSTART;VALUE=DATE:20260224
            DTEND;VALUE=DATE:20260228
            END:VEVENT
            BEGIN:VEVENT
            UID:promotion@calendarf1.com
            SUMMARY:The 2026 F1 season starts on Friday - get the CalendarF1 app
            DTSTART;VALUE=DATE:20260306
            DTEND;VALUE=DATE:20260307
            END:VEVENT
        """.trimIndent()
        val feed = ics(cancel = 24).replace("END:VCALENDAR", "$extras\nEND:VCALENDAR")
            .replace("SUMMARY:F1 2026: Round 1 GP", "SUMMARY:F1 2026: Round 1 GP (Sprint)")
        val calendar = parseCalendarF1(2026, feed)
        assertEquals(23, calendar.rounds.size)
        assertEquals(setOf("round-24"), calendar.cancelled)
        assertEquals(1, calendar.rounds.count { it.sprintWeekend })
        assertTrue(calendar.rounds.all { it.round == null && it.circuitId == null && it.race.start == null })
        assertThrows(IllegalArgumentException::class.java) {
            parseCalendarF1(2026, feed.replace("Pre-season testing", "Unverified extra event"))
        }
    }

    @Test fun calendarF1AcceptsExplicitUtcRaceTimesAlongsideDateOnlyWeekends() {
        val text = ics(cancel = 24)
        val mixed = text.replaceFirst("DTSTART;VALUE=DATE:20260306", "DTSTART:20260308T140000Z")
            .replaceFirst("DTEND;VALUE=DATE:20260309", "DTEND:20260308T160000Z")
        val calendar = parseCalendarF1(2026, mixed)
        val timed = calendar.rounds.single { it.id == "round-1" }
        assertEquals(Instant.parse("2026-03-08T14:00:00Z"), timed.race.start)
        assertEquals(LocalDate.parse("2026-03-08"), timed.weekendStart)
        assertNull(calendar.rounds.single { it.id == "round-2" }.race.start)
        assertTrue(calendar.rounds.all { it.round == null })
        assertEquals(setOf("round-24"), parseCalendarF1Cancellations(2026, mixed))
        assertThrows(IllegalArgumentException::class.java) {
            parseCalendarF1(2026, mixed.replaceFirst("20260308T140000Z", "20260308T140000"))
        }
    }

    @Test fun timedCalendarRecognizesPublishedCancellationStatus() {
        val timed = ics(cancel = 24)
            .replace("DTSTART;VALUE=DATE:20260306", "DTSTART:20260306T140000Z")
            .replace("DTEND;VALUE=DATE:20260309", "DTEND:20260306T160000Z")
            .replace(Regex("DESCRIPTION:Round .*"), "DESCRIPTION:Race weekend")
            .replace("Round 24 GP", "Round 24 GP (CANCELLED)")
        assertEquals(setOf("round-24"), parseCalendarF1Cancellations(2026, timed))
        assertTrue(parseCalendarF1Cancellations(2026, timed.replace("STATUS:CANCELLED", "STATUS:CONFIRMED")).isEmpty())
    }

    private fun assertRejected(previous: F1Season, api: F1Api) {
        var writes = 0
        assertTrue(runCatching { refreshF1Season(2026, previous, api, { NOW.plusSeconds(60) }) { _, _ -> writes++ } }.isFailure)
        assertEquals(0, writes)
    }

    private fun snapshot(body: String) = F1Season(F1Feed.JOLPICA, NOW, parseJolpica(2026, body)!!)

    private fun completeSeason(): Array<JSONObject> = Array(24) { index ->
        val date = LocalDate.of(2026, 3, 8).plusWeeks(index.toLong()).toString()
        race("Round ${index + 1} Grand Prix", date, index + 1).apply {
            listOf("Qualifying", "FirstPractice", "SecondPractice", "ThirdPractice").forEach { field ->
                put(field, JSONObject().put("date", date).put("time", "12:00:00Z"))
            }
        }
    }

    private fun ics(cancel: Int? = null) = buildString {
        appendLine("BEGIN:VCALENDAR")
        appendLine("VERSION:2.0")
        appendLine("PRODID:-//CalendarF1.com//F1 Calendar 2026//EN")
        for (round in 1..24) {
            appendLine("BEGIN:VEVENT")
            appendLine("UID:round-$round")
            appendLine("DTSTART;VALUE=DATE:20260306")
            appendLine("DTEND;VALUE=DATE:20260309")
            appendLine("SUMMARY:F1 2026: Round $round GP")
            appendLine("DESCRIPTION:Round $round of 24 in the 2026 F1 season.")
            appendLine("LOCATION:Circuit\\, City")
            appendLine("STATUS:${if (cancel == round) "CANCELLED" else "CONFIRMED"}")
            appendLine("END:VEVENT")
        }
        appendLine("END:VCALENDAR")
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
            var clock = NOW
            val api = F1HttpApi(client, server.url("/ergast/f1").toString(), server.url("/").toString(), now = { clock })
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1800"))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            fun failed() = runCatching {
                refreshF1Season(2026, previous, api, { NOW }) { _, _ -> throw AssertionError("HTTP error overwrite") }
            }.exceptionOrNull()
            val throttled = failed() as F1HttpException
            assertEquals(429, throttled.status)
            assertEquals(Duration.ofMinutes(30), f1RetryDelay(1, throttled))
            assertEquals(429, (failed() as F1HttpException).status)
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest().getHeader("User-Agent")!!.startsWith("DormPanel/"))
            clock = NOW.plusSeconds(1800)
            assertEquals(503, (failed() as F1HttpException).status)
            clock = clock.plusSeconds(900)
            val timeout = failed()
            assertTrue(timeout is java.io.InterruptedIOException)
            assertEquals(Duration.ofMinutes(30), f1RetryDelay(2, timeout as java.io.InterruptedIOException))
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
