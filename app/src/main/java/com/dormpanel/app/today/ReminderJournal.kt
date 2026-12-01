package com.dormpanel.app.today

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.time.LocalDate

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
        fun decode(row: JSONArray) = ReminderEvent(
            row.getString(0), ReminderKind.valueOf(row.getString(1)), row.getString(2), row.getString(3),
            LocalDate.parse(row.getString(4)), Instant.ofEpochMilli(row.getLong(5)),
            Instant.ofEpochMilli(row.getLong(6)), Instant.ofEpochMilli(row.getLong(7)), row.getBoolean(8),
            if (row.isNull(9)) null else row.getString(9), if (row.isNull(10)) null else row.getString(10),
            if (row.isNull(11)) null else row.getString(11), row.getBoolean(12), row.getBoolean(13),
            row.getString(14), row.getBoolean(15),
        )
    }
}

/** One durable transaction for new receipts and their display records. Main-thread owned. */
internal class ReminderJournal(private val file: AtomicFile, private val legacy: () -> Map<String, Long>) {
    private data class Entry(val id: String, val sequence: Long, val event: ReminderEvent? = null)
    private var snapshot: List<Entry>? = null

    private fun entries(): List<Entry> {
        snapshot?.let { return it }
        val data = try {
            val rows = JSONArray(file.readFully().toString(Charsets.UTF_8))
            List(rows.length()) { index ->
                val row = rows.getJSONArray(index)
                Entry(row.getString(0), row.getLong(1), row.optJSONArray(2)?.let(ReminderEvent::decode))
            }
        } catch (missing: FileNotFoundException) {
            if (File(file.baseFile.path + ".bak").exists() || file.baseFile.exists()) throw missing
            legacy().entries.sortedBy { it.value }.map { Entry(it.key, it.value) }
        }
        snapshot = data
        return data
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
        snapshot = next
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

    fun update(ids: Set<String>, change: (ReminderEvent) -> ReminderEvent?) {
        val rows = entries()
        val next = rows.map { entry ->
            if (entry.id in ids && entry.event != null) entry.copy(event = change(entry.event)) else entry
        }
        if (next != rows) save(next)
    }

    companion object {
        private const val MAX_RECEIPTS = 2048
        const val MAX_RECORDS = 100
    }
}

internal fun reminderCalendarTarget(identity: com.dormpanel.app.schedule.CalendarIdentity) =
    JSONArray(listOf(identity.type.name, identity.sourceId, identity.uid, identity.recurrenceId)).toString()
