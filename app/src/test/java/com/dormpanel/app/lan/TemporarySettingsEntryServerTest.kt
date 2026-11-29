package com.dormpanel.app.lan

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TemporarySettingsEntryServerTest {
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    private fun post(url: String, body: String, origin: String? = null) = client.newCall(Request.Builder().url(url)
        .apply { origin?.let { header("Origin", it) } }
        .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType())).build()).execute()

    private fun get(url: String) = client.newCall(Request.Builder().url(url).build()).execute()
    private fun closed(server: TemporarySettingsEntryServer) =
        runCatching { Socket("127.0.0.1", server.port).use {} }.isFailure

    @Test fun capabilityAndOriginChecksAndOneShotDelivery() {
        val latch = CountDownLatch(1)
        val count = AtomicInteger()
        var submitted = emptyMap<String, String>()
        TemporarySettingsEntryServer.start("127.0.0.1", { nonce, _ ->
            """<!doctype html><script nonce="$nonce">void(0)</script>"""
        }, { SettingsEntryReply(200, "pending", terminal = true) }, {
            submitted = it
            count.incrementAndGet()
            latch.countDown()
        }).use { server ->
            assertTrue(server.token.matches(Regex("[0-9a-f]{48}")))
            get(server.url).use {
                assertEquals(200, it.code)
                assertEquals("no-store", it.header("Cache-Control"))
                assertEquals("nosniff", it.header("X-Content-Type-Options"))
                assertEquals("no-referrer", it.header("Referrer-Policy"))
                assertEquals("DENY", it.header("X-Frame-Options"))
                assertTrue(it.header("Content-Security-Policy")!!.contains("script-src 'nonce-${server.token}'"))
            }
            post(server.url.replace(server.token, "z".repeat(48)), "_action=submit").use { assertEquals(404, it.code) }
            post(server.url, "_action=submit", "https://other.invalid").use { assertEquals(403, it.code) }
            assertEquals(0, count.get())
            post(server.url, "_action=submit&ha_token=&dav_password=fake-test-secret", "http://127.0.0.1:${server.port}").use {
                assertEquals(200, it.code)
                assertFalse(it.body!!.string().contains("fake-test-secret"))
            }
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertEquals("", submitted["ha_token"])
            assertEquals("fake-test-secret", submitted["dav_password"])
            assertTrue(closed(server))
            assertTrue(runCatching { post(server.url, "_action=submit").close() }.isFailure)
            assertEquals(1, count.get())
        }
    }

    @Test fun malformedOversizedAndRejectedRequestsDoNotConsumeSession() {
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "<!doctype html>" },
            { SettingsEntryReply(422, "invalid") }, { fail("Rejected submission delivered") }).use { server ->
            for (body in listOf("key=%ZZ", "key=%C3%28", "key=x&key=y", "key=x%00y", "key=x%0Ay", "key=x%09y", "1key=y")) {
                post(server.url, body).use { assertEquals(400, it.code) }
            }
            post(server.url, "x".repeat(17 * 1024)).use { assertEquals(413, it.code) }
            Socket("127.0.0.1", server.port).use { socket ->
                socket.getOutputStream().write(("POST /${server.token}/ HTTP/1.1\r\nHost: local\r\n" +
                    "X-Long: ${"a".repeat(8192)}\r\n\r\n").toByteArray())
                assertTrue(socket.getInputStream().readBytes().decodeToString().startsWith("HTTP/1.1 413"))
            }
            post(server.url, "unknown=x").use { assertEquals(422, it.code) }
            get(server.url).use { assertEquals(200, it.code) }
            server.close()
            assertTrue(closed(server))
        }
    }

    @Test fun onlyBirthdayNotesAcceptMultilineControls() {
        val prefix = "_action=calendar_submit&kind=birthday_save&"
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "" },
            { values -> SettingsEntryReply(200, values.getValue("birthday_notes")) },
            { fail("Calendar operation should keep the capability") }).use { server ->
            post(server.url, prefix + "birthday_notes=one%0D%0Atwo%09three").use {
                assertEquals(200, it.code)
                assertEquals("one\r\ntwo\tthree", it.body!!.string())
            }
            for (body in listOf(prefix + "birthday_name=one%0Atwo", prefix + "birthday_notes=one%00two",
                "_action=submit&birthday_notes=one%0Atwo")) {
                post(server.url, body).use { assertEquals(400, it.code) }
            }
        }
    }

    @Test fun acceptedOperationRetainsItsResultAcrossReplaysAndLaterOperations() {
        val slot = PortalOperationSlot()
        val first = checkNotNull(slot.accept("first", "create", "0") { "birthday id" }).revision
        assertNull(slot.accept("first", "create", "0") { error("Replay prepared another birthday") })
        assertThrows(SettingsEntryError::class.java) { slot.accept("first", "edited", "0") {} }
        assertThrows(SettingsEntryError::class.java) { slot.accept("other", "create", "1") {} }
        assertTrue(slot.run(first))
        assertTrue(slot.finish(first, "running", "success", "已保存"))
        val second = checkNotNull(slot.accept("other", "create", "1") { "different id" }).revision
        assertTrue(slot.finish(second, "pending", "cancelled", "取消"))
        assertEquals("success", slot.resolve("first")?.state)
        assertEquals("cancelled", slot.resolve("other")?.state)
        assertNull(slot.accept("first", "create", "0") { error("Completed request ran again") })
        val third = checkNotNull(slot.accept("third", "create", "2") {}).revision
        assertTrue(slot.run(third))
        assertFalse(slot.finish(first, "running", "failed", "旧回调"))
        assertTrue(slot.finish(third, "running", "failed", "存储失败"))
        assertEquals("存储失败", slot.resolve("third")?.message)
        val fourth = checkNotNull(slot.accept("fourth", "create", "3") {}).revision
        slot.close()
        assertFalse(slot.run(fourth))
        assertEquals("cancelled", slot.resolve("fourth")?.state)
        assertThrows(SettingsEntryError::class.java) { slot.accept("new", "create", "4") {} }
    }

    @Test fun resolvingUnacceptedRequestFencesDelayedDelivery() {
        val slot = PortalOperationSlot()
        assertNull(slot.resolve("delayed"))
        assertThrows(SettingsEntryError::class.java) {
            slot.accept("delayed", "create", "0") { error("Delayed request reached preparation") }
        }
        assertNotNull(slot.accept("retry", "create", "0") { "new attempt" })
    }

    @Test fun queuedMainTaskCannotRunAfterTimeout() {
        val calls = AtomicInteger()
        val task = CalendarMainTask { calls.incrementAndGet() }
        assertEquals(CalendarMainTask.Result.NotStarted, task.await(0, TimeUnit.MILLISECONDS))
        task.run()
        assertEquals(0, calls.get())
    }

    @Test fun runningMainTaskRemainsUncertainUntilItsReceiptExists() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val slot = PortalOperationSlot()
        val task = CalendarMainTask {
            entered.countDown()
            check(finish.await(3, TimeUnit.SECONDS))
            slot.accept("request", "create", "0") { "prepared" }
        }
        val worker = Thread(task).apply { start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(CalendarMainTask.Result.InProgress, task.await(0, TimeUnit.MILLISECONDS))
            assertFalse(task.preventStart())
        } finally {
            finish.countDown()
            worker.join(3000)
        }
        assertTrue(task.await(1, TimeUnit.SECONDS) is CalendarMainTask.Result.Done)
        assertEquals("pending", slot.resolve("request")?.state)
        assertNull(slot.accept("request", "create", "0") { error("Request already accepted") })
    }

    @Test fun concurrentSubmissionIsRejectedAndExpiryClosesActiveSockets() {
        val entered = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val requestDone = CountDownLatch(1)
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "<!doctype html>" }, {
            entered.countDown()
            CountDownLatch(1).await(10, TimeUnit.SECONDS)
            SettingsEntryReply(200, "pending", terminal = true)
        }, { fail("Expired session delivered data") }, { expired.countDown() }, lifetimeMs = 1500).use { server ->
            Thread {
                try { runCatching { post(server.url, "_action=submit").close() } }
                finally { requestDone.countDown() }
            }.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            post(server.url, "_action=submit").use { assertEquals(409, it.code) }
            assertTrue(expired.await(3, TimeUnit.SECONDS))
            assertTrue(requestDone.await(2, TimeUnit.SECONDS))
            assertTrue(closed(server))
        }
    }
}
