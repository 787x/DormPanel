package com.dormpanel.app.today

import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendar
import com.dormpanel.app.icloud.CloudCalendarEvent
import com.dormpanel.app.icloud.CloudEvent
import okhttp3.HttpUrl.Companion.toHttpUrl
import com.dormpanel.app.schedule.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class TodayRulesAndReminderTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val monday = LocalDate.of(2026, 11, 30)
    private fun moment(time: String, date: LocalDate = monday, zone: ZoneId = shanghai) =
        date.atTime(LocalTime.parse(time)).atZone(zone).toInstant()

    @Test fun overnightBelongsToStartDayAndFindsBothDstOffsets() {
        val rule = TimeWindow(setOf(DayOfWeek.MONDAY), LocalTime.of(22, 0), LocalTime.of(2, 0))
        val tuesday = monday.plusDays(1)
        assertFalse(rule.contains(moment("21:59").atZone(shanghai)))
        assertTrue(rule.contains(moment("22:00").atZone(shanghai)))
        assertTrue(rule.contains(moment("01:59", tuesday).atZone(shanghai)))
        assertFalse(rule.contains(moment("02:00", tuesday).atZone(shanghai)))
        assertEquals(moment("02:00", tuesday), rule.boundaries(moment("22:00"), shanghai).minOrNull())

        val newYork = ZoneId.of("America/New_York")
        val repeated = TimeWindow(setOf(DayOfWeek.SUNDAY), LocalTime.of(1, 15), LocalTime.of(1, 45))
        val edges = repeated.boundaries(Instant.parse("2026-11-01T04:00:00Z"), newYork).sorted().take(5).toList()
        assertEquals(listOf("05:15", "05:45", "06:00", "06:15", "06:45").map {
            Instant.parse("2026-11-01T$it:00Z")
        }, edges)
        val skipped = TimeWindow(setOf(DayOfWeek.SUNDAY), LocalTime.of(2, 15), LocalTime.of(3, 30))
        assertEquals(Instant.parse("2026-03-08T07:00:00Z"),
            skipped.boundaries(Instant.parse("2026-03-08T06:00:00Z"), newYork).minOrNull())
    }

    @Test fun unknownFollowsThreeValuedLogicAndEntityChecksSource() {
        val unknown = Condition.Entity("server", "switch.desk", true)
        val ha = Condition.Connection(true)
        val snapshot = snapshot(moment("09:00")).copy(entities = mapOf(("other" to "switch.desk") to false))
        assertEquals(Match.UNKNOWN, snapshot.evaluate(unknown))
        assertEquals(Match.NO, VisibilityRule(true, listOf(ha, unknown)).result(snapshot::evaluate))
        assertEquals(Match.UNKNOWN, VisibilityRule(false, listOf(ha, unknown)).result(snapshot::evaluate))
        val online = snapshot.copy(ha = HaConnectionState.CONNECTED, entities = mapOf(("server" to "switch.desk") to false))
        assertEquals(Match.NO, online.evaluate(unknown))
        assertEquals(Match.YES, VisibilityRule(false, listOf(ha, unknown)).result(online::evaluate))
        val rule = VisibilityRule(false, listOf(ha, unknown))
        assertEquals(rule, VisibilityRule.decode(rule.encode()))
        assertThrows(Exception::class.java) { VisibilityRule.decode(rule.encode().put("token", "private")) }
        assertThrows(Exception::class.java) { VisibilityRule.decode(JSONObject("""{"v":1,"all":false,"conditions":[{"type":"course","lead":"15"}]}""")) }
    }

    @Test fun usesActualCourseBoundariesAndProjectedDeadlineDates() {
        val entry = TimetableEntry("math", "离散数学", 1, 9 * 60, 10 * 60)
        val courses = CourseDayProjection.projectDate(ScheduleState(entries = listOf(entry)), moment("08:30"), shanghai, monday).all
        val repeats = TodoPlan(ProductivityDate("2026-11-29"), TodoPriority.HIGH, TodoRepeat.DAILY, 1)
        val offset = ProductivityDate("2026-11-29", "23:15", "-05:00")
        val todos = WorkWindow(listOf(WorkItem("本次重复待办", repeats.due(), true), WorkItem("固定偏移", offset)))
        val snapshot = snapshot(moment("08:44")).copy(courses = courses, upcomingCourses = courses, todos = mapOf("local:todo" to todos))
        assertEquals(listOf("固定偏移", "本次重复待办"), snapshot.relevant(todos, 0).map { it.title })
        assertFalse(checkNotNull(repeats.due()).overdue(snapshot.now, shanghai))
        assertEquals(Match.YES, snapshot.evaluate(Condition.Work(false, "local:todo")))
        assertEquals(Match.UNKNOWN, snapshot.evaluate(Condition.Work(false, "local:missing")))
        assertEquals(Match.NO, snapshot.evaluate(Condition.Course(15)))
        assertEquals(moment("08:45"), snapshot.nextBoundary(listOf(Condition.Course(15))))
        assertEquals(Match.YES, snapshot.copy(now = moment("08:45")).evaluate(Condition.Course(15)))
        assertEquals(entry, snapshot.copy(now = moment("09:00")).currentCourse?.entry)
        assertEquals(Match.NO, snapshot.copy(now = moment("10:00")).evaluate(Condition.Course(15)))
        assertEquals(Match.UNKNOWN, snapshot.copy(courseIssue = "读取失败").evaluate(Condition.Course(15)))
    }

    @Test fun reminderPlansAdjustedInstancesDoesNotReplayAndRemovesDeletedItems() {
        val entry = TimetableEntry("math", "离散数学", 1, 9 * 60, 10 * 60)
        val state = ScheduleState(entries = listOf(entry))
        val event = CalendarAgendaItem.Local(CalendarEvent("appt", "资料交接", moment("09:00").toEpochMilli(), moment("09:30").toEpochMilli()))
        val before = moment("08:44")
        val settings = ReminderSettings(true)
        fun candidates(state: ScheduleState, agenda: List<CalendarAgendaItem>, now: Instant = before) =
            reminderCandidates(settings, state, agenda, now, shanghai, monday.plusDays(1))
        assertTrue(reminderCandidates(ReminderSettings(), state, listOf(event), before, shanghai, monday).isEmpty())
        val planned = candidates(state, listOf(event, event))
        assertEquals(2, planned.size)
        assertEquals(moment("08:45"), planReminders(planned, { false }, before, shanghai, false).next)
        val firedAt = moment("08:46")
        val fired = planReminders(planned, { false }, firedAt, shanghai, true).due
        assertEquals(2, fired.size)
        assertTrue(planReminders(planned, { item -> fired.any { it.key == item.key } }, firedAt, shanghai, true).due.isEmpty())
        assertTrue(candidates(state, listOf(event), moment("09:10")).isEmpty())
        assertTrue(candidates(state.copy(dayAdjustments = listOf(DayAdjustment(monday.toString(), "none"))), emptyList()).isEmpty())
        val moved = candidates(state.copy(entries = listOf(entry.copy(startMinute = 9 * 60 + 15))), emptyList()).single()
        assertEquals(planned.first().key, moved.key)
        assertEquals(moment("09:00"), moved.trigger)

        val tuesday = monday.plusDays(1)
        val makeup = state.copy(dayAdjustments = listOf(DayAdjustment(monday.toString(), "none"),
            DayAdjustment(tuesday.toString(), "weekday", DayOfWeek.MONDAY.value)))
        assertEquals(moment("08:45", tuesday), candidates(makeup, emptyList()).single().trigger)
        val shiftedEvent = CalendarAgendaItem.Local(event.event.copy(start = moment("09:10").toEpochMilli()))
        val shiftedCandidate = candidates(state.copy(entries = emptyList()), listOf(shiftedEvent)).single()
        assertEquals(planned.first { it.kind == ReminderKind.CALENDAR }.key, shiftedCandidate.key)
        assertEquals(moment("08:55"), shiftedCandidate.trigger)

        val quiet = settings.copy(quiet = TimeWindow(DayOfWeek.entries.toSet(), LocalTime.of(8, 0), LocalTime.of(9, 0)))
        assertTrue(reminderCandidates(quiet, state, listOf(event), before, shanghai, monday).isEmpty())
    }

    @Test fun sameSeriesAndAnchorKeepDifferentEntriesAcrossOverlappingWeekProjections() {
        val sunday = monday.minusDays(1)
        fun instance(id: String, start: Instant, end: Instant) = ImportedClassOccurrence(id, "import", "series", "uid",
            start.toEpochMilli(), "课名", start.toEpochMilli(), end.toEpochMilli(), shanghai.id, "教室", "", null)
        val first = instance("first", moment("23:00", sunday), moment("00:30"))
        val second = instance("second", moment("23:15", sunday), moment("23:50", sunday))
        val state = ScheduleState(imported = listOf(first, second))
        val projections = listOf(sunday.minusDays(6), monday).flatMap { ScheduleProjection.week(state, it, shanghai) }
        assertEquals(2, projections.count { it.entry.id == first.id })
        assertEquals(1, projections.map { it.anchorDate }.distinct().size)

        val options = ReminderSettings(enabled = true, calendarLead = null)
        val now = moment("22:30", sunday)
        fun plans(state: ScheduleState) = reminderCandidates(options, state, emptyList(), now, shanghai, monday)
        val original = plans(state)
        assertEquals(listOf("first", "second"), original.map { it.key.last() })
        val previousFormat = original.first().key.dropLast(1)
        assertEquals(listOf(previousFormat, null), original.map { it.legacyKey })
        val afterEdit = plans(state.copy(imported = listOf(
            first.copy(title = "调课", location = "新教室", start = moment("23:05", sunday).toEpochMilli()), second)))
        assertEquals(original.map { it.key }, afterEdit.map { it.key })
        assertEquals(moment("22:50", sunday), afterEdit.first().trigger)
        val due = planReminders(afterEdit, { it.key == original.first().key }, moment("23:01", sunday), shanghai, true)
        assertEquals(listOf("second"), due.due.map { it.key.last() })
        assertEquals(listOf("second"), plans(state.copy(imported = listOf(second))).map { it.key.last() })
    }

    @Test fun aliasesTimeZonesAndAllDayPlanningKeepOneEventIdentity() {
        val timed = CalendarAgendaItem.Local(CalendarEvent("evt", "交接", moment("16:00").toEpochMilli(),
            moment("17:00").toEpochMilli()))
        val newYork = ZoneId.of("America/New_York")
        val source = CloudCalendar("calendar-id", "https://example.test/calendar/".toHttpUrl(), "测试", null, CalendarAccess.READ_ONLY)
        fun allDay(zone: ZoneId) = CalendarAgendaItem.Cloud(CloudCalendarEvent(source,
            CloudEvent("day", null, "全天", "", "", 0, 0, monday, monday.plusDays(1))), zone)
        val options = ReminderSettings(true, courseLead = null, calendarLead = 15, allDay = LocalTime.of(9, 0))
        val now = moment("01:00")
        val original = reminderCandidates(options, null, listOf(timed, allDay(shanghai)), now, shanghai, monday)
        val changed = reminderCandidates(options, null, listOf(timed, allDay(newYork)), now, newYork, monday)
        assertEquals(original.map { it.key }.toSet(), changed.map { it.key }.toSet())
        assertEquals(moment("09:00"), original.first().trigger)
        assertEquals(moment("09:00", monday, newYork), changed.first { it.allDay }.trigger)
        assertEquals(original.last { !it.allDay }.trigger, changed.first { !it.allDay }.trigger)
        assertTrue(reminderCandidates(options.copy(calendarLead = null), null, listOf(timed, allDay(shanghai)),
            now, shanghai, monday).single().allDay)
    }

    private fun snapshot(now: Instant) = TodaySnapshot(now, shanghai, emptyList(), emptyList(), null, null,
        AgendaWindow(emptyList(), emptyList()), emptyMap(), WorkWindow(emptyList()), HaConnectionState.RECONNECTING, emptyMap())
}
