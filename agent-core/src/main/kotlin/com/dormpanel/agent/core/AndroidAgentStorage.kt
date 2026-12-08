package com.dormpanel.agent.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Construct and call on an I/O dispatcher. Secrets are protected with an app-specific Keystore key. */
class AndroidAgentCredentials(context: Context) : AgentCredentials {
    private val preferences = context.applicationContext.getSharedPreferences("agent-secret-v1", Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val alias = "dormpanel-agent-device-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    @Synchronized
    override fun read(endpointId: String): AgentCredential? {
        val encrypted = preferences.getString(AgentProtocol.identity(endpointId), null) ?: return null
        val content = Base64.decode(encrypted, Base64.NO_WRAP)
        require(content.size in 29..4096)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, content.copyOfRange(0, 12)))
        cipher.updateAAD(endpointId.encodeToByteArray())
        val value = JSONObject(cipher.doFinal(content, 12, content.size - 12).decodeToString())
        val scopes = value.getJSONArray("scopes")
        return AgentCredential(value.getString("clientId"), value.getString("token"),
            List(scopes.length()) { scopes.getString(it) }.toSet())
    }

    @Synchronized
    override fun write(endpointId: String, value: AgentCredential?) {
        AgentProtocol.identity(endpointId)
        if (value == null) {
            check(preferences.edit().remove(endpointId).commit())
            return
        }
        check(preferences.contains(endpointId) || preferences.all.size < 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(endpointId.encodeToByteArray())
        val data = JSONObject().put("clientId", value.clientId).put("token", value.token)
            .put("scopes", JSONArray(value.scopes.toList())).toString()
        val encrypted = cipher.iv + cipher.doFinal(data.encodeToByteArray())
        check(preferences.edit().putString(endpointId, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }
}

/** Each cache value contains the projection, acknowledgement state and cursor in one atomic commit. */
class AndroidAgentCache(context: Context) : AgentCache {
    private val preferences = context.applicationContext.getSharedPreferences("agent-snapshot-v1", Context.MODE_PRIVATE)

    @Synchronized
    override fun read(key: String): String? = preferences.getString(key, null)

    @Synchronized
    override fun write(key: String, snapshot: String) {
        require(snapshot.length <= MAX_SNAPSHOT)
        val edit = preferences.edit()
        val keys = preferences.all.keys
        if (key !in keys && keys.size >= 8) {
            val victim = keys.firstOrNull { it.substringBefore('|') == key.substringBefore('|') } ?: keys.sorted().first()
            edit.remove(victim)
        }
        check(edit.putString(key, snapshot).commit())
    }
}

/** Read or write explicit host configuration on an I/O dispatcher. */
class AndroidAgentEndpoints(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("agent-endpoints-v1", Context.MODE_PRIVATE)

    @Synchronized
    fun read(): List<AgentEndpoint> {
        val rows = JSONArray(preferences.getString("hosts", "[]"))
        require(rows.length() <= 8)
        return List(rows.length()) {
            val row = rows.getJSONObject(it)
            AgentEndpoint(row.getString("endpointId"), row.getString("url"), row.getString("sha256"), row.getString("hostId"))
        }
    }

    @Synchronized
    fun write(endpoints: List<AgentEndpoint>) {
        require(endpoints.size <= 8 && endpoints.distinctBy { it.endpointId }.size == endpoints.size)
        val rows = JSONArray(endpoints.map {
            JSONObject().put("endpointId", it.endpointId).put("url", it.url)
                .put("sha256", it.sha256).put("hostId", it.hostId)
        })
        check(preferences.edit().putString("hosts", rows.toString()).commit())
    }
}
