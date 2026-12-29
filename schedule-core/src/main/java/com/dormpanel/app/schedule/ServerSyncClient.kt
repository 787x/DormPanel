package com.dormpanel.app.schedule

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ServerSpaceSummary(val id: String, val name: String, val currentRevision: Long, val businessHash: String)

data class ServerPairResult(
    val serverUrl: String,
    val deviceToken: String,
    val deviceId: String,
    val username: String,
    val space: ServerSpaceSummary,
)

data class ServerLoginResult(
    val serverUrl: String,
    val deviceToken: String,
    val deviceId: String,
    val username: String,
    val spaces: List<ServerSpaceSummary>,
)

data class ServerSyncResult(
    val revision: Long,
    val businessHash: String,
    val merged: Boolean,
    val mergeNote: String,
    val upToDate: Boolean,
    val state: ScheduleState?,
)

class ServerSyncException(message: String, val statusCode: Int = 0) : IOException(message)

class ServerSyncClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build(),
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun normalizeBase(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) { "服务器地址需以 http:// 或 https:// 开头" }
        return trimmed
    }

    private fun executeJson(request: Request): JSONObject {
        http.newCall(request).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            if (!res.isSuccessful) {
                val msg = parsed?.optString("error")?.takeIf { it.isNotBlank() } ?: "服务器返回 ${res.code}"
                throw ServerSyncException(msg, res.code)
            }
            return parsed ?: JSONObject()
        }
    }

    fun exchangePairing(serverUrl: String, code: String, deviceName: String, platform: String): ServerPairResult {
        val base = normalizeBase(serverUrl)
        val payload = JSONObject()
            .put("code", code.trim().uppercase())
            .put("deviceName", deviceName)
            .put("platform", platform)
        val req = Request.Builder()
            .url("$base/api/pair/exchange")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        val res = executeJson(req)
        val sp = res.getJSONObject("space")
        val dev = res.getJSONObject("device")
        val user = res.getJSONObject("user")
        return ServerPairResult(
            serverUrl = base,
            deviceToken = res.getString("deviceToken"),
            deviceId = dev.getString("id"),
            username = user.getString("username"),
            space = ServerSpaceSummary(
                id = sp.getString("id"),
                name = sp.getString("name"),
                currentRevision = sp.getLong("currentRevision"),
                businessHash = sp.optString("businessHash", ""),
            ),
        )
    }

    fun loginDevice(serverUrl: String, username: String, password: String, deviceName: String, platform: String): ServerLoginResult {
        val base = normalizeBase(serverUrl)
        val payload = JSONObject()
            .put("username", username.trim())
            .put("password", password)
            .put("mode", "device")
            .put("deviceName", deviceName)
            .put("platform", platform)
        val req = Request.Builder()
            .url("$base/api/auth/login")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        val res = executeJson(req)
        val dev = res.getJSONObject("device")
        val user = res.getJSONObject("user")
        val spaces = mutableListOf<ServerSpaceSummary>()
        val arr = res.optJSONArray("spaces")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                spaces += ServerSpaceSummary(
                    id = s.getString("id"),
                    name = s.getString("name"),
                    currentRevision = s.getLong("currentRevision"),
                    businessHash = s.optString("businessHash", ""),
                )
            }
        }
        return ServerLoginResult(
            serverUrl = base,
            deviceToken = res.getString("deviceToken"),
            deviceId = dev.getString("id"),
            username = user.getString("username"),
            spaces = spaces,
        )
    }

    fun createSpace(serverUrl: String, deviceToken: String, name: String, initialState: ScheduleState? = null): ServerSpaceSummary {
        val base = normalizeBase(serverUrl)
        val payload = JSONObject().put("name", name)
        if (initialState != null) payload.put("initialState", ServerStateJson.encode(initialState))
        val req = Request.Builder()
            .url("$base/api/spaces")
            .header("Authorization", "Bearer $deviceToken")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        val s = executeJson(req).getJSONObject("space")
        return ServerSpaceSummary(
            id = s.getString("id"),
            name = s.getString("name"),
            currentRevision = s.getLong("currentRevision"),
            businessHash = s.optString("businessHash", ""),
        )
    }

    fun pullState(binding: ServerSyncBinding, sinceRevision: Long? = null): ServerSyncResult {
        val base = normalizeBase(binding.serverUrl)
        val suffix = if (sinceRevision != null) "?sinceRevision=$sinceRevision" else ""
        val req = Request.Builder()
            .url("$base/api/spaces/${binding.spaceId}/state$suffix")
            .header("Authorization", "Bearer ${binding.deviceToken}")
            .get()
            .build()
        val res = executeJson(req)
        val upToDate = res.optBoolean("upToDate", false)
        return ServerSyncResult(
            revision = res.getLong("revision"),
            businessHash = res.optString("businessHash", ""),
            merged = false,
            mergeNote = "",
            upToDate = upToDate,
            state = if (upToDate || !res.has("state")) null else ServerStateJson.decode(res.getJSONObject("state")),
        )
    }

    fun pushSync(
        binding: ServerSyncBinding,
        baseRevision: Long,
        clientMutationId: String,
        state: ScheduleState,
        summary: String = "设备同步",
    ): ServerSyncResult {
        val base = normalizeBase(binding.serverUrl)
        val payload = JSONObject()
            .put("baseRevision", baseRevision)
            .put("clientMutationId", clientMutationId)
            .put("summary", summary)
            .put("state", ServerStateJson.encode(state))
        val req = Request.Builder()
            .url("$base/api/spaces/${binding.spaceId}/sync")
            .header("Authorization", "Bearer ${binding.deviceToken}")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        val res = executeJson(req)
        return ServerSyncResult(
            revision = res.getLong("revision"),
            businessHash = res.optString("businessHash", ""),
            merged = res.optBoolean("merged", false),
            mergeNote = res.optString("mergeNote", ""),
            upToDate = false,
            state = ServerStateJson.decode(res.getJSONObject("state")),
        )
    }

    fun connectWebSocket(
        binding: ServerSyncBinding,
        onRevisionUpdated: (Long) -> Unit,
        onStatusChanged: (Boolean) -> Unit,
    ): WebSocket {
        val wsBase = normalizeBase(binding.serverUrl)
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val req = Request.Builder()
            .url("$wsBase/api/ws?spaceId=${binding.spaceId}")
            .header("Authorization", "Bearer ${binding.deviceToken}")
            .build()
        return http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatusChanged(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val msg = JSONObject(text)
                    if (msg.optString("type") == "revision_updated") {
                        onRevisionUpdated(msg.optLong("revision", 0L))
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onStatusChanged(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onStatusChanged(false)
            }
        })
    }
}
