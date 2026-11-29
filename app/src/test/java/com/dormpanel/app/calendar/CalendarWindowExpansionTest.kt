package com.dormpanel.app.calendar

import com.dormpanel.app.icloud.MAX_EXPANSION_DATE_CHECKS
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class CalendarWindowExpansionTest {
    @Test fun oldCountRuleUsesBudgetLeftByFifteenSimpleSources() {
        val date = LocalDate.parse("2026-11-30")
        val zone = ZoneOffset.UTC
        val dates = (0..15).map { i ->
            val properties = if (i == 0) arrayOf("DTSTART:19901130T120000Z", "RRULE:FREQ=YEARLY;COUNT=100")
                else arrayOf("DTSTART:20261130T130000Z")
            val data = CalendarFileTest.fixture(CalendarFileTest.event("source-$i", *properties))
            CalendarFile.read(data.toByteArray(), zone)
        }
        val results = expandCalendarWindow(dates) { file, budget -> file.projectEvents(date, date, zone, budget) }
        assertEquals((0..15).map { "source-$it" }, results.map { it?.singleOrNull()?.uid })
    }

    @Test fun complexSourcesYieldWithoutRestartAndAllWorkCountsAgainstGlobalLimit() {
        val requested = listOf(200_000, 13_500, 365, 200_000)
        val attempts = IntArray(requested.size)
        val scanned = IntArray(requested.size)
        val results = expandCalendarWindow(requested.indices.toList()) { index, budget ->
            attempts[index]++
            repeat(requested[index]) {
                budget.scanPeriod(1)
                scanned[index]++
            }
            index
        }
        assertEquals(listOf(null, 1, 2, null), results)
        assertArrayEquals(intArrayOf(1, 1, 1, 1), attempts)
        assertEquals(MAX_EXPANSION_DATE_CHECKS, scanned.sum().toLong())
        assertTrue(scanned.first() > 40_000)
        assertTrue(scanned.last() > 40_000)
    }

    @Test fun loneSourceCanUseNearlyAllAvailableChecks() {
        val results = expandCalendarWindow(listOf(Unit)) { _, budget ->
            repeat(490) { budget.scanPeriod(366) }
            true
        }
        assertEquals(listOf(true), results)
    }
}
