package com.dormpanel.app.schedule

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.dormpanel.app.ha.TokenCipher
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

data class ServerSyncBinding(
    val serverUrl: String,
    val spaceId: String,
    val spaceName: String,
    val username: String,
    val deviceId: String,
    val deviceToken: String,
    val baseRevision: Long = 0L,
    val businessHash: String = "",
    val lastSyncAt: Long = 0L,
)

/**
 * 独立于 WebDAV 凭据的服务器协同配置。
 * 设备令牌通过 Android Keystore AES-GCM 加密存储，断开连接不会删除本地课表数据。
 */
class ServerSyncConfig(context: Context) {
    companion object {
        const val DEFAULT_SERVER_URL = "http://100.93.75.119:8780"
        @Volatile var overrideNamespace: String? = null
    }

    private val namespace = overrideNamespace ?: "server_sync_v1"
    private val prefs = context.getSharedPreferences("${namespace}_prefs", Context.MODE_PRIVATE)
    private val secrets = context.getSharedPreferences("${namespace}_secrets", Context.MODE_PRIVATE)
    private val alias = "DormPanel.ServerSync.Token.$namespace.v1"
    private val cipher = TokenCipher {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            generateKey()
        }
    }

    fun isActive(): Boolean = binding() != null

    fun hasCorruptedToken(): Boolean {
        val hasMeta = !prefs.getString("space_id", null).isNullOrBlank() && !prefs.getString("server_url", null).isNullOrBlank()
        val encrypted = secrets.getString("token", null)
        return hasMeta && !encrypted.isNullOrBlank() && runCatching { cipher.decrypt(encrypted) }.isFailure
    }

    fun binding(): ServerSyncBinding? {
        val url = prefs.getString("server_url", null)?.takeIf { it.isNotBlank() } ?: return null
        val spaceId = prefs.getString("space_id", null)?.takeIf { it.isNotBlank() } ?: return null
        val encrypted = secrets.getString("token", null) ?: return null
        val token = runCatching { cipher.decrypt(encrypted) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return ServerSyncBinding(
            serverUrl = url,
            spaceId = spaceId,
            spaceName = prefs.getString("space_name", "我的课表").orEmpty(),
            username = prefs.getString("username", "").orEmpty(),
            deviceId = prefs.getString("device_id", "").orEmpty(),
            deviceToken = token,
            baseRevision = prefs.getLong("base_revision", 0L),
            businessHash = prefs.getString("business_hash", "").orEmpty(),
            lastSyncAt = prefs.getLong("last_sync_at", 0L),
        )
    }

    fun saveBinding(binding: ServerSyncBinding) {
        secrets.edit().putString("token", cipher.encrypt(binding.deviceToken)).commit()
        prefs.edit()
            .putString("server_url", binding.serverUrl.trimEnd('/'))
            .putString("space_id", binding.spaceId)
            .putString("space_name", binding.spaceName)
            .putString("username", binding.username)
            .putString("device_id", binding.deviceId)
            .putLong("base_revision", binding.baseRevision)
            .putString("business_hash", binding.businessHash)
            .putLong("last_sync_at", binding.lastSyncAt)
            .commit()
    }

    fun updateSyncProgress(revision: Long, businessHash: String, syncedAt: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putLong("base_revision", revision)
            .putString("business_hash", businessHash)
            .putLong("last_sync_at", syncedAt)
            .remove("pending_mutation_id")
            .commit()
    }

    fun getOrCreateMutationId(): String {
        prefs.getString("pending_mutation_id", null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("pending_mutation_id", id).commit()
        return id
    }

    fun clearMutationId() {
        prefs.edit().remove("pending_mutation_id").commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
        secrets.edit().clear().commit()
    }
}
