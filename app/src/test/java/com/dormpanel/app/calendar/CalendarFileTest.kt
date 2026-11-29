package com.dormpanel.app.calendar

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class CalendarFileTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val from = LocalDate.parse("2026-03-01")
    private val through = LocalDate.parse("2026-03-10")

    @Test fun multipleUidsAndExceptionsSurviveRangeExport() {
        val text = fixture(
            event("series", "DTSTART;VALUE=DATE:20260301", "DTEND;VALUE=DATE:20260303",
                "RRULE:FREQ=DAILY;COUNT=4", "EXDATE;VALUE=DATE:20260302", "RDATE;VALUE=DATE:20260307"),
            event("series", "RECURRENCE-ID;VALUE=DATE:20260303", "STATUS:CANCELLED"),
            event("series", "RECURRENCE-ID;VALUE=DATE:20260304", "DTSTART;VALUE=DATE:20260305"),
            event("timed", "DTSTART;TZID=America/New_York:20260307T230000", "DTEND:20260308T150000Z",
                "SUMMARY:中文\\,测试", "DESCRIPTION:第一行\\n第\r\n 二行", "LOCATION:楼\u0020下")
        )
        val file = CalendarFile.read(text.toByteArray(), zone)
        val items = file.events(from, through, zone)
        assertEquals(4, items.size)
        assertEquals(listOf("2026-03-01", "2026-03-05", "2026-03-07"),
            items.mapNotNull { it.firstDay?.toString() }.sorted())
        val timed = items.single { it.uid == "timed" }
        assertEquals("中文,测试", timed.title)
        assertEquals("第一行\n第二行", timed.description)
        assertEquals("2026-03-08T04:00:00Z", java.time.Instant.ofEpochMilli(timed.start).toString())
        val prepared = CalendarExport.build(items.map { ExportEvent.from("import-id", it) }, java.time.Instant.EPOCH)
        val again = CalendarFile.read(prepared.bytes, zone).events(from, through, zone)
        assertEquals(4, again.map { it.uid }.toSet().size)
        assertEquals(items.map { it.uid to it.recurrence }.toSet(),
            again.map { checkNotNull(it.originalIdentity).let { origin -> origin.uid to origin.recurrenceId } }.toSet())
        assertEquals(items.map { it.copy(uid = "", recurrence = null, timezoneId = null) }.toSet(),
            again.map { it.copy(uid = "", recurrence = null, originalIdentity = null, timezoneId = null) }.toSet())
        assertEquals(prepared.bytes.toList(),
            CalendarExport.build(again.map { ExportEvent.from("reimport", it) }, java.time.Instant.EPOCH).bytes.toList())
    }

    @Test fun malformedAndOversizeFilesFailBeforeSave() {
        listOf(
            fixture(event("bad", "DTSTART:20260230T120000Z")),
            fixture(event("bad", "DTSTART:20260301T120000Z", "RRULE:FREQ=HOURLY")),
            fixture(event("bad", "DTSTART:20260301T120000Z", "RRULE:COUNT=12")),
            fixture(event("bad", "DTSTART:20260301T120000Z", "RRULE:FREQ=DAILY;COUNT=1,2")),
            fixture(event("bad", "DTSTART;TZID=Missing/Zone:20260301T120000")),
            fixture(event("dupe", "DTSTART:20260301T120000Z"), event("dupe", "DTSTART:20260302T120000Z")),
            fixture(event("range", "DTSTART:20260301T120000Z", "RDATE;VALUE=PERIOD:20260302T120000Z/PT2H"))
        ).forEach { assertTrue(runCatching { CalendarFile.read(it.toByteArray(), zone) }.isFailure) }
        assertTrue(runCatching { CalendarFile.read(ByteArray(MAX_ICS_BYTES + 1), zone) }.isFailure)
    }

    @Test fun openEndedWeeklyMonthlyAndYearlyRulesUseBoundedWindows() {
        val input = fixture(
            event("weekly", "DTSTART:20100104T100000Z", "RRULE:FREQ=WEEKLY;BYDAY=MO,WE;WKST=MO"),
            event("monthly", "DTSTART;VALUE=DATE:20260130", "RRULE:FREQ=MONTHLY;BYDAY=FR;BYSETPOS=-1"),
            event("yearly", "DTSTART;VALUE=DATE:20240229", "RRULE:FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=29;UNTIL=20280229")
        )
        val file = CalendarFile.read(input.toByteArray(), zone)
        val feb = file.events(LocalDate.parse("2028-02-27"), LocalDate.parse("2028-03-02"), zone)
        assertEquals(listOf("weekly", "weekly", "yearly"), feb.map { it.uid })
        val month = file.events(LocalDate.parse("2026-02-01"), LocalDate.parse("2026-02-28"), zone)
        assertEquals(LocalDate.parse("2026-02-27"), month.single { it.uid == "monthly" }.firstDay)
    }

    @Test fun embeddedTimezoneAndUtf8FoldingUseOriginalSemantics() {
        val zoneComponent = listOf("BEGIN:VTIMEZONE", "TZID:Custom/Office", "BEGIN:STANDARD",
            "DTSTART:19700101T000000", "TZOFFSETFROM:+0700", "TZOFFSETTO:+0700",
            "END:STANDARD", "END:VTIMEZONE", "").joinToString("\r\n")
        val line = "测试中文🙂".repeat(36)
        val text = fixture(event("custom", "DTSTART;TZID=Custom/Office:20260301T120000", "SUMMARY:$line"))
            .replace("BEGIN:VEVENT", zoneComponent + "BEGIN:VEVENT")
        val parsed = CalendarFile.read(text.toByteArray(), zone).events(from, through, zone).single()
        assertEquals("2026-03-01T05:00:00Z", java.time.Instant.ofEpochMilli(parsed.start).toString())
        val exported = CalendarExport.build(listOf(ExportEvent.from("custom", parsed)), java.time.Instant.EPOCH)
        assertTrue(exported.bytes.toString(Charsets.UTF_8).split("\r\n").all { it.toByteArray().size <= 75 })
        assertEquals(line, CalendarFile.read(exported.bytes, zone).events(from, through, zone).single().title)
    }

    @Test fun sameUidInTwoSourcesKeepsDistinctStableIdentityAcrossMonthBoundary() {
        val input = fixture(event("shared", "DTSTART;VALUE=DATE:20260330", "DTEND;VALUE=DATE:20260403"))
        val file = CalendarFile.read(input.toByteArray(), zone)
        val march = file.events(LocalDate.parse("2026-03-31"), LocalDate.parse("2026-03-31"), zone).single()
        val april = file.events(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-30"), zone).single()
        assertEquals(march, april)
        assertEquals(LocalDate.parse("2026-04-03"), april.endDay)
        val a = ExportEvent.from("A", march)
        val b = ExportEvent.from("B", april)
        fun uids(entries: List<ExportEvent>): Set<String> {
            val output = CalendarExport.build(entries, java.time.Instant.EPOCH)
            val decoded = CalendarFile.read(output.bytes, zone)
            return decoded.events(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-02"), zone)
                .map { it.uid }.toSet()
        }
        assertEquals(2, uids(listOf(a, b)).size)
        assertEquals(uids(listOf(a)) + uids(listOf(b)), uids(listOf(a, b)))
    }

    internal companion object {
        fun fixture(vararg events: String) =
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//DormPanel//Test//EN\r\nX-WR-CALNAME:测试日历\r\n" +
                events.joinToString("") + "END:VCALENDAR\r\n"
        fun event(uid: String, vararg properties: String) =
            "BEGIN:VEVENT\r\nUID:$uid\r\nDTSTAMP:20260101T000000Z\r\n" +
                properties.joinToString("\r\n") + "\r\nEND:VEVENT\r\n"
    }
}
