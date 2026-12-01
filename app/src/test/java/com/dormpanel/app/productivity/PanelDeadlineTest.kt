package com.dormpanel.app.productivity

import com.dormpanel.app.schedule.ProductivityDate
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class PanelDeadlineTest {
    @Test fun civilDateStaysOnSelectedDayAndTimedDateUsesTheDeviceOffset() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2027, 1, 15)
        assertEquals(ProductivityDate("2027-01-15"), panelDeadline(day, null, zone))
        assertEquals(ProductivityDate("2027-01-15", "19:30", "+08:00"), panelDeadline(day, LocalTime.of(19, 30), zone))
        assertEquals("2027-01-16 08:30", ProductivityDate("2027-01-15", "19:30", "-05:00").panelDeadlineLabel(zone))
        assertEquals("+00:00", panelDeadline(day, LocalTime.NOON, ZoneOffset.UTC).offset)
    }

    @Test fun daylightSavingUsesTheSelectedDateAndRejectsNonexistentLocalTimes() {
        val zone = ZoneId.of("America/New_York")
        val spring = LocalDate.of(2027, 3, 14)
        assertThrows(IllegalArgumentException::class.java) { panelDeadline(spring, LocalTime.of(2, 30), zone) }
        assertEquals("-04:00", panelDeadline(spring, LocalTime.of(3, 30), zone).offset)
        assertEquals("-04:00", panelDeadline(LocalDate.of(2027, 11, 7), LocalTime.of(1, 30), zone).offset)
    }
}
