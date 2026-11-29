package com.dormpanel.app.calendar

import com.dormpanel.app.icloud.CloudEvent
import com.dormpanel.app.icloud.ExpansionBudget
import com.dormpanel.app.icloud.PreparedCalendar
import com.dormpanel.app.icloud.MAX_INSTANCES
import com.dormpanel.app.icloud.OriginalCalendarIdentity
import com.dormpanel.app.icloud.exchangeUidPattern
import com.dormpanel.app.icloud.runImmediateExpansion
import com.dormpanel.app.schedule.CalendarEvent
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.Base64

internal const val MAX_ICS_BYTES = 256 * 1024
internal const val MAX_EXPORT_DAYS = 366L

internal data class CalendarFile(val bytes: ByteArray, val fingerprint: String, val calendar: PreparedCalendar) {
    fun events(from: LocalDate, through: LocalDate, zone: ZoneId, budget: ExpansionBudget = ExpansionBudget()): List<CloudEvent> =
        runImmediateExpansion { projectEvents(from, through, zone, budget) }

    suspend fun projectEvents(from: LocalDate, through: LocalDate, zone: ZoneId, budget: ExpansionBudget): List<CloudEvent> {
        checkRange(from, through)
        return calendar.events(from, through, zone, budget)
    }

    companion object {
        fun read(bytes: ByteArray, zone: ZoneId): CalendarFile {
            require(bytes.size in 1..MAX_ICS_BYTES) { "ICS 文件须介于 1 字节和 256 KiB 之间。" }
            val text = try {
                // Unfold at byte level so a producer's split UTF-8 code point still decodes correctly.
                val unfolded = ByteArray(bytes.size)
                var count = 0
                var offset = 0
                while (offset < bytes.size) {
                    val lineBreak = when {
                        bytes[offset] == 13.toByte() && bytes.getOrNull(offset + 1) == 10.toByte() -> 2
                        bytes[offset] == 10.toByte() -> 1
                        else -> 0
                    }
                    val next = bytes.getOrNull(offset + lineBreak)
                    if (lineBreak > 0 && (next == 32.toByte() || next == 9.toByte())) offset += lineBreak + 1
                    else unfolded[count++] = bytes[offset++]
                }
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(unfolded, 0, count)).toString()
            } catch (e: java.nio.charset.CharacterCodingException) {
                throw IllegalArgumentException("ICS 文件须使用 UTF-8。", e)
            }
            require(text.none { it < ' ' && it !in "\t\r\n" || it == '\u007f' }) { "ICS 文件包含无效控制字符。" }
            return CalendarFile(bytes, bytes.sha256(), PreparedCalendar.parse(text, zone))
        }

        fun read(stream: InputStream, zone: ZoneId): CalendarFile {
            val buffer = ByteArray(MAX_ICS_BYTES + 1)
            var size = 0
            while (size < buffer.size) {
                val count = stream.read(buffer, size, buffer.size - size)
                if (count < 0) break
                size += count
            }
            return read(buffer.copyOf(size), zone)
        }
    }
}

internal fun checkRange(from: LocalDate, through: LocalDate) {
    require(from.year in 1..9999 && through.year in 1..9999 &&
        ChronoUnit.DAYS.between(from, through) in 0 until MAX_EXPORT_DAYS) { "日期范围最多为 366 天，结束日期不得早于开始日期。" }
}

internal fun ByteArray.sha256(): String {
    val hex = "0123456789abcdef"
    val digest = MessageDigest.getInstance("SHA-256").digest(this)
    return buildString(digest.size * 2) {
        digest.forEach {
            val byte = it.toInt() and 255
            append(hex[byte ushr 4])
            append(hex[byte and 15])
        }
    }
}

internal data class ExportEvent(val sourceId: String, val item: CloudEvent) {
    companion object {
        fun from(sourceId: String, item: CloudEvent) = ExportEvent(sourceId, item)
        fun local(event: CalendarEvent) = ExportEvent("local", CloudEvent(
            event.id, null, event.title, "", event.note, event.start, event.end
        ))
    }
}

internal data class PreparedExport(val bytes: ByteArray, val count: Int)

internal object CalendarExport {
    private val utc = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)
    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val date = DateTimeFormatter.BASIC_ISO_DATE

    fun build(entries: List<ExportEvent>, now: Instant, currentLocal: List<CalendarEvent> = emptyList()): PreparedExport =
        build(entries.asSequence(), now, currentLocal)

    fun build(entries: Sequence<ExportEvent>, now: Instant, currentLocal: List<CalendarEvent> = emptyList()): PreparedExport {
        val localById by lazy { currentLocal.associateBy { it.id } }
        val variants = linkedMapOf<VariantKey, ExchangeInstance>()
        for (entry in entries) {
            val original = entry.item.originalIdentity
            val local = original?.let { localById[it.uid] }
            val instance = exchangeInstance(entry, local)
            val key = VariantKey(instance.uid, instance.original.uid, instance.original.recurrenceId, instance.fingerprint)
            val previous = variants[key]
            if (previous == null || exportPriority.compare(instance, previous) < 0) variants[key] = instance
            require(variants.size <= MAX_INSTANCES) { "导出超过 1200 个实例，请缩短日期范围或减少来源。" }
        }
        require(variants.isNotEmpty()) { "所选来源在此范围内没有日程。" }
        val indexed = linkedMapOf<String, ExchangeInstance>()
        for (group in variants.values.groupBy { it.uid }.values) {
            // Older snapshots may share an exchange UID with another revision but
            // carry no baseline from which to establish which file was edited.
            group.sortedWith(exportPriority).forEachIndexed { position, instance ->
                val chosen = if (position == 0) instance else instance.fork()
                val previous = indexed.putIfAbsent(chosen.uid, chosen)
                require(previous == null || previous.fingerprint == chosen.fingerprint &&
                    previous.exchangeUid == chosen.exchangeUid && previous.original.uid == chosen.original.uid &&
                    previous.original.recurrenceId == chosen.original.recurrenceId) { "导出包含冲突的日程身份。" }
            }
        }
        val out = java.io.ByteArrayOutputStream()
        fun line(value: String) {
            require(Charsets.UTF_8.newEncoder().canEncode(value)) { "日程文本包含无效 Unicode 字符。" }
            val bytes = value.toByteArray()
            require(bytes.size <= 16_384) { "日程文本过长，无法生成可重新导入的 ICS。" }
            var start = 0
            while (start < bytes.size) {
                var end = minOf(bytes.size, start + if (start == 0) 75 else 74)
                while (end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
                if (start > 0) out.write(32)
                out.write(bytes, start, end - start)
                out.write(13)
                out.write(10)
                require(out.size() <= MAX_ICS_BYTES) { "导出超过 256 KiB，请缩短日期范围或减少来源。" }
                start = end
            }
        }
        fun timestamp(value: Long): String {
            val time = Instant.ofEpochMilli(value)
            require(time.atOffset(ZoneOffset.UTC).year in 1..9999 && time.nano == 0) {
                "存在超出 ICS 日期范围或精度的本机日程。"
            }
            return utc.format(time)
        }
        fun dateValue(value: LocalDate): String {
            require(value.year in 1..9999) { "全天日程日期超出 ICS 范围。" }
            return date.format(value)
        }
        line("BEGIN:VCALENDAR")
        line("VERSION:2.0")
        line("PRODID:-//DormPanel//X08E Calendar//EN")
        indexed.values.sortedWith(compareBy({ it.event.start }, { it.uid })).forEach { instance ->
            val event = instance.event
            val original = instance.original
            line("BEGIN:VEVENT")
            line("UID:${instance.uid}")
            line("X-DORMPANEL-EXCHANGE-UID:${instance.exchangeUid}")
            line("X-DORMPANEL-CONTENT-SHA256:${instance.fingerprint}")
            if (instance.uid != instance.exchangeUid) line("X-DORMPANEL-FORK-UID:${instance.uid}")
            line("X-DORMPANEL-UID:${base64.encodeToString(original.uid.toByteArray())}")
            original.recurrenceId?.let {
                line("X-DORMPANEL-RECURRENCE-ID:${base64.encodeToString(it.toByteArray())}")
            }
            line("DTSTAMP:${utc.format(now)}")
            if (event.firstDay != null) {
                line("DTSTART;VALUE=DATE:${dateValue(event.firstDay)}")
                line("DTEND;VALUE=DATE:${dateValue(checkNotNull(event.endDay))}")
            } else {
                line("DTSTART:${timestamp(event.start)}")
                if (event.end != event.start) line("DTEND:${timestamp(event.end)}")
            }
            line("SUMMARY:${escape(event.title)}")
            if (event.location.isNotEmpty()) line("LOCATION:${escape(event.location)}")
            if (event.description.isNotEmpty()) line("DESCRIPTION:${escape(event.description)}")
            line("END:VEVENT")
        }
        line("END:VCALENDAR")
        return PreparedExport(out.toByteArray(), indexed.size)
    }

    fun matchesLocalCopy(event: CloudEvent, local: CalendarEvent): Boolean {
        val original = event.originalIdentity ?: return false
        if (original.forkUid != null || original.uid != local.id || original.recurrenceId != null ||
            event.recurrence != null || !sameLocalContent(event, local)
        ) return false
        val uid = qualifiedUid("local", local.id, null)
        if (event.uid == uid) return original.exchangeUid == null || original.exchangeUid == uid
        return original.exchangeUid == uid && original.contentFingerprint == null &&
            event.uid == legacySnapshotUid(uid, original, event)
    }

    private data class VariantKey(val uid: String, val originalUid: String, val recurrenceId: String?, val fingerprint: String)

    private data class ExchangeInstance(
        val uid: String, val exchangeUid: String, val original: OriginalCalendarIdentity,
        val event: CloudEvent, val fingerprint: String, val sourceId: String, val owner: Boolean,
    ) {
        fun fork() = copy(uid = hashedUid(listOf("dormpanel-exchange-fork-v1", exchangeUid, uid, sourceId)))
    }

    private val exportPriority = compareByDescending<ExchangeInstance> { it.owner }
        .thenBy { it.sourceId }.thenBy { it.event.uid }

    private fun exchangeInstance(entry: ExportEvent, local: CalendarEvent?): ExchangeInstance {
        val event = entry.item
        val inherited = event.originalIdentity?.takeIf {
            entry.sourceId != "local" && event.recurrence == null && exchangeUidPattern.matches(event.uid)
        }
        val original = inherited ?: OriginalCalendarIdentity(event.uid, event.recurrence)
        val scopedUid = qualifiedUid(entry.sourceId, original.uid, original.recurrenceId)
        val exchangeUid = inherited?.let { it.exchangeUid ?: event.uid } ?: scopedUid
        val owner = scopedUid == exchangeUid
        val currentFingerprint = fingerprint(event)
        val instance = ExchangeInstance(inherited?.forkUid ?: exchangeUid, exchangeUid, original, event,
            currentFingerprint, entry.sourceId, owner)
        if (inherited == null || inherited.forkUid != null || owner) return instance
        if (local != null && matchesLocalCopy(event, local)) return instance
        val edited = inherited.contentFingerprint?.let { it != currentFingerprint }
            ?: (inherited.exchangeUid != null && event.uid != exchangeUid && event.uid != legacySnapshotUid(exchangeUid, original, event))
        val staleLocalCopy = local != null && original.recurrenceId == null &&
            exchangeUid == qualifiedUid("local", local.id, null)
        return if (edited || staleLocalCopy) instance.fork() else instance
    }

    private fun sameLocalContent(event: CloudEvent, local: CalendarEvent) =
        event.firstDay == null && event.start == local.start && event.end == local.end &&
            event.title == normalizeText(local.title) && event.location.isEmpty() &&
            event.description == normalizeText(local.note)

    private fun contentFields(event: CloudEvent): List<String> {
        val time = if (event.firstDay == null) listOf("instant", event.start.toString(), event.end.toString())
            else listOf("date", event.firstDay.toString(), checkNotNull(event.endDay).toString())
        return time + listOf(normalizeText(event.title), normalizeText(event.location), normalizeText(event.description))
    }

    private fun fingerprint(event: CloudEvent) = hashFields(contentFields(event))

    // Read-only compatibility with the snapshot UIDs produced before the stable UID format.
    private fun legacySnapshotUid(exchangeUid: String, original: OriginalCalendarIdentity, event: CloudEvent) =
        hashedUid(listOf("dormpanel-exchange-instance-v1", exchangeUid, original.uid, original.recurrenceId.orEmpty()) +
            contentFields(event))

    private fun qualifiedUid(sourceId: String, uid: String, recurrence: String?) =
        hashedUid(listOf(sourceId, uid, recurrence.orEmpty()))

    private fun hashedUid(fields: List<String>) = hashFields(fields) + "@calendar.dormpanel"

    private fun hashFields(fields: List<String>) =
        fields.joinToString("") { "${it.length}:$it" }.toByteArray().sha256()

    private fun normalizeText(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')

    private fun escape(text: String): String {
        require(text.none { it < ' ' && it !in "\r\n\t" || it == '\u007f' }) { "日程文本包含无效控制字符。" }
        return text.replace("\\", "\\\\").replace("\r\n", "\\n").replace("\r", "\\n")
            .replace("\n", "\\n").replace(",", "\\,").replace(";", "\\;")
    }
}
