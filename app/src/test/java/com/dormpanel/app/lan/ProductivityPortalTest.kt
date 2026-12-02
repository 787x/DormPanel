package com.dormpanel.app.lan

import com.dormpanel.app.schedule.ProductivityDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ProductivityPortalTest {
    private fun time(date: String, time: String, offset: String = "", zone: String? = null) =
        JSONObject().put("date", date).put("time", time).put("offset", offset).put("zone", zone)

    @Test fun deviceZoneResolvesNewTimeAndStoredOffsetIsPreserved() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val new = parsePortalDate(time("2026-12-02", "20:00", zone = shanghai.id), shanghai)
        assertEquals(Instant.parse("2026-12-02T12:00:00Z"), new.instant())
        val previous = parsePortalDate(time("2026-12-02", "20:00", "+08:00"), ZoneId.of("UTC"))
        assertEquals(new, previous)
        assertEquals(ProductivityDate("2026-12-02"), parsePortalDate(time("2026-12-02", ""), shanghai))
        assertThrows(SettingsEntryError::class.java) {
            parsePortalDate(time("2026-12-02", "20:00", zone = "UTC"), shanghai)
        }
    }

    @Test fun daylightSavingGapRejectsAndOverlapChoosesFirstOccurrence() {
        val ny = ZoneId.of("America/New_York")
        assertEquals("-04:00", parsePortalDate(time("2026-10-24", "20:00", zone = ny.id), ny).offset)
        assertEquals("-05:00", parsePortalDate(time("2026-11-24", "20:00", zone = ny.id), ny).offset)
        assertEquals("-04:00", parsePortalDate(time("2026-11-01", "01:30", zone = ny.id), ny).offset)
        assertThrows(SettingsEntryError::class.java) {
            parsePortalDate(time("2026-03-08", "02:30", zone = ny.id), ny)
        }
    }

    @Test fun filtersUseDeviceDateAndDistinguishFinishedExamsFromOverdueWork() {
        val now = Instant.parse("2026-12-01T17:00:00Z")
        val zone = ZoneId.of("Asia/Shanghai")
        val yesterday = ProductivityDate("2026-12-01")
        val today = ProductivityDate("2026-12-02")
        assertTrue(PortalTaskFilter("today", now = now, zone = zone).matches(today, false))
        val overdue = PortalTaskFilter("overdue", now = now, zone = zone)
        assertTrue(overdue.matches(yesterday, false))
        assertFalse(overdue.matches(yesterday, false, exam = true))
        assertFalse(overdue.matches(yesterday, false, ended = true))
        assertFalse(PortalTaskFilter("open", now = now, zone = zone).matches(yesterday, false, exam = true))
    }

    @Test fun pagingCountsMatchesFromBeyondTheFirstUnfilteredPage() {
        val numbers = (1..160).toList()
        val filtered = productivityPage(numbers, 0, { it >= 60 }, { JSONObject().put("number", it) })
        assertEquals(101, filtered.getInt("total"))
        assertEquals(60, filtered.getJSONArray("items").getJSONObject(0).getInt("number"))
        val last = productivityPage(numbers, 99, { it >= 60 }, { JSONObject().put("number", it) })
        assertEquals(2, last.getInt("page"))
        assertEquals(5, last.getJSONArray("items").length())
    }
}
