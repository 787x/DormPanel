package com.dormpanel.app.calendar

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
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
                assertTrue(runCatching { dao.save(unrelated, "wrong.ics", target, 4) }.isFailure)
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER reject_fixture AFTER UPDATE ON ics_sources BEGIN SELECT RAISE(ABORT, 'fixture'); END"
                )
                assertTrue(runCatching { dao.save(replacement, "blocked.ics", target, 5) }.isFailure)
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
                assertEquals(1, dao.delete(retainedId))
                assertArrayEquals(unrelated.bytes, dao.sources().single().payload)
            }
        } finally {
            context.deleteDatabase(name)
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
