package com.dormpanel.app.f1

import android.os.Handler
import android.os.Looper

/** Owns only subscriptions. All data and status are read from the repository. */
internal class F1Subscriptions(private val repository: F1Repository, private val render: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val queries = linkedMapOf<F1Query, AutoCloseable>()
    private val years = linkedMapOf<Int, AutoCloseable>()
    private var active = false
    private val redraw = Runnable { if (active) render() }
    private val invalidate: () -> Unit = {
        if (active) {
            handler.removeCallbacks(redraw)
            handler.post(redraw)
        }
    }

    fun activate() {
        if (active) return
        active = true
        repository.calendar.addStatusListener(invalidate)
    }

    fun bind(wantedYears: Set<Int>, wantedQueries: Set<F1Query>) {
        if (!active) return
        // Acquire first so changing year does not transiently deactivate the calendar service.
        wantedYears.forEach { year -> years.getOrPut(year) { repository.calendar.observeSeason(year) } }
        (years.keys - wantedYears).forEach { years.remove(it)?.close() }
        (queries.keys - wantedQueries).forEach { queries.remove(it)?.close() }
        wantedQueries.forEach { query -> queries.getOrPut(query) { repository.watch(query, invalidate) } }
    }

    fun refresh() = repository.refresh(queries.keys, years.keys)

    fun release() {
        if (!active) return
        active = false
        repository.calendar.removeStatusListener(invalidate)
        queries.values.forEach(AutoCloseable::close)
        years.values.forEach(AutoCloseable::close)
        queries.clear()
        years.clear()
        handler.removeCallbacks(redraw)
    }

}
