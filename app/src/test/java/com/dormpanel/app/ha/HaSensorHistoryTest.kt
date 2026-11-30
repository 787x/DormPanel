package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HaSensorHistoryTest {
    private val id = "sensor.temperature"
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val end = start.plusSeconds(3600)

    private fun reading(at: String, state: String, unit: String = "°C") =
        JSONObject().put("entity_id", id).put("last_updated", at).put("state", state)
            .put("attributes", JSONObject().put("unit_of_measurement", unit))

    private fun body(vararg rows: JSONObject) = JSONArray().put(JSONArray(rows.toList())).toString()

    @Test fun initialReadingIsHeldAcrossAnOtherwiseConstantRange() {
        val prior = reading(start.minusSeconds(600).toString(), "23.5")
        val model = parseSensorHistory(JSONArray(body(prior)), id, start, end)
        assertEquals(listOf(HistoryPoint(start, 23.5, 0, boundary = true),
            HistoryPoint(end, 23.5, 0, boundary = true)), model.points)
        val changed = parseSensorHistory(JSONArray(body(prior, reading(start.plusSeconds(300).toString(), "24"))), id, start, end)
        assertEquals(listOf(23.5, 23.5, 24.0, 24.0), changed.points.map { it.value })
        assertTrue(changed.points[1].boundary)
        assertFalse(changed.points[2].boundary)
    }

    @Test fun unavailableInitialStateOverridesOlderValuesAndGapsDoNotExtendTheTail() {
        val prior = reading(start.minusSeconds(600).toString(), "23.5", "°F")
        val missing = reading(start.minusSeconds(60).toString(), "unavailable")
        val at = start.plusSeconds(300)
        val measured = reading(at.toString(), "24")
        val gap = reading(start.plusSeconds(800).toString(), "unknown")
        val model = parseSensorHistory(JSONArray(body(gap, missing, measured, prior)), id, start, end)
        assertEquals(listOf(at), model.points.map { it.at })
        assertFalse(model.unitChanged)
        assertTrue(parseSensorHistory(JSONArray(body(prior, missing)), id, start, end).points.isEmpty())
        assertTrue(parseSensorHistory(JSONArray("[]"), id, start, end).points.isEmpty())
        val heldUntilGap = parseSensorHistory(JSONArray(body(prior, gap)), id, start, end)
        assertEquals(listOf(start, start.plusSeconds(800).minusNanos(1)), heldUntilGap.points.map { it.at })
        assertTrue(heldUntilGap.points.all { it.boundary })
    }

    @Test fun parsingSortsUtcBreaksGapsAndKeepsOnlyComparableUnits() {
        val history = JSONArray().put(JSONArray().apply {
            put(reading("2026-01-01T00:50:00Z", "19"))
            put(reading("2026-01-01T00:00:00Z", "66", "°F"))
            put(reading("2026-01-01T08:10:00+08:00", "4"))
            put(reading("2026-01-01T00:10:00Z", "4"))
            put(reading("2026-01-01T00:15:00Z", "1"))
            put(reading("2026-01-01T00:20:00Z", "unknown"))
            put(reading("2026-01-01T00:22:00Z", "NaN"))
            put(reading("2026-01-01T00:24:00Z", "Infinity"))
            put(reading("2026-01-01T00:30:00Z", "22"))
            put(reading("2026-01-01T00:30:00Z", "21"))
            put(reading("2026-01-01T00:40:00Z", "17"))
        })
        val model = parseSensorHistory(history, id, start, end)
        assertEquals(listOf(4.0, 1.0, 17.0, 19.0, 19.0), model.points.map { it.value })
        assertEquals(2, model.points.map { it.segment }.distinct().size)
        assertEquals("°C", model.unit)
        assertTrue(model.unitChanged)
    }

    @Test fun downsamplingBoundsPointsAndRetainsPeaksAndValleys() {
        val rows = JSONArray()
        repeat(3500) { second ->
            rows.put(reading(start.plusSeconds(second.toLong()).toString(), when (second) {
                168 -> "106"
                170 -> "-124"
                else -> "9"
            }))
        }
        val model = parseSensorHistory(JSONArray().put(rows), id, start, end)
        assertTrue(model.points.size <= 240)
        assertEquals(106.0, model.points.maxOf { it.value }, 0.01)
        assertEquals(-124.0, model.points.minOf { it.value }, 0.01)
    }

    @Test fun groupedDashboardIdsResolveToSeparateHaMeasurements() {
        val scheduler = ManualScheduler()
        val store = HaEntityStore()
        store.snapshot(JSONArray("""[
            {"entity_id":"sensor.temperature","state":"23","attributes":{"device_class":"temperature"}},
            {"entity_id":"sensor.humidity","state":"44","attributes":{"device_class":"humidity"}}
        ]"""))
        store.registry(JSONArray("""[
            {"entity_id":"sensor.temperature","device_id":"room"},
            {"entity_id":"sensor.humidity","device_id":"room"}
        ]"""))
        val cards = HaCardControls(store, scheduler, HaSensorHistory(haHttpClient(), scheduler), { _, _ -> false }, {})
        assertEquals(listOf("sensor.temperature", "sensor.humidity"), cards.measurements("ha:device:room"))
        assertTrue(cards.measurements("ha:device:missing").isEmpty())
    }

    @Test fun identicalRequestsShareAResultAndSwitchCancelsOldWork() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                val scheduler = ManualScheduler()
                var now = end
                val repository = HaSensorHistory(haHttpClient(), scheduler) { now }
                repository.configure(HaEndpoint.parse(first.url("/prefix").toString()), "fixture-one")
                repository.connection(true)
                val body = JSONArray().put(JSONArray().put(reading(start.toString(), "21"))).toString()
                first.enqueue(MockResponse().setBody(body))
                val results = mutableListOf<HistoryResult>()
                val a = repository.observe(id, HistoryRange.HOUR) { results += it }
                val b = repository.observe(id, HistoryRange.HOUR) { results += it }
                val request = first.takeRequest(3, TimeUnit.SECONDS)!!
                assertEquals("/prefix/api/history/period/${start.minusMillis(1)}", request.requestUrl!!.encodedPath)
                assertEquals(end.toString(), request.requestUrl!!.queryParameter("end_time"))
                assertEquals(id, request.requestUrl!!.queryParameter("filter_entity_id"))
                assertEquals("Bearer fixture-one", request.getHeader("Authorization"))
                await(scheduler) { results.count { it.status == HistoryStatus.READY } == 2 }
                assertEquals(1, first.requestCount)
                a()
                b()
                val c = repository.observe(id, HistoryRange.HOUR) { results += it }
                assertEquals(HistoryStatus.READY, results.last().status)
                now = now.plusSeconds(20)
                first.enqueue(MockResponse().setBody(body).setBodyDelay(500, TimeUnit.MILLISECONDS))
                repository.refresh(id, HistoryRange.HOUR)
                assertNotNull(first.takeRequest(3, TimeUnit.SECONDS))
                repository.configure(HaEndpoint.parse(second.url("/").toString()), "fixture-two")
                assertNull(results.last().history)
                second.enqueue(MockResponse().setChunkedBody("x".repeat(2 * 1024 * 1024 + 1), 16384))
                repository.connection(true)
                await(scheduler) { results.last().status == HistoryStatus.TOO_LARGE }
                assertEquals("Bearer fixture-two", second.takeRequest(3, TimeUnit.SECONDS)!!.getHeader("Authorization"))
                Thread.sleep(550)
                scheduler.advance()
                assertEquals(HistoryStatus.TOO_LARGE, results.last().status)
                assertNull(results.last().history)
                c()
            }
        }
    }

    @Test fun emptyRecorderAccessAndOfflineStatesAreDistinct() {
        val cases = listOf(200 to HistoryStatus.EMPTY, 401 to HistoryStatus.AUTH,
            403 to HistoryStatus.DENIED, 404 to HistoryStatus.RECORDER, 500 to HistoryStatus.FAILED)
        MockWebServer().use { server ->
            val scheduler = ManualScheduler()
            val repository = HaSensorHistory(haHttpClient(), scheduler) { end }
            repository.configure(HaEndpoint.parse(server.url("/").toString()), "fixture")
            repository.connection(true)
            cases.forEachIndexed { index, (code, expected) ->
                server.enqueue(MockResponse().setResponseCode(code).setBody("[]"))
                var result: HistoryResult? = null
                val cancel = repository.observe("sensor.fixture_$index", HistoryRange.DAY) { result = it }
                assertEquals(HistoryStatus.LOADING, result?.status)
                await(scheduler) { result?.status == expected }
                assertNull(result?.history)
                cancel()
            }
            repository.connection(false)
            var result: HistoryResult? = null
            val cancel = repository.observe(id, HistoryRange.WEEK) { result = it }
            assertEquals(HistoryStatus.OFFLINE, result?.status)
            assertEquals(cases.size, server.requestCount)
            cancel()
        }
    }

    @Test fun sevenDaysOfMinuteSamplesKeepSeamGapsAndExtremaWithinTheDrawingBudget() {
        MockWebServer().use { server ->
            val finish = start.plus(HistoryRange.WEEK.duration)
            val padding = "x".repeat(240)
            val windows = (0 until 7).map { day ->
                val from = start.plusSeconds(day * 86_400L)
                val records = JSONArray()
                repeat(1440) { minute ->
                    val value = when (day to minute) {
                        2 to 123 -> "104"
                        2 to 124 -> "-51"
                        3 to 0 -> "unavailable"
                        4 to 120 -> "unknown"
                        else -> (20 + minute % 3).toString()
                    }
                    val row = reading(from.plusSeconds(minute * 60L).toString(), value)
                    row.getJSONObject("attributes").put("friendly_name", padding)
                    records.put(row)
                }
                server.enqueue(MockResponse().setBody(JSONArray().put(records).toString()))
                from
            }
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler, finish)
            var result: HistoryResult? = null
            val cancel = history.observe(id, HistoryRange.WEEK) { result = it }
            await(scheduler) { result?.status == HistoryStatus.READY }
            val model = checkNotNull(result?.history)
            assertEquals(start, model.start)
            assertEquals(finish, model.end)
            assertTrue(model.points.size <= 240)
            assertEquals(104.0, model.points.maxOf { it.value }, 0.0)
            assertEquals(-51.0, model.points.minOf { it.value }, 0.0)
            assertTrue(model.points.zipWithNext().all { (a, b) -> a.at < b.at })
            assertEquals(3, model.points.map { it.segment }.distinct().size)
            assertEquals(7, server.requestCount)
            windows.forEachIndexed { day, from ->
                val url = server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!
                assertEquals(from.minusMillis(1).toString(), url.pathSegments.last())
                assertEquals(from.plusSeconds(86_400).toString(), url.queryParameter("end_time"))
                assertEquals(day != 0, "skip_initial_state" in url.queryParameterNames)
            }
            cancel()
        }
    }

    @Test fun oversizedWindowsAreSplitAndAnIncompleteRangeIsNeverPublished() {
        MockWebServer().use { server ->
            val oversized = "x".repeat(2 * 1024 * 1024 + 1)
            val scheduler = ManualScheduler()
            val finish = start.plus(HistoryRange.DAY.duration)
            val history = repository(server, scheduler, finish)
            val middle = start.plusSeconds(43_200)
            server.enqueue(MockResponse().setChunkedBody(oversized, 16384))
            server.enqueue(MockResponse().setBody(body(reading(start.toString(), "15"))))
            server.enqueue(MockResponse().setBody(body(reading(middle.toString(), "28"))))
            var result: HistoryResult? = null
            val cancel = history.observe(id, HistoryRange.DAY) { result = it }
            await(scheduler) { result?.status == HistoryStatus.READY }
            assertEquals(finish, result?.history?.end)
            assertEquals(listOf(15.0, 28.0, 28.0), result?.history?.points?.map { it.value })
            assertEquals(3, server.requestCount)
            cancel()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val from = Instant.parse(request.requestUrl!!.pathSegments.last())
                    return if (from < finish.minusSeconds(6 * 86_400L))
                        MockResponse().setBody(body(reading(from.plusSeconds(10).toString(), "15")))
                    else MockResponse().setBody(oversized)
                }
            }
            val failed = history.observe(id, HistoryRange.WEEK) { result = it }
            await(scheduler) { result?.status == HistoryStatus.TOO_LARGE }
            assertNull(result?.history)
            val count = server.requestCount
            assertTrue(count in 5..27)
            scheduler.advance(900_000)
            assertEquals(count, server.requestCount)
            failed()
        }
    }

    @Test fun transientHttpAndReadTimeoutRecoverWithoutParallelManualRequests() {
        MockWebServer().use { server ->
            var now = end
            val scheduler = ManualScheduler()
            val http = haHttpClient().newBuilder().readTimeout(200, TimeUnit.MILLISECONDS).build()
            val history = HaSensorHistory(http, scheduler, scheduler::elapsedMillis) { now }
            history.configure(HaEndpoint.parse(server.url("/").toString()), "fixture")
            history.connection(true)
            val response = body(reading(start.toString(), "24"))
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setBody(response))
            var result: HistoryResult? = null
            val cancel = history.observe(id, HistoryRange.HOUR) { result = it }
            await(scheduler) { result?.status == HistoryStatus.FAILED }
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(HistoryStatus.LOADING, result?.status)
            repeat(5) { history.refresh(id, HistoryRange.HOUR) }
            await(scheduler) { result?.status == HistoryStatus.READY }
            scheduler.advance(5000)
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(2, server.requestCount)

            scheduler.advance(6000)
            now = now.plusSeconds(11)
            server.enqueue(MockResponse().setBody(response).setHeadersDelay(1, TimeUnit.SECONDS))
            server.enqueue(MockResponse().setBody(response))
            history.refresh(id, HistoryRange.HOUR)
            await(scheduler) { result?.status == HistoryStatus.TIMEOUT }
            assertNotNull(result?.history)
            scheduler.advance(5000)
            await(scheduler) { result?.status == HistoryStatus.READY }
            assertEquals(4, server.requestCount)
            cancel()
        }
    }

    @Test fun retryBudgetAndRetryAfterAreRespectedAndAuthenticationDoesNotRetry() {
        MockWebServer().use { server ->
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler)
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "20"))
            repeat(3) { server.enqueue(MockResponse().setResponseCode(500)) }
            val failures = mutableListOf<HistoryStatus>()
            val cancel = history.observe(id, HistoryRange.HOUR) { failures += it.status }
            await(scheduler) { failures.last() == HistoryStatus.RATE_LIMITED }
            history.refresh(id, HistoryRange.HOUR)
            scheduler.advance(19_999)
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(1, server.requestCount)
            for ((index, delay) in listOf(1L, 30_000, 120_000).withIndex()) {
                scheduler.advance(delay)
                history.refresh(id, HistoryRange.HOUR)
                await(scheduler) { failures.count { it == HistoryStatus.FAILED } == index + 1 }
            }
            scheduler.advance(899_999)
            assertEquals(4, server.requestCount)
            server.enqueue(MockResponse().setBody(body(reading(start.toString(), "23"))))
            scheduler.advance(1)
            await(scheduler) { failures.last() == HistoryStatus.READY }
            cancel()

            for (code in listOf(401, 403)) {
                server.enqueue(MockResponse().setResponseCode(code))
                val stop = history.observe("sensor.auth_$code", HistoryRange.HOUR) { failures += it.status }
                await(scheduler) { failures.last() == if (code == 401) HistoryStatus.AUTH else HistoryStatus.DENIED }
                scheduler.advance(900_000)
                stop()
            }
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun manualRefreshReplacesLongBackoffAndFailureQueuesOnlyOneNewRetry() {
        MockWebServer().use { server ->
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler)
            repeat(5) { server.enqueue(MockResponse().setResponseCode(500)) }
            server.enqueue(MockResponse().setBody(body(reading(start.toString(), "27"))))
            var failures = 0
            var result: HistoryResult? = null
            val stop = history.observe(id, HistoryRange.HOUR) {
                result = it
                if (it.status == HistoryStatus.FAILED) failures++
            }
            await(scheduler) { failures == 1 }
            for ((index, delay) in listOf(5_000L, 30_000, 120_000).withIndex()) {
                scheduler.advance(delay)
                await(scheduler) { failures == index + 2 }
            }
            scheduler.advance(1000)
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(HistoryStatus.LOADING, result?.status)
            await(scheduler) { failures == 5 }
            repeat(5) { history.refresh(id, HistoryRange.HOUR) }
            scheduler.advance(899_000) // The superseded automatic retry was due here.
            assertEquals(5, server.requestCount)
            scheduler.advance(1000)
            history.refresh(id, HistoryRange.HOUR) // The replacement retry already owns the slot.
            await(scheduler) { result?.status == HistoryStatus.READY }
            assertEquals(27.0, result?.history?.points?.last()?.value)
            assertEquals(6, server.requestCount)
            stop()
        }
    }

    @Test fun serverCooldownSurvivesResubscriptionAndReconnectButNotBackendSwitch() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                val scheduler = ManualScheduler()
                val history = repository(first, scheduler)
                first.enqueue(MockResponse().setResponseCode(503)
                    .setHeader("Date", "Thu, 01 Jan 2026 00:00:00 GMT")
                    .setHeader("Retry-After", "Thu, 01 Jan 2026 00:00:30 GMT"))
                var result: HistoryResult? = null
                val hour = history.observe(id, HistoryRange.HOUR) { result = it }
                await(scheduler) { result?.status == HistoryStatus.RATE_LIMITED }
                hour()
                history.connection(false)
                val day = history.observe(id, HistoryRange.DAY) { result = it }
                history.refresh(id, HistoryRange.DAY)
                assertEquals(HistoryStatus.OFFLINE, result?.status)
                history.connection(true)
                history.refresh(id, HistoryRange.DAY)
                assertEquals(HistoryStatus.RATE_LIMITED, result?.status)
                scheduler.advance(29_999)
                assertEquals(1, first.requestCount)

                history.configure(HaEndpoint.parse(second.url("/").toString()), "fixture")
                second.enqueue(MockResponse().setBody("[]"))
                history.connection(true)
                await(scheduler) { result?.status == HistoryStatus.EMPTY }
                scheduler.advance(1000)
                assertEquals(1, first.requestCount)
                assertEquals(1, second.requestCount)
                day()
            }
        }
    }

    @Test fun cooldownLongerThanADayResumesAutomaticallyAtTheDeadline() {
        MockWebServer().use { server ->
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler)
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "86401"))
            server.enqueue(MockResponse().setBody("[]"))
            var result: HistoryResult? = null
            val stop = history.observe(id, HistoryRange.HOUR) { result = it }
            await(scheduler) { result?.status == HistoryStatus.RATE_LIMITED }
            assertEquals(listOf(86_400_000L), scheduler.pendingDelays())
            scheduler.advance(86_400_000)
            assertEquals(listOf(1000L), scheduler.pendingDelays())
            scheduler.advance(999)
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(HistoryStatus.RATE_LIMITED, result?.status)
            assertEquals(1, server.requestCount)
            scheduler.advance(1)
            await(scheduler) { result?.status == HistoryStatus.EMPTY }
            assertEquals(2, server.requestCount)
            stop()
        }
    }

    @Test fun longAndSaturatedCooldownsOnlyScheduleBoundedCancellableChecks() {
        for (header in listOf("86401", "999999999999999999999999")) {
            MockWebServer().use { server ->
                val scheduler = ManualScheduler()
                val history = repository(server, scheduler)
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", header))
                var status: HistoryStatus? = null
                val stop = history.observe(id, HistoryRange.HOUR) { status = it.status }
                await(scheduler) { status == HistoryStatus.RATE_LIMITED }
                assertEquals(listOf(86_400_000L), scheduler.pendingDelays())
                scheduler.advance(86_400_000)
                assertEquals(listOf(if (header == "86401") 1000L else 86_400_000L), scheduler.pendingDelays())
                stop()
                assertTrue(scheduler.pendingDelays().isEmpty())
                scheduler.advance(172_800_000)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun manualRefreshCanReplaceLocalBackoffAsSoonAsServerCooldownEnds() {
        MockWebServer().use { server ->
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler)
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "8"))
            server.enqueue(MockResponse().setBody("[]"))
            var result: HistoryResult? = null
            val stop = history.observe(id, HistoryRange.HOUR) { result = it }
            await(scheduler) { result?.status == HistoryStatus.FAILED }
            scheduler.advance(5000)
            await(scheduler) { result?.status == HistoryStatus.RATE_LIMITED }
            scheduler.advance(7999)
            history.refresh(id, HistoryRange.HOUR)
            assertEquals(2, server.requestCount)
            scheduler.advance(1)
            history.refresh(id, HistoryRange.HOUR)
            await(scheduler) { result?.status == HistoryStatus.EMPTY }
            scheduler.advance(22_000)
            assertEquals(3, server.requestCount)
            stop()
        }
    }

    @Test fun queuedRetriesAreCancelledOnRangeAndServerOrTokenChange() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                val scheduler = ManualScheduler()
                val history = repository(first, scheduler)
                var result: HistoryResult? = null
                first.enqueue(MockResponse().setResponseCode(500))
                val hour = history.observe(id, HistoryRange.HOUR) { result = it }
                await(scheduler) { result?.status == HistoryStatus.FAILED }
                hour()
                first.enqueue(MockResponse().setResponseCode(500))
                val day = history.observe(id, HistoryRange.DAY) { result = it }
                await(scheduler) { result?.status == HistoryStatus.FAILED }
                history.configure(HaEndpoint.parse(second.url("/").toString()), "next-token")
                second.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
                history.connection(true)
                await(scheduler) { result?.status == HistoryStatus.RATE_LIMITED }
                history.configure(HaEndpoint.parse(second.url("/").toString()), "rotated-token")
                second.enqueue(MockResponse().setBody(body(reading(start.toString(), "30"))))
                history.connection(true)
                await(scheduler) { result?.status == HistoryStatus.READY }
                scheduler.advance(6000)
                assertEquals(2, first.requestCount)
                assertEquals(2, second.requestCount)
                assertEquals("Bearer next-token", second.takeRequest().getHeader("Authorization"))
                assertEquals("Bearer rotated-token", second.takeRequest().getHeader("Authorization"))
                assertEquals(30.0, result?.history?.points?.last()?.value)
                day()
            }
        }
    }

    @Test fun onlyTwoQueriesCanHoldNetworkSlotsAtOnce() {
        MockWebServer().use { server ->
            val firstTwo = CountDownLatch(2)
            val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    firstTwo.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) return MockResponse().setResponseCode(500)
                    return MockResponse().setBody("[]")
                }
            }
            val scheduler = ManualScheduler()
            val history = repository(server, scheduler)
            var completed = 0
            val observers = (1..3).map { index ->
                history.observe("sensor.queue_$index", HistoryRange.HOUR) {
                    if (it.status == HistoryStatus.EMPTY) completed++
                }
            }
            try {
                assertTrue(firstTwo.await(3, TimeUnit.SECONDS))
                assertEquals(2, server.requestCount)
            } finally {
                release.countDown()
            }
            await(scheduler) { completed == 3 }
            assertEquals(3, server.requestCount)
            observers.forEach { it() }
        }
    }

    private fun repository(server: MockWebServer, scheduler: ManualScheduler, now: Instant = end) =
        HaSensorHistory(haHttpClient(), scheduler, scheduler::elapsedMillis) { now }.apply {
            configure(HaEndpoint.parse(server.url("/").toString()), "fixture")
            connection(true)
        }

    private fun await(scheduler: ManualScheduler, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(10)
            scheduler.advance()
        }
        assertTrue(condition())
    }
}
