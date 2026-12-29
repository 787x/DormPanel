package com.dormpanel.app.schedule

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * ScheduleState 与 sync-server REST JSON 之间的双向无损转换器。
 * 保持八集合及 DPV3/4 sharedRecords 字节级一致。
 */
object ServerStateJson {
    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key)

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (!has(key) || isNull(key)) null else getInt(key)

    private fun List<Byte>.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.fromHex(): List<Byte> {
        require(length % 2 == 0) { "无效的 hex payload" }
        return List(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun encode(state: ScheduleState): JSONObject {
        val root = JSONObject()
        root.put("events", JSONArray().apply {
            state.events.forEach { e ->
                put(JSONObject()
                    .put("id", e.id)
                    .put("title", e.title)
                    .put("start", e.start)
                    .put("end", e.end)
                    .put("note", e.note))
            }
        })
        root.put("entries", JSONArray().apply {
            state.entries.forEach { e ->
                put(JSONObject()
                    .put("id", e.id)
                    .put("title", e.title)
                    .put("day", e.day)
                    .put("startMinute", e.startMinute)
                    .put("endMinute", e.endMinute)
                    .put("location", e.location))
            }
        })
        root.put("sources", JSONArray().apply {
            state.sources.forEach { s ->
                put(JSONObject()
                    .put("id", s.id)
                    .put("displayName", s.displayName)
                    .put("filename", s.filename)
                    .put("kind", s.kind)
                    .put("locator", s.locator ?: JSONObject.NULL)
                    .put("calendarName", s.calendarName ?: JSONObject.NULL)
                    .put("sha256", s.sha256)
                    .put("importedAt", s.importedAt)
                    .put("timezones", s.timezones)
                    .put("occurrenceCount", s.occurrenceCount)
                    .put("firstStart", s.firstStart)
                    .put("lastEnd", s.lastEnd)
                    .put("termKey", s.termKey ?: JSONObject.NULL))
            }
        })
        root.put("imported", JSONArray().apply {
            state.imported.forEach { o ->
                put(JSONObject()
                    .put("id", o.id)
                    .put("sourceId", o.sourceId)
                    .put("seriesId", o.seriesId)
                    .put("uid", o.uid ?: JSONObject.NULL)
                    .put("originalStart", o.originalStart)
                    .put("title", o.title)
                    .put("start", o.start)
                    .put("end", o.end)
                    .put("timezone", o.timezone)
                    .put("location", o.location)
                    .put("description", o.description)
                    .put("periodLabel", o.periodLabel ?: JSONObject.NULL))
            }
        })
        root.put("dayAdjustments", JSONArray().apply {
            state.dayAdjustments.forEach { d ->
                put(JSONObject()
                    .put("date", d.date)
                    .put("mode", d.mode)
                    .put("weekday", d.weekday ?: JSONObject.NULL)
                    .put("label", d.label))
            }
        })
        root.put("classOverrides", JSONArray().apply {
            state.classOverrides.forEach { ov ->
                put(JSONObject()
                    .put("key", ov.key)
                    .put("sourceId", ov.sourceId ?: JSONObject.NULL)
                    .put("seriesId", ov.seriesId)
                    .put("anchorDate", ov.anchorDate ?: JSONObject.NULL)
                    .put("title", ov.title ?: JSONObject.NULL)
                    .put("weekday", ov.weekday ?: JSONObject.NULL)
                    .put("date", ov.date ?: JSONObject.NULL)
                    .put("periodStart", ov.periodStart ?: JSONObject.NULL)
                    .put("periodEnd", ov.periodEnd ?: JSONObject.NULL)
                    .put("timingMode", ov.timingMode ?: JSONObject.NULL)
                    .put("startMinute", ov.startMinute ?: JSONObject.NULL)
                    .put("endMinute", ov.endMinute ?: JSONObject.NULL)
                    .put("location", ov.location ?: JSONObject.NULL)
                    .put("teacher", ov.teacher ?: JSONObject.NULL)
                    .put("note", ov.note ?: JSONObject.NULL))
            }
        })
        root.put("profiles", JSONArray().apply {
            state.profiles.values.sortedBy { it.termKey }.forEach { p ->
                put(JSONObject()
                    .put("termKey", p.termKey)
                    .put("timezone", p.timezone)
                    .put("week1Monday", p.week1Monday.toString())
                    .put("phases", JSONArray().apply {
                        p.phases.forEach { ph ->
                            put(JSONObject()
                                .put("effectiveFrom", ph.effectiveFrom.toString())
                                .put("periods", JSONArray().apply {
                                    ph.periods.forEach { per ->
                                        put(JSONObject()
                                            .put("periodNumber", per.periodNumber)
                                            .put("start", per.start.toString())
                                            .put("end", per.end.toString()))
                                    }
                                }))
                        }
                    }))
            }
        })
        root.put("customProfileKeys", JSONArray().apply {
            state.customProfileKeys.sorted().forEach { put(it) }
        })
        root.put("sharedRecords", JSONArray().apply {
            (state.sharedRecords ?: emptyList()).forEach { r ->
                put(JSONObject()
                    .put("typeId", r.typeId)
                    .put("recordId", r.recordId)
                    .put("schemaVersion", r.schemaVersion)
                    .put("required", r.required)
                    .put("dependencies", JSONArray().apply { r.dependencies.forEach { put(it) } })
                    .put("payload", r.payload.toHex()))
            }
        })
        return root
    }

    fun encodeSharedRecords(records: List<SharedRecord>): String = JSONArray().apply {
        records.forEach { r ->
            put(
                JSONObject()
                    .put("typeId", r.typeId)
                    .put("recordId", r.recordId)
                    .put("schemaVersion", r.schemaVersion)
                    .put("required", r.required)
                    .put("dependencies", JSONArray(r.dependencies))
                    .put("payload", r.payload.toHex()),
            )
        }
    }.toString()

    fun decodeSharedRecords(raw: String): List<SharedRecord> {
        val arr = JSONArray(raw)
        val out = mutableListOf<SharedRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val deps = mutableListOf<String>()
            o.optJSONArray("dependencies")?.let { da ->
                for (d in 0 until da.length()) deps += da.getString(d)
            }
            out += SharedRecord(
                typeId = o.getString("typeId"),
                recordId = o.getString("recordId"),
                schemaVersion = o.getInt("schemaVersion"),
                required = o.optBoolean("required", false),
                dependencies = deps,
                payload = o.getString("payload").fromHex(),
            )
        }
        return out
    }

    fun decode(root: JSONObject): ScheduleState {
        val events = mutableListOf<CalendarEvent>()
        root.optJSONArray("events")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                events += CalendarEvent(
                    id = o.getString("id"),
                    title = o.getString("title"),
                    start = o.getLong("start"),
                    end = o.getLong("end"),
                    note = o.optString("note", ""),
                )
            }
        }
        val entries = mutableListOf<TimetableEntry>()
        root.optJSONArray("entries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                entries += TimetableEntry(
                    id = o.getString("id"),
                    title = o.getString("title"),
                    day = o.getInt("day"),
                    startMinute = o.getInt("startMinute"),
                    endMinute = o.getInt("endMinute"),
                    location = o.optString("location", ""),
                )
            }
        }
        val sources = mutableListOf<ImportSource>()
        root.optJSONArray("sources")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                sources += ImportSource(
                    id = o.getString("id"),
                    displayName = o.getString("displayName"),
                    filename = o.getString("filename"),
                    kind = o.getString("kind"),
                    locator = o.optNullableString("locator"),
                    calendarName = o.optNullableString("calendarName"),
                    sha256 = o.getString("sha256"),
                    importedAt = o.getLong("importedAt"),
                    timezones = o.optString("timezones", ""),
                    occurrenceCount = o.getInt("occurrenceCount"),
                    firstStart = o.getLong("firstStart"),
                    lastEnd = o.getLong("lastEnd"),
                    termKey = o.optNullableString("termKey"),
                )
            }
        }
        val imported = mutableListOf<ImportedClassOccurrence>()
        root.optJSONArray("imported")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                imported += ImportedClassOccurrence(
                    id = o.getString("id"),
                    sourceId = o.getString("sourceId"),
                    seriesId = o.getString("seriesId"),
                    uid = o.optNullableString("uid"),
                    originalStart = o.getLong("originalStart"),
                    title = o.getString("title"),
                    start = o.getLong("start"),
                    end = o.getLong("end"),
                    timezone = o.getString("timezone"),
                    location = o.optString("location", ""),
                    description = o.optString("description", ""),
                    periodLabel = o.optNullableString("periodLabel"),
                )
            }
        }
        val dayAdjustments = mutableListOf<DayAdjustment>()
        root.optJSONArray("dayAdjustments")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                dayAdjustments += DayAdjustment(
                    date = o.getString("date"),
                    mode = o.getString("mode"),
                    weekday = o.optNullableInt("weekday"),
                    label = o.optString("label", ""),
                )
            }
        }
        val classOverrides = mutableListOf<ClassOverride>()
        root.optJSONArray("classOverrides")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                classOverrides += ClassOverride(
                    key = o.getString("key"),
                    sourceId = o.optNullableString("sourceId"),
                    seriesId = o.getString("seriesId"),
                    anchorDate = o.optNullableString("anchorDate"),
                    title = o.optNullableString("title"),
                    weekday = o.optNullableInt("weekday"),
                    date = o.optNullableString("date"),
                    periodStart = o.optNullableInt("periodStart"),
                    periodEnd = o.optNullableInt("periodEnd"),
                    timingMode = o.optNullableString("timingMode"),
                    startMinute = o.optNullableInt("startMinute"),
                    endMinute = o.optNullableInt("endMinute"),
                    location = o.optNullableString("location"),
                    teacher = o.optNullableString("teacher"),
                    note = o.optNullableString("note"),
                )
            }
        }
        val profiles = linkedMapOf<String, TermScheduleProfile>()
        root.optJSONArray("profiles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val phases = mutableListOf<SchedulePhase>()
                val phArr = o.getJSONArray("phases")
                for (j in 0 until phArr.length()) {
                    val ph = phArr.getJSONObject(j)
                    val periods = mutableListOf<PeriodTime>()
                    val pArr = ph.getJSONArray("periods")
                    for (k in 0 until pArr.length()) {
                        val per = pArr.getJSONObject(k)
                        periods += PeriodTime(
                            periodNumber = per.getInt("periodNumber"),
                            start = LocalTime.parse(per.getString("start")),
                            end = LocalTime.parse(per.getString("end")),
                        )
                    }
                    phases += SchedulePhase(LocalDate.parse(ph.getString("effectiveFrom")), periods)
                }
                val profile = TermScheduleProfile(
                    termKey = o.getString("termKey"),
                    timezone = ZoneId.of(o.getString("timezone")).id,
                    week1Monday = LocalDate.parse(o.getString("week1Monday")),
                    phases = phases,
                )
                profiles[profile.termKey] = profile
            }
        }
        val customKeys = linkedSetOf<String>()
        root.optJSONArray("customProfileKeys")?.let { arr ->
            for (i in 0 until arr.length()) customKeys += arr.getString(i)
        }
        val shared = mutableListOf<SharedRecord>()
        root.optJSONArray("sharedRecords")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val deps = mutableListOf<String>()
                o.optJSONArray("dependencies")?.let { da ->
                    for (d in 0 until da.length()) deps += da.getString(d)
                }
                shared += SharedRecord(
                    typeId = o.getString("typeId"),
                    recordId = o.getString("recordId"),
                    schemaVersion = o.getInt("schemaVersion"),
                    required = o.optBoolean("required", false),
                    dependencies = deps,
                    payload = o.getString("payload").fromHex(),
                )
            }
        }
        return ScheduleState(
            events = events,
            entries = entries,
            sources = sources,
            imported = imported,
            dayAdjustments = dayAdjustments,
            classOverrides = classOverrides,
            profiles = profiles,
            customProfileKeys = customKeys,
            sharedRecords = shared,
        )
    }
}
