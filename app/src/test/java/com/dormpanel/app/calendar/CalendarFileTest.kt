package com.dormpanel.app.calendar

import com.dormpanel.app.schedule.CalendarAgendaItem
import com.dormpanel.app.schedule.CalendarEvent
import com.dormpanel.app.schedule.withoutLocalExportCopies
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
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

    @Test fun recurrenceIdMustExistBeforeTheOverrideIsApplied() {
        val invalidRules = listOf(
            emptyList(),
            listOf("RRULE:FREQ=DAILY;COUNT=2"),
            listOf("RRULE:FREQ=DAILY;UNTIL=20260302"),
            listOf("RRULE:FREQ=DAILY;INTERVAL=2", "EXDATE;VALUE=DATE:20260304")
        )
        invalidRules.forEach { rules ->
            val input = fixture(
                event("series", "DTSTART;VALUE=DATE:20260301", *rules.toTypedArray()),
                event("series", "RECURRENCE-ID;VALUE=DATE:20260304", "DTSTART;VALUE=DATE:20260410")
            )
            assertThrows(com.dormpanel.app.icloud.CalDavFailure::class.java) {
                CalendarFile.read(input.toByteArray(), zone)
            }
        }
    }

    @Test fun countLimitedAnchorFailsIfVerifyingThePrefixExceedsBudget() {
        val input = fixture(
            event("series", "DTSTART;VALUE=DATE:10000301", "RRULE:FREQ=YEARLY;COUNT=2000"),
            event("series", "RECURRENCE-ID;VALUE=DATE:25000301", "STATUS:CANCELLED")
        )
        val failure = assertThrows(com.dormpanel.app.icloud.CalDavFailure::class.java) {
            CalendarFile.read(input.toByteArray(), zone)
        }
        assertEquals(com.dormpanel.app.icloud.CalDavProblem.CAPACITY, failure.problem)
    }

    @Test fun originalRdateExdateAndRangeAnchorsRemainUsable() {
        val input = fixture(
            event("series", "DTSTART;VALUE=DATE:20260301", "RRULE:FREQ=DAILY;COUNT=5",
                "EXDATE;VALUE=DATE:20260302,20260310", "RDATE;VALUE=DATE:20260310"),
            event("series", "RECURRENCE-ID;VALUE=DATE:20260302", "STATUS:CANCELLED"),
            event("series", "RECURRENCE-ID;VALUE=DATE;RANGE=THISANDFUTURE:20260303", "DTSTART;VALUE=DATE:20260403"),
            event("series", "RECURRENCE-ID;VALUE=DATE:20260310", "DTSTART;VALUE=DATE:20260422")
        )
        val file = CalendarFile.read(input.toByteArray(), zone)
        assertEquals(listOf("2026-03-01"), file.events(from, through, zone).map { it.recurrence })
        val moved = file.events(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-30"), zone)
        assertEquals(
            mapOf("2026-03-03" to "2026-04-03", "2026-03-04" to "2026-04-04",
                "2026-03-05" to "2026-04-05", "2026-03-10" to "2026-04-22"),
            moved.associate { it.recurrence to it.firstDay.toString() }
        )
    }

    @Test fun recurrenceIdUsesMasterTimeZoneAndSkipsGeneratedDstGap() {
        val master = event("series", "DTSTART;TZID=America/New_York:20260307T023000", "RRULE:FREQ=DAILY;COUNT=2")
        val valid = event("series", "RECURRENCE-ID:20260309T063000Z", "DTSTART:20260401T120000Z")
        val invalid = event("series", "RECURRENCE-ID;TZID=America/New_York:20260308T023000", "STATUS:CANCELLED")
        assertEquals(listOf("2026-03-07T07:30:00Z"),
            CalendarFile.read(fixture(master, valid).toByteArray(), zone).events(from, through, zone).map { it.recurrence })
        assertThrows(com.dormpanel.app.icloud.CalDavFailure::class.java) {
            CalendarFile.read(fixture(master, invalid).toByteArray(), zone)
        }
    }

    @Test fun onlyRecognizedUnchangedLocalExportCopiesAreSuppressed() {
        val start = Instant.parse("2026-03-01T15:00:00Z").toEpochMilli()
        val end = Instant.parse("2026-03-02T01:00:00Z").toEpochMilli()
        val local = CalendarEvent("original", "跨夜", start, end, "第一行\r\n第二行")
        fun project(data: ByteArray, id: String, date: LocalDate): CalendarAgendaItem.Imported {
            val file = CalendarFile.read(data, zone)
            val info = CalendarSourceInfo(id, id, DEFAULT_ICS_COLOR, true, "$id.ics", file.fingerprint, 0, file.summary(zone))
            return CalendarAgendaItem.Imported(info, file.events(date, date, zone).single(), zone)
        }
        val original = ExportEvent.local(local)
        val own = CalendarExport.build(listOf(original), Instant.EPOCH).bytes
        val other = CalendarExport.build(listOf(original.copy(sourceId = "independent")), Instant.EPOCH).bytes
        val plain = fixture(event(local.id, "DTSTART:20260301T150000Z", "DTEND:20260302T010000Z",
            "SUMMARY:跨夜", "DESCRIPTION:第一行\\n第二行")).toByteArray()
        for (date in listOf(from, from.plusDays(1))) {
            val copy = project(own, "copy", date)
            val expected = listOf(project(other, "other", date), project(plain, "plain", date))
            assertEquals(expected, withoutLocalExportCopies(listOf(local), listOf(copy) + expected))
            assertEquals(listOf(copy), withoutLocalExportCopies(emptyList(), listOf(copy)))
            assertEquals(listOf(copy), withoutLocalExportCopies(listOf(local.copy(note = "新描述")), listOf(copy)))
        }
    }

    @Test fun editingLocalEventDoesNotChangeWireUid() {
        val start = Instant.parse("2026-03-01T12:00:00Z").toEpochMilli()
        val local = CalendarEvent("stable-id", "标题", start, start + 3_600_000, "备注")
        fun read(event: CalendarEvent): String {
            val result = CalendarExport.build(listOf(ExportEvent.local(event)), Instant.EPOCH)
            return CalendarFile.read(result.bytes, zone).events(from, through, zone).single().uid
        }
        assertEquals(read(local), read(local.copy(title = "新标题", note = "新备注",
            start = start + 86_400_000, end = start + 90_000_000)))
    }

    @Test fun identicalCopyUsesItsOwnUidAloneAndExportsOnlyTheLocalOriginalTogether() {
        val local = CalendarEvent("local-a", "跨夜",
            Instant.parse("2026-03-01T15:00:00Z").toEpochMilli(),
            Instant.parse("2026-03-02T01:00:00Z").toEpochMilli(), "备注")
        val original = ExportEvent.local(local)
        fun export(vararg entries: ExportEvent) = CalendarExport.build(entries.toList(), Instant.EPOCH)
        fun events(prepared: PreparedExport) = CalendarFile.read(prepared.bytes, zone).events(from, through, zone)
        val uid = events(export(original)).single().uid
        val copy = ExportEvent.from("file-source", events(export(original)).single())
        val copyUid = events(export(copy)).single().uid
        assertNotEquals(uid, copyUid)
        assertTrue(CalendarExport.matchesLocalCopy(events(export(copy)).single(), local))
        val together = export(original, copy)
        assertEquals(1, together.count)
        val reimport = events(together).single()
        assertEquals(uid, reimport.uid)
        assertTrue(CalendarExport.matchesLocalCopy(reimport, local))
        assertArrayEquals(together.bytes, export(copy, original).bytes)

        val changed = copy.copy(item = copy.item.copy(title = "独立修改"))
        val changedUid = events(export(changed)).single().uid
        assertEquals(copyUid, changedUid)
        val editedAgain = changed.copy(item = changed.item.copy(title = "再次修改",
            start = changed.item.start + 3600_000, end = changed.item.end + 3600_000,
            location = "新地点", description = "新描述"))
        assertEquals(changedUid, events(export(editedAgain)).single().uid)
        assertEquals(setOf(uid, changedUid), events(export(editedAgain, original)).map { it.uid }.toSet())
        assertFalse(CalendarExport.matchesLocalCopy(events(export(changed)).single(), local))
        val transferred = ExportEvent.from("new-source", events(export(changed)).single())
        assertEquals(changedUid, events(export(transferred.copy(item = transferred.item.copy(title = "转入后修改")))).single().uid)

        val updatedLocal = local.copy(title = "本机已编辑")
        val combined = events(export(ExportEvent.local(updatedLocal), copy))
        assertEquals(mapOf(uid to updatedLocal.title, copyUid to local.title), combined.associate { it.uid to it.title })
        val aligned = copy.copy(item = copy.item.copy(title = updatedLocal.title))
        assertEquals(uid, events(export(aligned, ExportEvent.local(updatedLocal))).single().uid)
    }

    @Test fun legacyLocalExportsKeepTheirOriginAndMergeWithCurrentExports() {
        val start = Instant.parse("2026-03-01T12:00:00Z").toEpochMilli()
        val local = CalendarEvent("legacy-local", "原日程", start, start + 3_600_000)
        val original = ExportEvent.local(local)
        fun export(vararg entries: ExportEvent) = CalendarExport.build(entries.toList(), Instant.EPOCH)
        fun events(bytes: ByteArray) = CalendarFile.read(bytes, zone).events(from, through, zone)
        val modern = events(export(original).bytes).single()
        val originUid = checkNotNull(modern.originalIdentity?.exchangeUid)
        val encodedOriginal = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(local.id.toByteArray())
        val legacy = events(fixture(event(originUid, "X-DORMPANEL-UID:$encodedOriginal",
            "DTSTART:20260301T120000Z", "DTEND:20260301T130000Z", "SUMMARY:原日程")).toByteArray()).single()
        assertTrue(CalendarExport.matchesLocalCopy(legacy, local))
        val imported = ExportEvent.from("legacy-source", legacy)
        val archived = events(export(imported).bytes).single()
        assertNotEquals(modern.uid, archived.uid)
        assertEquals(originUid, archived.originalIdentity?.exchangeUid)
        assertTrue(CalendarExport.matchesLocalCopy(archived, local))
        assertEquals(modern.uid, events(export(imported, original).bytes).single().uid)
    }

    @Test fun previousSnapshotFormatReimportsAndConvergesToPersistentIdentity() {
        val start = Instant.parse("2026-03-01T12:00:00Z").toEpochMilli()
        val local = CalendarEvent("snapshot-local", "标题", start, start + 3_600_000, "备注")
        val original = ExportEvent.local(local)
        fun events(bytes: ByteArray) = CalendarFile.read(bytes, zone).events(from, through, zone)
        val modern = events(CalendarExport.build(listOf(original), Instant.EPOCH).bytes).single()
        val root = checkNotNull(modern.originalIdentity?.exchangeUid)
        val oldFields = listOf("dormpanel-exchange-instance-v1", root, local.id, "", "instant",
            local.start.toString(), local.end.toString(), local.title, "", local.note)
        val oldUid = oldFields.joinToString("") { "${it.length}:$it" }.toByteArray().sha256() + "@calendar.dormpanel"
        val originalId = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(local.id.toByteArray())
        val legacy = events(fixture(event(oldUid, "X-DORMPANEL-EXCHANGE-UID:$root", "X-DORMPANEL-UID:$originalId",
            "DTSTART:20260301T120000Z", "DTEND:20260301T130000Z", "SUMMARY:标题", "DESCRIPTION:备注")).toByteArray()).single()
        assertTrue(CalendarExport.matchesLocalCopy(legacy, local))
        val merged = CalendarExport.build(listOf(ExportEvent.from("previous-version", legacy), original), Instant.EPOCH)
        assertEquals(1, merged.count)
        assertEquals(modern.uid, events(merged.bytes).single().uid)
    }

    @Test fun recurringInstancesKeepOriginalIdentityWhenMovedAndExportedOverNarrowerRange() {
        fun source(movedTo: String) = CalendarFile.read(fixture(
            event("series", "DTSTART;VALUE=DATE:20260301", "RRULE:FREQ=DAILY;COUNT=3"),
            event("series", "RECURRENCE-ID;VALUE=DATE:20260302", "DTSTART;VALUE=DATE:$movedTo", "SUMMARY:改期")
        ).toByteArray(), zone)
        fun exported(file: CalendarFile, first: LocalDate): Map<String?, String> {
            val output = CalendarExport.build(file.events(first, through, zone).map { ExportEvent.from("series-source", it) }, Instant.EPOCH)
            return CalendarFile.read(output.bytes, zone).events(first, through, zone)
                .associate { it.originalIdentity?.recurrenceId to it.uid }
        }
        val initial = exported(source("20260304"), from)
        assertEquals(3, initial.values.toSet().size)
        assertEquals(initial - "2026-03-01", exported(source("20260306"), from.plusDays(1)))
    }

    @Test fun independentFileSourcesKeepTheirUidsAcrossPayloadEditsAndSelectionOrder() {
        val initial = CalendarFile.read(fixture(event("shared", "DTSTART:20260301T120000Z", "SUMMARY:A")).toByteArray(), zone)
            .events(from, through, zone).single()
        val first = ExportEvent.from("source-a", initial)
        val edited = first.copy(item = initial.copy(title = "编辑", location = "地点", description = "描述",
            start = initial.start + 3_600_000, end = initial.end + 3_600_000))
        val independent = ExportEvent.from("source-b", initial.copy(title = "独立"))
        fun export(vararg items: ExportEvent) = CalendarExport.build(items.toList(), Instant.EPOCH)
        fun uids(output: PreparedExport) = CalendarFile.read(output.bytes, zone).events(from, through, zone).map { it.uid }.toSet()
        assertEquals(uids(export(first)), uids(export(edited)))
        assertEquals(2, export(edited, independent).count)
        assertEquals(uids(export(edited)) + uids(export(independent)), uids(export(edited, independent)))
        assertArrayEquals(export(edited, independent).bytes, export(independent, edited).bytes)
    }

    @Test fun archivedRevisionsWithTheSameRootCannotCreateDuplicateWireUids() {
        val start = Instant.parse("2026-03-01T12:00:00Z").toEpochMilli()
        val original = CalendarEvent("original", "原版", start, start + 3_600_000)
        val revised = original.copy(title = "新版")
        fun export(vararg items: ExportEvent) = CalendarExport.build(items.toList(), Instant.EPOCH)
        fun events(output: PreparedExport) = CalendarFile.read(output.bytes, zone).events(from, through, zone)
        val first = ExportEvent.from("archive-a", events(export(ExportEvent.local(original))).single())
        val second = ExportEvent.from("archive-b", events(export(ExportEvent.local(revised))).single())
        assertEquals(first.item.uid, second.item.uid)

        val independent = listOf(first, second).associate { it.item.title to events(export(it)).single().uid }
        val combined = export(first, second)
        assertEquals(2, combined.count)
        assertEquals(independent, events(combined).associate { it.title to it.uid })
        assertEquals(independent.getValue(second.item.title), events(export(second)).single().uid)
        assertArrayEquals(combined.bytes, export(second, first).bytes)
        val saved = events(combined)
        assertEquals(setOf(original.title, revised.title), saved.map { it.title }.toSet())
        assertEquals(2, saved.map { it.uid }.toSet().size)
        val fork = saved.single { it.title == revised.title }
        val edited = ExportEvent.from("archive-c", fork.copy(title = "分叉后修改"))
        assertEquals(fork.uid, events(export(edited)).single().uid)
    }

    @Test fun differentHistoricalWireUidsInOneFileKeepSeparateIdentities() {
        val root = "a".repeat(64) + "@calendar.dormpanel"
        val firstWire = "b".repeat(64) + "@calendar.dormpanel"
        val secondWire = "c".repeat(64) + "@calendar.dormpanel"
        fun snapshot(uid: String, title: String) =
            event(uid, "X-DORMPANEL-EXCHANGE-UID:$root", "X-DORMPANEL-UID:b3JpZ2luYWw",
                "DTSTART:20260301T120000Z", "SUMMARY:$title")
        val file = CalendarFile.read(fixture(snapshot(firstWire, "原版"), snapshot(secondWire, "新版")).toByteArray(), zone)
        fun uids(entries: List<ExportEvent>): Map<String, String> {
            val output = CalendarExport.build(entries, Instant.EPOCH)
            val actual = CalendarFile.read(output.bytes, zone).events(from, through, zone)
            assertEquals(output.count, actual.size)
            return actual.associate { it.title to it.uid }
        }
        val archives = file.events(from, through, zone).map { ExportEvent.from("archive", it) }
        val standalone = archives.flatMap { uids(listOf(it)).entries }.associate { it.toPair() }
        assertEquals(2, standalone.values.toSet().size)
        assertEquals(standalone, uids(archives))
    }

    @Test fun contradictoryClaimsToTheSameExplicitBranchFailWithoutRewritingIt() {
        val raw = CalendarFile.read(fixture(event("event", "DTSTART:20260301T120000Z", "SUMMARY:原版")).toByteArray(), zone)
            .events(from, through, zone).single()
        val output = CalendarExport.build(listOf(ExportEvent.from("origin", raw)), Instant.EPOCH)
        val branch = CalendarFile.read(output.bytes, zone).events(from, through, zone).single()
        val first = ExportEvent.from("copy-a", branch)
        val second = ExportEvent.from("copy-b", branch.copy(title = "不同内容"))
        assertThrows(IllegalArgumentException::class.java) {
            CalendarExport.build(listOf(first, second), Instant.EPOCH)
        }
        for (item in listOf(first, second)) {
            val standalone = CalendarExport.build(listOf(item), Instant.EPOCH)
            assertEquals(branch.uid, CalendarFile.read(standalone.bytes, zone).events(from, through, zone).single().uid)
        }
    }

    @Test fun generatedLookingUidWithoutExchangeMetadataRemainsSourceScoped() {
        val sharedUid = "a".repeat(64) + "@calendar.dormpanel"
        val ordinary = CalendarFile.read(fixture(event(sharedUid, "DTSTART:20260301T120000Z")).toByteArray(), zone)
            .events(from, through, zone).single()
        val first = ExportEvent.from("first", ordinary)
        val second = ExportEvent.from("second", ordinary)
        fun uids(vararg entries: ExportEvent) = CalendarFile.read(CalendarExport.build(entries.toList(), Instant.EPOCH).bytes, zone)
            .events(from, through, zone).map { it.uid }.toSet()
        assertEquals(2, uids(first, second).size)
        assertEquals(uids(first) + uids(second), uids(second, first))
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
