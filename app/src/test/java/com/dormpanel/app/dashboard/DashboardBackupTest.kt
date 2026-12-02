package com.dormpanel.app.dashboard

import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.AppearanceStore
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.dashboard.persistence.*
import com.dormpanel.app.data.FakeDashboardDataSource
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.data.HistoryRange
import com.dormpanel.app.data.SwitchIdentity
import com.dormpanel.app.weather.WeatherSourceRef
import com.dormpanel.app.today.TodayCardProvider
import com.dormpanel.app.today.TodayConfig
import com.dormpanel.app.today.TodaySection
import com.dormpanel.app.productivity.ProductivityLayoutSource
import com.dormpanel.app.schedule.*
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

    @Test fun todayWeatherSelectionSurvivesBackupAndHistoricalDefaults() {
        val clockProvider = requireNotNull(registry.provider("clock"))
        val overview = object : DashboardCardProvider by clockProvider {
            override val typeKey = TodayCardProvider.TYPE
        }
        val overviewRegistry = DashboardCardRegistry(registry.providers + overview)
        val old = clock.copy(providerType = TodayCardProvider.TYPE)
        fun restored(card: PlacedCard, version: Int): TodayConfig {
            val payload = json(card).put("version", version).toString().toByteArray()
            val restored = DashboardBackup.decode(payload, overviewRegistry).cards.single()
            return TodayConfig.decode(JSONObject(restored.configurationJson))
        }
        for (version in 1..3) assertFalse(TodaySection.WEATHER in restored(old, version).sections)
        val disabled = TodayConfig(setOf(TodaySection.COURSES))
        val enabled = disabled.copy(sections = disabled.sections + TodaySection.WEATHER)
        for (config in listOf(disabled, enabled)) {
            assertEquals(config, restored(old.copy(configurationJson = config.encode().toString()), 3))
        }
    }

    @Test fun visibilityRulesRoundTripAndUnsafeRuleIsIsolated() {
        val rule = com.dormpanel.app.today.VisibilityRule(true, listOf(com.dormpanel.app.today.Condition.Course(15)))
        val configured = switch.copy(visibilityRuleJson = rule.encode().toString())
        val modern = json(clock, configured)
        assertEquals(listOf(clock, configured), decode(modern).cards)
        val old = json(clock, switch).put("version", 2)
        assertEquals(listOf(clock, switch), decode(old).cards)
        val deadline = com.dormpanel.app.today.Condition.Deadline(
            com.dormpanel.app.today.DeadlineKind.HOMEWORK, com.dormpanel.app.today.DeadlineRange.THREE)
        val extended = configured.copy(visibilityRuleJson = rule.copy(conditions = rule.conditions + deadline).encode().toString())
        assertEquals(listOf(clock, extended), DashboardBackup.decode(DashboardBackup.encode(listOf(clock, extended)), registry).cards)
        modern.cards().getJSONObject(1).getJSONObject("visibilityRule").put("future", "fixture-secret")
        val isolated = decode(modern).isolated.single()
        assertNull(isolated.raw.visibilityRuleJson)
        assertEquals("{}", isolated.raw.configurationJson)
    }

    @Test fun failedRuleWriteLeavesOriginalBindingAndRuleUnchanged() {
        val store = RestoreStore(switch)
        val holder = DashboardStateHolder(registry, store)
        val rule = com.dormpanel.app.today.VisibilityRule(true, listOf(com.dormpanel.app.today.Condition.Course(15)))
        store.rejectSave = true
        holder.updateVisibilityRule(switch.id, null, rule) { assertFalse(it) }
        assertEquals(switch, holder.state.cards.single())
        store.rejectSave = false
        holder.updateVisibilityRule(switch.id, null, rule) { assertTrue(it) }
        assertEquals(switch.copy(visibilityRuleJson = rule.encode().toString()), holder.state.cards.single())
    }

    @Test fun haBindingsPreserveLayoutAndRejectUnlistedOrMistypedConfiguration() {
        val source = "a".repeat(64)
        val kinds = HaCardKind.entries
        val cards = kinds.mapIndexed { index, kind ->
            val binding = HaCardConfiguration(source, "${kind.domain}.example", "My shortcut",
                HaCardIcon.MOON, confirm = false, range = HistoryRange.WEEK)
            PlacedCard(kind.type, kind.type, index * 2, 0, CardSize(2, if (kind == HaCardKind.HISTORY) 2 else 1),
                binding.encode(kind))
        }
        assertEquals(cards, decode(json(*cards.toTypedArray())).cards)
        val invalid = json(clock.copy(row = 3), *cards.toTypedArray())
        invalid.cards().getJSONObject(1).getJSONObject("configuration").put("token", "fixture")
        invalid.cards().getJSONObject(2).getJSONObject("configuration").put("confirm", "false")
        invalid.cards().getJSONObject(3).getJSONObject("configuration").put("entity", "script.example")
        val layout = decode(invalid)
        assertEquals(listOf(clock.copy(row = 3)), layout.cards)
        assertEquals(cards.map { it.id }, layout.isolated.map { it.raw.id })
        assertTrue(layout.isolated.all { it.raw.configurationJson == "{}" })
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
            json(clock).put("version", 4),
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

    @Test fun legacyAndVersionedProductivityReferencesCheckDatasetRecordAndKind() {
        val productivity = DashboardCardRegistry(registry.providers + listOf("todo", "memo").map { type ->
            object : DashboardCardProvider by registry.providers.first() { override val typeKey = type }
        })
        val dataset = "11111111-1111-1111-1111-111111111111"
        val list = ProductivityRecord.TodoList("22222222-2222-2222-2222-222222222222", "私密清单")
        val memo = ProductivityRecord.Memo("33333333-3333-3333-3333-333333333333", "私密备忘", "私密正文")
        val records = listOf(list, memo).map(SharedProductivity::encode)
        val view = ProductivityView(SharedProductivity.project(records), ProductivityVersion(dataset, 1, ""),
            writeBlock = null, conflict = null, pending = false)
        val todoCard = clock.copy(providerType = "todo")
        val memoCard = weather.copy(providerType = "memo", configurationJson = "{}")
        val legacy = json(todoCard, memoCard).put("version", 1).toString().toByteArray()
        for (card in DashboardBackup.decode(legacy, productivity).cards) {
            val reference = ProductivityLayoutSource.readPortable(JSONObject(card.configurationJson))
            assertEquals(ProductivityLayoutSource.REBIND, reference)
            assertTrue(productivitySourcePreview(card.providerType, reference, view).contains("需要重新绑定"))
        }

        val refs = listOf(ProductivityTarget(dataset, list.id).encode(), ProductivityTarget(dataset, memo.id).encode())
        val portable = listOf(todoCard, memoCard).zip(refs).map { (card, ref) ->
            card.copy(configurationJson = ProductivityLayoutSource.portable(ref).toString())
        }
        val bytes = DashboardBackup.encode(portable)
        assertFalse(bytes.decodeToString().contains("私密"))
        val layout = DashboardBackup.decode(bytes, productivity)
        assertEquals(portable, layout.cards)
        for ((card, ref) in layout.cards.zip(refs)) {
            assertTrue(productivitySourcePreview(card.providerType, ref, view).contains("已验证，可以恢复"))
            assertTrue(productivitySourcePreview(card.providerType, ref, null).contains("需要重新绑定"))
            assertTrue(productivitySourcePreview(card.providerType, ref, view.copy(
                version = ProductivityVersion("44444444-4444-4444-4444-444444444444", 1, ""))).contains("需要重新绑定"))
            assertTrue(productivitySourcePreview(card.providerType, ref, view.copy(
                content = SharedProductivity.project(emptyList()))).contains("需要重新绑定"))
        }
        assertTrue(productivitySourcePreview("memo", refs.first(), view).contains("需要重新绑定"))
        assertTrue(productivitySourcePreview("todo", "local", view).contains("本机数据"))
        assertThrows(IllegalArgumentException::class.java) {
            DashboardBackup.encode(listOf(todoCard.copy(
                configurationJson = """{"productivitySource":"token/password"}""")))
        }
    }

    @Test fun portableProductivitySourcePreservesExplicitStatesAndRejectsInvalidValues() {
        val shared = "11111111-1111-1111-1111-111111111111/22222222-2222-2222-2222-222222222222"
        for ((source, expected) in listOf(null to "local", "local" to "local", "rebind" to "rebind", shared to shared)) {
            assertEquals(expected, ProductivityLayoutSource.readPortable(ProductivityLayoutSource.portable(source)))
        }
        for (source in listOf("", " ", "invalid", "$shared/extra",
            "00000000-0000-0000-0000-000000000000/22222222-2222-2222-2222-222222222222")) {
            assertThrows(IllegalArgumentException::class.java) { ProductivityLayoutSource.portable(source) }
        }
    }

    @Test fun restoreRequiresMatchingPreviewAndOnlyPublishesAfterSuccessfulWrite() {
        val store = RestoreStore(clock)
        val holder = DashboardStateHolder(registry, store)
        val layout = decode(json(weather))
        val cancelled = holder.previewRestore(layout, emptyList())
        holder.recordRestore(DashboardRestoreOutcome.CANCELLED)
        assertEquals(DashboardRestoreOutcome.CANCELLED, holder.latestRestore?.outcome)
        assertEquals(0, store.restoreCalls)
        holder.move(clock.id, 1, 0)
        holder.restore(cancelled) { assertTrue(it.isFailure) }
        assertEquals(DashboardRestoreOutcome.CONFLICT, holder.latestRestore?.outcome)
        assertEquals(0, store.restoreCalls)
        val current = holder.state.cards
        val preview = holder.previewRestore(layout, emptyList())
        holder.restore(preview) { assertTrue(it.isFailure) }
        assertEquals(current, holder.state.cards)
        assertFalse(holder.delete(clock.id) is com.dormpanel.app.dashboard.layout.LayoutMutationResult.Success)
        store.finish(Result.failure(IllegalStateException("Injected write failure")))
        assertEquals(current, holder.state.cards)
        assertEquals(DashboardRestoreOutcome.STORAGE_FAILED, holder.latestRestore?.outcome)
        assertTrue(requireNotNull(holder.latestRestore).time > 0)
        assertFalse(holder.state.storageError)
        holder.restore(preview) { assertTrue(it.isSuccess) }
        assertEquals(current, holder.state.cards)
        store.finish(Result.success(Unit))
        assertEquals(layout.cards, holder.state.cards)
        assertEquals(DashboardRestoreOutcome.SUCCESS, holder.latestRestore?.outcome)
        holder.restore(preview) { assertTrue(it.isFailure) }
        assertEquals(2, store.restoreCalls)
    }

    private class RestoreStore(card: PlacedCard) : DashboardStore {
        private val initial = StoredDashboard(true, 5, listOf(card))
        private var revision = initial.revision
        private lateinit var result: (Result<Unit>) -> Unit
        var restoreCalls = 0
        var rejectSave = false
        override fun load(callback: (Result<StoredDashboard>) -> Unit) = callback(Result.success(initial))
        override fun save(cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit) {
            if (rejectSave) {
                callback(Result.failure(IllegalStateException("Injected write failure")))
                return
            }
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
