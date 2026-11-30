package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import org.json.JSONObject

internal class HaCardControls(
    private val store: HaEntityStore,
    private val scheduler: HaScheduler,
    private val histories: HaSensorHistory,
    private val send: (String, (JSONObject) -> Unit) -> Boolean,
    private val onChanged: () -> Unit,
) : HaCardData {
    private val listeners = linkedSetOf<() -> Unit>()
    private class Request(var state: HaActionState, var cancel: (() -> Unit)? = null)
    private val requests = mutableMapOf<String, Request>()
    override val scope get() = store.homeSourceId
    override var connected = false
        private set

    fun connection(value: Boolean, authError: Boolean = false) {
        connected = value
        if (!value) {
            requests.values.forEach { it.cancel?.invoke() }
            requests.clear()
        }
        histories.connection(value, authError)
    }

    override fun discover(kind: HaCardKind): List<HaCardEntity> =
        if (!connected) emptyList() else store.discovered(kind.domain).mapNotNull { raw ->
            val model = entity(raw.id) ?: return@mapNotNull null
            model.takeIf { kind != HaCardKind.HISTORY || it.value != null ||
                raw.attributes.text("state_class") in setOf("measurement", "total", "total_increasing") }
        }

    override fun entity(id: String): HaCardEntity? {
        val raw = store.entities[id]?.takeIf(store::enabled) ?: return null
        return HaCardEntity(id, store.name(raw), raw.value.toDoubleOrNull()?.takeIf { it.isFinite() },
            raw.attributes.text("unit_of_measurement"), when {
                !connected -> HaActionState.OFFLINE
                id.startsWith("sensor.") -> if (raw.usable) HaActionState.READY else HaActionState.UNAVAILABLE
                else -> store.actionState(raw).let { if (it.canRun) requests[id]?.state ?: it else it }
            }, id.startsWith("script.") && connected && raw.value == "on")
    }

    override fun measurements(sensorId: String): List<String> = store.sensorGroups()
        .firstOrNull { it.id == sensorId }?.let { listOfNotNull(it.temperature, it.humidity) }.orEmpty()

    override fun execute(id: String): Boolean {
        if (id.substringBefore('.') !in setOf("scene", "script") || entity(id)?.action?.canRun != true) return false
        val request = Request(HaActionState.SENDING)
        requests[id] = request
        val sent = send(id) { result ->
            if (requests[id] === request) {
                finish(id, request, when {
                    result.optBoolean("success") -> HaActionState.ACCEPTED
                    result.optJSONObject("error")?.text("code") == "timeout" -> HaActionState.TIMED_OUT
                    else -> HaActionState.FAILED
                })
            }
        }
        if (sent) onChanged() else finish(id, request, HaActionState.FAILED)
        return sent
    }

    private fun finish(id: String, request: Request, state: HaActionState) {
        request.state = state
        request.cancel = scheduler.after(if (state == HaActionState.ACCEPTED) 2500 else 4500) {
            if (requests[id] === request) requests.remove(id)
            onChanged()
        }
        onChanged()
    }

    override fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        listener()
        return { listeners -= listener }
    }

    fun notifyChanged() = listeners.toList().forEach { it() }

    override fun history(id: String, range: HistoryRange, listener: (HistoryResult) -> Unit) =
        histories.observe(id, range, listener)
    override fun refreshHistory(id: String, range: HistoryRange) = histories.refresh(id, range)
}
