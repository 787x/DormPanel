package com.dormpanel.app.calendar

import org.junit.Assert.*
import org.junit.Test

class WebcalTimingTest {
    private val wall = 1_800_000_000_000L
    private val elapsed = 500_000L
    private val interval = 30 * 60_000L
    private val cooldown = WebcalCooldown.after(wall, elapsed, 27, 180_000)

    private val info = WebcalInfo(1, true, 30, true, wall, wall, wall, cooldown, 0, null)

    @Test fun ordinaryDeadlineTracksWallClockWhileCooldownTracksElapsedTime() {
        assertEquals(interval, webcalRefreshDelay(info, wall, false))
        assertEquals(1, webcalRefreshDelay(info, wall + interval - 1, false))
        assertEquals(0, webcalRefreshDelay(info, wall + interval, false))
        assertEquals(0, webcalRefreshDelay(info, wall - 10 * interval, false))
        assertEquals(180_000, cooldown.remaining(elapsed, 27))
        assertEquals(1, cooldown.remaining(elapsed + 179_999, 27))
        assertEquals(0, cooldown.remaining(elapsed + 180_000, 27))
        assertEquals(179_000, cooldown.remaining(1_000, 28))
        assertEquals(MAX_COOLDOWN_MS,
            WebcalCooldown.after(wall, elapsed, 27, Long.MAX_VALUE).remaining(elapsed, 27))
    }

    @Test fun networkRecoveryShortensOnlyOrdinaryBackoff() {
        val failed = info.copy(failures = 3, error = "failed")
        assertEquals(240_000, webcalRefreshDelay(failed, wall, false))
        assertEquals(50_000, webcalRefreshDelay(failed, wall + 10_000, true))
        assertEquals(170_000, cooldown.remaining(elapsed + 10_000, 27))
    }

    @Test fun noticeUsesVisibleSourcesAndRespectsOptOut() {
        val summary = CalendarFileSummary(1, 1, 0, 0, null, emptySet())
        val normal = CalendarSourceInfo("id", "fixture", 0, true, "", "", wall, summary, info)
        val failed = normal.copy(webcal = info.copy(error = "failed"))
        val paused = normal.copy(webcal = info.copy(automatic = false))
        val unavailable = normal.copy(summary = null)
        assertNull(webcalCacheNotice(listOf(normal), wall + interval - 1))
        assertEquals(WebcalCacheNotice.STALE, webcalCacheNotice(listOf(normal), wall + interval))
        assertEquals(WebcalCacheNotice.FAILED, webcalCacheNotice(listOf(normal, failed), wall + interval))
        assertEquals(WebcalCacheNotice.UNAVAILABLE, webcalCacheNotice(listOf(unavailable, failed), wall))
        assertNull(webcalCacheNotice(listOf(failed.copy(visible = false), paused, unavailable.copy(visible = false)), wall + interval))
        assertEquals(WebcalCacheNotice.FAILED, webcalCacheNotice(listOf(paused.copy(webcal = failed.webcal!!.copy(automatic = false))), wall))
    }
}
