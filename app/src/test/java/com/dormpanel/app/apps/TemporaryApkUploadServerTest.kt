package com.dormpanel.app.apps

import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class TemporaryApkUploadServerTest {
    private fun post(url: String, body: ByteArray, type: String): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"; connection.setRequestProperty("Content-Type", type)
        connection.doOutput = true; connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
        return connection.responseCode.also { connection.disconnect() }
    }

    @Test fun tokenOneShotMalformedRetryAndStop() {
        val directory = Files.createTempDirectory("apk-lan").toFile()
        val received = mutableListOf<String>()
        val server = TemporaryApkUploadServer.startForTest("127.0.0.1", directory, 60_000,
            { input, _ -> val value = input.readBytes().decodeToString(); if (value == "valid") { received += value; true } else false })
        try {
            assertEquals(48, server.token.length)
            assertEquals(404, runCatching { (URL(server.url.replace(server.token, "0".repeat(48))).openConnection() as HttpURLConnection).responseCode }.getOrDefault(404))
            assertEquals(422, post(server.url + "upload", "bad".toByteArray(), "application/vnd.android.package-archive"))
            assertEquals(200, post(server.url + "upload", "valid".toByteArray(), "application/vnd.android.package-archive"))
            assertEquals(listOf("valid"), received)
            assertTrue(runCatching { post(server.url + "upload", "valid".toByteArray(), "application/vnd.android.package-archive") }.getOrDefault(404) != 200)
        } finally { server.close(); directory.deleteRecursively() }
    }

    @Test fun processingRejectsConcurrentUploadButRejectionAllowsImmediateRetry() {
        val directory = Files.createTempDirectory("apk-retry").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mime = "application/vnd.android.package-archive"
        val server = TemporaryApkUploadServer.startForTest("127.0.0.1", directory, 60_000,
            { input, _ ->
                val body = input.readBytes().decodeToString()
                if (body == "pending") {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                body == "valid"
            })
        try {
            val url = server.url + "upload"
            val first = FutureTask { post(url, "pending".toByteArray(), mime) }
            Thread(first).start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(409, post(url, "valid".toByteArray(), mime))
            release.countDown()
            assertEquals(422, first.get(5, TimeUnit.SECONDS))
            repeat(10) { assertEquals(422, post(url, "bad".toByteArray(), mime)) }
            assertEquals(200, post(url, "valid".toByteArray(), mime))
        } finally {
            release.countDown()
            server.close()
            directory.deleteRecursively()
        }
    }

    @Test fun multipartFileStreamsToReceiver() {
        val directory = Files.createTempDirectory("apk-lan").toFile()
        var received = ""
        val server = TemporaryApkUploadServer.startForTest("127.0.0.1", directory, 60_000,
            { input, _ -> received = input.readBytes().decodeToString(); true })
        try {
            val boundary = "AaB03x"
            val body = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"demo.apk\"\r\nContent-Type: application/vnd.android.package-archive\r\n\r\nhello APK\r\n--$boundary--\r\n"
            assertEquals(200, post(server.url + "upload", body.toByteArray(), "multipart/form-data; boundary=$boundary"))
            assertEquals("hello APK", received)
        } finally { server.close(); directory.deleteRecursively() }
    }
}
