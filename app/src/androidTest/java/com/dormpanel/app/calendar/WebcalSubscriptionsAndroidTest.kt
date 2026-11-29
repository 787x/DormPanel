package com.dormpanel.app.calendar

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.schedule.CalendarSourceType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WebcalSubscriptionsAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val date = LocalDate.parse("2026-11-29")
    private val zone = ZoneOffset.UTC

    @Test fun durableSnapshotsRefreshRecoveryAndConcurrentReplacementOrDeletion() {
        val suffix = UUID.randomUUID()
        val filesName = "webcal-files-$suffix.db"
        val remoteName = "webcal-remote-$suffix.db"
        val previousVersion = ImportedCalendarDatabase.open(context, filesName)
        val original = CalendarFile.read(fixture("既有 ICS").toByteArray(), zone)
        previousVersion.calendars().save(original, "before-update.ics", null, 12)
        val fileId = previousVersion.calendars().sources().single().id
        previousVersion.close()
        var now = System.currentTimeMillis()
        var elapsed = 2_000_000L
        var online = true
        fun repo() = main {
            ImportedCalendars(ImportedCalendarDatabase.open(context, filesName), context,
                WebcalDatabase.open(context, remoteName), WebcalHttp(now = { now }), { now }, { online }, { elapsed })
        }
        var calendars = repo()
        fun service() = checkNotNull(calendars.subscriptions)
        fun entries() = main { calendars.sources }
        fun entry(id: String) = entries().single { it.id == id }
        fun inspect(id: String) = await("inspect") {
            calendars.inspect(entryOnMain(calendars, id), date, date.plusDays(3), zone, it)
        }.getOrThrow()
        fun project() = eventually {
            main { calendars.window(date, date.plusDays(3), zone) }
        }
        fun export(id: String) = await("export") {
            calendars.export(date, date.plusDays(3), zone, setOf(id), emptyList(), it)
        }.getOrThrow().let { CalendarFile.read(it.bytes, zone).events(date, date.plusDays(3), zone) }

        try {
            MockWebServer().use { server ->
                eventually { entries().singleOrNull() }
                val firstUrl = server.url("/first?private=fixture-token")
                val otherUrl = server.url("/other")
                fun enqueue(title: String, etag: String) = server.enqueue(
                    MockResponse().setBody(fixture(title)).setHeader("ETag", etag)
                )
                fun preview(url: okhttp3.HttpUrl, target: CalendarSourceInfo? = null) =
                    await<WebcalPreview>("preview") { service().preview(url, target, zone, done = it) }
                fun save(preview: WebcalPreview, target: CalendarSourceInfo? = null) =
                    await<Unit>("save") { service().save(preview, target, done = it) }.getOrThrow()
                fun refresh(id: String) = await<Unit>("refresh") { service().refresh(entryOnMain(calendars, id), done = it) }
                fun request(path: String) = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).also {
                    assertEquals(path, it.path)
                }

                enqueue("旧快照", "v1")
                val first = preview(firstUrl).getOrThrow()
                request("/first?private=fixture-token")
                assertEquals(listOf(fileId), entries().map { it.id })
                save(first)
                val id = entries().single { it.webcal != null }.id
                assertTrue(preview(firstUrl).isFailure)
                enqueue("其他快照", "other")
                save(preview(otherUrl).getOrThrow())
                request("/other")
                val firstSource = entry(id)
                assertEquals("订阅链接未变化。", preview(firstUrl, firstSource).exceptionOrNull()?.message)
                assertEquals("此链接已保存为订阅。", preview(otherUrl, firstSource).exceptionOrNull()?.message)
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                val other = entries().single { it.webcal != null && it.id != id }
                val before = inspect(id)
                assertEquals(4, before.size)
                assertTrue(before.any { it.allDay })
                assertTrue(before.any { it.title == "例外" && it.event.recurrence != null })
                assertTrue(before.all { it.identity.type == CalendarSourceType.WEBCAL && !it.writable })
                val exportBefore = export(id)
                assertEquals(4, exportBefore.size)

                val current = entry(id)
                await<Unit>("configure") { service().configure(current, "自定义名称", 7, false, false, 30, done = it) }.getOrThrow()
                assertFalse(project().events.any { it.identity.sourceId == id })
                assertTrue(project().events.any { it.identity.sourceId == other.id })
                val hidden = entry(id)
                val window = project()
                now += 1_000
                server.enqueue(MockResponse().setResponseCode(304))
                refresh(id).getOrThrow()
                assertEquals("v1", request("/first?private=fixture-token").getHeader("If-None-Match"))
                assertSame(window, project())
                assertEquals(hidden.webcal?.updatedAt, entry(id).webcal?.updatedAt)

                now += 1_000
                enqueue("旧快照", "v1-same")
                refresh(id).getOrThrow()
                request("/first?private=fixture-token")
                assertSame(window, project())
                assertEquals(hidden.webcal?.updatedAt, entry(id).webcal?.updatedAt)

                now += 1_000
                enqueue("新快照", "v2")
                refresh(id).getOrThrow()
                request("/first?private=fixture-token")
                val updated = entry(id)
                assertEquals(before.map { it.identity }, inspect(id).map { it.identity })
                assertTrue(inspect(id).any { it.title == "新快照" })
                assertEquals(exportBefore.map { it.uid }, export(id).map { it.uid })

                server.enqueue(MockResponse().setBody("invalid fixture"))
                assertTrue(refresh(id).isFailure)
                request("/first?private=fixture-token")
                assertEquals(updated.copy(webcal = null), entry(id).copy(webcal = null))
                assertTrue(inspect(id).any { it.title == "新快照" })
                assertEquals(other, entry(other.id))

                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "180"))
                assertTrue(refresh(id).isFailure)
                request("/first?private=fixture-token")
                assertEquals(now + 180_000, entry(id).webcal?.cooldown?.wallUntil)
                assertTrue(refresh(id).isFailure)
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))

                // Close both Room instances and reconstruct the repository with connectivity absent.
                main { calendars.close(); online = false }
                calendars = repo()
                eventually { entries().takeIf { it.size == 3 } }
                assertEquals(original.fingerprint, entry(fileId).fingerprint)
                assertEquals("before-update.ics", entry(fileId).filename)
                assertEquals(updated.copy(webcal = null), entry(id).copy(webcal = null))
                assertTrue(inspect(id).any { it.title == "新快照" })
                assertTrue(refresh(id).isFailure)
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))

                val hiddenAfterRestart = entry(id)
                await<Unit>("enable") {
                    service().configure(hiddenAfterRestart, "自定义名称", 7, true, true, 30, done = it)
                }.getOrThrow()
                val normalWall = now
                // Pause the unrelated source so the fake jump only exercises the target.
                val otherSource = entry(other.id)
                await<Unit>("pause other") {
                    service().configure(otherSource, otherSource.name, otherSource.color, true, false, 60, done = it)
                }.getOrThrow()
                now += 4 * 60 * 60_000
                assertTrue(refresh(id).isFailure)
                main { online = true; service().networkChanged() }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                now = normalWall - 4 * 60 * 60_000
                elapsed += 120_000
                assertTrue(refresh(id).isFailure)
                main { online = true; service().networkChanged() }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS)) // Server cooldown still applies.
                enqueue("恢复快照", "v3")
                elapsed += 61_000
                main { service().schedule() }
                request("/first?private=fixture-token")
                eventually { entry(id).takeIf { it.webcal?.error == null } }
                assertTrue(project().events.any { it.title == "恢复快照" })
                // Wall-forward skips the old timer. Wall-backward cannot strand the saved check in the future.
                enqueue("前跳刷新", "v4")
                now += 30 * 60_000
                main { service().schedule() }
                request("/first?private=fixture-token")
                eventually { project().takeIf { window -> window.events.any { it.title == "前跳刷新" } } }
                enqueue("回拨刷新", "v5")
                now -= 60 * 60_000
                main { service().schedule() }
                request("/first?private=fixture-token")
                eventually { project().takeIf { window -> window.events.any { it.title == "回拨刷新" } } }


                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                main { service().refresh(entryOnMain(calendars, id)) }
                request("/first?private=fixture-token")
                val target = entry(id)
                enqueue("替换链接快照", "replacement")
                save(preview(server.url("/new"), target).getOrThrow(), target)
                request("/new")
                assertEquals(target.id, entry(id).id)
                assertEquals(target.name, entry(id).name)
                assertTrue(inspect(id).any { it.title == "替换链接快照" })

                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                main { service().refresh(entryOnMain(calendars, id)) }
                request("/new")
                await<Unit>("delete") { service().delete(entryOnMain(calendars, id), done = it) }.getOrThrow()
                assertEquals(setOf(fileId, other.id), entries().map { it.id }.toSet())
                assertFalse(project().events.any { it.identity.sourceId == id })
            }
        } finally {
            main { calendars.close() }
        }
    }

    private fun entryOnMain(calendars: ImportedCalendars, id: String) = calendars.sources.single { it.id == id }

    private fun <T : Any> eventually(action: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            action()?.let { return it }
            Thread.sleep(25)
        }
        error("Expected calendar state did not arrive")
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private fun <T> await(name: String, register: ((Result<T>) -> Unit) -> Unit): Result<T> {
        val results = ArrayBlockingQueue<Result<T>>(1)
        main { register { results.add(it) } }
        return checkNotNull(results.poll(10, TimeUnit.SECONDS)) { "$name took too long" }
    }

    // One multi-day all-day item and a zoned series with a moved exception.
    private fun fixture(title: String) = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//DormPanel//Verification//EN
        X-WR-CALNAME:$title
        BEGIN:VEVENT
        UID:all-day
        DTSTAMP:20260101T000000Z
        DTSTART;VALUE=DATE:20261129
        DTEND;VALUE=DATE:20261201
        SUMMARY:$title
        END:VEVENT
        BEGIN:VEVENT
        UID:series
        DTSTAMP:20260101T000000Z
        DTSTART;TZID=Asia/Shanghai:20261129T213000
        DTEND;TZID=Asia/Shanghai:20261129T223000
        RRULE:FREQ=DAILY;COUNT=3
        SUMMARY:固定
        END:VEVENT
        BEGIN:VEVENT
        UID:series
        DTSTAMP:20260101T000000Z
        RECURRENCE-ID;TZID=Asia/Shanghai:20261130T213000
        DTSTART;TZID=Asia/Shanghai:20261130T193000
        DTEND;TZID=Asia/Shanghai:20261130T203000
        SUMMARY:例外
        END:VEVENT
        END:VCALENDAR
    """.trimIndent()
}
