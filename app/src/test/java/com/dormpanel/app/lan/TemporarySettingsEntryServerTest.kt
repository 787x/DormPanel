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

    @Test fun managementUploadEnforcesIndependentLimitsAndCompleteStream() {
        val id = "f".repeat(32)
        val visits = AtomicInteger()
        val complete = AtomicInteger()
        val streams = object : SettingsEntryStreams {
            override fun limit(kind: String) = if (kind == "apk") 32L else 12L
            override fun upload(kind: String, id: String, input: java.io.InputStream, length: Long): Boolean {
                visits.incrementAndGet()
                val bytes = input.readBytes()
                if (bytes.size.toLong() != length) return false
                complete.incrementAndGet()
                return true
            }
        }
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "" }, { SettingsEntryReply(200, "") },
            {}, streams = streams).use { server ->
            fun upload(route: String, bytes: Int, type: String = "application/octet-stream") =
                client.newCall(Request.Builder().url(server.url + "$route/$id")
                    .post(ByteArray(bytes).toRequestBody(type.toMediaType())).build()).execute().use { it.code }
            assertEquals(413, upload("course-upload", 13))
            assertEquals(415, upload("apk-upload", 13, "application/json"))
            assertEquals(200, upload("apk-upload", 13))
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write(("POST /${server.token}/apk-upload/$id HTTP/1.1\r\n" +
                    "Content-Length: 20\r\nContent-Type: application/octet-stream\r\n\r\n123").toByteArray())
                socket.shutdownOutput()
                assertEquals(-1, socket.getInputStream().read())
            }
            assertEquals(2, visits.get())
            assertEquals(1, complete.get())
        }
    }

    @Test fun fileRouteChecksCompletenessIntegritySizeAndOrigin() {
        val id = "1".repeat(32)
        val bytes = ByteArray(256 * 1024) { it.toByte() }
        val crc = java.util.zip.CRC32().apply { update(bytes) }.value.toString(16).padStart(8, '0')
        val stored = java.util.concurrent.atomic.AtomicReference<ByteArray>()
        val approved = java.util.concurrent.atomic.AtomicBoolean(false)
        val now = java.util.concurrent.atomic.AtomicLong(0)
        val files = object : SettingsEntryFiles {
            override fun upload(id: String, bytes: ByteArray): Boolean {
                stored.set(bytes)
                return true
            }
            override fun download(id: String) =
                if (approved.get()) stored.get()?.let { SettingsEntryDownload(id, "fixture.ics", it) } else null
        }
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "" },
            { SettingsEntryReply(200, "form") }, {}, now = now::get, files = files).use { server ->
            val upload = server.url + "ics-upload/$id"
            val download = server.url + "ics-download/$id"
            fun send(url: String, data: ByteArray) =
                client.newCall(Request.Builder().url(url).header("Origin", "http://127.0.0.1:${server.port}")
                    .header("X-DormPanel-CRC32", crc)
                    .post(data.toRequestBody("application/octet-stream".toMediaType())).build()).execute()
            fun uploadHeader(length: Int, origin: String? = null) =
                ("POST /${server.token}/ics-upload/$id HTTP/1.1\r\n" +
                    "Content-Length: $length\r\nContent-Type: application/octet-stream\r\n" +
                    (origin?.let { "Origin: $it\r\n" } ?: "") + "X-DormPanel-CRC32: $crc\r\n\r\n").toByteArray()
            fun rejectBeforeBody(length: Int, code: Int, origin: String? = null) {
                Socket("127.0.0.1", server.port).use { socket ->
                    socket.soTimeout = 3000
                    socket.getOutputStream().write(uploadHeader(length, origin))
                    assertTrue(socket.getInputStream().readBytes().decodeToString().startsWith("HTTP/1.1 $code"))
                }
            }
            // Check the independent form limit on an idle receiver. EOF on a truncated
            // upload does not guarantee its worker is ready for another handoff.
            post(server.url, "key=" + "x".repeat(17 * 1024)).use { assertEquals(413, it.code) }
            get(download).use { assertEquals(404, it.code) }
            rejectBeforeBody(bytes.size, 403, "https://other.invalid")
            rejectBeforeBody(bytes.size + 1, 413)
            val reordered = bytes.copyOf().apply { this[0] = 1; this[1] = 0 }
            send(upload, reordered).use { assertEquals(422, it.code) }
            send(upload, bytes.copyOf(20_000)).use { assertEquals(422, it.code) }
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write(uploadHeader(bytes.size))
                socket.getOutputStream().write(bytes, 0, 20_000)
                socket.shutdownOutput()
                assertEquals(-1, socket.getInputStream().read())
            }
            assertNull(stored.get())
            repeat(2) { send(upload, bytes).use { assertEquals(200, it.code) } }
            assertArrayEquals(bytes, stored.get())
            approved.set(true)
            client.newCall(Request.Builder().url(download).header("Sec-Fetch-Site", "cross-site").build()).execute().use {
                assertEquals(403, it.code)
            }
            client.newCall(Request.Builder().url(download).build()).execute().use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.byteStream().read() >= 0) // Interrupt this download.
            }
            repeat(2) {
                get(download).use {
                    assertEquals("attachment; filename=\"fixture.ics\"", it.header("Content-Disposition"))
                    assertEquals("no-store", it.header("Cache-Control"))
                    assertArrayEquals(bytes, it.body!!.bytes())
                }
            }
            now.set(server.expiresAt)
            get(download).use { assertEquals(404, it.code) }
            rejectBeforeBody(bytes.size, 404)
            server.close()
            assertTrue(runCatching { get(download).close() }.isFailure)
            assertTrue(runCatching { send(upload, bytes).close() }.isFailure)
        }
    }

    @Test fun layoutTransfersHaveSeparateTypeLimitCapabilityAndAttachment() {
        val id = "a".repeat(32)
        val json = """{"format":"DormPanel.dashboard","version":1,"cards":[]}""".toByteArray()
        val clock = java.util.concurrent.atomic.AtomicLong(0)
        var accepted = 0
        val layouts = object : SettingsEntryFiles {
            override fun upload(id: String, bytes: ByteArray): Boolean {
                accepted++
                return bytes.contentEquals(json)
            }
            override fun download(id: String) = SettingsEntryDownload(id, "DormPanel-layout.json", json)
        }
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "" }, { SettingsEntryReply(200, "") },
            {}, now = clock::get, layouts = layouts).use { server ->
            fun send(url: String, body: ByteArray, mime: String) =
                client.newCall(Request.Builder().url(url)
                    .header("X-DormPanel-CRC32", java.util.zip.CRC32().apply { update(body) }.value.toString(16).padStart(8, '0'))
                    .post(body.toRequestBody(mime.toMediaType())).build()).execute().use { it.code }
            val upload = server.url + "layout-upload/$id"
            val download = server.url + "layout-download/$id"
            val wrongToken = server.token.map { if (it == '0') '1' else '0' }.joinToString("")
            assertEquals(404, send(upload.replace(server.token, wrongToken), json, "application/json"))
            get(download.replace(server.token, wrongToken)).use { assertEquals(404, it.code) }
            assertEquals(404, send(server.url + "layout-upload/invalid", json, "application/json"))
            assertEquals(415, send(upload, json, "application/octet-stream"))
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write(
                    ("POST /%s/layout-upload/%s HTTP/1.1\r\nContent-Length: 131073\r\n" +
                        "Content-Type: application/json\r\n\r\n").format(server.token, id).toByteArray())
                assertTrue(socket.getInputStream().readBytes().decodeToString().startsWith("HTTP/1.1 413"))
            }
            assertEquals(200, send(upload, json, "application/json"))
            get(download).use {
                assertEquals(200, it.code)
                assertEquals("application/json; charset=utf-8", it.header("Content-Type"))
                assertArrayEquals(json, it.body!!.bytes())
            }
            clock.set(server.expiresAt)
            assertEquals(404, send(upload, json, "application/json"))
            get(download).use { assertEquals(404, it.code) }
            assertEquals(1, accepted)
        }
    }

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

    @Test fun slowRejectedResponseDoesNotBlockTheNextSubmission() {
        val calls = AtomicInteger()
        TemporarySettingsEntryServer.start("127.0.0.1", { _, _ -> "" }, {
            calls.incrementAndGet()
            SettingsEntryReply(422, "x".repeat(8 * 1024 * 1024))
        }, { fail("Rejected submission delivered") }).use { server ->
            // Hold the response body in flight after the handler has returned.
            Socket().use { slow ->
                slow.receiveBufferSize = 4096
                slow.soTimeout = 5000
                slow.connect(java.net.InetSocketAddress("127.0.0.1", server.port))
                val request = "POST /${server.token}/ HTTP/1.1\r\nHost: local\r\n" +
                    "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 3\r\n\r\na=b"
                slow.getOutputStream().write(request.toByteArray())
                assertTrue(slow.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 422 "))
                post(server.url, "key=%ZZ").use { assertEquals(400, it.code) }
                assertEquals(1, calls.get())
            }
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
