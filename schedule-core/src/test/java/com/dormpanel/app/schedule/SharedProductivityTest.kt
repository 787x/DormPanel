package com.dormpanel.app.schedule

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SharedProductivityTest {
    private val vector = listOf(File("../test-vectors"), File("test-vectors")).first { it.isDirectory }
        .resolve("sync-v3-productivity/vector.json").readText().let(::JSONObject)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private val listId = "00000000-0000-0000-0000-000000000001"
    private val task = ProductivityRecord.Task("00000000-0000-0000-0000-000000000002", listId, "  茶 ☕  ", true, 7)
    private val memo = ProductivityRecord.Memo("00000000-0000-0000-0000-000000000003", "Plan 🌙", "一\r\n二\n\uFEFF")
    private val empty = ProductivityRecord.Memo("00000000-0000-0000-0000-000000000004", "Empty", "")
    private val base = ScheduleState(sharedRecords = listOf(ProductivityRecord.TodoList(listId, "购物"), task, memo, empty)
        .map(SharedProductivity::encode))
    private val course = TimetableEntry("manual-course-01", "课程", 1, 480, 540)
    private val plan = TodoPlan(ProductivityDate("2024-01-31", "23:30", "-05:00"), TodoPriority.HIGH, TodoRepeat.MONTHLY)
    private val homework = ProductivityRecord.Academic("00000000-0000-0000-0000-000000000010", AcademicKind.HOMEWORK,
        "读书笔记 📚", "", ProductivityDate("2024-02-29"), AcademicCourse(null, course.id), true)
    private val exam = ProductivityRecord.Academic("00000000-0000-0000-0000-000000000011", AcademicKind.EXAM,
        "考试", null, ProductivityDate("2024-03-31", "00:30", "+08:00"))

    @Test fun recurrenceDatesAndCanonicalBytesMatchSharedVectors() {
        val vectors = listOf(File("../test-vectors"), File("test-vectors")).first { it.isDirectory }
            .resolve("sync-v3-productivity/recurrence.json").readText().let(::JSONArray)
        fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key)
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i)
            val name = vector.getString("name")
            val p = vector.getJSONObject("plan")
            val a = p.getJSONObject("anchor")
            val r = p.getJSONObject("rule")
            val current = TodoPlan(ProductivityDate(a.getString("date"), a.optional("time"), a.optional("offset")),
                TodoPriority.valueOf(p.getString("priority")), TodoRepeat.valueOf(p.getString("repeat")),
                p.getInt("occurrence"), TodoRecurrence(r.getInt("interval"), r.getInt("weekdays"), r.getBoolean("monthEnd"),
                    r.optional("until"), if (r.isNull("count")) null else r.getInt("count"), r.optional("zone")),
                p.getBoolean("ended"), p.getBoolean("skippedFinal"), p.getLong("occurrenceBase"))
            assertEquals(name, vector.optional("due"), current.due()?.toString())
            assertEquals(name, vector.optional("nextDue"), current.nextDue()?.toString())
            val row = ProductivityRecord.TaskPlan(task.id, current)
            val encoded = SharedProductivity.encode(row)
            assertEquals(name, vector.getInt("schemaVersion"), encoded.schemaVersion)
            assertEquals(name, vector.getString("payloadHex"), hex(encoded.payload.toByteArray()))
            assertEquals(name, row, SharedProductivity.decode(encoded))
        }
    }

    @Test fun finalActionsHaveConsistentStateAndPreserveTheStableTask() {
        val rule = plan.copy(rule = TodoRecurrence(count = 2))
        val initial = base.editProductivity(ProductivityEdit.EditTask(task.id, task.text, rule))
        val first = initial.editProductivity(ProductivityEdit.SkipTask(task.id, 0))
        assertThrows(IllegalArgumentException::class.java) { first.editProductivity(ProductivityEdit.SkipTask(task.id, 0)) }
        val renamed = first.editProductivity(ProductivityEdit.EditTask(task.id, "新正文", rule.copy(priority = TodoPriority.LOW)))
        assertEquals(1, SharedProductivity.project(renamed.sharedRecords!!).plan(task.id).occurrence)
        val last = first.editProductivity(ProductivityEdit.SetTaskCompleted(task.id, true, 1))
        val skipped = first.editProductivity(ProductivityEdit.SkipTask(task.id, 1))
        assertTrue(SharedProductivity.project(last.sharedRecords!!).tasks.single().completed)
        assertFalse(SharedProductivity.project(skipped.sharedRecords!!).tasks.single().completed)
        assertTrue(SharedProductivity.project(skipped.sharedRecords).plan(task.id).skippedFinal)
        assertThrows(IllegalArgumentException::class.java) { skipped.editProductivity(ProductivityEdit.SkipTask(task.id, 1)) }
        assertFalse(ScheduleMerge.merge(first, last, skipped).conflicts.isEmpty())
        val stopped = first.editProductivity(ProductivityEdit.StopTaskRepeat(task.id, 1))
        val stoppedPlan = SharedProductivity.project(stopped.sharedRecords!!).plan(task.id)
        assertEquals(TodoRepeat.NONE, stoppedPlan.repeat)
        assertEquals(rule.advance().due(), stoppedPlan.due())
        assertEquals(rule.advance().occurrenceIdentity, stoppedPlan.occurrenceIdentity)
        val old = SharedTypeRegistry(SharedTypes.adapters.filter { it.schemaVersion == 1 })
        assertThrows(IllegalArgumentException::class.java) { old.writable(first.sharedRecords!!) }
        assertArrayEquals(SyncV3Codec.stateBytes(first), SyncV3Codec.stateBytes(first, old))
    }

    @Test fun extendedCanonicalBytesAndOldWriterProtection() {
        val vector = listOf(File("../test-vectors"), File("test-vectors")).first { it.isDirectory }
            .resolve("sync-v3-productivity/pr116.json").readText().let(::JSONObject)
        val records = listOf(ProductivityRecord.TodoList(listId, "购物"), task.copy(completed = false),
            ProductivityRecord.TaskPlan(task.id, plan.advance()), homework, exam)
        val rows = records.map(SharedProductivity::encode)
        val state = ScheduleState(entries = listOf(course), sharedRecords = rows)
        assertEquals(records, rows.map(SharedProductivity::decode))
        assertEquals(vector.getString("recordBlockHex"), hex(SharedRecordCodec.encode(rows)))
        assertEquals(vector.getString("rawHex"), hex(SyncV3Codec.stateBytes(state)))
        assertEquals(vector.getString("businessHash"), SyncV3Codec.businessHash(state))
        val old = SharedTypeRegistry(SharedTypes.adapters.filterNot { it.typeId in setOf(SharedProductivity.PLAN, SharedProductivity.ACADEMIC) })
        assertEquals(vector.getString("rawHex"), hex(SyncV3Codec.stateBytes(state, old)))
        assertThrows(IllegalArgumentException::class.java) { old.writable(rows) }
        assertThrows(IllegalArgumentException::class.java) { old.writable(rows.filterNot { it.typeId == SharedProductivity.PLAN }) }
        assertThrows(IllegalArgumentException::class.java) { SharedTypes.registry().validate(rows.drop(2) + rows[1].copy(payload = rows[1].payload + 0.toByte())) }
        assertThrows(IllegalArgumentException::class.java) {
            SharedProductivity.encode(homework.copy(note = "课".repeat(1366)))
        }
        val many = List(2049) { SharedProductivity.encode(exam.copy(id = java.util.UUID(0, it + 1L).toString())) }
        assertThrows(IllegalArgumentException::class.java) { SharedTypes.registry().validate(many) }
    }

    @Test fun recurrenceUsesPlanAndRejectsAlreadyCompletedOccurrence() {
        assertEquals(TodoPlan(), SharedProductivity.project(base.sharedRecords!!).plan(task.id))
        val ordinary = base.editProductivity(ProductivityEdit.SetTaskCompleted(task.id, false))
        val planned = ordinary.editProductivity(ProductivityEdit.EditTask(task.id, task.text, plan))
        val complete = ProductivityEdit.SetTaskCompleted(task.id, true, 0)
        val february = planned.editProductivity(complete)
        assertThrows(IllegalArgumentException::class.java) { february.editProductivity(complete) }
        val march = february.editProductivity(complete.copy(occurrence = 1))
        val result = SharedProductivity.project(march.sharedRecords!!)
        assertEquals(task.copy(completed = false), result.tasks.single())
        assertEquals("2024-02-29", plan.advance().due()?.date)
        assertEquals("2024-03-31 23:30 UTC-05:00", result.plan(task.id).due().toString())
        val due = result.plan(task.id).due()!!
        val now = Instant.parse("2024-04-01T04:31:00Z")
        assertEquals(LocalDate.parse("2024-04-01"), due.onDate(ZoneId.of("America/New_York")))
        assertTrue(due.overdue(now, ZoneId.of("Asia/Shanghai")))
        assertFalse(ProductivityDate("2024-04-01").overdue(now, ZoneId.of("Asia/Shanghai")))
        assertEquals(listOf(exam), SharedProductivity.Content(emptyList(), emptyList(), emptyList(), academics = listOf(homework, exam))
            .academicOn(LocalDate.parse("2024-03-30"), ZoneId.of("UTC")))
        for (invalid in listOf(
            { ProductivityDate("2023-02-29") }, { ProductivityDate("0000-01-01") },
            { ProductivityDate("2024-02-29", "24:00", "+08:00") }, { ProductivityDate("2024-02-29", "12:00", "Asia/Shanghai") },
            { ProductivityDate("2024-02-29", null, "+08:00") }, { ProductivityDate("2024-02-29", "12:00", "-00:00") },
            { TodoPlan(repeat = TodoRepeat.WEEKLY) }, { TodoPlan(ProductivityDate("9999-12-31"), repeat = TodoRepeat.DAILY, occurrence = 1) }
        )) assertTrue(runCatching(invalid).isFailure)
        val deleted = planned.editProductivity(ProductivityEdit.DeleteTask(task.id))
        val conflict = ScheduleMerge.merge(planned, deleted, february)
        assertEquals(setOf("shared:todo.task/${task.id}", "shared:todo.plan/${task.id}"), conflict.conflicts.single().keys)
        assertTrue(SharedProductivity.project(conflict.state.sharedRecords!!).plans.isEmpty())
        assertEquals(february.sharedRecords, ScheduleMerge.merge(planned, deleted, february, ScheduleMerge.Choice.REMOTE)
            .state.sharedRecords)
    }

    @Test fun academicCourseIdentitySurvivesRenameAndPreventsOrphans() {
        val withCourse = base.copy(entries = listOf(course, course.copy(id = "second-same-title")))
            .editProductivity(ProductivityEdit.Create(homework))
            .editProductivity(ProductivityEdit.Create(exam.copy(course = homework.course)))
        assertEquals(2, SharedProductivity.project(withCourse.sharedRecords!!).academicFor(homework.course!!).size)
        val renamed = withCourse.copy(entries = withCourse.entries.map { it.copy(title = "改名") })
        SyncV3Codec.stateBytes(renamed)
        val withoutCourse = renamed.copy(entries = renamed.entries.drop(1))
        assertThrows(IllegalArgumentException::class.java) { SyncV3Codec.stateBytes(withoutCourse) }
        val local = renamed.editProductivity(ProductivityEdit.EditAcademic(homework.copy(course = null)))
            .editProductivity(ProductivityEdit.DeleteAcademic(exam.id)).copy(entries = withoutCourse.entries)
        val remote = renamed.editProductivity(ProductivityEdit.EditAcademic(homework.copy(title = "新备注标题")))
        val merged = ScheduleMerge.merge(renamed, local, remote)
        assertEquals(1, merged.conflicts.size)
        assertTrue("class:${course.id}" in merged.conflicts.single().keys)
        assertNull(SharedProductivity.project(merged.state.sharedRecords!!).academics.single().course)
        val rebound = local.editProductivity(ProductivityEdit.EditAcademic(homework.copy(course = AcademicCourse(null, "second-same-title"))))
        assertEquals("second-same-title", SharedProductivity.project(rebound.sharedRecords!!).academics.single().course?.seriesId)
        assertEquals(homework.copy(title = "新备注标题"), SharedProductivity.project(
            ScheduleMerge.merge(renamed, local, remote, ScheduleMerge.Choice.REMOTE).state.sharedRecords!!).academics.first())
    }

    @Test fun canonicalAndInvalidRecords() {
        val records = base.sharedRecords!!
        assertEquals(vector.getString("recordBlockHex"), hex(SharedRecordCodec.encode(records)))
        assertEquals(vector.getString("rawHex"), hex(SyncV3Codec.stateBytes(base)))
        assertEquals(vector.getString("businessHash"), SyncV3Codec.businessHash(base))
        val registry = SharedTypes.registry()
        assertEquals(memo, SharedProductivity.project(records).memos.first())
        for (bad in listOf(records + records.first(), records.drop(1),
            records.map { if (it.typeId == SharedProductivity.TASK) it.copy(required = false) else it },
            records.map { if (it.typeId == SharedProductivity.MEMO) it.copy(payload = it.payload + 0.toByte()) else it })) {
            assertTrue(runCatching { registry.validate(bad) }.isFailure)
        }
        for (text in listOf(" \n\t", "甲".repeat(1366), "\uD800", "a\u0000b")) {
            assertTrue(runCatching { SharedProductivity.encode(task.copy(text = text)) }.isFailure)
        }
        val many = List(33) { index -> SharedProductivity.encode(memo.copy(id = java.util.UUID(0, index.toLong() + 1).toString(), body = "a".repeat(32768))) }
        assertTrue(runCatching { registry.validate(many) }.isFailure)
        val old = SharedTypeRegistry(listOf(SharedCourseColor, SharedCourseSchedule))
        old.validate(records)
        assertThrows(IllegalArgumentException::class.java) { old.writable(records) }
        old.writable(records.filter { it.typeId == SharedProductivity.MEMO })
        assertThrows(IllegalArgumentException::class.java) {
            registry.validate(records.map { if (it.typeId == SharedProductivity.TASK) it.copy(dependencies = emptyList()) else it })
        }
        val a = base.copy(entries = listOf(TimetableEntry("x", "旧客户端新课程", 1, 480, 540)))
        assertEquals(records.toSet(), ScheduleMerge.merge(base, a, base, sharedRegistry = old).state.sharedRecords!!.toSet())
        assertTrue(runCatching { ScheduleState().editProductivity(ProductivityEdit.DeleteMemo(memo.id)) }.isFailure)
    }

    @Test fun independentEditsAndLinkedDeletion() {
        val secondList = ProductivityRecord.TodoList("00000000-0000-0000-0000-000000000005", "分类")
        val secondTask = task.copy(id = "00000000-0000-0000-0000-000000000006", text = "第二条")
        val createTask = ProductivityEdit.Create(secondTask)
        val source = base.editProductivity(ProductivityEdit.Create(secondList)).editProductivity(createTask)
        val left = source.editProductivity(ProductivityEdit.SetTaskCompleted(task.id, false))
            .editProductivity(ProductivityEdit.EditMemo(memo.id, "本地\n第二行"))
        val right = source.editProductivity(ProductivityEdit.EditTask(secondTask.id, "远端"))
            .editProductivity(ProductivityEdit.RenameMemo(empty.id, "远端改名"))
        val merged = ScheduleMerge.merge(source, left, right)
        assertTrue(merged.conflicts.isEmpty())
        val view = SharedProductivity.project(merged.state.sharedRecords!!)
        assertEquals(listOf(listId, secondList.id), view.lists.map { it.id })
        assertEquals(listOf(task.id, secondTask.id), view.tasks(listId).map { it.id })
        assertFalse(view.tasks.first().completed)
        assertEquals("远端", view.tasks.last().text)
        assertEquals("本地\n第二行", view.memos.first().body)
        assertTrue(ScheduleMerge.merge(source, left, left).conflicts.isEmpty())

        val different = source.editProductivity(ProductivityEdit.EditMemo(memo.id, "另一份\r\n"))
            .editProductivity(ProductivityEdit.EditTask(task.id, "同一任务的远端修改"))
        val conflict = ScheduleMerge.merge(source, left, different)
        val sides = SharedProductivity.conflictRows(conflict.conflicts.flatMap { it.keys }.toSet(), source, left, different)
        assertEquals(2, sides.size)
        assertEquals("本地\n第二行", (sides.first().local as ProductivityRecord.Memo).body)
        assertEquals("另一份\r\n", (sides.first().remote as ProductivityRecord.Memo).body)
        val taskDeleted = source.editProductivity(ProductivityEdit.DeleteTask(task.id))
        assertEquals(1, ScheduleMerge.merge(source, taskDeleted, left).conflicts.size)
        val memoDeleted = source.editProductivity(ProductivityEdit.DeleteMemo(memo.id))
        assertEquals(1, ScheduleMerge.merge(source, memoDeleted, different).conflicts.size)
        assertTrue(runCatching { base.editProductivity(ProductivityEdit.DeleteList(listId)) }.isFailure)
        val deleted = base.editProductivity(ProductivityEdit.DeleteList(listId, setOf(task.id)))
        val added = base.editProductivity(createTask)
        val linked = ScheduleMerge.merge(base, deleted, added)
        assertEquals(3, linked.conflicts.single().keys.size)
        val resolved = ScheduleMerge.merge(base, deleted, added, ScheduleMerge.Choice.REMOTE)
        assertEquals(2, SharedProductivity.project(resolved.state.sharedRecords!!).tasks.size)
    }
}
