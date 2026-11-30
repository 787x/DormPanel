package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.TimeUnit

class HaSensorHistoryTest {
    private val id = "sensor.temperature"
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val end = start.plusSeconds(3600)

    private fun reading(at: String, state: String, unit: String = "°C") =
        JSONObject().put("entity_id", id).put("last_updated", at).put("state", state)
            .put("attributes", JSONObject().put("unit_of_measurement", unit))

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
        assertEquals(listOf(4.0, 1.0, 17.0, 19.0), model.points.map { it.value })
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
                assertEquals("/prefix/api/history/period/${start}", request.requestUrl!!.encodedPath)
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

    private fun await(scheduler: ManualScheduler, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(10)
            scheduler.advance()
        }
        assertTrue(condition())
    }
}
