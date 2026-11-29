package com.dormpanel.app.calendar

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WebcalMigrationAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val boot get() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private val payload = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//DormPanel//Migration Test//EN
        BEGIN:VEVENT
        UID:retained-event
        DTSTAMP:20260101T000000Z
        DTSTART;VALUE=DATE:20261129
        SUMMARY:迁移后保留
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().toByteArray()

    @Test fun migrateLegacyCooldownsAndPreserveAllSubscriptionData() {
        val name = "webcal-migration-" + UUID.randomUUID() + ".db"
        val wall = System.currentTimeMillis()
        val checked = wall - 60_000
        val retry = 180_000L
        val encrypted = webcalCipher().encrypt("https://calendar.invalid/feed?token=fixture")
        val cases = listOf(
            legacy("clock-forward", encrypted, checked - 4 * 3_600_000, checked - 4 * 3_600_000 + retry) to retry,
            legacy("normal", encrypted, checked, checked + retry) to retry,
            legacy("clock-backward", encrypted, checked + 4 * 3_600_000, checked + 4 * 3_600_000 + retry) to retry,
            legacy("no-cooldown", encrypted, checked, 0).copy(failures = 0, error = null) to 0L,
            // The wall clock alone cannot prove that this otherwise valid deadline has expired.
            legacy("apparently-expired", encrypted, wall - 240_000, wall - 60_000) to retry,
            legacy("deadline-before-check", encrypted, checked, checked - 1) to 0L,
            legacy("zero-length", encrypted, checked, checked) to 0L,
            legacy("invalid-check-time", encrypted, Long.MIN_VALUE, Long.MAX_VALUE) to 0L,
            legacy("unbounded-deadline", encrypted, checked, Long.MAX_VALUE) to MAX_COOLDOWN_MS,
        )
        try {
            createV1(name, cases.map { it.first })
            val before = SystemClock.elapsedRealtime()
            withRoom(name) { room ->
                val rows = room.subscriptions().sources().associateBy { it.id }
                val after = SystemClock.elapsedRealtime()
                assertEquals(2, room.openHelper.readableDatabase.version)
                assertEquals(cases.size, rows.size)
                cases.forEach { (original, delay) ->
                    val row = rows.getValue(original.id)
                    assertEquals(original.id, delay, row.retryDelay)
                    assertArrayEquals(row.id, original.payload, row.payload)
                    assertEquals(original, row.copy(payload = original.payload,
                        retryDelay = 0, retryElapsedAt = 0, retryBoot = -1))
                    if (delay == 0L) {
                        assertEquals(0L, row.cooldown.remaining(after, boot))
                    } else {
                        assertEquals(boot, row.retryBoot)
                        assertTrue(row.retryElapsedAt in (before + delay)..(after + delay))
                        assertEquals(1L, row.cooldown.remaining(row.retryElapsedAt - 1, boot))
                        assertEquals(0L, row.cooldown.remaining(row.retryElapsedAt, boot))
                    }
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun migratedForwardJumpCooldownBlocksManualRefreshUntilMonotonicDeadline() {
        val suffix = UUID.randomUUID().toString()
        val remoteName = "webcal-migration-request-$suffix.db"
        val filesName = "webcal-migration-files-$suffix.db"
        MockWebServer().use { server ->
            val url = server.url("/feed")
            val now = System.currentTimeMillis()
            val checked = now - 4 * 3_600_000 - 60_000
            val row = legacy("forward-jump", webcalCipher().encrypt(url.toString()), checked, checked + 180_000)
            createV1(remoteName, listOf(row))
            val deadline = withRoom(remoteName) {
                checkNotNull(it.subscriptions().source(row.id)).retryElapsedAt
            }
            var elapsed = (deadline - 1).coerceAtLeast(0L)
            lateinit var calendars: ImportedCalendars
            val loaded = ArrayBlockingQueue<CalendarSourceInfo>(1)
            instrumentation.runOnMainSync {
                calendars = ImportedCalendars(ImportedCalendarDatabase.open(context, filesName), context,
                    WebcalDatabase.open(context, remoteName), WebcalHttp(), { now }, { false }, { elapsed })
                calendars.addListener {
                    if (!calendars.loading) calendars.sources.singleOrNull()?.let { loaded.offer(it) }
                }
            }
            fun refresh(): Result<Unit> {
                val results = ArrayBlockingQueue<Result<Unit>>(1)
                instrumentation.runOnMainSync {
                    calendars.subscriptions!!.refresh(calendars.sources.single()) { results.add(it) }
                }
                return checkNotNull(results.poll(5, TimeUnit.SECONDS))
            }
            try {
                assertNotNull(loaded.poll(5, TimeUnit.SECONDS))
                server.enqueue(MockResponse().setResponseCode(304))
                val blocked = refresh()
                assertEquals("The cooling source must not make a network request", 0, server.requestCount)
                assertEquals("服务器冷却中，请稍后刷新。", blocked.exceptionOrNull()?.message)
                elapsed = deadline
                refresh().getOrThrow()
                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals(row.etag, request.getHeader("If-None-Match"))
                assertEquals(row.modified, request.getHeader("If-Modified-Since"))
                instrumentation.runOnMainSync {
                    val current = calendars.sources.single()
                    assertEquals(row.digest, current.fingerprint)
                    assertEquals(0L, current.webcal!!.cooldown.remaining(elapsed, boot))
                }
            } finally {
                instrumentation.runOnMainSync { calendars.close() }
            }
        }
    }

    private fun legacy(id: String, encrypted: String, checked: Long, retry: Long) = StoredWebcal(
        id, encrypted, 3, "迁移测试", 0xff397d4b.toInt(), true, false, 30, true,
        CalendarFile.read(payload, ZoneOffset.UTC).fingerprint, payload,
        "legacy-tag", "Sun, 29 Nov 2026 00:00:00 GMT",
        checked, 1_799_000_000_000, 1_798_000_000_000, retry, 1, "服务器暂时限制刷新（HTTP 429）。",
    )

    private fun <T> withRoom(name: String, action: (WebcalDatabase) -> T): T {
        val db = WebcalDatabase.open(context, name)
        try {
            return action(db)
        } finally {
            db.close()
        }
    }

    private fun createV1(name: String, rows: List<StoredWebcal>) {
        val path = context.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            // Exact v1 table shape. Opening it via WebcalDatabase.open runs Room's registered migration.
            db.execSQL("""
                CREATE TABLE webcal_sources (
                    id TEXT NOT NULL PRIMARY KEY, encryptedUrl TEXT NOT NULL, revision INTEGER NOT NULL,
                    name TEXT NOT NULL, color INTEGER NOT NULL, visible INTEGER NOT NULL, automatic INTEGER NOT NULL,
                    minutes INTEGER NOT NULL, https INTEGER NOT NULL, digest TEXT NOT NULL, payload BLOB NOT NULL,
                    etag TEXT, modified TEXT, checkedAt INTEGER NOT NULL, successAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL, retryAt INTEGER NOT NULL, failures INTEGER NOT NULL, error TEXT
                )
            """.trimIndent())
            rows.forEach { row ->
                db.insertOrThrow("webcal_sources", null, ContentValues().apply {
                    put("id", row.id)
                    put("encryptedUrl", row.encryptedUrl)
                    put("revision", row.revision)
                    put("name", row.name)
                    put("color", row.color)
                    put("visible", row.visible)
                    put("automatic", row.automatic)
                    put("minutes", row.minutes)
                    put("https", row.https)
                    put("digest", row.digest)
                    put("payload", row.payload)
                    put("etag", row.etag)
                    put("modified", row.modified)
                    put("checkedAt", row.checkedAt)
                    put("successAt", row.successAt)
                    put("updatedAt", row.updatedAt)
                    put("retryAt", row.retryAt)
                    put("failures", row.failures)
                    put("error", row.error)
                })
            }
            db.version = 1
        }
    }
}
