package com.dormpanel.app.productivity

import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.schedule.ProductivityBindings
import com.dormpanel.app.schedule.ProductivityTarget
import org.json.JSONObject
import java.util.UUID

/** A restored card has a fresh override key. Its initial source commits with its Room row. */
internal object ProductivityLayoutSource {
    const val REBIND = "rebind"
    private const val LOCAL = "local"
    private const val SOURCE = "productivitySource"
    private const val SCOPE = "bindingScope"
    private val identity = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private const val ZERO_ID = "00000000-0000-0000-0000-000000000000"

    fun supports(type: String) = type == "todo" || type == "memo"

    fun readPortable(config: JSONObject): String {
        require(config.keys().asSequence().all { it == SOURCE })
        val value = if (config.length() == 0) REBIND else config.get(SOURCE) as? String
        require(value == LOCAL || value == REBIND || target(value) != null)
        return requireNotNull(value)
    }

    fun target(value: String?) = ProductivityTarget.decode(value)?.takeIf {
        listOf(it.datasetId, it.recordId).all { id -> identity.matches(id) && id != ZERO_ID }
    }

    fun portable(value: String?): JSONObject {
        val source = value ?: LOCAL
        require(source == LOCAL || source == REBIND || target(source) != null)
        return JSONObject().put(SOURCE, source)
    }

    fun restored(card: PlacedCard, value: String): PlacedCard = card.copy(configurationJson =
        JSONObject().put(SOURCE, value).put(SCOPE, UUID.randomUUID().toString()).toString())

    fun binding(card: PlacedCard, config: JSONObject = JSONObject(card.configurationJson)): Binding {
        if (config.length() == 0) return Binding(card.id, null, false)
        require(config.has(SOURCE))
        val scope = config.get(SCOPE) as? String ?: error("Missing binding scope")
        require(UUID.fromString(scope).toString() == scope)
        config.remove(SCOPE)
        return Binding("restore:$scope", readPortable(config).takeUnless { it == LOCAL }, true)
    }

    data class Binding(private val key: String, private val initial: String?, private val restored: Boolean) {
        fun readForBackup(persisted: JSONObject, cached: JSONObject?): String? {
            val source = readSnapshot(persisted)
            if (cached != null) check((readSnapshot(cached) ?: LOCAL) == (source ?: LOCAL))
            return source
        }

        private fun readSnapshot(snapshot: JSONObject): String? =
            if (snapshot.has(key)) snapshot.get(key) as? String ?: error("Invalid stored binding") else initial

        fun isLocalIn(persisted: JSONObject): Boolean {
            val source = readSnapshot(persisted)
            return source == null || restored && source == LOCAL
        }

        fun read(bindings: ProductivityBindings): String? {
            val value = bindings.get(key) ?: return initial
            return value.takeUnless { restored && it == LOCAL }
        }

        fun setIf(bindings: ProductivityBindings, expected: String?, value: String?) {
            val stored = bindings.get(key)
            val current = if (stored == null) initial else stored.takeUnless { restored && it == LOCAL }
            check(current == expected) { "数据来源已变化，请重新选择" }
            bindings.setIf(key, stored, if (restored) value ?: LOCAL else value)
        }
    }
}
