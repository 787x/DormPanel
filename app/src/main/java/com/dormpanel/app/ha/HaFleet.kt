package com.dormpanel.app.ha

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun haId() = UUID.randomUUID().toString()
internal fun String.isValidHaToken() = length in 1..8192 && all { it.code in 33..126 }
internal data class HaKey(val id: String, val name: String, val token: String) {
    override fun toString() = "HaKey($id)"
}
internal data class HaAddress(val url: String, val key: String, val enabled: Boolean = true, val id: String = haId())
internal data class HaServer(
    val id: String, val name: String, val scope: String,
    val keys: List<HaKey>, val addresses: List<HaAddress>, val mapping: HaConnectionSettings,
) {
    fun token(address: HaAddress?) = keys.find { it.id == address?.key }?.token
    val routes get() = addresses.filter { it.enabled && token(it) != null }
}

internal class HaRound(routes: List<HaAddress>) {
    private val remaining = routes.iterator()
    private val denied = mutableSetOf<String>()
    fun next(rejected: String? = null, available: (HaAddress) -> Boolean = { true }): HaAddress? {
        rejected?.let(denied::add)
        while (remaining.hasNext()) {
            val address = remaining.next()
            if (address.key !in denied && available(address)) return address
        }
        return null
    }
}

private fun JSONObject.rows(field: String): List<JSONObject> = getJSONArray(field).let { array ->
    List(array.length()) { array.getJSONObject(it) }
}
private fun JSONObject.label() = getString("name").trim().also {
    require(it.length in 1..64 && !Regex("[\\p{Cc}\\p{Cf}]").containsMatchIn(it))
}
private fun JSONObject.identifier() = getString("id").also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) }
private fun <T> List<T>.uniqueBy(key: (T) -> String) = apply { require(map(key).distinct().size == size) }

internal data class HaFleet(
    val servers: List<HaServer>, val selected: String, val mode: BackendMode, val revision: String = haId(),
) {
    val current get() = servers.find { it.id == selected }
    val routes get() = current?.routes.orEmpty()
    val primary get() = routes.firstOrNull() ?: current?.addresses?.firstOrNull()
    val settings get() = (current?.mapping ?: HaConnectionSettings()).copy(mode = mode, baseUrl = primary?.url.orEmpty())
    fun json(privateData: Boolean = false) = JSONObject().put("revision", revision).put("selected", selected)
        .put("mode", mode.name).put("servers", JSONArray(servers.map { server ->
            val m = server.mapping
            JSONObject().put("id", server.id).put("name", server.name).put("weather", m.weatherEntity)
                .put("keys", JSONArray(server.keys.map { key ->
                    JSONObject().put("id", key.id).put("name", key.name).apply { if (privateData) put("token", key.token) }
                })).put("addresses", JSONArray(server.addresses.map { address ->
                    JSONObject().put("id", address.id).put("url", address.url).put("key", address.key).put("enabled", address.enabled)
                })).apply {
                    if (privateData) {
                        put("scope", server.scope)
                        put("mapping", JSONArray(listOf(m.themeEntity, m.opacityEntity, m.displayBrightnessEntity,
                            m.mediaVolumeEntity, m.systemBrightnessEntity, m.blackoutEntity, m.systemAutomaticEntity,
                            m.followSystemEntity, m.keepAwakeEntity, m.startAfterBootEntity)))
                    }
                }
        }))

    // Keep the old key outside the active server, even when a new address is added later.
    internal fun recoverLegacy(value: HaConnectionSettings, token: String, bound: String?): HaFleet {
        val active = current ?: HaServer(haId(), "Home Assistant", haId(), emptyList(), emptyList(),
            value.copy(mode = BackendMode.DEMO, baseUrl = ""))
        val oldUrl = bound?.let { runCatching { HaEndpoint.parse(it).base }.getOrNull() }
        val recovery = HaServer(haId(), "旧凭据（待确认）", haId(),
            listOf(HaKey(haId(), "旧凭据", token)),
            listOfNotNull(oldUrl?.let { HaAddress(it, "", enabled = false) }), HaConnectionSettings())
        return copy(servers = listOf(active, recovery), selected = active.id)
    }

    fun review(draft: JSONObject): HaFleet {
        require(draft.getString("revision") == revision) { "配置已修改，请重新加载" }
        return decode(draft, this)
    }

    fun summary(old: HaFleet) = buildString {
        appendLine("当前：${current?.name ?: "无"} · $mode")
        for (server in old.servers.filter { prior -> servers.none { it.id == prior.id } })
            appendLine("删除服务器：${server.name} 及其地址、凭据")
        for (server in servers) {
            val before = old.servers.find { it.id == server.id }
            if (before == server) continue
            appendLine("服务器：${server.name}")
            if (server.mapping.weatherEntity != before?.mapping?.weatherEntity)
                appendLine("天气实体：${server.mapping.weatherEntity.ifEmpty { "自动" }}")
            for (key in server.keys) {
                val previous = before?.keys?.find { it.id == key.id }
                if (key != previous) appendLine("凭据：${previous?.name?.plus(" → ").orEmpty()}${key.name}" +
                    if (key.token != previous?.token) "（写入令牌）" else "")
            }
            before?.keys?.filter { k -> server.keys.none { it.id == k.id } }?.forEach { appendLine("删除凭据：${it.name}") }
            before?.addresses?.filter { a -> server.addresses.none { it.url == a.url } }?.forEach { appendLine("移除：${it.url}") }
            server.addresses.forEachIndexed { i, a ->
                val key = server.keys.find { it.id == a.key }
                appendLine("${i+1}. ${a.url} ← ${key?.name ?: "无凭据"}${if (a.enabled) "" else "（停用）"}")
            }
        }
    }

    companion object {
        fun create(value: HaConnectionSettings, token: String?) = singleServer(value, token, legacy = false)
        fun migrate(value: HaConnectionSettings, token: String?) = singleServer(value, token, legacy = true)

        private fun singleServer(value: HaConnectionSettings, token: String?, legacy: Boolean): HaFleet {
            if (value.baseUrl.isBlank()) return HaFleet(emptyList(), "", value.mode)
            val url = HaEndpoint.parse(value.baseUrl).base
            val key = token?.takeIf { it.isNotBlank() }?.let { HaKey(haId(), "默认凭据", it) }
            // Only an upgrade needs to match cards that were originally bound by URL.
            val server = HaServer(haId(), "Home Assistant", if (legacy) url else haId(), listOfNotNull(key),
                listOf(HaAddress(url, key?.id.orEmpty(), key != null)), value.copy(mode = BackendMode.DEMO, baseUrl = ""))
            return HaFleet(listOf(server), server.id, value.mode)
        }
        fun restore(json: JSONObject) = decode(json, null)
        // Only encrypted local snapshots may supply card scopes and advanced mappings.
        private fun decode(json: JSONObject, source: HaFleet?): HaFleet {
            val servers = json.rows("servers").map { s ->
                val id = s.identifier()
                val old = source?.servers?.find { it.id == id }
                val keys = s.rows("keys").map { k ->
                    val kid = k.identifier()
                    val secret = k.optString("token").trim().ifBlank { old?.keys?.find { it.id == kid }?.token.orEmpty() }
                    require(secret.isValidHaToken())
                    HaKey(kid, k.label(), secret)
                }.uniqueBy { it.id }.uniqueBy { it.name }
                val addresses = s.rows("addresses").map { a ->
                    val key = a.getString("key")
                    val enabled = a.getBoolean("enabled")
                    require((!enabled && key.isEmpty()) || keys.any { it.id == key })
                    val url = a.getString("url")
                    require(url.length in 1..2048)
                    HaAddress(HaEndpoint.parse(url).base, key, enabled, a.identifier())
                }.uniqueBy { it.id }.uniqueBy { it.url }
                val mapping = if (source != null) old?.mapping ?: HaConnectionSettings() else {
                    val m = s.getJSONArray("mapping")
                    HaConnectionSettings(BackendMode.DEMO, "", "", m.getString(0), m.getString(1), m.getString(2),
                        m.getString(3), m.getString(4), m.getString(5), m.getString(6), m.getString(7), m.getString(8), m.getString(9))
                }
                val weather = s.optString("weather")
                require(weather.isEmpty() || weather == mapping.weatherEntity || weather.matches(Regex("weather\\.[a-z0-9_]+")))
                val scope = if (source == null) s.getString("scope") else old?.scope ?: haId()
                HaServer(id, s.label(), scope, keys, addresses, mapping.copy(weatherEntity = weather))
            }.uniqueBy { it.id }.uniqueBy { it.name }
            val selected = json.getString("selected")
            require(if (servers.isEmpty()) selected.isEmpty() else servers.any { it.id == selected })
            return HaFleet(servers, selected, BackendMode.valueOf(json.getString("mode")), json.getString("revision"))
        }
    }
}
