package com.dormpanel.app.data

import java.time.Duration
import java.time.Instant

enum class HaCardKind(val type: String, val domain: String) {
    SCENE("ha_scene", "scene"), SCRIPT("ha_script", "script"), HISTORY("ha_history", "sensor");

    companion object {
        fun forType(type: String) = entries.firstOrNull { it.type == type }
    }
}

enum class HaActionState(val canRun: Boolean = false) {
    READY(true), RUNNING(true), OFFLINE, UNAVAILABLE, MISSING, NEEDS_INPUT, INPUT_UNKNOWN,
    SENDING, ACCEPTED, FAILED, TIMED_OUT
}

data class HaCardEntity(
    val id: String,
    val name: String,
    val value: Double? = null,
    val unit: String = "",
    val action: HaActionState = HaActionState.UNAVAILABLE,
    val running: Boolean = false,
)

enum class HistoryRange(val label: String, val duration: Duration) {
    HOUR("1h", Duration.ofHours(1)), DAY("24h", Duration.ofDays(1)), WEEK("7d", Duration.ofDays(7))
}

data class HistoryPoint(val at: Instant, val value: Double, val segment: Int, val boundary: Boolean = false)
data class SensorHistory(
    val start: Instant, val end: Instant, val unit: String, val points: List<HistoryPoint>,
    val unitChanged: Boolean = false,
)

enum class HistoryStatus { LOADING, READY, EMPTY, STALE, OFFLINE, AUTH, DENIED, RECORDER, TIMEOUT, TOO_LARGE, RATE_LIMITED, FAILED }
data class HistoryResult(val status: HistoryStatus, val history: SensorHistory? = null)

/** Main-thread projections and subscriptions shared by Demo and HA. */
interface HaCardData {
    val scope: String
    val connected: Boolean
    fun discover(kind: HaCardKind): List<HaCardEntity>
    fun entity(id: String): HaCardEntity?
    fun measurements(sensorId: String): List<String>
    fun execute(id: String): Boolean
    fun observe(listener: () -> Unit): () -> Unit
    fun history(id: String, range: HistoryRange, listener: (HistoryResult) -> Unit): () -> Unit
    fun refreshHistory(id: String, range: HistoryRange)
}
