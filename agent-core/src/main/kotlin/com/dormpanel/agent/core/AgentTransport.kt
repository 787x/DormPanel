package com.dormpanel.agent.core

import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AgentEndpoint(val endpointId: String, val url: String, val sha256: String, val hostId: String) {
    internal val address = url.toHttpUrl()
    val hub: Boolean get() = address.encodedPath != "/"
    init {
        AgentProtocol.identity(endpointId)
        AgentProtocol.identity(hostId)
        require(address.isHttps && address.username.isEmpty() && address.password.isEmpty())
        require((address.pathSegments == listOf("") || address.pathSegments == listOf("hub", "v1", hostId)) &&
            address.query == null && address.fragment == null)
        require(sha256.matches(Regex("[a-fA-F0-9]{64}")))
    }
}

data class AgentCredential(val clientId: String, val token: String, val scopes: Set<String>, val hostId: String) {
    init {
        AgentProtocol.identity(clientId)
        AgentProtocol.identity(hostId)
        require(token.matches(Regex("[a-zA-Z0-9_-]{43,128}")))
        require("observe" in scopes)
    }

    override fun toString(): String = "AgentCredential(clientId=$clientId, scopes=$scopes)"
}

internal class AgentHttpError(val status: Int, val notAccepted: String? = null, val detail: String? = null) :
    IOException("Agent API request failed ($status)")

private class PinnedTrust(sha256: String) : X509TrustManager {
    private val pin = sha256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("Client certificates are unsupported")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("Missing peer certificate")
        leaf.checkValidity()
        val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        if (!MessageDigest.isEqual(digest, pin)) throw CertificateException("Peer certificate mismatch")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal class AgentTransport(private val endpoint: AgentEndpoint) : AutoCloseable {
    private val trust = PinnedTrust(endpoint.sha256)
    private val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
    private val client = OkHttpClient.Builder()
        .sslSocketFactory(tls.socketFactory, trust)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private fun request(path: String, credential: AgentCredential?, query: Map<String, String>): Request.Builder {
        if (credential != null && credential.hostId != endpoint.hostId) throw AgentAuth()
        val url = endpoint.address.newBuilder().addPathSegment("v1")
        path.split('/').forEach { url.addPathSegment(it) }
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        return Request.Builder().url(url.build()).apply {
            if (credential != null) header("Authorization", "Bearer " + credential.token)
        }
    }

    suspend fun rest(
        path: String,
        credential: AgentCredential? = null,
        query: Map<String, String> = emptyMap(),
        payload: JSONObject? = null,
    ): JSONObject = suspendCancellableCoroutine { continuation ->
        val builder = request(path, credential, query)
        if (payload != null) builder.post(payload.toString().toRequestBody("application/json".toMediaType()))
        val call = client.newCall(builder.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (response.code == 401) throw AgentAuth()
                        if (!response.isSuccessful) {
                            val error = if (path == "control/commands" || path.startsWith("control/receipts/")) runCatching {
                                val bytes = response.body?.source() ?: return@runCatching null
                                if (bytes.request(4097)) null else JSONObject(bytes.readUtf8())
                            }.getOrNull() else null
                            throw AgentHttpError(response.code, error?.takeIf { it.optString("admission") == "notAccepted" }
                                ?.optString("operationId"), error?.optString("detail"))
                        }
                        val body = response.body ?: throw IOException("Missing response")
                        val source = body.source()
                        if (body.contentLength() > MAX_SNAPSHOT || source.request(MAX_SNAPSHOT.toLong() + 1)) {
                            throw IOException("Response exceeds budget")
                        }
                        parseAgentJson(source.readUtf8(), MAX_SNAPSHOT)
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }

    fun connect(snapshot: AgentSnapshot, credential: AgentCredential): AgentStream {
        val frames = Channel<String>(capacity = 128, onBufferOverflow = BufferOverflow.SUSPEND)
        val request = request("events", credential, mapOf("epoch" to snapshot.epoch, "cursor" to snapshot.cursor.toString()))
        val socket = client.newWebSocket(request.build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > MAX_FRAME || frames.trySend(text).isFailure) {
                    frames.close(AgentGap())
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                frames.close(AgentGap())
                webSocket.cancel()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                frames.close(when (code) {
                    4401 -> AgentAuth()
                    4409 -> AgentGap()
                    else -> IOException("Agent stream disconnected")
                })
                webSocket.close(code, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                frames.close(if (response?.code == 401 || response?.code == 403) AgentAuth() else t)
                response?.close()
            }
        })
        return AgentStream(socket, frames)
    }

    fun discardIdleConnections() = client.connectionPool.evictAll()

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

internal fun parseAgentJson(text: String, limit: Int): JSONObject {
    require(text.length <= limit)
    var depth = 0
    var quoted = false
    var escaped = false
    for (character in text) {
        if (quoted) {
            if (escaped) escaped = false
            else if (character == '\\') escaped = true
            else if (character == '"') quoted = false
        } else {
            when (character) {
                '"' -> quoted = true
                '{', '[' -> require(++depth <= 12)
                '}', ']' -> require(--depth >= 0)
            }
        }
    }
    require(depth == 0 && !quoted)
    return JSONObject(text)
}

internal class AgentStream(private val socket: WebSocket, val frames: Channel<String>) : AutoCloseable {
    override fun close() {
        frames.cancel()
        socket.cancel()
    }
}

object AgentPairing {
    suspend fun verifyHost(endpoint: AgentEndpoint): Unit = withContext(Dispatchers.IO) {
        AgentTransport(endpoint).use { transport ->
            val result = transport.rest("health")
            AgentProtocol.version(result)
            require(result.optString("hostId") == endpoint.hostId && result.optBoolean("healthy"))
            require((result.optInt("hubVersion") == 1) == endpoint.hub)
        }
    }

    suspend fun pair(endpoint: AgentEndpoint, code: String, label: String): AgentCredential =
        withContext(Dispatchers.IO) {
            AgentProtocol.identity(label)
            require(code.matches(Regex("[a-zA-Z0-9_-]{24}")))
            AgentTransport(endpoint).use { transport ->
                val result = transport.rest("pair", payload = JSONObject().put("code", code).put("label", label))
                AgentProtocol.version(result)
                require(result.getString("hostId") == endpoint.hostId)
                require((result.optInt("hubVersion") == 1) == endpoint.hub)
                val scopes = result.getJSONArray("scopes")
                require(scopes.length() <= 8)
                AgentCredential(result.getString("clientId"), result.getString("token"),
                    List(scopes.length()) { scopes.getString(it) }.toSet(), endpoint.hostId)
            }
        }
}
