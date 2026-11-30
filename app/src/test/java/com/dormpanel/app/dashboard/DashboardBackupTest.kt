package com.dormpanel.app.dashboard

import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.AppearanceStore
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.dashboard.persistence.*
import com.dormpanel.app.data.FakeDashboardDataSource
import com.dormpanel.app.data.SwitchIdentity
import com.dormpanel.app.weather.WeatherSourceRef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DashboardBackupTest {
    private val registry = coreCardRegistry(FakeDashboardDataSource(), AppearanceController(object : AppearanceStore {
        override fun read() = AppearanceState()
        override fun write(state: AppearanceState) = Unit
    }))
    private val clock = PlacedCard("clock-id", "clock", 0, 0, CardSize(3, 2))
    private val weather = PlacedCard("weather-id", "weather", 3, 0, CardSize(3, 2),
        WeatherCardConfiguration.Bound("home", WeatherSourceRef.QWeatherCity("101010100"), "北京",
            WeatherCardMetric.HUMIDITY).encode())
    private val switch = PlacedCard("group-id", "switch_group", 0, 3, CardSize(1, 2),
        SwitchCardConfiguration("server", "wall", listOf(
            SwitchChannelBinding(SwitchIdentity("ha:switch.right", "wall", "right-entry"), "灯"),
            SwitchChannelBinding(SwitchIdentity("ha:switch.left", "wall", "left-entry")),
        ), "墙壁开关").encode())

    private fun json(vararg cards: PlacedCard) = JSONObject(DashboardBackup.encode(cards.toList()).decodeToString())
    private fun JSONObject.cards() = getJSONArray("cards")
    private fun decode(json: JSONObject) = DashboardBackup.decode(json.toString().toByteArray(), registry)

    @Test fun realBindingsAndGeometryRoundTrip() {
        val layout = decode(json(clock, weather, switch))
        assertEquals(listOf(clock, weather, switch), layout.cards)
        assertTrue(layout.warnings.isEmpty())
        assertTrue(decode(json()).cards.isEmpty())
    }

    @Test fun malformedUnsupportedDuplicateOverlappingAndOversizedAreRejected() {
        for (bytes in listOf(
            "{truncated".toByteArray(),
            """{"format":"DormPanel.dashboard","version":1,"cards":[],}""".toByteArray(),
            """{"format":"DormPanel.dashboard","version":1,"version":1,"cards":[]}""".toByteArray(),
            byteArrayOf(0x80.toByte()),
            ByteArray(DashboardBackup.MAX_BYTES + 1),
        )) assertThrows(IllegalArgumentException::class.java) { DashboardBackup.decode(bytes, registry) }
        for (candidate in listOf(
            json(clock).put("version", 2),
            json(clock, weather).apply { cards().getJSONObject(1).put("id", clock.id) },
            json(clock, weather).apply { cards().getJSONObject(1).put("column", 2) },
            json(clock).apply { cards().getJSONObject(0).put("width", 0) },
            json(clock).apply { cards().getJSONObject(0).put("width", 1) },
            json(clock).apply { cards().getJSONObject(0).put("column", 2147483647) },
            json(clock).put("cards", JSONArray(List(49) { JSONObject() })),
        )) assertThrows(IllegalArgumentException::class.java) { decode(candidate) }
    }

    @Test fun incompatibleCardsAreIsolatedWithoutOpaqueConfiguration() {
        val candidate = json(clock, weather, switch)
        val rows = candidate.cards()
        rows.getJSONObject(1).put("type", "future.card").put("configuration", JSONObject().put("token", "fixture-secret"))
        rows.getJSONObject(2).getJSONObject("configuration").put("channels", "invalid")
        val parsed = decode(candidate)
        assertEquals(listOf(clock), parsed.cards)
        assertEquals(listOf(weather.id, switch.id), parsed.isolated.map { it.raw.id })
        assertTrue(parsed.isolated.all { it.reason == RecoveryReason.BACKUP_ISOLATED && it.raw.configurationJson == "{}" })
        assertEquals(2, parsed.warnings.size)
        assertFalse(parsed.warnings.joinToString().contains("fixture-secret"))
        assertThrows(IllegalArgumentException::class.java) { DashboardBackup.encode(listOf(clock.copy(configurationJson =
            """{"token":"fixture-secret"}"""))) }
    }

    @Test fun restoreRequiresMatchingPreviewAndOnlyPublishesAfterSuccessfulWrite() {
        val store = RestoreStore(clock)
        val holder = DashboardStateHolder(registry, store)
        val layout = decode(json(weather))
        val cancelled = holder.previewRestore(layout, emptyList())
        assertEquals(0, store.restoreCalls)
        holder.move(clock.id, 1, 0)
        holder.restore(cancelled) { assertTrue(it.isFailure) }
        assertEquals(0, store.restoreCalls)
        val current = holder.state.cards
        val preview = holder.previewRestore(layout, emptyList())
        holder.restore(preview) { assertTrue(it.isFailure) }
        assertEquals(current, holder.state.cards)
        assertFalse(holder.delete(clock.id) is com.dormpanel.app.dashboard.layout.LayoutMutationResult.Success)
        store.finish(Result.failure(IllegalStateException("Injected write failure")))
        assertEquals(current, holder.state.cards)
        holder.restore(preview) { assertTrue(it.isSuccess) }
        assertEquals(current, holder.state.cards)
        store.finish(Result.success(Unit))
        assertEquals(layout.cards, holder.state.cards)
        holder.restore(preview) { assertTrue(it.isFailure) }
        assertEquals(2, store.restoreCalls)
    }

    private class RestoreStore(card: PlacedCard) : DashboardStore {
        private val initial = StoredDashboard(true, 5, listOf(card))
        private var revision = initial.revision
        private lateinit var result: (Result<Unit>) -> Unit
        var restoreCalls = 0
        override fun load(callback: (Result<StoredDashboard>) -> Unit) = callback(Result.success(initial))
        override fun save(cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit) {
            revision++
            callback(Result.success(Unit))
        }
        override fun saveRepair(cards: List<PlacedCard>, quarantine: List<QuarantinedCard>, callback: (Result<Unit>) -> Unit) =
            save(cards, callback)
        override fun restore(expectedRevision: Long, cards: List<PlacedCard>, isolated: List<QuarantinedCard>,
            callback: (Result<Unit>) -> Unit) {
            assertEquals(revision, expectedRevision)
            restoreCalls++
            result = callback
        }
        fun finish(status: Result<Unit>) {
            if (status.isSuccess) revision++
            result(status)
        }
        override fun close() = Unit
    }
}
