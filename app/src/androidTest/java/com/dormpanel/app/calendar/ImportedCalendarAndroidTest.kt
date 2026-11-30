package com.dormpanel.app.calendar

import android.os.SystemClock
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ImportedCalendarAndroidTest {
    @Test fun replacementRollbackDuplicateSettingsDeleteAndReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ics-test-${UUID.randomUUID()}.db"
        val zone = ZoneOffset.UTC
        fun file(uid: String) = CalendarFile.read(
            ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//DormPanel//Test//EN\r\nBEGIN:VEVENT\r\n" +
                "UID:$uid\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20261130T120000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n").toByteArray(), zone)
        val original = file("original")
        val replacement = file("replacement")
        val unrelated = file("unrelated")
        var retainedId = ""
        try {
            withDatabase(context, name) { db ->
                val dao = db.calendars()
                assertEquals(0, dao.count()) // Parsing/cancelling before confirmation never calls save.
                assertTrue(dao.save(original, "first.ics", null, 1))
                assertFalse(dao.save(original, "renamed-copy.ics", null, 2))
                assertTrue(dao.save(unrelated, "other.ics", null, 3))
                val row = dao.sources().first()
                retainedId = row.id
                val target = CalendarSourceInfo(row.id, row.name, row.color, row.visible, row.filename,
                    row.fingerprint, row.importedAt, original.summary(zone))
                val color = 0xffaa4652.toInt()
                assertEquals(1, dao.configure(row.id, "保留设置", color, false))
                assertTrue(runCatching { dao.save(replacement, "stale.ics", target, 4, reviewed = true) }.isFailure)
                assertTrue(runCatching { dao.configureReviewed(target, "过期", 0, true) }.isFailure)
                assertTrue(runCatching { dao.deleteReviewed(target) }.isFailure)
                val reviewed = target.copy(name = "保留设置", color = color, visible = false)
                assertTrue(dao.checkImport(replacement, reviewed))
                assertTrue(runCatching { dao.save(unrelated, "wrong.ics", target, 4) }.isFailure)
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER reject_fixture AFTER UPDATE ON ics_sources BEGIN SELECT RAISE(ABORT, 'fixture'); END"
                )
                assertTrue(runCatching { dao.save(replacement, "blocked.ics", reviewed, 5, reviewed = true) }.isFailure)
                assertArrayEquals(original.bytes, dao.source(row.id)?.payload)
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_fixture")
                assertTrue(dao.save(replacement, "replacement.ics", target, 6))
                assertTrue(runCatching { dao.save(original, "stale.ics", target, 7) }.isFailure)
                val saved = checkNotNull(dao.source(row.id))
                assertEquals("保留设置", saved.name)
                assertEquals(color, saved.color)
                assertFalse(saved.visible)
                assertEquals("replacement.ics", saved.filename)
            }
            withDatabase(context, name) { db ->
                val dao = db.calendars()
                assertArrayEquals(replacement.bytes, dao.source(retainedId)?.payload)
                val row = checkNotNull(dao.source(retainedId))
                val reviewed = CalendarSourceInfo(row.id, row.name, row.color, row.visible, row.filename,
                    row.fingerprint, row.importedAt, replacement.summary(zone))
                assertEquals(1, dao.deleteReviewed(reviewed))
                assertArrayEquals(unrelated.bytes, dao.sources().single().payload)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
    @Test fun exhaustedSourceKeepsOtherSourcesWithinTheirOwnWindowBudget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val zone = ZoneOffset.UTC
        val date = LocalDate.parse("2026-11-30")
        fun calendar(components: Int, old: Boolean): CalendarFile {
            val content = buildString {
                append("BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:-//DormPanel//Test//EN\n")
                repeat(components) {
                    append("BEGIN:VEVENT\nUID:fixture-$it\nDTSTAMP:20260101T000000Z\n")
                    append(if (old) "DTSTART:19001130T120000Z\n" else "DTSTART:20261130T120000Z\n")
                    append("RRULE:FREQ=YEARLY;COUNT=200\nEND:VEVENT\n")
                }
                append("END:VCALENDAR\n")
            }
            return CalendarFile.read(content.toByteArray(), zone)
        }
        val db = Room.inMemoryDatabaseBuilder(context, ImportedCalendarDatabase::class.java).build()
        // This source alone needs more than 180,000 checks for the requested date.
        db.calendars().save(calendar(5, old = true), "expensive.ics", null, 1)
        db.calendars().save(calendar(1, old = false), "normal.ics", null, 2)
        val service = ImportedCalendars(db)
        fun awaitWindow(): ImportedWindow {
            val deadline = SystemClock.uptimeMillis() + 10_000
            var result: ImportedWindow? = null
            while (result == null && SystemClock.uptimeMillis() < deadline) {
                instrumentation.runOnMainSync { result = service.window(date, date, zone) }
                if (result == null) Thread.sleep(50)
            }
            return checkNotNull(result)
        }
        try {
            val projected = awaitWindow()
            assertEquals(listOf("expensive"), projected.unavailable)
            assertEquals(listOf("normal"), projected.events.map { it.source })
            val hidden = java.util.concurrent.CountDownLatch(1)
            instrumentation.runOnMainSync {
                val source = service.sources.single { it.name == "expensive" }
                service.configure(source, source.name, source.color, false) {
                    it.getOrThrow()
                    hidden.countDown()
                }
            }
            assertTrue(hidden.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val refreshed = awaitWindow()
            assertTrue(refreshed.unavailable.isEmpty())
            assertEquals(listOf("normal"), refreshed.events.map { it.source })
        } finally {
            instrumentation.runOnMainSync { service.close() }
        }
    }

    private fun withDatabase(context: android.content.Context, name: String, action: (ImportedCalendarDatabase) -> Unit) {
        val db = ImportedCalendarDatabase.open(context, name)
        try {
            action(db)
        } finally {
            db.close()
        }
    }
}
