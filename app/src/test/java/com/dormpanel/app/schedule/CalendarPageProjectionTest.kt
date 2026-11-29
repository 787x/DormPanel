package com.dormpanel.app.schedule

import com.dormpanel.app.calendar.Birthday
import com.dormpanel.app.calendar.BirthdayCalendar
import com.dormpanel.app.calendar.CalendarExport
import com.dormpanel.app.calendar.CalendarFile
import com.dormpanel.app.calendar.CalendarSourceInfo
import com.dormpanel.app.calendar.ExportEvent
import com.dormpanel.app.calendar.birthdayExport
import com.dormpanel.app.calendar.WebcalCooldown
import com.dormpanel.app.calendar.WebcalInfo
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.f1.F1Feed
import com.dormpanel.app.f1.F1GrandPrix
import com.dormpanel.app.f1.F1Session
import com.dormpanel.app.f1.F1SessionType
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendar
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudEvent
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.util.Locale

class CalendarPageProjectionTest {
    @Test fun weeksUseLocaleAndNavigationRetainsASelectedDayAcrossTheYear() {
        val date = LocalDate.parse("2026-12-31")
        assertEquals(LocalDate.parse("2026-12-27"), calendarDays(CalendarViewMode.WEEK, date, Locale.US).first())
        assertEquals(LocalDate.parse("2026-12-28"), calendarDays(CalendarViewMode.WEEK, date, Locale.UK).first())
        assertEquals(LocalDate.parse("2027-01-03"), calendarDays(CalendarViewMode.WEEK, date, Locale.UK).last())
        assertEquals(LocalDate.parse("2027-01-07"), moveCalendarDate(date, CalendarViewMode.WEEK, 1))
        val feb = moveCalendarDate(date, CalendarViewMode.MONTH, 2)
        assertEquals(LocalDate.parse("2027-02-28"), feb)
        assertTrue(feb in calendarDays(CalendarViewMode.MONTH, feb, Locale.UK))
    }

    @Test fun sixSourcesShareDayMembershipAndIdentityAcrossWindowBoundaries() {
        val date = LocalDate.parse("2026-12-31")
        val next = date.plusDays(1)
        val start = date.atTime(23, 0).toInstant(UTC)
        val end = start.plusSeconds(7200)
        val local = CalendarEvent("local", "Local event", start.toEpochMilli(), end.toEpochMilli())
        val calendar = CloudCalendar("cloud", "https://example.test/".toHttpUrl(), "iCloud", 0xff996633.toInt(), CalendarAccess.WRITABLE)
        val remote = CloudEvent("cloud-uid", "instance", "Cloud event", "", "", local.start, local.end)
        fun cloud(event: CloudEvent) = CalendarAgendaItem.Cloud(CloudCalendarEvent(calendar, event), UTC)
        val stale = cloud(remote.copy(uid = "deleted-in-january", start = end.toEpochMilli(), end = end.plusSeconds(60).toEpochMilli()))
        val source = CalendarSourceInfo("file", "ICS file", 0xff225522.toInt(), true, "", "", 0, null)
        val webcal = source.copy(id = "remote", name = "Webcal", webcal = WebcalInfo(
            1, true, 60, true, 0, 0, 0, WebcalCooldown.after(0, 0, 0, 0), 0, null))
        val holiday = remote.copy(uid = "all-day", recurrence = null, firstDay = date, endDay = next.plusDays(1))
        val exception = remote.copy(uid = "series", recurrence = "original-occurrence", title = "Moved exception")
        val copy = CalendarFile.read(CalendarExport.build(listOf(ExportEvent.local(local)), start).bytes, UTC)
            .events(date, next, UTC).single()
        val session = F1Session(F1SessionType.RACE, next, null)
        val race = CalendarAgendaItem.Formula1(F1Event(
            F1GrandPrix(2027, "1", "Fixture", "", "", listOf(session)), session, F1Feed.JOLPICA), UTC)
        val windows = mapOf(YearMonth.from(date) to listOf(cloud(remote), stale),
            YearMonth.from(next) to listOf(cloud(remote), cloud(remote)))
        val imported = listOf(CalendarAgendaItem.Imported(source, holiday, UTC),
            CalendarAgendaItem.Imported(source, exception, UTC), CalendarAgendaItem.Imported(source, exception, UTC),
            CalendarAgendaItem.Imported(webcal, exception, UTC), CalendarAgendaItem.Imported(source, copy, UTC))
        val days = calendarDays(CalendarViewMode.WEEK, date, Locale.UK)
        val record = Birthday("birthday", "Fixture", BirthdayCalendar.GREGORIAN, 1, 1)
        val birthday = CalendarAgendaItem.Birthday(record.occurrences(date, next).single(), UTC)
        val projection = projectCalendarPage(days, UTC, ScheduleState(events = listOf(local)), windows, listOf(race),
            imported, false, birthdays = listOf(birthday))
        val january = projection.single { it.date == next }
        val items = january.entries.filterIsInstance<CalendarPageEntry.Event>().map { it.item }
        assertEquals(CalendarSourceType.entries.toSet(), items.map { it.identity.type }.toSet())
        assertEquals(7, items.size)
        assertEquals(2, items.count { it.title == "Moved exception" })
        assertEquals(1, items.count { it.title == local.title })
        assertEquals(calendar.color, items.single { it.identity.type == CalendarSourceType.ICLOUD }.color)
        assertEquals(listOf("all-day", birthday.identity.uid, race.identity.uid),
            january.entries.filter { january.timeSpan(it, UTC) == null }.map { (it as CalendarPageEntry.Event).item.identity.uid })
        assertTrue(projection.single { it.date == next.plusDays(1) }.entries.isEmpty())
        val dec = projection.single { it.date == date }
        val before = dec.timeSpan(dec.entries.single { it.title == local.title }, UTC)!!
        val after = january.timeSpan(january.entries.single { it.title == local.title }, UTC)!!
        assertEquals(listOf(1380f, 1440f, 0f, 60f), listOf(before.startMinute, before.endMinute, after.startMinute, after.endMinute))
        val groups = calendarBlockGroups(january.entries.mapNotNull { january.timeSpan(it, UTC) }, 2400, 48)
        assertEquals(4, groups.single().size)
    }

    @Test fun onlyVisibleLocalBirthdaysFoldMatchingIcsCopiesInAllProjections() {
        val date = LocalDate.parse("2027-02-05")
        val clock = object : ScheduleClock {
            override fun instant() = date.atTime(12, 0).toInstant(UTC)
            override fun zone() = UTC
            override fun locale() = Locale.US
        }
        val store = object : ScheduleStore {
            override fun load(callback: (Result<ScheduleState>) -> Unit) = callback(Result.success(ScheduleState()))
            override fun put(event: CalendarEvent, callback: (Result<Unit>) -> Unit) = error("Unexpected write")
            override fun put(entry: TimetableEntry, callback: (Result<Unit>) -> Unit) = error("Unexpected write")
            override fun deleteEvent(id: String, callback: (Result<Unit>) -> Unit) = error("Unexpected write")
            override fun deleteEntry(id: String, callback: (Result<Unit>) -> Unit) = error("Unexpected write")
            override fun close() = Unit
        }
        val schedule = ScheduleSource(store, clock)
        val record = Birthday("birthday", "同名", BirthdayCalendar.GREGORIAN, 2, 5)
        fun instance(value: Birthday) = value.occurrences(date, date).single()
        val wire = CalendarExport.build(listOf(birthdayExport(instance(record))), Instant.EPOCH)
        val file = CalendarFile.read(wire.bytes, UTC)
        val copyEvent = file.events(date, date, UTC).single()
        val copied = CalendarSourceInfo("copied", "副本", 0, true, "copy.ics", file.fingerprint, 0, null)
        val exact = CalendarAgendaItem.Imported(copied, copyEvent, UTC)
        val independent = CalendarAgendaItem.Imported(copied.copy(id = "independent"),
            copyEvent.copy(uid = "independent", originalIdentity = null), UTC)
        fun checkVisible(local: Birthday?, show: Boolean, showIcsCopy: Boolean, expected: Set<CalendarIdentity>) {
            val birthdays = listOfNotNull(local?.let { CalendarAgendaItem.Birthday(instance(it), UTC) })
            val imports = listOfNotNull(independent, exact.takeIf { showIcsCopy })
            for (mode in CalendarViewMode.entries) {
                val selected = projectCalendarPage(calendarDays(mode, date, Locale.US), UTC, schedule.state,
                    emptyMap(), emptyList(), imports, false, birthdays, showBirthdays = show).single { it.date == date }
                val items = selected.entries.filterIsInstance<CalendarPageEntry.Event>()
                assertEquals(expected, items.map { it.item.identity }.toSet())
                assertEquals(expected.size, items.size)
                assertTrue(items.all { selected.timeSpan(it, UTC) == null })
            }
            val recent = recentAgenda(schedule, null, null, 10, imported = imports, birthdays = birthdays, showBirthdays = show)
            assertEquals(expected, recent.map { it.identity }.toSet())
            assertEquals(expected.size, recent.size)
        }
        val bothImports = setOf(exact.identity, independent.identity)
        val localIdentity = CalendarAgendaItem.Birthday(instance(record), UTC).identity
        val withLocal = setOf(localIdentity, independent.identity)
        checkVisible(record, true, true, withLocal)
        checkVisible(record, false, true, bothImports)
        checkVisible(record, true, true, withLocal)
        checkVisible(null, true, true, bothImports)
        checkVisible(record, false, false, setOf(independent.identity))
        checkVisible(record.copy(notes = "已编辑"), true, true, bothImports + localIdentity)
    }

    @Test fun projectionUsesCurrentZoneAndKeepsBothFallbackHourEventsAccessible() {
        val date = LocalDate.parse("2026-11-01")
        val zone = ZoneId.of("America/New_York")
        fun event(id: String, start: String, end: String) =
            CalendarEvent(id, id, Instant.parse(start).toEpochMilli(), Instant.parse(end).toEpochMilli())
        val state = ScheduleState(events = listOf(
            event("near midnight", "2026-11-01T02:00:00Z", "2026-11-01T03:00:00Z"),
            event("fallback", "2026-11-01T05:50:00Z", "2026-11-01T06:05:00Z"),
            event("later 01:00", "2026-11-01T06:20:00Z", "2026-11-01T06:30:00Z"),
        ))
        fun project(zone: ZoneId) =
            projectCalendarPage(listOf(date.minusDays(1), date), zone, state, emptyMap(), emptyList(), emptyList(), false)
        assertTrue(project(UTC).first().entries.isEmpty())
        assertEquals("near midnight", project(zone).first().entries.single().title)
        val day = project(zone).last()
        val spans = day.entries.mapNotNull { day.timeSpan(it, zone) }
        assertEquals(listOf(60f, 120f), listOf(spans.first().startMinute, spans.first().endMinute))
        assertEquals(2, calendarBlockGroups(spans, 2400, 48).single().size)
    }

    @Test fun overlayMatchesFinalCourseProjectionAndKeepsCrossWeekInstancesUniquePerDate() {
        val monday = LocalDate.parse("2026-12-28")
        val sunday = monday.plusDays(6)
        val start = monday.plusDays(1).atTime(9, 0).toInstant(UTC).toEpochMilli()
        val imported = ImportedClassOccurrence("imported", "csv", "series", null, start, "Imported", start,
            start + 3600000, "UTC", "", "", null)
        val slot = CourseSlot("night", null, "local", null, monday.toString(), listOf(1), 7, 1380, 60,
            0, 0, true, "Shared overnight", "", "", "")
        val state = ScheduleState(entries = listOf(TimetableEntry("local", "Local course", 1, 600, 660)),
            imported = listOf(imported), sharedRecords = listOf(SharedCourseSchedule.record(slot)),
            classOverrides = listOf(ClassOverride.of("csv", "series", null, ClassPatch(startMinute = 630, endMinute = 690))),
            dayAdjustments = listOf(DayAdjustment(monday.plusDays(1).toString(), "none"),
                DayAdjustment(monday.plusDays(2).toString(), "weekday", 2)),
            events = listOf(CalendarEvent("event", "Calendar event", start, start + 3600000)))
        val dates = List(14) { monday.plusDays(it.toLong()) }
        fun project(overlay: Boolean) =
            projectCalendarPage(dates, UTC, state, emptyMap(), emptyList(), emptyList(), overlay)
        val days = project(true)
        days.forEach { day ->
            val expected = ScheduleProjection.week(state, ScheduleProjection.weekStart(day.date, Locale.UK), UTC)
                .filter { it.start < day.date.plusDays(1).atStartOfDay(UTC).toInstant() && it.end > day.date.atStartOfDay(UTC).toInstant() }
            assertEquals(expected, day.entries.filterIsInstance<CalendarPageEntry.Course>().map { it.item })
        }
        assertEquals("Local course", days.first().entries.single().title)
        assertEquals("Calendar event", days[1].entries.single().title)
        val makeup = (days[2].entries.single() as CalendarPageEntry.Course).item
        assertEquals(630, makeup.entry.startMinute)
        assertEquals(monday.plusDays(1), makeup.copiedFrom)
        val overnight = days.single { it.date == sunday }.entries.single()
        assertEquals("Shared overnight", overnight.title)
        assertEquals(overnight, days.single { it.date == sunday.plusDays(1) }.entries.first())
        assertEquals(listOf("Calendar event"), project(false).flatMap { it.entries }.map { it.title })
    }
}
