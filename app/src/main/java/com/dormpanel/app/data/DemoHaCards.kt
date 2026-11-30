package com.dormpanel.app.data

import com.dormpanel.app.ha.HaScheduler
import java.time.Instant
import kotlin.math.sin

/** Deterministic fixtures use the production card and history views. */
internal class DemoHaCards(private val scheduler: HaScheduler) : HaCardData {
    override val scope = "demo"
    override val connected = true
    private val listeners = linkedSetOf<() -> Unit>()
    private class Action(var state: HaActionState)
    private val actions = mutableMapOf<String, Action>()
    private val samples = listOf(
        HaCardEntity("scene.night", "晚安场景", action = HaActionState.READY),
        HaCardEntity("scene.denied", "场景 · 执行失败", action = HaActionState.READY),
        HaCardEntity("scene.timeout", "场景 · 请求超时", action = HaActionState.READY),
        HaCardEntity("script.study", "开始学习", action = HaActionState.READY),
        HaCardEntity("script.input", "脚本 · 需要参数", action = HaActionState.NEEDS_INPUT),
        HaCardEntity("script.unverified", "脚本 · 参数未知", action = HaActionState.INPUT_UNKNOWN),
        HaCardEntity("sensor.room_temperature", "室内温度", 23.6, "°C", HaActionState.READY),
        HaCardEntity("sensor.room_humidity", "室内湿度", 54.0, "%", HaActionState.READY),
        HaCardEntity("sensor.desk_temperature", "桌边温度", 24.1, "°C", HaActionState.READY),
        HaCardEntity("sensor.desk_humidity", "桌边湿度", 51.0, "%", HaActionState.READY),
        HaCardEntity("sensor.power", "插座功率", 82.5, "W", HaActionState.READY),
        HaCardEntity("sensor.empty", "传感器 · 空历史", 413.0, "ppm", HaActionState.READY),
        HaCardEntity("sensor.failed", "传感器 · 加载失败", 3.0, "kWh", HaActionState.READY),
    ).associateBy { it.id }
    private val historyObservers = mutableMapOf<Pair<String, HistoryRange>, MutableSet<(HistoryResult) -> Unit>>()
    override fun discover(kind: HaCardKind) = samples.keys.filter { it.startsWith(kind.domain + ".") }.mapNotNull(::entity)
    override fun entity(id: String) = samples[id]?.let {
        val action = actions[id]?.state
        it.copy(action = action ?: it.action, running = action == HaActionState.RUNNING)
    }
    override fun measurements(sensorId: String) = when (sensorId) {
        "room" -> listOf("sensor.room_temperature", "sensor.room_humidity")
        "desk" -> listOf("sensor.desk_temperature", "sensor.desk_humidity")
        else -> emptyList()
    }

    override fun execute(id: String): Boolean {
        if (id.startsWith("sensor.") || entity(id)?.action?.canRun != true) return false
        val request = Action(HaActionState.SENDING)
        actions[id] = request
        fun show(state: HaActionState?) {
            if (actions[id] !== request) return
            if (state == null) actions.remove(id) else request.state = state
            listeners.toList().forEach { it() }
        }
        show(HaActionState.SENDING)
        scheduler.after(if (id.endsWith(".timeout")) 2200 else 500) {
            show(when (id) {
                "scene.denied" -> HaActionState.FAILED
                "scene.timeout" -> HaActionState.TIMED_OUT
                else -> HaActionState.ACCEPTED
            })
            scheduler.after(2500) {
                show(if (id.startsWith("script.")) HaActionState.RUNNING else null)
                if (id.startsWith("script.")) scheduler.after(3500) { show(null) }
            }
        }
        return true
    }

    override fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        listener()
        return { listeners -= listener }
    }

    override fun history(id: String, range: HistoryRange, listener: (HistoryResult) -> Unit): () -> Unit {
        val key = id to range
        val observers = historyObservers.getOrPut(key) { linkedSetOf() }
        observers += listener
        listener(HistoryResult(HistoryStatus.LOADING))
        val cancel = scheduler.after(300) { listener(historyResult(id, range)) }
        return {
            cancel()
            observers -= listener
            if (observers.isEmpty()) historyObservers.remove(key)
        }
    }

    override fun refreshHistory(id: String, range: HistoryRange) {
        val observers = historyObservers[id to range]?.toList().orEmpty()
        val result = historyResult(id, range)
        observers.forEach { it(result) }
    }

    private fun historyResult(id: String, range: HistoryRange): HistoryResult {
        val entry = entity(id)
        if (id == "sensor.failed") return HistoryResult(HistoryStatus.FAILED)
        if (id == "sensor.empty" || entry?.value == null) return HistoryResult(HistoryStatus.EMPTY)
        val end = Instant.now()
        val start = end.minus(range.duration)
        val points = (0..80).filter { it !in 30..36 }.map { index ->
            HistoryPoint(start.plusSeconds(range.duration.seconds * index / 80),
                entry.value + sin(index * 0.19) * (entry.value * 0.12) + sin(index * 0.87) * (entry.value * 0.025),
                if (index < 30) 0 else 1)
        }
        return HistoryResult(HistoryStatus.READY, SensorHistory(start, end, entry.unit, points))
    }
}
