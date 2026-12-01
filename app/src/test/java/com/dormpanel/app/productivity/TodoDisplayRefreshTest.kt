package com.dormpanel.app.productivity

import com.dormpanel.app.schedule.ProductivityDate
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class TodoDisplayRefreshTest {
    private class Card(var now: Instant, var zone: ZoneId) {
        var dates = emptyList<ProductivityDate>()
        var visible = true
        var labels = emptyList<Boolean>()
        val callbacks = linkedMapOf<Runnable, Long>()
        val display = TodoDisplayRefresh({ task, delay -> callbacks[task] = delay }, { callbacks.remove(it) }, ::render)
        fun render() {
            labels = dates.map { it.overdue(now, zone) }
            display.update(visible, dates, now, zone)
        }
        fun crossBoundary() {
            val (task, delay) = callbacks.entries.single()
            callbacks.remove(task)
            now = now.plusMillis(delay)
            task.run()
        }
    }

    @Test fun dateOnlyChangesAtCivilMidnightAndTimedAtFixedOffset() {
        val card = Card(Instant.parse("2026-03-09T03:59:59.500Z"), ZoneId.of("America/New_York"))
        card.dates = listOf(ProductivityDate("2026-03-08"), ProductivityDate("2026-03-09", "12:00", "+08:00"))
        card.render()
        assertEquals(listOf(false, false), card.labels)
        assertEquals(500L, card.callbacks.values.single())
        card.crossBoundary()
        assertEquals(listOf(true, false), card.labels)
        assertEquals(1L, card.callbacks.values.single())
        card.crossBoundary()
        assertEquals(listOf(true, true), card.labels)
        assertTrue(card.callbacks.isEmpty())
    }

    @Test fun replacementZoneAndVisibilityCancelTheOldCallback() {
        val card = Card(Instant.parse("2026-04-01T20:00:00Z"), ZoneId.of("UTC"))
        card.dates = listOf(ProductivityDate("2026-04-01"))
        card.render()
        val old = card.callbacks.keys.single()
        card.dates = listOf(ProductivityDate("2026-04-02")) // Edit or replacement binding
        card.render()
        val replacement = card.callbacks.keys.single()
        old.run()
        assertEquals(replacement, card.callbacks.keys.single())
        card.zone = ZoneId.of("Asia/Shanghai")
        card.render()
        assertEquals(20 * 60 * 60 * 1000L, card.callbacks.values.single())
        replacement.run()
        assertEquals(1, card.callbacks.size)
        card.visible = false
        val hidden = card.callbacks.keys.single()
        card.render()
        hidden.run()
        assertTrue(card.callbacks.isEmpty())
        card.visible = true
        card.render()
        val detached = card.callbacks.keys.single()
        card.display.stop()
        detached.run()
        assertTrue(card.callbacks.isEmpty())
        card.dates = emptyList()
        card.render()
        assertTrue(card.callbacks.isEmpty())
        card.dates = listOf(ProductivityDate("2026-04-01"))
        card.render()
        assertEquals(listOf(true), card.labels)
        card.now = Instant.parse("2026-04-01T15:59:00Z")
        card.render()
        assertEquals(listOf(false), card.labels)
        assertEquals(60_000L, card.callbacks.values.single())
    }
}
