package com.dormpanel.app.productivity

import com.dormpanel.app.schedule.ProductivityDate
import java.time.Instant
import java.time.ZoneId

/** The card owns one callback for the earliest outstanding display change. */
internal class TodoDisplayRefresh(
    private val post: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val render: () -> Unit
) {
    private var pending: Runnable? = null

    fun update(visible: Boolean, dates: List<ProductivityDate>, now: Instant, zone: ZoneId) {
        stop()
        if (!visible) return
        val next = dates.asSequence().map { it.overdueBoundary(zone) }.filter { it > now }.minOrNull() ?: return
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                render()
            }
        }
        pending = task
        post(task, next.toEpochMilli() - now.toEpochMilli())
    }

    fun stop() {
        val task = pending
        pending = null
        task?.let(cancel)
    }
}
