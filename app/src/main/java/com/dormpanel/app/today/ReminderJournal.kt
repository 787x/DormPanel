package com.dormpanel.app.today

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.time.LocalDate

private inline fun <reified T> JSONArray.field(index: Int): T {
    val value = get(index)
    require(value is T) { "Invalid reminder field $index" }
    return value
}

private fun JSONArray.longField(index: Int): Long = when (val value = get(index)) {
    is Int -> value.toLong()
    is Long -> value
    else -> error("Invalid reminder integer $index")
}

private fun JSONArray.optionalString(index: Int) =
    if (get(index) === JSONObject.NULL) null else field<String>(index)

internal data class ReminderEvent(
    val id: String,
    val kind: ReminderKind,
    val title: String,
    val detail: String,
    val day: LocalDate,
    val start: Instant,
    val trigger: Instant,
    val fired: Instant,
    val allDay: Boolean,
    val target: String?,
    val itemId: String?,
    val dataset: String?,
    val read: Boolean = false,
    val visual: Boolean = false,
    val audio: String = "",
    val notification: Boolean = false,
) {
    fun timing(zone: java.time.ZoneId): String {
        val time = start.atZone(zone).toLocalTime().withSecond(0).withNano(0)
        val early = trigger < start && !allDay
        return when (kind) {
            ReminderKind.COURSE, ReminderKind.CALENDAR -> when {
                allDay -> "$day · 全天"
                early -> "$day $time 开始"
                else -> "$day $time"
            }
            ReminderKind.EXAM -> if (allDay) "$day · 考试日" else "$day $time 开考"
            else -> if (allDay) "$day 截止" else "$day $time 截止"
        }
    }

    fun encode() = JSONArray().put(id).put(kind.name).put(title).put(detail).put(day.toString())
        .put(start.toEpochMilli()).put(trigger.toEpochMilli()).put(fired.toEpochMilli()).put(allDay)
        .put(target ?: JSONObject.NULL).put(itemId ?: JSONObject.NULL).put(dataset ?: JSONObject.NULL)
        .put(read).put(visual).put(audio).put(notification)

    companion object {
        fun decode(row: JSONArray): ReminderEvent {
            require(row.length() == 16)
            return ReminderEvent(
                row.field(0), ReminderKind.valueOf(row.field(1)), row.field(2), row.field(3),
                LocalDate.parse(row.field<String>(4)), Instant.ofEpochMilli(row.longField(5)),
                Instant.ofEpochMilli(row.longField(6)), Instant.ofEpochMilli(row.longField(7)), row.field(8),
                row.optionalString(9), row.optionalString(10), row.optionalString(11), row.field(12),
                row.field(13), row.field(14), row.field(15),
            )
        }
    }
}

/** One durable transaction for new receipts and their display records. Main-thread owned. */
internal class ReminderJournal(private val file: AtomicFile, private val legacy: () -> Map<String, Long>) {
    class ReadFailure(cause: Exception) : Exception(cause)

    private data class Entry(val id: String, val sequence: Long, val event: ReminderEvent? = null)
    private var snapshot: List<Entry>? = null
    private var knownJournal = false
    var checkedAt: Long = 0
        private set
    val hasReadableSnapshot get() = snapshot != null

    private fun entries(): List<Entry> {
        snapshot?.let { return it }
        return try {
            load().also { snapshot = it; checkedAt = System.currentTimeMillis() }
        } catch (error: Exception) {
            checkedAt = System.currentTimeMillis()
            throw ReadFailure(error)
        }
    }

    private fun load(): List<Entry> {
        val base = file.baseFile
        val backup = File(base.path + ".bak")
        val staging = File(base.path + ".new")
        if (base.exists() || backup.exists() || staging.exists()) knownJournal = true
        // AtomicFile can restore its rollback backup. A lone staging file proves neither commit nor absence.
        check(base.exists() || backup.exists() || !staging.exists())
        // Validate the rollback source before AtomicFile can replace the primary with it.
        if (backup.exists()) decode(backup.readBytes())
        else if (staging.exists()) decode(base.readBytes())
        return try {
            val bytes = file.readFully()
            knownJournal = true
            decode(bytes)
        } catch (missing: FileNotFoundException) {
            // A directory must be enumerable before a missing file can be treated as an initial install.
            val siblings = base.parentFile?.list() ?: throw missing
            if (knownJournal || siblings.any { it == base.name || it == backup.name || it == staging.name }) throw missing
            legacy().entries.sortedBy { it.value }.map { Entry(it.key, it.value) }
        }
    }

    private fun decode(bytes: ByteArray): List<Entry> {
        val json = JSONTokener(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
        val rows = json.nextValue() as? JSONArray ?: error("Invalid reminder journal")
        require(json.nextClean() == '\u0000' && rows.length() <= MAX_RECEIPTS)
        val ids = hashSetOf<String>()
        var previous = 0L
        return List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            require(row.length() == 3)
            val id = row.field<String>(0)
            val sequence = row.longField(1)
            val event = if (row.get(2) === JSONObject.NULL) null else ReminderEvent.decode(row.field(2))
            require(id.isNotBlank() && ids.add(id) && sequence >= previous && sequence < Long.MAX_VALUE &&
                (event == null || event.id == id))
            previous = sequence
            Entry(id, sequence, event)
        }
    }

    fun verify(writable: Boolean = false) {
        snapshot = null
        val rows = entries()
        if (writable) save(rows)
    }

    private fun save(next: List<Entry>) {
        val rows = JSONArray()
        for (entry in next) rows.put(JSONArray().put(entry.id).put(entry.sequence)
            .put(entry.event?.encode() ?: JSONObject.NULL))
        val bytes = rows.toString().toByteArray(Charsets.UTF_8)
        snapshot = null
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        file.finishWrite(stream)
        // AtomicFile logs rename failures. Verify the committed generation before changing memory.
        check(file.readFully().contentEquals(bytes)) { "提醒记录未成功提交" }
        knownJournal = true
        snapshot = next
        checkedAt = System.currentTimeMillis()
    }

    fun delivered(id: String, oldId: String?): Boolean {
        val rows = entries()
        if (rows.any { it.id == id }) return true
        val old = rows.firstOrNull { it.id == oldId } ?: return false
        // Only the first eligible sibling claims a PR118 legacy receipt.
        save(rows.map { if (it === old) it.copy(id = id) else it })
        return true
    }

    fun append(events: List<ReminderEvent>): List<ReminderEvent> {
        val rows = entries()
        val seen = rows.mapTo(hashSetOf()) { it.id }
        val fresh = events.filter { seen.add(it.id) }
        if (fresh.isEmpty()) return fresh
        val sequence = rows.lastOrNull()?.sequence ?: 0L
        val next = (rows + fresh.mapIndexed { index, event -> Entry(event.id, sequence + index + 1, event) })
            .takeLast(MAX_RECEIPTS)
        val retained = next.asReversed().asSequence().filter { it.event != null }.take(MAX_RECORDS)
            .map { it.id }.toSet()
        save(next.map { if (it.id in retained) it else it.copy(event = null) })
        return fresh
    }

    fun records() = entries().asReversed().mapNotNull { it.event }

    fun update(ids: Set<String>, change: (ReminderEvent) -> ReminderEvent?): Boolean {
        val rows = entries()
        val next = rows.map { entry ->
            if (entry.id in ids && entry.event != null) entry.copy(event = change(entry.event)) else entry
        }
        if (next == rows) return false
        save(next)
        return true
    }

    companion object {
        private const val MAX_RECEIPTS = 2048
        const val MAX_RECORDS = 100
    }
}

internal fun reminderCalendarTarget(identity: com.dormpanel.app.schedule.CalendarIdentity) =
    JSONArray(listOf(identity.type.name, identity.sourceId, identity.uid, identity.recurrenceId)).toString()
