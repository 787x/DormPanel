package com.dormpanel.app.schedule

import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.f1.F1Feed
import com.dormpanel.app.f1.F1GrandPrix
import com.dormpanel.app.f1.F1Session
import com.dormpanel.app.f1.F1SessionType
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendar
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudEvent
import com.dormpanel.app.today.ReminderSettings
import com.dormpanel.app.today.reminderCandidates
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class F1CalendarAgendaTest {
    private val zone = ZoneOffset.UTC
    private val now = Instant.parse("2026-11-29T08:00:00Z")
    private val until = now.plusSeconds(14 * 86400L)

    @Test fun agendaSortsSourcesAndKeepsReadOnlyTypeAndUnknownEnd() {
        val local = local(now.plusSeconds(600))
        val cloud = cloud(now.plusSeconds(1800))
        val formula1 = CalendarAgendaItem.Formula1(race(now.plusSeconds(1200)), zone)
        val pending = CalendarAgendaItem.Formula1(race(null), zone)
        val date = now.atZone(zone).toLocalDate()
        val day = projectCalendarPage(listOf(date), zone, ScheduleState(events = listOf(local.event)),
            mapOf(java.time.YearMonth.from(date) to listOf(cloud)), listOf(pending, formula1), emptyList(), false)
            .single().entries.map { (it as CalendarPageEntry.Event).item }
        assertEquals(listOf(local, formula1, cloud, pending).map { it.identity }, day.map { it.identity })
        assertEquals("F1", formula1.source)
        assertNull(formula1.end)
        assertEquals("iCloud fixture", cloud.source)
        assertEquals("本机", local.source)
    }

    @Test fun distantRaceFillsAvailableSpaceAndDoesNotDisplaceNearerEvents() {
        val closer = listOf(local(now.plusSeconds(30)), cloud(now.plusSeconds(120)))
        val distant = race(until.plusSeconds(86400))
        val later = race(until.plusSeconds(3 * 86400))
        assertEquals(closer, mergeUpcomingCalendar(closer, listOf(later, distant), now, until, zone, 2))
        val extra = mergeUpcomingCalendar(closer, listOf(later, distant), now, until, zone, 4)
        assertEquals(3, extra.size)
        assertEquals(distant, (extra.last() as CalendarAgendaItem.Formula1).event)
        assertEquals(distant, (mergeUpcomingCalendar(emptyList(), listOf(distant), now, until, zone, 1)
            .single() as CalendarAgendaItem.Formula1).event)
    }

    @Test fun pendingTodayAndUpcomingSessionsAppearButPastSessionsDoNot() {
        val known = race(now.plusSeconds(600))
        val pending = race(null)
        val past = race(now.minusSeconds(1))
        val far = race(until.plusSeconds(86400))
        val events = mergeUpcomingCalendar(emptyList(), listOf(far, pending, past, known), now, until, zone, 4)
        assertEquals(listOf(known, pending), events.map { (it as CalendarAgendaItem.Formula1).event })
        assertTrue(mergeUpcomingCalendar(emptyList(), emptyList(), now, until, zone, 4).isEmpty())
    }

    @Test fun independentLeadPreservesTheLegacyIdentityAndSkipsDateOnlyEntries() {
        val item = race(now.plusSeconds(3600))
        val day = now.atZone(zone).toLocalDate()
        val legacy = reminderCandidates(ReminderSettings(enabled = true), null,
            listOf(CalendarAgendaItem.Formula1(item, zone)), now, zone, day).single()
        val configured = reminderCandidates(ReminderSettings(enabled = true, calendarLead = null), null,
            listOf(CalendarAgendaItem.Formula1(item, zone, 30), CalendarAgendaItem.Formula1(race(null), zone, 30)),
            now, zone, day).single()
        assertEquals(legacy.key, configured.key)
        assertEquals(item.session.start!!.minusSeconds(1800), configured.trigger)
    }

    private fun local(time: Instant): CalendarAgendaItem.Local =
        CalendarAgendaItem.Local(CalendarEvent("local", "本机日程", time.toEpochMilli(), time.plusSeconds(60).toEpochMilli()))

    private fun cloud(time: Instant): CalendarAgendaItem.Cloud {
        val calendar = CloudCalendar("cloud", "https://example.test/".toHttpUrl(), "iCloud fixture", null, CalendarAccess.READ_ONLY)
        val event = CloudEvent("remote", null, "远端日程", "", "", time.toEpochMilli(), time.plusSeconds(60).toEpochMilli())
        return CalendarAgendaItem.Cloud(CloudCalendarEvent(calendar, event), zone)
    }

    private fun race(time: Instant?): F1Event {
        val date = time?.atZone(zone)?.toLocalDate() ?: LocalDate.parse("2026-11-29")
        val session = F1Session(F1SessionType.RACE, date, time)
        val gp = F1GrandPrix(date.year, if (time == null) "$date-pending" else date.toString(),
            "Fixture Grand Prix", "Fixture circuit", "Fixture city", listOf(session))
        return F1Event(gp, session, F1Feed.JOLPICA)
    }
}
