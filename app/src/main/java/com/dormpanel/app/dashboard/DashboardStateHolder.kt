package com.dormpanel.app.dashboard

import com.dormpanel.app.dashboard.card.DashboardCardRegistry
import com.dormpanel.app.dashboard.layout.DashboardLayoutEngine
import com.dormpanel.app.dashboard.layout.LayoutFailureReason
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.DashboardGridPolicy
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.dashboard.persistence.DashboardStore
import com.dormpanel.app.dashboard.persistence.DashboardRevisionConflict
import com.dormpanel.app.dashboard.persistence.DashboardRestoreRejected
import com.dormpanel.app.dashboard.persistence.QuarantinedCard
import com.dormpanel.app.dashboard.card.WeatherCardConfiguration
import com.dormpanel.app.dashboard.card.canSave
import com.dormpanel.app.dashboard.card.isWeatherCard
import com.dormpanel.app.dashboard.card.isSwitchCard
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.dashboard.card.SwitchCardConfiguration
import java.util.UUID
import com.dormpanel.app.dashboard.persistence.ParkedCard
import com.dormpanel.app.dashboard.persistence.RawDashboardCard
import com.dormpanel.app.dashboard.catalog.CardAddCandidate

enum class ConfigurationSaveState { SAVING, FAILED }

data class DashboardUiState(
    val cards: List<PlacedCard> = emptyList(),
    val loaded: Boolean = false,
    val storageError: Boolean = false,
    val configurationSaves: Map<String, ConfigurationSaveState> = emptyMap(),
)

class DashboardStateHolder(
    private val registry: DashboardCardRegistry,
    private val store: DashboardStore,
    private val weatherPlaces: com.dormpanel.app.weather.WeatherPlaceStore? = null,
    initialOwner: String = "demo",
) {
    private var owner = initialOwner
    private var parked = emptyList<ParkedCard>()
    internal val hiddenCount get() = parked.count { it.owner == owner }
    internal var onHidden: (Int) -> Unit = {}
    internal fun readyForSwitch() = canRestore()

    private fun PlacedCard.belongsToHa() = providerType.isSwitchCard() ||
        HaCardKind.forType(providerType) != null || providerType in setOf("light", "sensor", "climate", "fan")

    private fun remainingParked(scope: String, visible: List<PlacedCard>): List<ParkedCard> {
        val ids = visible.mapTo(hashSetOf()) { it.id }
        return parked.filterNot { it.owner == scope && it.card.id in ids }
    }

    private fun arrange(cards: List<PlacedCard>, previous: String): List<PlacedCard> {
        // Older restores could leave a stale hidden copy of a visible card on disk.
        val pending = remainingParked(previous, cards)
        val visible = cards.filterNot { previous != owner && it.belongsToHa() }.toMutableList()
        val inactive = pending.filter { it.owner != owner }.toMutableList()
        if (previous != owner) cards.filter { it.belongsToHa() }.forEach {
            inactive += ParkedCard(previous, RawDashboardCard.from(it))
        }
        for (saved in pending.filter { it.owner == owner }) {
            val card = runCatching { saved.card.toModel() }.getOrNull()
            when {
                card == null -> inactive += saved
                engine.validate(visible + card) == null -> visible += card
                else -> {
                    val result = engine.addFirstAvailable(visible, card)
                    if (result is LayoutMutationResult.Success) visible += result.cards.first { it.id == card.id }
                    else inactive += saved
                }
            }
        }
        parked = inactive
        store.stageLayout(owner, parked)
        return visible
    }

    internal fun switchOwner(next: String) {
        val previous = owner
        owner = next
        if (!state.loaded) return
        val cards = arrange(state.cards, previous)
        state = state.copy(cards = cards)
        persist(cards)
        notifyListeners()
        if (hiddenCount > 0) onHidden(hiddenCount)
    }

    private val engine = DashboardLayoutEngine(DashboardGridPolicy.definition, registry)
    // All owner operations and callbacks run on the UI scheduler.
    private var closed = false
    private var pendingRecovery: List<QuarantinedCard>? = null
    private class ConfigurationWrite(val waitForLatest: Boolean = false, var attempt: Long = 0)
    private val configurationWrites = mutableMapOf<String, ConfigurationWrite>()
    private var writeAttempt = 0L
    private var completedAttempt = 0L
    private var storedRevision = 0L
    private var restoring = false
    internal var latestRestore: DashboardRestoreStatus? = null
        private set

    private var restoreHistory: DashboardRestoreHistory? = null

    internal fun useRestoreHistory(history: DashboardRestoreHistory) {
        restoreHistory = history
        latestRestore = history.read()
    }

    internal fun recordRestore(outcome: DashboardRestoreOutcome) {
        if (restoring || closed) return
        val result = DashboardRestoreStatus(outcome, System.currentTimeMillis())
        latestRestore = result
        restoreHistory?.record(result)
    }

    internal data class RestorePreview(val layout: DashboardBackup.Layout, val attempt: Long, val revision: Long,
        val replacedCount: Int, val bindingWarnings: List<String>) {
        val summary: String get() = buildString {
            append("将替换当前桌面的 $replacedCount 张卡片，恢复 ${layout.cards.size} 张卡片。")
            val ruleCount = layout.cards.count { it.visibilityRuleJson != null }
            if (ruleCount > 0) append("\n其中 $ruleCount 张卡片包含显示条件。")
            append("\n隔离 ${layout.isolated.size} 张卡片。课程、日程、待办、备忘及服务设置保持原样。")
            if (layout.warnings.isNotEmpty()) append("\n\n" + layout.warnings.joinToString("\n"))
            if (bindingWarnings.isNotEmpty()) append("\n\n" + bindingWarnings.joinToString("\n"))
        }
    }

    internal fun backupCards(): List<PlacedCard> {
        check(canRestore()) { "桌面尚未保存，请稍后重试" }
        return state.cards.toList()
    }

    internal fun previewRestore(layout: DashboardBackup.Layout, bindingWarnings: List<String>): RestorePreview {
        check(canRestore()) { "桌面尚未保存，请稍后重新预览" }
        return RestorePreview(layout, writeAttempt, storedRevision, state.cards.size, bindingWarnings)
    }

    private fun canRestore() = !closed && !restoring && state.loaded && !state.storageError &&
        completedAttempt == writeAttempt

    internal fun restore(preview: RestorePreview, done: (Result<Unit>) -> Unit) {
        if (preview.attempt != writeAttempt || preview.revision != storedRevision || restoring) {
            recordRestore(DashboardRestoreOutcome.CONFLICT)
            done(Result.failure(DashboardRevisionConflict()))
            return
        }
        if (!canRestore()) {
            recordRestore(DashboardRestoreOutcome.NOT_STARTED)
            done(Result.failure(IllegalStateException("桌面尚未保存，请重新预览")))
            return
        }
        restoring = true
        val restoredParked = remainingParked(owner, preview.layout.cards)
        fun complete(result: Result<Unit>) {
            if (result.isSuccess) parked = restoredParked else store.stageLayout(owner, parked)
            restoring = false
            recordRestore(when (result.exceptionOrNull()) {
                null -> DashboardRestoreOutcome.SUCCESS
                is DashboardRevisionConflict -> DashboardRestoreOutcome.CONFLICT
                is DashboardRestoreRejected -> DashboardRestoreOutcome.NOT_STARTED
                else -> DashboardRestoreOutcome.STORAGE_FAILED
            })
            if (!closed && result.isSuccess) {
                storedRevision++
                configurationWrites.clear()
                state = state.copy(cards = preview.layout.cards, configurationSaves = emptyMap())
                notifyListeners()
            }
            done(result)
        }
        try {
            // Room captures the staged rows in the same revision-checked transaction as the layout.
            store.stageLayout(owner, restoredParked)
            store.restore(preview.revision, preview.layout.cards, preview.layout.isolated, ::complete)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            complete(Result.failure(error))
        }
    }
    private val listeners = linkedSetOf<(DashboardUiState) -> Unit>()
    var state = DashboardUiState()
        private set

    init {
        store.load(::onLoaded)
    }

    fun addListener(listener: (DashboardUiState) -> Unit) {
        if (closed) return
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (DashboardUiState) -> Unit) {
        listeners -= listener
    }

    fun add(candidate: CardAddCandidate): LayoutMutationResult = add(candidate, UUID.randomUUID().toString())

    internal fun add(candidate: CardAddCandidate, cardId: String): LayoutMutationResult {
        val placement = previewAdd(candidate, cardId)
        if (!closed && !restoring && placement is LayoutMutationResult.Success && candidate.providerType.isSwitchCard()) {
            beginConfigurationSave(cardId, waitForLatest = true)
        }
        return commit(placement)
    }

    internal fun previewAdd(candidate: CardAddCandidate, cardId: String): LayoutMutationResult {
        val provider = registry.provider(candidate.providerType)
            ?: return LayoutMutationResult.Failure(LayoutFailureReason.UNKNOWN_PROVIDER, state.cards)
        if (!validConfiguration(provider.typeKey, candidate.configurationJson, editing = false)) {
            return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_CONFIGURATION, state.cards)
        }
        val newCard = PlacedCard(
            id = cardId,
            providerType = provider.typeKey,
            column = 0,
            row = 0,
            size = provider.defaultSize,
            configurationJson = candidate.configurationJson,
        )
        return engine.addBestFit(state.cards, newCard)
    }

    internal val editVersion: String? get() = if (canRestore()) "$storedRevision:$writeAttempt" else null

    internal fun previewCardEdit(cardId: String, change: (PlacedCard) -> PlacedCard?): LayoutMutationResult {
        val old = state.cards.firstOrNull { it.id == cardId }
            ?: return LayoutMutationResult.Failure(LayoutFailureReason.CARD_NOT_FOUND, state.cards)
        val replacement = change(old)
        if (replacement != null && (replacement.id != old.id || replacement.providerType != old.providerType ||
                replacement.configurationJson != old.configurationJson &&
                !validConfiguration(old.providerType, replacement.configurationJson, editing = true))) {
            return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_CONFIGURATION, state.cards)
        }
        val cards = state.cards.mapNotNull { if (it.id == cardId) replacement else it }
        val failure = engine.validate(cards)
        return if (failure == null) LayoutMutationResult.Success(cards) else LayoutMutationResult.Failure(failure, state.cards)
    }

    internal fun savePortalEdit(expected: String, cards: List<PlacedCard>, done: (Result<Unit>) -> Unit) {
        if (editVersion != expected || engine.validate(cards) != null) {
            done(Result.failure(DashboardRevisionConflict()))
            return
        }
        restoring = true
        val attempt = ++writeAttempt
        fun complete(result: Result<Unit>) {
            restoring = false
            completedAttempt = attempt
            if (result.isSuccess && !closed) {
                storedRevision++
                state = state.copy(cards = cards)
                notifyListeners()
            }
            done(result)
        }
        try {
            store.saveAtRevision(storedRevision, cards, ::complete)
        } catch (error: IllegalStateException) {
            complete(Result.failure(error))
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            complete(Result.failure(error))
        }
    }

    internal fun guardPortalBinding(expected: String, work: ((Result<Unit>) -> Unit) -> Unit,
        done: (Result<Unit>) -> Unit) {
        if (editVersion != expected) {
            done(Result.failure(DashboardRevisionConflict()))
            return
        }
        restoring = true
        val attempt = ++writeAttempt
        val complete: (Result<Unit>) -> Unit = { result ->
            restoring = false
            completedAttempt = attempt
            if (result.isSuccess && !closed) notifyListeners()
            done(result)
        }
        try { work(complete) } catch (error: Exception) { complete(Result.failure(error)) }
    }

    fun updateConfiguration(cardId: String, configurationJson: String): LayoutMutationResult {
        if (closed || restoring) return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_EXISTING_LAYOUT, state.cards)
        val card = state.cards.firstOrNull { it.id == cardId }
            ?: return LayoutMutationResult.Failure(LayoutFailureReason.CARD_NOT_FOUND, state.cards)
        if (!validConfiguration(card.providerType, configurationJson, editing = true)) {
            return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_CONFIGURATION, state.cards)
        }
        val saveState = state.configurationSaves[cardId]
        if (card.configurationJson == configurationJson &&
            (saveState == ConfigurationSaveState.SAVING || (saveState == null && !state.storageError))) {
            return LayoutMutationResult.Success(state.cards)
        }
        beginConfigurationSave(cardId, configurationWrites[cardId]?.waitForLatest == true)
        return commit(LayoutMutationResult.Success(state.cards.map {
            if (it.id == cardId) it.copy(configurationJson = configurationJson) else it
        }))
    }

    internal fun updateVisibilityRule(cardId: String, expected: String?, rule: com.dormpanel.app.today.VisibilityRule?,
        saved: (Boolean) -> Unit): LayoutMutationResult {
        val card = state.cards.firstOrNull { it.id == cardId }
        if (!canRestore() || card == null || card.visibilityRuleJson != expected)
            return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_CONFIGURATION, state.cards)
        return saveCardSettings(card.copy(visibilityRuleJson = rule?.encode()?.toString()), saved)
    }

    internal fun updateTodayConfig(cardId: String, expected: String, config: com.dormpanel.app.today.TodayConfig,
        saved: (Boolean) -> Unit): LayoutMutationResult {
        val card = state.cards.firstOrNull { it.id == cardId }
        if (!canRestore() || card?.providerType != com.dormpanel.app.today.TodayCardProvider.TYPE ||
            card.configurationJson != expected)
            return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_CONFIGURATION, state.cards)
        return saveCardSettings(card.copy(configurationJson = config.encode().toString()), saved)
    }

    internal fun updateF1Config(cardId: String, expected: String, json: String, saved: (Boolean) -> Unit): Boolean {
        val card = state.cards.firstOrNull { it.id == cardId } ?: return false
        if (!canRestore() || card.configurationJson != expected ||
            com.dormpanel.app.f1.F1CardType.fromType(card.providerType) == null ||
            !validConfiguration(card.providerType, json, editing = true)) return false
        return saveCardSettings(card.copy(configurationJson = json), saved) is LayoutMutationResult.Success
    }

    private fun saveCardSettings(card: PlacedCard, saved: (Boolean) -> Unit): LayoutMutationResult {
        val cards = state.cards.map { if (it.id == card.id) card else it }
        if (cards == state.cards) {
            saved(true)
            return LayoutMutationResult.Success(cards)
        }
        restoring = true
        val attempt = ++writeAttempt
        val complete: (Result<Unit>) -> Unit = { result ->
            restoring = false
            completedAttempt = attempt
            if (result.isSuccess && !closed) {
                storedRevision++
                state = state.copy(cards = cards)
                notifyListeners()
            }
            saved(result.isSuccess)
        }
        try {
            store.save(cards, complete)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            complete(Result.failure(error))
        }
        return LayoutMutationResult.Success(cards)
    }

    private fun beginConfigurationSave(cardId: String, waitForLatest: Boolean) {
        configurationWrites[cardId] = ConfigurationWrite(waitForLatest)
        state = state.copy(configurationSaves = state.configurationSaves + (cardId to ConfigurationSaveState.SAVING))
    }

    private fun validConfiguration(type: String, json: String, editing: Boolean) = when {
        HaCardKind.forType(type) != null -> HaCardConfiguration.decode(checkNotNull(HaCardKind.forType(type)), json) != null
        com.dormpanel.app.f1.F1CardType.fromType(type) != null -> runCatching {
            com.dormpanel.app.f1.F1CardConfig.validate(org.json.JSONObject(json))
        }.isSuccess
        type.isWeatherCard() -> WeatherCardConfiguration.decode(json).canSave(weatherPlaces)
        type.isSwitchCard() -> SwitchCardConfiguration.decode(json)?.canSave(type) == true
        type == com.dormpanel.app.today.TodayCardProvider.TYPE -> runCatching {
            com.dormpanel.app.today.TodayConfig.decode(org.json.JSONObject(json))
        }.isSuccess
        type == "calendar" && editing -> com.dormpanel.app.icloud.CardCalendars.decodeOrNull(json) != null
        else -> !editing
    }

    fun delete(cardId: String): LayoutMutationResult = commit(engine.delete(state.cards, cardId))

    fun move(cardId: String, column: Int, row: Int): LayoutMutationResult =
        commit(engine.move(state.cards, cardId, column, row))

    fun resize(cardId: String, size: CardSize): LayoutMutationResult {
        val current = state.cards.firstOrNull { it.id == cardId }
            ?: return LayoutMutationResult.Failure(LayoutFailureReason.CARD_NOT_FOUND, state.cards)
        if (current.size == size) return LayoutMutationResult.Success(state.cards)
        return commit(engine.resize(state.cards, cardId, size))
    }

    fun previewMove(
        cards: List<PlacedCard>,
        cardId: String,
        column: Int,
        row: Int,
    ): LayoutMutationResult = engine.move(cards, cardId, column, row)

    fun previewResize(
        cards: List<PlacedCard>,
        cardId: String,
        size: CardSize,
    ): LayoutMutationResult = engine.resize(cards, cardId, size)

    fun close() {
        if (closed) return
        closed = true
        listeners.clear()
        store.close()
    }

    private fun onLoaded(result: Result<com.dormpanel.app.dashboard.persistence.StoredDashboard>) {
        if (closed) return
        result.fold(
            onSuccess = { stored ->
                storedRevision = stored.revision
                val repair = com.dormpanel.app.dashboard.layout.DashboardLayoutRepair(
                    DashboardGridPolicy.definition, registry,
                ).repair(stored.rawCards, stored.quarantine)
                parked = stored.parked
                val restored = arrange(if (!stored.initialized) seededCards() else repair.cards, stored.owner ?: owner)
                if (hiddenCount > 0) onHidden(hiddenCount)
                state = DashboardUiState(cards = restored, loaded = true)
                // Submit before notifying: a listener may synchronously edit or close this holder.
                if (!stored.initialized) persist(restored)
                // Persist even the legacy demo owner before readyForSwitch can become true.
                else if (stored.owner != owner || parked != stored.parked ||
                    restored.map(RawDashboardCard::from) != stored.rawCards ||
                    repair.quarantine != stored.quarantine) {
                    pendingRecovery = repair.quarantine
                    persist(restored)
                }
                notifyListeners()
            },
            onFailure = {
                state = DashboardUiState(cards = seededCards(), loaded = true, storageError = true)
                notifyListeners()
            },
        )
    }

    private fun commit(result: LayoutMutationResult): LayoutMutationResult {
        if (closed || restoring) return LayoutMutationResult.Failure(LayoutFailureReason.INVALID_EXISTING_LAYOUT, state.cards)
        if (result is LayoutMutationResult.Success) {
            val ids = result.cards.mapTo(mutableSetOf()) { it.id }
            configurationWrites.keys.retainAll(ids)
            state = state.copy(cards = result.cards, storageError = false,
                configurationSaves = state.configurationSaves.filterKeys { it in ids })
            persist(result.cards)
            notifyListeners()
        }
        return result
    }

    private fun persist(cards: List<PlacedCard>) {
        if (closed) return
        val attempt = ++writeAttempt
        val writes = configurationWrites.toMap()
        writes.values.forEach { it.attempt = attempt }
        val recovery = pendingRecovery
        val complete: (Result<Unit>) -> Unit = complete@{ result ->
            if (closed) return@complete
            if (result.isSuccess) storedRevision++
            completedAttempt = attempt
            if (recovery != null && result.isSuccess && pendingRecovery === recovery) pendingRecovery = null

            val saves = state.configurationSaves.toMutableMap()
            writes.forEach { (id, write) ->
                if (configurationWrites[id] === write) {
                    if (result.isSuccess && (!write.waitForLatest || write.attempt == attempt)) {
                        configurationWrites.remove(id)
                        saves.remove(id)
                    } else if (result.isFailure && write.attempt == attempt) {
                        saves[id] = ConfigurationSaveState.FAILED
                    }
                }
            }
            val error = if (attempt == writeAttempt) result.isFailure else state.storageError
            if (error != state.storageError || saves != state.configurationSaves) {
                state = state.copy(storageError = error, configurationSaves = saves)
                notifyListeners()
            }
        }
        if (recovery == null) store.save(cards, complete)
        else store.saveRepair(cards, recovery, complete)
    }

    private fun notifyListeners() {
        for (listener in listeners.toList()) {
            if (closed) break
            listener(state)
        }
    }

    private fun seededCards(): List<PlacedCard> = listOf(
        PlacedCard("seed-clock", "clock", 0, 0, CardSize(3, 3)),
        PlacedCard("seed-weather", "weather", 3, 0, CardSize(3, 3)),
        PlacedCard("seed-weather-compact", "weather_compact_2x3", 6, 0, CardSize(2, 3)),
        PlacedCard("seed-sensor", "sensor", 0, 3, CardSize(2, 2), "{\"sensorId\":\"room\"}"),
        PlacedCard("seed-light", "light", 2, 3, CardSize(2, 2), "{\"lightId\":\"desk\"}"),
        PlacedCard("seed-bedside", "light", 4, 3, CardSize(2, 2), "{\"lightId\":\"bedside\"}"),
        PlacedCard("seed-ceiling", "light", 6, 3, CardSize(2, 2), "{\"lightId\":\"ceiling\"}"),
    )
}
