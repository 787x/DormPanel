package com.dormpanel.app.ha

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class HaTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
    private val alias = "DormPanel.HA.Token.v1"
    private val cipher = TokenCipher {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false).build())
            generateKey()
        }
    }
    internal fun hasFleet() = prefs.contains("fleet")
    internal fun hasIsolatedToken() = prefs.contains("isolatedPayload")
    internal fun loadFleet(legacy: HaConnectionSettings): HaFleet {
        prefs.getString("fleet", null)?.let {
            return HaFleet.restore(org.json.JSONObject(checkNotNull(cipher.decrypt(it))))
        }
        val endpoint = runCatching { HaEndpoint.parse(legacy.baseUrl).base }.getOrNull()
        val bound = prefs.getString("endpoint", null)
        // Decrypt before migration. A damaged payload must never be replaced by an empty fleet.
        val payload = prefs.getString("payload", null)
        val token = payload?.let { checkNotNull(cipher.decrypt(it)) }
        if (token != null && !token.isValidHaToken()) {
            // Keep the original ciphertext outside the routable key list, even after later saves.
            val disabled = HaFleet.migrate(legacy.copy(baseUrl = endpoint.orEmpty()), null)
            val recovered = if (disabled.current != null) disabled else {
                val server = HaServer(haId(), "Home Assistant", haId(), emptyList(), emptyList(),
                    legacy.copy(mode = BackendMode.DEMO, baseUrl = ""))
                disabled.copy(servers = listOf(server), selected = server.id)
            }
            saveFleet(recovered, prefs.edit().putString("isolatedPayload", payload).putString("isolatedEndpoint", bound))
            return recovered
        }
        val matched = endpoint != null && (bound == null || bound == endpoint)
        val fleet = HaFleet.migrate(legacy.copy(baseUrl = endpoint.orEmpty()), token.takeIf { matched })
        if (token == null) return fleet
        val migrated = if (matched) fleet else fleet.recoverLegacy(legacy, token, bound)
        saveFleet(migrated)
        return migrated
    }
    internal fun saveFleet(value: HaFleet) = saveFleet(value, prefs.edit())
    private fun saveFleet(value: HaFleet, editor: android.content.SharedPreferences.Editor) {
        val encrypted = cipher.encrypt(value.json(true).toString())
        check(HaFleet.restore(org.json.JSONObject(checkNotNull(cipher.decrypt(encrypted)))) == value)
        check(editor.putString("fleet", encrypted).remove("payload").remove("endpoint").commit())
    }
    fun read(): String? {
        if (prefs.contains("fleet")) {
            val fleet = loadFleet(HaConnectionSettings())
            return fleet.current?.token(fleet.primary)
        }
        return prefs.getString("payload", null)?.let(cipher::decrypt)
    }
    // Legacy credentials have no explicit binding. The backend adopts them for its existing URL.
    internal fun readFor(endpoint: String): String? {
        if (prefs.contains("fleet")) {
            val fleet = loadFleet(HaConnectionSettings())
            return fleet.current?.token(fleet.primary)?.takeIf { endpoint == fleet.settings.baseUrl }
        }
        val bound = prefs.getString("endpoint", null)
        if (endpoint.isBlank() || (bound != null && bound != endpoint)) return null
        val token = read()?.takeIf(String::isNotBlank) ?: return null
        if (bound == null && !prefs.edit().putString("endpoint", endpoint).commit()) return null
        return token
    }
    fun write(token: String, endpoint: String? = null) {
        check(prefs.edit().putString("payload", cipher.encrypt(token)).putString("endpoint", endpoint).commit()) {
            "无法保存 HA 访问令牌"
        }
    }
    fun clear() {
        prefs.edit().clear().apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
    }
}
class HaSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("ha_settings", Context.MODE_PRIVATE)
    private val credentials = HaTokenStore(context)
    fun read() = if (credentials.hasFleet()) credentials.loadFleet(readLegacy()).settings else readLegacy()
    internal fun readLegacy() = HaConnectionSettings(
        runCatching { BackendMode.valueOf(prefs.getString("mode", "DEMO")!!) }.getOrDefault(BackendMode.DEMO),
        prefs.getString("url", "")!!, prefs.getString("weather", "")!!,
        prefs.getString("theme", "")!!, prefs.getString("opacity", "")!!,
        prefs.getString("display_brightness", "")!!, prefs.getString("media_volume", "")!!,
        prefs.getString("system_brightness", "")!!, prefs.getString("blackout", "")!!,
        prefs.getString("system_automatic", "")!!, prefs.getString("follow_system", "")!!,
        prefs.getString("keep_awake", "")!!, prefs.getString("start_after_boot", "")!!,
    )
    fun write(value: HaConnectionSettings): Boolean = prefs.edit().putString("mode", value.mode.name).putString("url", value.baseUrl)
        .putString("weather", value.weatherEntity).putString("theme", value.themeEntity).putString("opacity", value.opacityEntity)
        .putString("display_brightness", value.displayBrightnessEntity).putString("media_volume", value.mediaVolumeEntity)
        .putString("system_brightness", value.systemBrightnessEntity).putString("blackout", value.blackoutEntity)
        .putString("system_automatic", value.systemAutomaticEntity).putString("follow_system", value.followSystemEntity)
        .putString("keep_awake", value.keepAwakeEntity).putString("start_after_boot", value.startAfterBootEntity).commit()
}
