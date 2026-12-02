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

    @Test fun deadlineStagesRespectCivilDatesQuietHoursSourcesAndReceipts() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2024-03-09T00:00:00Z")
        val through = LocalDate.parse("2024-03-11")
        val exam = DeadlineItem("dataset", "exam", ReminderKind.EXAM, "考试",
            ProductivityDate("2024-03-10", "09:00", "-04:00"))
        val task = DeadlineItem("local:today", "todo", ReminderKind.TODO, "待办", ProductivityDate("2024-03-10"))
        val homework = DeadlineItem("dataset", "hw", ReminderKind.HOMEWORK, "作业", ProductivityDate("2024-03-10"))
        val options = ReminderSettings(enabled = true, todo = DeadlineReminder(true, 0),
            homework = DeadlineReminder(true, 1440), exam = DeadlineReminder(true, 1440, 60),
            todoSources = setOf(task.source))
        val items = listOf(exam, task, task.copy(source = "local:excluded"), homework)
        fun candidates(clock: Instant = now, settings: ReminderSettings = options, data: List<DeadlineItem> = items,
            deviceZone: ZoneId = zone) = deadlineCandidates(settings, data, clock, deviceZone, through)
        assertTrue(candidates(settings = ReminderSettings(enabled = true)).isEmpty())
        val scheduled = candidates()
        assertEquals(4, scheduled.size)
        val (first, second) = scheduled.filter { it.kind == ReminderKind.EXAM }
        assertEquals(Instant.parse("2024-03-09T14:00:00Z"), first.trigger)
        assertEquals(Instant.parse("2024-03-10T12:00:00Z"), second.trigger)
        assertNotEquals(first.key, second.key)
        assertEquals(Instant.parse("2024-03-09T14:00:00Z"), scheduled.single { it.kind == ReminderKind.HOMEWORK }.trigger)
        val todo = scheduled.single { it.kind == ReminderKind.TODO }
        assertEquals(Instant.parse("2024-03-10T13:00:00Z"), todo.trigger)
        assertEquals(Instant.parse("2024-03-10T01:00:00Z"),
            candidates(deviceZone = shanghai).single { it.kind == ReminderKind.TODO }.trigger)
        assertTrue(planReminders(scheduled, { false }, first.trigger, zone, false).due.isEmpty())
        assertTrue(planReminders(scheduled, { it.key == first.key }, first.trigger, zone, true).due.none { it.key == first.key })
        assertTrue(candidates(data = listOf(task.copy(occurrence = 1))).none { it.key == todo.key })
        assertTrue(candidates(data = emptyList()).isEmpty())
        assertTrue(candidates(settings = options.copy(todoSources = setOf("local:unknown"))).none { it.kind == ReminderKind.TODO })
        assertTrue(candidates(Instant.parse("2024-03-11T12:00:00Z")).isEmpty())
    }

    @Test fun sharedDeadlinesRejectUnavailableDataAndTrackCurrentTodoAndAcademicRows() {
        val list = ProductivityRecord.TodoList("00000000-0000-0000-0000-000000000001", "共享")
        val task = ProductivityRecord.Task("00000000-0000-0000-0000-000000000002", list.id, "重复", false, 0)
        val academic = ProductivityRecord.Academic("00000000-0000-0000-0000-000000000003", AcademicKind.HOMEWORK,
            "作业", null, ProductivityDate("2027-01-01"))
        val exam = academic.copy(id = "00000000-0000-0000-0000-000000000004", kind = AcademicKind.EXAM, title = "考试")
        val dataset = "00000000-0000-0000-0000-000000000005"
        val course = TimetableEntry("course", "课程", 1, 480, 540, "")
        val plan = TodoPlan(ProductivityDate("2026-12-31"), repeat = TodoRepeat.DAILY, rule = TodoRecurrence(interval = 2, count = 2))
        val opts = ReminderSettings(enabled = true, todo = DeadlineReminder(true, 0), todoSources =
            setOf(ProductivityTarget(dataset, list.id).encode()), homework = DeadlineReminder(true, 0), exam = DeadlineReminder(true, 0))
        fun snapshot(task: ProductivityRecord.Task, plan: TodoPlan, homework: ProductivityRecord.Academic) =
            ScheduleState(entries = listOf(course), sync = SnapshotIdentity(dataset, "verified"),
                sharedRecords = listOf(list, task, ProductivityRecord.TaskPlan(task.id, plan), homework, exam).map(SharedProductivity::encode))
        val first = snapshot(task, plan, academic)
        val firstTodo = sharedDeadlineItems(first, opts).single { it.kind == ReminderKind.TODO }
        val changed = snapshot(task, plan.advance(), academic.copy(course = AcademicCourse(null, course.id)))
        val current = sharedDeadlineItems(changed, opts)
        assertEquals(3, current.size)
        val nextTodo = current.single { it.kind == ReminderKind.TODO }
        assertEquals(firstTodo.copy(occurrence = 1, due = ProductivityDate("2027-01-02")), nextTodo)
        assertEquals(academic.id, current.single { it.kind == ReminderKind.HOMEWORK }.id)
        val final = snapshot(task.copy(completed = true), plan.advance().advance(), academic.copy(completed = true))
        assertEquals(listOf(ReminderKind.EXAM), sharedDeadlineItems(final, opts).map { it.kind })
        assertTrue(sharedDeadlineItems(first.copy(invalidRecords = 1), opts).isEmpty())
        assertTrue(sharedDeadlineItems(null, opts).isEmpty())
        val deleted = first.copy(sharedRecords = first.sharedRecords!!.filterNot { it.recordId == task.id })
        assertTrue(sharedDeadlineItems(deleted, opts).none { it.kind == ReminderKind.TODO })
    }

    @Test fun editedDeadlinesGetNewReceiptsAndUnchangedReloadsKeepThem() {
        val now = Instant.parse("2026-11-30T00:00:00Z")
        val options = ReminderSettings(enabled = true, todo = DeadlineReminder(true, 15),
            homework = DeadlineReminder(true, 1440), exam = DeadlineReminder(true, 1440, 60),
            todoSources = setOf("local:list"))
        val delivered = mutableSetOf<List<String?>>()
        fun plan(item: DeadlineItem, settings: ReminderSettings = options, zone: ZoneId = ZoneOffset.UTC) =
            deadlineCandidates(settings, listOf(item), now, zone, LocalDate.parse("2026-12-08"))
        fun due(candidate: ReminderCandidate, candidates: List<ReminderCandidate>) =
            planReminders(candidates, { it.key in delivered }, candidate.trigger, ZoneOffset.UTC, true).due
        for (kind in listOf(ReminderKind.TODO, ReminderKind.HOMEWORK, ReminderKind.EXAM)) {
            val item = DeadlineItem(if (kind == ReminderKind.TODO) "local:list" else "dataset", "item",
                kind, "原正文", ProductivityDate("2026-12-04", "12:00", "+00:00"))
            val original = plan(item)
            for (candidate in original) {
                assertEquals(listOf(candidate), due(candidate, original))
                delivered += candidate.key
            }
            val updated = item.copy(due = ProductivityDate("2026-12-07", "18:00", "+00:00"))
            val next = plan(updated)
            assertEquals(original.size, next.size)
            for (candidate in next) {
                assertEquals(listOf(candidate), due(candidate, next))
                delivered += candidate.key
                assertTrue(due(candidate, plan(updated.copy(title = "修改正文"))).isEmpty())
            }
            if (kind == ReminderKind.EXAM) {
                assertEquals(next.map { it.key }, plan(updated, options.copy(exam = DeadlineReminder(true, 60, 1440))).map { it.key })
                assertNotEquals(next.last().key, plan(updated, options.copy(exam = DeadlineReminder(true, 1440, 30))).last().key)
            }
            if (kind == ReminderKind.TODO) {
                assertNotEquals(next.single().key, plan(updated.copy(occurrence = 1)).single().key)
                val sameInstant = updated.copy(due = ProductivityDate("2026-12-08", "02:00", "+08:00"))
                assertEquals(next.single().key, plan(sameInstant, zone = shanghai).single().key)
                val civil = updated.copy(due = ProductivityDate("2026-12-07"))
                assertEquals(plan(civil).single().key, plan(civil, zone = shanghai).single().key)
            }
        }
    }

    @Test fun sourceAvailabilityKeepsSavedIdentityAcrossAbsenceAndRecovery() {
        val id = "00000000-0000-0000-0000-000000000001"
        val dataset = "00000000-0000-0000-0000-000000000002"
        val otherDataset = "00000000-0000-0000-0000-000000000003"
        val selected = setOf(ProductivityTarget(dataset, id).encode())
        val taskId = "00000000-0000-0000-0000-000000000004"
        val due = ProductivityDate("2026-12-01")
        fun state(dataset: String) = ScheduleState(sync = SnapshotIdentity(dataset, "verified"),
            sharedRecords = listOf(ProductivityRecord.TodoList(id, "课程待办"),
                ProductivityRecord.Task(taskId, id, "共享任务", false, 0),
                ProductivityRecord.TaskPlan(taskId, TodoPlan(due))).map(SharedProductivity::encode))
        val options = ReminderSettings(enabled = true, todo = DeadlineReminder(true, 0), todoSources = selected)
        assertTrue(sharedDeadlineItems(null, options).isEmpty())
        assertEquals(due, sharedDeadlineItems(state(dataset), options).single().due)
        assertTrue(sharedDeadlineItems(state(otherDataset), options).isEmpty())
        assertEquals(TodoReminderAvailability.TEMPORARY, sharedTodoChoices(null, selected).single().availability)
        val changed = sharedTodoChoices(state(otherDataset), selected)
        assertEquals(TodoReminderAvailability.CHANGED, changed.single { it.id in selected }.availability)
        assertEquals(TodoReminderAvailability.READABLE, sharedTodoChoices(state(dataset), selected).single().availability)
        assertEquals(TodoReminderAvailability.MISSING, localTodoSource("removed", Result.success(null)).availability)
        assertEquals(TodoReminderAvailability.TEMPORARY, localTodoSource("saved", Result.failure(IllegalStateException())).availability)
        assertEquals(TodoReminderAvailability.READABLE, localTodoSource("saved", Result.success(emptyList())).availability)
    }

    @Test fun deadlineQuietAcrossMidnightDefersOnlyWithinValidity() {
        val options = ReminderSettings(enabled = true, exam = DeadlineReminder(true, 60),
            quiet = TimeWindow(DayOfWeek.entries.toSet(), LocalTime.of(22, 0), LocalTime.of(7, 0)))
        val valid = DeadlineItem("dataset", "late", ReminderKind.EXAM, "跨年考试",
            ProductivityDate("2027-01-01", "07:30", "+08:00"))
        val invalid = valid.copy(id = "passed", due = ProductivityDate("2026-12-31", "23:30", "+08:00"))
        val diagnostics = mutableListOf<String>()
        val wall = LocalDate.of(2026, 12, 31)
        val result = deadlineCandidates(options, listOf(valid, invalid), moment("22:35", wall), shanghai, wall.plusDays(1)) {
            item, reason -> diagnostics += "${item.id} $reason"
        }
        assertEquals(moment("07:00", wall.plusDays(1)), result.single().trigger)
        assertEquals(listOf("passed 静默结束时已过有效期"), diagnostics)
    }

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
        assertEquals(Match.UNKNOWN, online.copy(ha = HaConnectionState.RECONNECTING).evaluate(unknown))
        assertTrue(online.copy(ha = HaConnectionState.ERROR).explain(unknown).reason.orEmpty().contains("尚未连接"))
        assertEquals(Match.UNKNOWN, online.copy(haScope = "different").evaluate(unknown))
        assertEquals(Match.YES, online.copy(entities = mapOf(("server" to "switch.desk") to true)).evaluate(unknown))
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

    @Test fun deadlineConditionsUseCivilDatesAndExpireTimedExamsOnly() {
        val beforeMidnight = moment("23:58")
        val tomorrow = monday.plusDays(1)
        val timed = ProductivityDate(tomorrow.toString(), "00:00", "+08:00")
        val civil = ProductivityDate(tomorrow.toString())
        val homework = Condition.Deadline(DeadlineKind.HOMEWORK, DeadlineRange.THREE)
        val exam = Condition.Deadline(DeadlineKind.EXAM, DeadlineRange.DAY)
        val items = WorkWindow(listOf(
            WorkItem("作业", ProductivityDate(monday.minusDays(7).toString()), academicKind = AcademicKind.HOMEWORK),
            WorkItem("考试", timed, academicKind = AcademicKind.EXAM),
        ))
        val before = snapshot(beforeMidnight).copy(academics = items)
        assertEquals(Match.YES, before.evaluate(homework))
        assertEquals(Match.YES, before.evaluate(exam))
        assertEquals(timed.instant(), before.nextBoundary(listOf(exam)))
        val midnight = before.copy(now = timed.instant())
        assertEquals(Match.YES, midnight.evaluate(exam))
        val past = midnight.copy(now = timed.instant().plusMillis(1))
        assertEquals(Match.NO, past.evaluate(exam))
        assertEquals(Match.YES, past.evaluate(homework))
        val civilExam = past.copy(academics = WorkWindow(listOf(items.items.last().copy(due = civil))))
        assertEquals(Match.YES, civilExam.evaluate(exam))
        assertEquals(Match.NO, civilExam.copy(now = moment("00:00", tomorrow.plusDays(1))).evaluate(exam))
        assertEquals(Match.NO, before.evaluate(exam.copy(range = DeadlineRange.TODAY)))
        assertEquals(Match.YES, before.copy(zone = ZoneOffset.UTC).evaluate(exam.copy(range = DeadlineRange.TODAY)))
    }

    @Test fun deadlineTracksTodoOccurrenceAndKeepsLegacyCachedWorkSemantics() {
        val rule = Condition.Deadline(DeadlineKind.TODO, DeadlineRange.THREE, "local:todo")
        val plan = TodoPlan(ProductivityDate(monday.toString()), repeat = TodoRepeat.DAILY,
            rule = TodoRecurrence(interval = 4, count = 2))
        fun read(plan: TodoPlan) = WorkWindow(if (plan.ended) emptyList() else listOf(WorkItem("待办", plan.due())))
        val before = snapshot(moment("23:00")).copy(todos = mapOf("local:todo" to read(plan)))
        assertEquals(Match.YES, before.evaluate(rule))
        val skipped = before.copy(todos = mapOf("local:todo" to read(plan.advance())))
        assertEquals(Match.NO, skipped.evaluate(rule))
        assertEquals(Match.YES, skipped.copy(now = moment("00:00", monday.plusDays(1))).evaluate(rule))
        assertEquals(Match.NO, before.copy(todos = mapOf("local:todo" to read(plan.advance().advance()))).evaluate(rule))
        val cached = before.copy(todos = mapOf("local:todo" to read(plan).copy(issue = "读取失败")))
        assertEquals(ConditionEvaluation(Match.UNKNOWN, "读取失败"), cached.explain(rule))
        assertEquals(Match.YES, cached.evaluate(Condition.Work(false, "local:todo")))
        assertEquals(Match.UNKNOWN, before.copy(todos = emptyMap()).evaluate(rule))
        val highWithoutDate = WorkWindow(listOf(WorkItem("无日期", null, high = true)))
        assertEquals(Match.NO, before.copy(todos = mapOf("local:todo" to highWithoutDate)).evaluate(rule))
        val combined = VisibilityRule(false, listOf(rule, Condition.Course(15)))
        assertEquals(combined, VisibilityRule.decode(combined.encode()))
        assertEquals(Match.UNKNOWN, combined.result(cached.copy(courseIssue = "课表加载中")::evaluate))
        assertEquals("课表加载中", cached.copy(courseIssue = "课表加载中").explain(Condition.Course(15)).reason)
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
