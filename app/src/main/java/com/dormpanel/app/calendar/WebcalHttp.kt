package com.dormpanel.app.calendar

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

internal fun webcalUrl(input: String): HttpUrl {
    val value = input.trim()
    val scheme = value.substringBefore("://", "").lowercase(Locale.ROOT)
    val transport = when (scheme) {
        "webcal", "http" -> "http"
        "webcals", "https" -> "https"
        else -> throw WebcalFailure("请输入 Webcal、Webcals、HTTPS 或 HTTP 链接。")
    }
    val url = "$transport://${value.substringAfter("://")}".toHttpUrlOrNull()
    if (value.length > 4096 || value.any { it.isWhitespace() || it.isISOControl() || it == '\\' } ||
        url == null || url.toString().length > 4096 || url.fragment != null || url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() ||
        value.substringAfter("://").substringBefore('/').substringBefore('?').contains('@')) {
        throw WebcalFailure("订阅链接无效。请使用包含所需访问令牌的完整链接。")
    }
    return url
}

internal class WebcalFailure(
    val label: String, val retryAt: Long = 0, val retryDelay: Long = 0,
) : Exception(label)

// A null file means an existing verified snapshot was unchanged.
internal data class WebcalDownload(val file: CalendarFile?, val etag: String?, val modified: String?)

internal class WebcalRequest {
    @Volatile private var call: Call? = null
    @Volatile var cancelled = false
        private set

    fun bind(next: Call) {
        call = next
        if (cancelled) next.cancel()
    }

    fun cancel() {
        cancelled = true
        call?.cancel()
    }
}

internal class WebcalHttp(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE)
        .cache(null)
        .build()

    fun fetch(
        initial: HttpUrl, zone: ZoneId, request: WebcalRequest,
        etag: String? = null, modified: String? = null, cachedDigest: String? = null,
    ): WebcalDownload {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        var url = initial
        repeat(5) { hop ->
            val remaining = deadline - System.nanoTime()
            if (request.cancelled || remaining <= 0) throw WebcalFailure("下载已取消或超时。")
            val builder = Request.Builder().url(url).header("Accept", "text/calendar, */*;q=0.1")
            val conditional = hop == 0 && (etag != null || modified != null)
            if (hop == 0) {
                etag?.let { builder.header("If-None-Match", it) }
                modified?.let { builder.header("If-Modified-Since", it) }
            }
            val call = client.newCall(builder.build())
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
            request.bind(call)
            try {
                call.execute().use { response ->
                    when (response.code) {
                        301, 302, 303, 307, 308 -> {
                            val location = response.header("Location")
                            val next = location?.takeIf { it.length <= 4096 && '\\' !in it }?.let(url::resolve)
                            if (hop == 4 || next == null || next.encodedUsername.isNotEmpty() ||
                                next.encodedPassword.isNotEmpty() || (url.isHttps && !next.isHttps) ||
                                (!next.isHttps && (next.host != initial.host || next.port != initial.port))) {
                                throw WebcalFailure("已拒绝不安全、无效或过多的重定向。")
                            }
                            url = next.newBuilder().fragment(null).build()
                        }
                        304 -> {
                            if (!conditional) throw WebcalFailure("服务器返回了无对应缓存的 304。")
                            return WebcalDownload(null, response.validator("ETag", hop) ?: etag,
                                response.validator("Last-Modified", hop) ?: modified)
                        }
                        200 -> {
                            val body = response.body ?: throw WebcalFailure("服务器没有返回 ICS。")
                            if (body.contentLength() > MAX_ICS_BYTES) throw WebcalFailure("ICS 超过 256 KiB。")
                            val bytes = body.byteStream().use(::readCalendarBytes)
                            val file = if (cachedDigest != null && bytes.sha256() == cachedDigest) null
                                else parseSnapshot(bytes, zone)
                            return WebcalDownload(file, response.validator("ETag", hop), response.validator("Last-Modified", hop))
                        }
                        429, 503 -> {
                            val current = now()
                            val retry = retryAfter(response.header("Retry-After"), current, response.header("Date"))
                            throw WebcalFailure("服务器暂时限制刷新（HTTP ${response.code}）。", retry, retry - current)
                        }
                        else -> throw WebcalFailure("服务器返回 HTTP ${response.code}。")
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                throw WebcalFailure("下载超时。")
            } catch (_: javax.net.ssl.SSLException) {
                throw WebcalFailure("无法验证 HTTPS 连接。")
            } catch (_: IOException) {
                throw WebcalFailure("网络不可用、连接已中断或下载超时。")
            } catch (_: com.dormpanel.app.icloud.CalDavFailure) {
                throw WebcalFailure("ICS 格式、时区或重复规则不受支持，或超出容量。")
            } catch (_: IllegalArgumentException) {
                throw WebcalFailure("ICS 格式无效或超过 256 KiB。")
            } catch (_: java.time.DateTimeException) {
                throw WebcalFailure("ICS 包含无效日期或时区。")
            }
        }
        throw WebcalFailure("重定向次数过多。")
    }

    private fun parseSnapshot(bytes: ByteArray, zone: ZoneId): CalendarFile {
        val file = CalendarFile.read(bytes, zone)
        // Validate the window the panel needs immediately, within the existing expansion budget.
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        val month = YearMonth.from(today)
        file.events(month.atDay(1).minusDays(6), maxOf(month.atEndOfMonth().plusDays(6), today.plusDays(13)), zone)
        return file
    }

    private fun okhttp3.Response.validator(name: String, hop: Int): String? =
        header(name)?.takeIf { hop == 0 && it.length in 1..1024 && it.all { char -> char in ' '..'~' } }
}

internal fun retryAfter(value: String?, now: Long, serverDate: String? = null): Long {
    val delay = value?.trim().orEmpty()
    if (delay.isNotEmpty() && delay.all { it in '0'..'9' }) {
        val maxSeconds = (Long.MAX_VALUE - now) / 1000
        val seconds = delay.toLongOrNull()?.coerceAtMost(maxSeconds) ?: maxSeconds
        return now + seconds * 1000
    }
    fun parseDate(text: String?) = runCatching {
        ZonedDateTime.parse(text.orEmpty(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
    val deadline = parseDate(value) ?: return Instant.ofEpochMilli(now).plusSeconds(60).toEpochMilli()
    return now + (deadline - (parseDate(serverDate) ?: now)).coerceIn(0, Long.MAX_VALUE - now)
}
