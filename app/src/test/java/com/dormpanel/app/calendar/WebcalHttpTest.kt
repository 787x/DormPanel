package com.dormpanel.app.calendar

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class WebcalHttpTest {
    private val utc = ZoneOffset.UTC
    private val epoch = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    private val ics = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//DormPanel//Test//EN
        BEGIN:VEVENT
        UID:event
        DTSTAMP:20260101T000000Z
        DTSTART;VALUE=DATE:20261129
        END:VEVENT
        END:VCALENDAR
    """.trimIndent()

    @Test fun normalizationAndUnsafeForms() {
        assertEquals("http://example.test/feed?token=a", webcalUrl("webcal://EXAMPLE.test:80/feed?token=a").toString())
        assertEquals("https://example.test/feed", webcalUrl("webcals://example.test/feed").toString())
        listOf("file:///temp", "https://user:pass@example.test", "https://example.test/#token",
            "https://example.test\\other.test", "https://example.test/a b").forEach {
            assertThrows(WebcalFailure::class.java) { webcalUrl(it) }
        }
    }

    @Test fun conditionalHeaders304AndChanged200() {
        MockWebServer().use { server ->
            val date = "Thu, 1 Jan 2026 00:00:00 GMT"
            val client = WebcalHttp()
            val url = server.url("/feed?private=token")
            server.enqueue(MockResponse().setBody(ics).setHeader("ETag", "\"one\"").setHeader("Last-Modified", date))
            val original = client.fetch(url, utc, WebcalRequest())
            assertNotNull(original.file)
            assertNull(server.takeRequest().getHeader("If-None-Match"))
            server.enqueue(MockResponse().setResponseCode(304))
            val checked = client.fetch(url, utc, WebcalRequest(), original.etag, original.modified)
            assertNull(checked.file)
            assertEquals(original.etag, checked.etag)
            val request = server.takeRequest()
            assertEquals("\"one\"", request.getHeader("If-None-Match"))
            assertEquals(date, request.getHeader("If-Modified-Since"))
            server.enqueue(MockResponse().setResponseCode(304))
            assertThrows(WebcalFailure::class.java) { client.fetch(url, utc, WebcalRequest()) }
            server.enqueue(MockResponse().setBody(ics).setHeader("ETag", "same-bytes"))
            val unchanged = client.fetch(url, utc, WebcalRequest(), cachedDigest = original.file!!.fingerprint)
            assertNull(unchanged.file)
            assertEquals("same-bytes", unchanged.etag)
            server.enqueue(MockResponse().setBody(ics.replace("20261129", "20261201")))
            assertNotEquals(original.file?.fingerprint, client.fetch(url, utc, WebcalRequest()).file?.fingerprint)
        }
    }

    @Test fun tlsRedirectsNeverForwardValidatorsOrDowngrade() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client = WebcalHttp(OkHttpClient.Builder().sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager).build())
        MockWebServer().use { origin ->
            MockWebServer().use { destination ->
                origin.useHttps(tls.sslSocketFactory(), false)
                destination.useHttps(tls.sslSocketFactory(), false)
                val url = origin.url("/private?token=one").newBuilder().host("127.0.0.1").build()
                val redirected = destination.url("/public").newBuilder().host("127.0.0.1").build()
                origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", redirected))
                destination.enqueue(MockResponse().setBody(ics).setHeader("ETag", "other"))
                assertNull(client.fetch(url, utc, WebcalRequest(), "secret-validator").etag)
                assertEquals("secret-validator", origin.takeRequest().getHeader("If-None-Match"))
                val next = destination.takeRequest()
                assertEquals("/public", next.path)
                assertNull(next.getHeader("If-None-Match"))
                assertNull(next.getHeader("Cookie"))
                assertNull(next.getHeader("Referer"))

                origin.enqueue(MockResponse().setResponseCode(302)
                    .setHeader("Location", destination.url("/unsafe").newBuilder().scheme("http").build()))
                assertThrows(WebcalFailure::class.java) { client.fetch(url, utc, WebcalRequest()) }
                assertEquals(1, destination.requestCount)

                repeat(5) { origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop")) }
                assertThrows(WebcalFailure::class.java) { client.fetch(url, utc, WebcalRequest()) }
                assertEquals(7, origin.requestCount)
            }
        }
    }

    @Test fun cooldownTimeoutBadContentDecodedLimitAndRecovery() {
        MockWebServer().use { server ->
            val client = WebcalHttp(OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build()) { epoch }
            val url = server.url("/feed?private-token")
            fun failed() = assertThrows(WebcalFailure::class.java) { client.fetch(url, utc, WebcalRequest()) }
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "90"))
            assertEquals(epoch + 90_000, failed().retryAt)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "Thu, 1 Jan 2026 00:02:00 GMT"))
            assertEquals(epoch + 120_000, failed().retryAt)
            server.enqueue(MockResponse().setResponseCode(503)
                .setHeader("Date", "Fri, 2 Jan 2026 00:00:00 GMT")
                .setHeader("Retry-After", "Fri, 2 Jan 2026 00:02:00 GMT"))
            assertEquals(120_000, failed().retryDelay)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            assertFalse(failed().label.contains("private-token"))
            server.enqueue(MockResponse().setBody("damaged private-token"))
            assertFalse(failed().label.contains("private-token"))
            server.enqueue(MockResponse().setChunkedBody("a".repeat(MAX_ICS_BYTES + 1), 16 * 1024))
            failed()
            val compressed = ByteArrayOutputStream()
            GZIPOutputStream(compressed).use { it.write(ByteArray(MAX_ICS_BYTES + 1) { 'a'.code.toByte() }) }
            server.enqueue(MockResponse().setBody(Buffer().write(compressed.toByteArray())).setHeader("Content-Encoding", "gzip"))
            failed()
            val dense = buildString {
                append("BEGIN:VCALENDAR\nVERSION:2.0\nPRODID:-//DormPanel//Test//EN\n")
                repeat(650) { index ->
                    append("BEGIN:VEVENT\nUID:event-$index\nDTSTAMP:20260101T000000Z\n")
                    append("DTSTART;VALUE=DATE:20260101\nRRULE:FREQ=DAILY;COUNT=2\nEND:VEVENT\n")
                }
                append("END:VCALENDAR\n")
            }
            server.enqueue(MockResponse().setBody(dense))
            failed()
            server.enqueue(MockResponse().setBody(ics))
            assertNotNull(client.fetch(url, utc, WebcalRequest()).file)
        }
    }
}
