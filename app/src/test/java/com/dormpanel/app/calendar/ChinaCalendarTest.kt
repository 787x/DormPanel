package com.dormpanel.app.calendar

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ChinaCalendarTest {
    @Test fun completeAnnualNotices() {
        val vacations = mapOf(
            2025 to listOf("01-01/01-01", "01-28/02-04", "04-04/04-06", "05-01/05-05", "05-31/06-02", "10-01/10-08"),
            2026 to listOf("01-01/01-03", "02-15/02-23", "04-04/04-06", "05-01/05-05", "06-19/06-21", "09-25/09-27", "10-01/10-07"),
            2027 to listOf("01-01/01-03", "02-05/02-13", "04-03/04-05", "05-01/05-05", "06-09/06-09", "09-15/09-15", "10-01/10-07"),
        )
        val makeup = mapOf(
            2025 to listOf("01-26", "02-08", "04-27", "09-28", "10-11"),
            2026 to listOf("01-04", "02-14", "02-28", "05-09", "09-20", "10-10"),
            2027 to listOf("01-31", "02-14", "05-08", "09-26", "10-09"),
        )
        assertEquals(vacations.keys, ChinaHolidays.notices.keys)
        vacations.forEach { (year, ranges) ->
            fun date(value: String) = LocalDate.parse("$year-$value")
            val rest = ranges.flatMap {
                val (first, last) = it.split('/')
                generateSequence(date(first)) { it.plusDays(1) }.takeWhile { it <= date(last) }.toList()
            }.toSet()
            val work = makeup.getValue(year).map(::date).toSet()
            val note = ChinaHolidays.notices.getValue(year)
            assertTrue(note.version.startsWith("国办发明电"))
            assertTrue(note.source.startsWith("https://"))
            generateSequence(LocalDate.of(year, 1, 1)) { it.plusDays(1) }.takeWhile { it.year == year }.forEach { date ->
                val expected = when {
                    date in rest -> ChinaDayKind.HOLIDAY
                    date in work -> ChinaDayKind.MAKEUP
                    date.dayOfWeek.value >= 6 -> ChinaDayKind.WEEKEND
                    else -> ChinaDayKind.WORKDAY
                }
                val info = ChinaHolidays.day(date)
                assertEquals(date.toString(), expected, info.kind)
                if (date in rest || date in work) assertFalse(info.name.isNullOrBlank())
            }
        }
        assertEquals("春节", ChinaHolidays.day(LocalDate.parse("2027-02-13")).name)
        assertEquals(ChinaDayKind.UNKNOWN, ChinaHolidays.day(LocalDate.parse("2028-01-01")).kind)
    }

    @Test fun gregorianLeapBirthdaysHaveStableYearlyIdentity() {
        val leap = Birthday("first", "测试", BirthdayCalendar.GREGORIAN, 2, 29, birthYear = 2000)
        val range = LocalDate.parse("2023-12-30") to LocalDate.parse("2025-03-01")
        val instances = leap.occurrences(range.first, range.second).toList()
        assertEquals(listOf("2024-02-29", "2025-02-28"), instances.map { it.date.toString() })
        assertEquals(listOf(24, 25), instances.map { it.age })
        assertEquals(listOf("first-2024", "first-2025"), instances.map { it.uid })
        val sameName = leap.copy(id = "second", birthYear = null)
        val edited = leap.copy(name = "修改")
        assertEquals(instances.first().uid, edited.occurrences(range.first, range.second).first().uid)
        assertEquals(2, birthdayWindow(listOf(leap, sameName), instances.first().date, instances.first().date).count())
        assertNull(sameName.occurrences(range.first, range.second).first().age)
        assertTrue(leap.occurrences(LocalDate.parse("1999-02-01"), LocalDate.parse("1999-03-01")).none())
    }
}
