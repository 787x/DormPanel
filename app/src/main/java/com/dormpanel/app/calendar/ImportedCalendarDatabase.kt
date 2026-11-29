package com.dormpanel.app.calendar

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import java.util.UUID

internal const val DEFAULT_ICS_COLOR = 0xff277bb5.toInt()

@Entity(tableName = "ics_sources", indices = [Index(value = ["fingerprint"], unique = true)])
internal data class StoredCalendar(
    @PrimaryKey val id: String,
    val name: String,
    val color: Int,
    val visible: Boolean,
    val filename: String,
    val fingerprint: String,
    val importedAt: Long,
    val formatVersion: Int,
    val payload: ByteArray,
)

internal data class CalendarSourceInfo(
    val id: String,
    val name: String,
    val color: Int,
    val visible: Boolean,
    val filename: String,
    val fingerprint: String,
    val importedAt: Long,
    val summary: CalendarFileSummary?,
    val webcal: WebcalInfo? = null,
)

@Dao
internal abstract class ImportedCalendarDao {
    @Query("SELECT * FROM ics_sources ORDER BY importedAt, id")
    abstract fun sources(): List<StoredCalendar>

    @Query("SELECT * FROM ics_sources WHERE id = :id")
    abstract fun source(id: String): StoredCalendar?

    @Query("SELECT id FROM ics_sources WHERE fingerprint = :fingerprint LIMIT 1")
    abstract fun matching(fingerprint: String): String?

    @Query("SELECT COUNT(*) FROM ics_sources")
    abstract fun count(): Int

    @Insert
    abstract fun insert(source: StoredCalendar)

    @Update
    abstract fun update(source: StoredCalendar): Int

    @Query("UPDATE ics_sources SET name = :name, color = :color, visible = :visible WHERE id = :id")
    abstract fun configure(id: String, name: String, color: Int, visible: Boolean): Int

    @Query("DELETE FROM ics_sources WHERE id = :id")
    abstract fun delete(id: String): Int

    internal open fun requireCurrent(expected: CalendarSourceInfo): StoredCalendar =
        source(expected.id)?.takeIf {
            it.fingerprint == expected.fingerprint && it.name == expected.name && it.color == expected.color &&
                it.visible == expected.visible && it.filename == expected.filename && it.importedAt == expected.importedAt
        } ?: error("此 ICS 来源已变化，请读取设备状态并重新核对。")

    @Transaction
    open fun configureReviewed(expected: CalendarSourceInfo, name: String, color: Int, visible: Boolean): Int {
        requireCurrent(expected)
        return configure(expected.id, name, color, visible)
    }

    @Transaction
    open fun deleteReviewed(expected: CalendarSourceInfo): Int {
        requireCurrent(expected)
        return delete(expected.id)
    }

    internal fun checkImport(file: CalendarFile, target: CalendarSourceInfo?): Boolean {
        target?.let(::requireCurrent)
        return canImport(file, target?.id)
    }

    private fun canImport(file: CalendarFile, targetId: String?): Boolean {
        val match = matching(file.fingerprint)
        if (match != null) {
            require(targetId == null || match == targetId) { "相同文件已属于另一来源，请在来源管理中查看。" }
            return false
        }
        if (targetId == null) require(count() < 16) { "最多保存 16 个 ICS 来源。" }
        return true
    }

    @Transaction
    open fun save(file: CalendarFile, filename: String, target: CalendarSourceInfo?, now: Long, reviewed: Boolean = false): Boolean {
        val old = target?.let {
            if (reviewed) requireCurrent(it)
            else source(it.id)?.takeIf { row -> row.fingerprint == it.fingerprint }
                ?: error("此来源已变化，请重新预览。")
        }
        if (!canImport(file, old?.id)) return false
        val row = StoredCalendar(
            old?.id ?: UUID.randomUUID().toString(),
            old?.name ?: (file.calendar.name ?: filename.removeSuffix(".ics")).take(120).ifBlank { "导入日历" },
            old?.color ?: DEFAULT_ICS_COLOR, old?.visible ?: true, filename,
            file.fingerprint, now, 1, file.bytes
        )
        if (old == null) insert(row) else check(update(row) == 1)
        return true
    }
}

@Database(entities = [StoredCalendar::class], version = 1, exportSchema = false)
internal abstract class ImportedCalendarDatabase : RoomDatabase() {
    abstract fun calendars(): ImportedCalendarDao

    companion object {
        fun open(context: Context, name: String = "x08e-calendar-ics.db") =
            Room.databaseBuilder(context.applicationContext, ImportedCalendarDatabase::class.java, name).build()
    }
}
