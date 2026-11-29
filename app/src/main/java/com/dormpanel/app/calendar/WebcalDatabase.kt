package com.dormpanel.app.calendar

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import com.dormpanel.app.ha.TokenCipher
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal const val WEBCAL_DB = "x08e-calendar-webcal.db"
internal val webcalIntervals = listOf(30, 60, 180, 360, 720, 1440)

@Entity(tableName = "webcal_sources")
internal data class StoredWebcal(
    @PrimaryKey val id: String,
    val encryptedUrl: String,
    val revision: Long,
    val name: String,
    val color: Int,
    val visible: Boolean,
    val automatic: Boolean,
    val minutes: Int,
    val https: Boolean,
    val digest: String,
    val payload: ByteArray,
    val etag: String?,
    val modified: String?,
    val checkedAt: Long,
    val successAt: Long,
    val updatedAt: Long,
    val retryAt: Long,
    val failures: Int,
    val error: String?,
)

internal val StoredWebcal.nextAt: Long get() {
    val delay = if (failures == 0) minutes * 60_000L
        else minOf(minutes * 60_000L, 60_000L shl (failures - 1).coerceIn(0, 8))
    return maxOf(retryAt, checkedAt + delay)
}

internal fun StoredWebcal.refreshed(download: WebcalDownload, now: Long): StoredWebcal {
    val file = checkNotNull(download.file)
    return copy(
        digest = file.fingerprint, payload = file.bytes,
        etag = download.etag, modified = download.modified,
        checkedAt = now, successAt = now, updatedAt = now,
        retryAt = 0, failures = 0, error = null,
    )
}

internal data class WebcalInfo(
    val revision: Long,
    val automatic: Boolean,
    val minutes: Int,
    val https: Boolean,
    val checkedAt: Long,
    val successAt: Long,
    val updatedAt: Long,
    val retryAt: Long,
    @get:androidx.room.Ignore
    val nextAt: Long,
    val failures: Int,
    val error: String?,
)

@Dao
internal interface WebcalDao {
    @Query("SELECT * FROM webcal_sources ORDER BY id")
    fun sources(): List<StoredWebcal>

    @Query("SELECT encryptedUrl FROM webcal_sources")
    fun links(): List<String>

    @Query("SELECT * FROM webcal_sources WHERE id = :id")
    fun source(id: String): StoredWebcal?

    @Insert
    fun insert(row: StoredWebcal)

    @Update
    fun update(row: StoredWebcal): Int

    @Query("UPDATE webcal_sources SET etag = :etag, modified = :modified, checkedAt = :now, successAt = :now, retryAt = 0, failures = 0, error = NULL WHERE id = :id")
    fun checked(id: String, etag: String?, modified: String?, now: Long): Int

    @Query("UPDATE webcal_sources SET checkedAt = :now, retryAt = :retryAt, failures = :failures, error = :error WHERE id = :id")
    fun failed(id: String, now: Long, retryAt: Long, failures: Int, error: String): Int

    @Query("UPDATE webcal_sources SET name = :name, color = :color, visible = :visible, automatic = :automatic, minutes = :minutes WHERE id = :id")
    fun configure(id: String, name: String, color: Int, visible: Boolean, automatic: Boolean, minutes: Int): Int

    @Query("DELETE FROM webcal_sources WHERE id = :id")
    fun delete(id: String): Int
}

@Database(entities = [StoredWebcal::class], version = 1, exportSchema = false)
internal abstract class WebcalDatabase : RoomDatabase() {
    abstract fun subscriptions(): WebcalDao

    companion object {
        fun open(context: Context, name: String = WEBCAL_DB): WebcalDatabase =
            Room.databaseBuilder(context.applicationContext, WebcalDatabase::class.java, name).build()
    }
}

internal fun webcalCipher() = TokenCipher {
    val alias = "DormPanel.Calendar.Webcal.v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(false).build())
        generateKey()
    }
}
