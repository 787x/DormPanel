package com.dormpanel.app.lan

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class SettingsEntryReply(val code: Int, val text: String, val terminal: Boolean = false)
internal class SettingsEntryError(val field: String, message: String) : IllegalArgumentException(message)
internal data class SettingsEntryDownload(val id: String, val filename: String, val bytes: ByteArray)
internal interface SettingsEntryFiles {
    fun upload(id: String, bytes: ByteArray): Boolean
    fun download(id: String): SettingsEntryDownload?
}
internal interface SettingsEntryStreams {
    fun limit(kind: String): Long?
    fun upload(kind: String, id: String, input: java.io.InputStream, length: Long): Boolean
}

/** Bounded capability URL. Reviewed operations share the session until expiry or explicit closure. */
internal class TemporarySettingsEntryServer private constructor(
    private val listener: ServerSocket, val address: String, val token: String,
    val expiresAt: Long, private val page: (String, Long) -> String,
    private val onPost: (Map<String, String>) -> SettingsEntryReply,
    private val onFinished: (Map<String, String>) -> Unit, private val onExpired: () -> Unit,
    private val now: () -> Long, private val files: SettingsEntryFiles?,
    private val layouts: SettingsEntryFiles?,
    private val streams: SettingsEntryStreams?,
    private val configs: SettingsEntryFiles?,
) : AutoCloseable {
    val url = "http://$address:${listener.localPort}/$token/"
    val port: Int get() = listener.localPort
    fun isActive() = !closed.get() && now() < expiresAt
    private val closed = AtomicBoolean(false)
    private val submitting = AtomicBoolean(false)
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val workers = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue()) {
        task -> Thread(task, "settings-entry-client").apply { isDaemon = true }
    }
    private val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "settings-entry-expiry").apply { isDaemon = true } }

    private val acceptThread: Thread

    init {
        acceptThread = Thread({
            while (!closed.get()) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                if (closed.get()) { socket.close(); break }
                socket.soTimeout = 15_000
                clients.add(socket)
                if (closed.get()) { clients.remove(socket); socket.close(); break }
                try { workers.execute { serve(socket) } } catch (_: Exception) {
                    clients.remove(socket)
                    runCatching { reply(socket, 503, "Receiver busy.") }
                    socket.close()
                }
            }
        }, "settings-entry-accept")
        timer.schedule({ if (finish(null)) onExpired() }, (expiresAt - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        acceptThread.apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        try {
            socket.use {
                val input = it.getInputStream()
                val header = ByteArrayOutputStream()
                var end = 0
                while (header.size() < HEADER_LIMIT && end != 4) {
                    val next = input.read()
                    if (next < 0) return
                    header.write(next)
                    end = when {
                        next == "\r\n\r\n"[end].code -> end + 1
                        next == '\r'.code -> 1
                        else -> 0
                    }
                }
                if (end != 4) { reply(it, 413, "Request headers too large."); return }
                val lines = header.toString("ISO-8859-1").split("\r\n")
                val request = lines.firstOrNull()?.split(' ') ?: emptyList()
                if (request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1")) {
                    reply(it, 400, "Invalid request."); return
                }
                val expected = "/$token/".toByteArray(StandardCharsets.US_ASCII)
                val path = request[1]
                val capability = path.split('/', limit = 5)
                val fileId = capability.getOrNull(3)?.takeIf { it.matches(FILE_ID) && capability.size == 4 }
                val fileRoute = capability.getOrNull(2)
                val layout = fileRoute == "layout-upload" || fileRoute == "layout-download"
                val config = fileRoute == "config-upload" || fileRoute == "config-download"
                val streamKind = when (fileRoute) {
                    "course-upload" -> "course"
                    "apk-upload" -> "apk"
                    else -> null
                }
                val streamLimit = streamKind?.let { streams?.limit(it) }
                val transfer = when (fileRoute) {
                    "ics-upload", "ics-download" -> files
                    "layout-upload", "layout-download" -> layouts
                    "config-upload", "config-download" -> configs
                    else -> null
                }
                val fileRequest = (transfer != null || streamLimit != null) && fileId != null && capability.first().isEmpty() &&
                    (fileRoute?.endsWith("-upload") == true && request[0] == "POST" ||
                        fileRoute?.endsWith("-download") == true && request[0] == "GET")
                val supplied = if (fileRequest) "/${capability[1]}/" else path
                if (!isActive() || !MessageDigest.isEqual(supplied.toByteArray(StandardCharsets.US_ASCII), expected)) {
                    reply(it, 404, "Not found."); return
                }
                if (!fileRequest && request[0] == "GET") { reply(it, 200, page(token, expiresAt - now()), html = true, nonce = token); return }
                if (!fileRequest && request[0] != "POST") { reply(it, 405, "Method not allowed."); return }
                val post = request[0] == "POST"
                if (post && !submitting.compareAndSet(false, true)) { reply(it, 409, "Submission in progress."); return }
                // Only the request that acquired the slot may release it. A later POST
                // can already own it while this socket is still writing its response.
                var ownsSubmission = post
                fun releaseSubmission() {
                    if (ownsSubmission) {
                        ownsSubmission = false
                        submitting.set(false)
                    }
                }
                fun respond(code: Int, message: String) {
                    releaseSubmission()
                    reply(socket, code, message)
                }
                try {
                    val pairs = lines.drop(1).filter { line -> line.isNotEmpty() }.map { line ->
                        val colon = line.indexOf(':')
                        if (colon <= 0) { respond(400, "Invalid request."); return }
                        line.substring(0, colon).lowercase() to line.substring(colon + 1).trim()
                    }
                    val headers = pairs.toMap()
                    val origin = "http://$address:$port"
                    if (pairs.count { entry -> entry.first == "origin" } > 1 ||
                        headers["origin"]?.let { value -> value != origin } == true ||
                        headers["sec-fetch-site"] == "cross-site" ||
                        fileRequest && headers["sec-fetch-site"]?.let { value -> value != "same-origin" } == true) {
                        respond(403, "请求来源无效"); return
                    }
                    if (fileRequest && !post) {
                        val download = transfer?.download(checkNotNull(fileId))
                        if (download == null || !isActive()) respond(404, "没有可下载的已确认文件")
                        else send(it, 200, download.bytes, if (layout || config) "application/json; charset=utf-8" else "text/calendar; charset=utf-8",
                            attachment = download.filename)
                        return
                    }
                    if (pairs.count { entry -> entry.first == "content-length" } != 1 ||
                        headers.containsKey("transfer-encoding")) { respond(411, "Content length required."); return }
                    val length = headers["content-length"]?.toIntOrNull()
                    if (length == null || length < 0) { respond(411, "Content length required."); return }
                    val type = headers["content-type"].orEmpty().lowercase()
                    val memoRequest = !fileRequest && type == "application/vnd.dormpanel.memo+form"
                    val limit = streamLimit ?: when {
                        fileRequest && layout -> com.dormpanel.app.dashboard.DashboardBackup.MAX_BYTES
                        fileRequest && config -> ConfigBackupPortal.MAX_BYTES
                        fileRequest -> com.dormpanel.app.calendar.MAX_ICS_BYTES
                        memoRequest -> 128 * 1024
                        headers["x-dormpanel-form"] == "ha" -> 256 * 1024
                        else -> BODY_LIMIT
                    }.toLong()
                    if (length > limit) { respond(413, "请求超过容量上限"); return }
                    if (fileRequest && type != (if (layout || config) "application/json" else "application/octet-stream") ||
                        !fileRequest && !memoRequest && (type.substringBefore(';').trim() != "application/x-www-form-urlencoded" ||
                            type.contains(';') && type.substringAfter(';').trim() != "charset=utf-8")) {
                        respond(415, "Unsupported form type."); return
                    }
                    if (streamKind != null && streamLimit != null) {
                        if (length == 0) { respond(400, "文件为空"); return }
                        val bounded = BoundedUpload(input, length, now() + 180_000L) { isActive() && now() < it }
                        val accepted = streams?.upload(streamKind, checkNotNull(fileId), bounded, length.toLong()) == true
                        if (!isActive()) respond(404, "会话已结束")
                        else if (!accepted || bounded.remaining != 0) respond(422, "设备未能接收或验证此文件")
                        else respond(200, "文件已检查，等待设备确认")
                        return
                    }
                    val checksum = headers["x-dormpanel-crc32"]
                    if (fileRequest && (length == 0 || checksum?.matches(CRC32_HEX) != true ||
                            pairs.count { entry -> entry.first == "x-dormpanel-crc32" } != 1)) {
                        respond(400, "缺少有效的文件校验值或文件为空"); return
                    }
                    val bytes = ByteArray(length)
                    val started = now()
                    var read = 0
                    while (read < length) {
                        val count = input.read(bytes, read, length - read)
                        if (count < 0) throw IOException("Incomplete form")
                        read += count
                        if (fileRequest && now() - started > 20_000) throw IOException("Upload timed out")
                    }
                    if (fileRequest) {
                        val crc = java.util.zip.CRC32().apply { update(bytes) }.value
                        when {
                            !isActive() -> respond(404, "会话已结束")
                            crc != checksum?.toLongOrNull(16) -> respond(422, "文件传输校验失败，请重新上传")
                            transfer?.upload(checkNotNull(fileId), bytes) == true -> respond(200, "文件已接收")
                            else -> respond(409, "设备暂不能接收此文件，请检查操作状态后重试")
                        }
                        return
                    }
                    val values = parse(bytes) ?: run { respond(400, "表单格式无效"); return }
                    if (memoRequest && (values["_action"] != "management_submit" ||
                            values["module"] != "memo" || values["key"] != "save")) {
                        respond(400, "备忘请求格式无效"); return
                    }
                    if (closed.get() || now() >= expiresAt) {
                        respond(404, "会话已结束"); return
                    }
                    val response = try { onPost(values) } catch (_: Exception) {
                        SettingsEntryReply(500, """{"message":"设备暂时无法处理请求"}""")
                    }
                    if (!response.terminal) {
                        if (!closed.get()) respond(response.code, response.text)
                        return
                    }
                    if (now() >= expiresAt || !finish(it)) {
                        reply(it, 404, "会话已结束"); return
                    }
                    try { reply(it, response.code, response.text) }
                    finally { onFinished(values) }
                } finally { releaseSubmission() }
            }
        } catch (_: IOException) { /* Closed or disconnected browser. */ }
        finally { clients.remove(socket) }
    }

    private fun parse(bytes: ByteArray): Map<String, String>? = runCatching {
        val raw = String(bytes, StandardCharsets.US_ASCII)
        val result = linkedMapOf<String, String>()
        for (part in raw.split('&')) {
            val equals = part.indexOf('=')
            require(equals > 0)
            val key = decode(part.substring(0, equals))
            require(key.matches(Regex("[A-Za-z_][A-Za-z_0-9]{0,63}")) && key !in result && result.size < 64)
            result[key] = decode(part.substring(equals + 1))
        }
        require(result.none { (key, value) -> value.any { char ->
            char.isISOControl() && !(result["_action"] == "calendar_submit" &&
                result["kind"] == "birthday_save" && key == "birthday_notes" && char in "\r\n\t")
        } })
        result
    }.getOrNull()

    private fun decode(raw: String): String {
        val out = ByteArrayOutputStream()
        var index = 0
        while (index < raw.length) {
            when (val char = raw[index]) {
                '+' -> out.write(' '.code)
                '%' -> {
                    require(index + 2 < raw.length)
                    val value = raw.substring(index + 1, index + 3).toIntOrNull(16) ?: error("Invalid escape")
                    out.write(value); index += 2
                }
                else -> {
                    require(char.code in 0x21..0x7e)
                    out.write(char.code)
                }
            }
            index++
        }
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out.toByteArray())).toString()
    }

    override fun close() { finish(null) }

    private fun finish(except: Socket?): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        runCatching { listener.close() }
        // Linux may retain the listening descriptor until accept() unwinds.
        try { acceptThread.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        timer.shutdownNow()
        synchronized(clients) { clients.toList().filter { it !== except }.forEach { runCatching { it.close() } } }
        if (except == null) workers.shutdownNow() else workers.shutdown()
        return true
    }

    companion object {
        const val LIFETIME_MS = 10 * 60 * 1000L
        private const val HEADER_LIMIT = 8192
        private const val BODY_LIMIT = 16 * 1024
        private val FILE_ID = Regex("[a-f0-9]{32}")
        private val CRC32_HEX = Regex("[a-f0-9]{8}")

        fun start(address: String, page: (String, Long) -> String,
            onPost: (Map<String, String>) -> SettingsEntryReply,
            onFinished: (Map<String, String>) -> Unit, onExpired: () -> Unit = {},
            now: () -> Long = { System.nanoTime() / 1_000_000 }, lifetimeMs: Long = LIFETIME_MS,
            files: SettingsEntryFiles? = null, layouts: SettingsEntryFiles? = null,
            streams: SettingsEntryStreams? = null, configs: SettingsEntryFiles? = null): TemporarySettingsEntryServer {
            require(lifetimeMs > 0)
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val token = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
            val listener = ServerSocket(0, 8, InetAddress.getByName(address))
            return TemporarySettingsEntryServer(listener, address, token, now() + lifetimeMs, page,
                onPost, onFinished, onExpired, now, files, layouts, streams, configs)
        }

        private fun reply(socket: Socket, code: Int, message: String, html: Boolean = false, nonce: String = "") {
            send(socket, code, message.toByteArray(StandardCharsets.UTF_8),
                "${if (html) "text/html" else "text/plain"}; charset=utf-8", nonce)
        }

        private fun send(socket: Socket, code: Int, bytes: ByteArray, type: String, nonce: String = "", attachment: String? = null) {
            val headers = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
                "Content-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                (attachment?.let { "Content-Disposition: attachment; filename=\"$it\"\r\n" } ?: "") +
                "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n" +
                "Content-Security-Policy: default-src 'none'; script-src 'nonce-$nonce'; connect-src 'self'; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; frame-ancestors 'none'\r\n" +
                "X-Frame-Options: DENY\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(headers.toByteArray(StandardCharsets.US_ASCII))
            socket.getOutputStream().write(bytes)
            socket.getOutputStream().flush()
        }
    }
}

private class BoundedUpload(
    private val source: java.io.InputStream,
    length: Int,
    private val deadline: Long,
    private val canRead: (Long) -> Boolean,
) : java.io.InputStream() {
    var remaining = length
        private set

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (remaining == 0) return -1
        if (!canRead(deadline)) throw IOException("Upload ended")
        val received = source.read(bytes, offset, minOf(count, remaining))
        if (received < 0) throw IOException("Incomplete upload")
        remaining -= received
        return received
    }
}
