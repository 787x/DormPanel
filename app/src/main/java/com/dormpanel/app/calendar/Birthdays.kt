package com.dormpanel.app.calendar

import android.content.Context
import android.content.SharedPreferences
import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import org.json.JSONObject

internal enum class BirthdayCalendar { GREGORIAN, LUNAR }

internal data class Birthday(
    val id: String, val name: String, val calendar: BirthdayCalendar, val month: Int, val day: Int,
    val leapMonth: Boolean = false, val birthYear: Int? = null, val notes: String = "",
) {
    init {
        require(name.isNotBlank() && month in 1..12 && day >= 1) { "请填写有效的姓名、月份和日期。" }
        require((name + notes).none { it < ' ' && it !in "\n\r\t" || it == '\u007f' }) { "文字包含无效字符。" }
        when (calendar) {
            BirthdayCalendar.GREGORIAN -> {
                require(!leapMonth && day <= Month.of(month).maxLength()) { "公历日期无效。" }
                require(birthYear == null || birthYear in 1..9999 &&
                    day <= YearMonth.of(birthYear, month).lengthOfMonth()) { "该出生年份没有这个日期。" }
            }
            BirthdayCalendar.LUNAR -> {
                require(day <= 30) { "农历日期须为初一至三十。" }
                require(birthYear == null || birthYear in ChineseLunarDates.birthYears &&
                    ChineseLunarDates.toGregorian(LunarDate(birthYear, month, day, leapMonth)) != null) {
                    "请填写对应公历 1901–2100 年的有效农历出生日期，或留空。"
                }
            }
        }
    }

    val dateLabel get() = if (calendar == BirthdayCalendar.GREGORIAN) "公历 ${month}月${day}日"
        else LunarDate(0, month, day, leapMonth).let { "农历 ${it.monthLabel}${it.dayLabel}" }

    fun occurrences(first: LocalDate, last: LocalDate): Sequence<BirthdayOccurrence> {
        // A lunar year can extend into January or February of the following civil year.
        val firstYear = if (calendar == BirthdayCalendar.LUNAR) first.year - 1 else first.year
        return (maxOf(firstYear, birthYear ?: firstYear)..last.year).asSequence().mapNotNull { year ->
            val date = if (calendar == BirthdayCalendar.GREGORIAN) YearMonth.of(year, month).let {
                it.atDay(minOf(day, it.lengthOfMonth()))
            } else ChineseLunarDates.observedBirthday(LunarDate(year, month, day, leapMonth))
            date?.takeIf { it in first..last }?.let { BirthdayOccurrence(this, it, year) }
        }
    }
}

internal data class BirthdayOccurrence(val birthday: Birthday, val date: LocalDate, val anniversaryYear: Int) {
    val age get() = birthday.birthYear?.let { anniversaryYear - it }
    val title get() = "${birthday.name}的生日"
    val note get() = listOfNotNull(age?.let { "${it}岁" }, birthday.notes.takeIf { it.isNotBlank() }).joinToString(" · ")
    val uid get() = "${birthday.id}-$anniversaryYear"
}

internal fun birthdayWindow(records: List<Birthday>, first: LocalDate, last: LocalDate) =
    records.asSequence().flatMap { it.occurrences(first, last) }

internal data class BirthdayLoad(val records: List<Birthday>, val invalidCount: Int) {
    val warning get() = if (invalidCount > 0) "有 ${invalidCount} 条生日无法读取，原始记录已保留。" else null
}

internal class BirthdayStore(context: Context) {
    private val prefs = context.getSharedPreferences("x08e_birthdays_v1", Context.MODE_PRIVATE)

    private var previous: Map<String, *>? = null
    private var loaded = BirthdayLoad(emptyList(), 0)

    fun load(): BirthdayLoad {
        val snapshot = prefs.all
        if (snapshot == previous) return loaded
        val valid = snapshot.mapNotNull { (id, raw) ->
            (raw as? String)?.let { readBirthday(id, it) }
        }.sortedWith(compareBy({ it.name }, { it.id }))
        loaded = BirthdayLoad(valid, snapshot.size - valid.size)
        previous = snapshot
        return loaded
    }

    fun save(record: Birthday): Boolean = write(record.id, JSONObject().apply {
        put("name", record.name)
        put("calendar", record.calendar.name)
        put("month", record.month)
        put("day", record.day)
        put("leapMonth", record.leapMonth)
        put("birthYear", record.birthYear)
        put("notes", record.notes)
    }.toString())

    fun contains(id: String) = prefs.contains(id)
    fun delete(id: String): Boolean = write(id, null)

    private fun write(id: String, raw: String?): Boolean {
        // Only the target record is touched, including when restoring after a storage error.
        val previous = prefs.all[id] as? String
        if (previous == null && prefs.contains(id)) return false
        if (prefs.edit().putString(id, raw).commit()) return true
        prefs.edit().putString(id, previous).apply()
        return false
    }
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.registerOnSharedPreferenceChangeListener(listener)
    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.unregisterOnSharedPreferenceChangeListener(listener)
}

// SharedPreferences stores the original bytes as supplied. Reject bad entries at the
// record boundary without rewriting them or including their values in diagnostics.
private fun readBirthday(id: String, raw: String): Birthday? {
    val fields = try {
        JsonReader(StringReader(raw)).use { reader ->
            buildMap<String, Any> {
                reader.beginObject()
                while (reader.hasNext()) {
                    val field = reader.nextName()
                    require(field !in this)
                    when (field) {
                        "name", "calendar", "notes" -> {
                            require(reader.peek() == JsonToken.STRING)
                            put(field, reader.nextString())
                        }
                        "month", "day", "birthYear" -> {
                            require(reader.peek() == JsonToken.NUMBER)
                            put(field, reader.nextString().toInt())
                        }
                        "leapMonth" -> put(field, reader.nextBoolean())
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
        }
    } catch (_: IOException) {
        return null
    } catch (_: IllegalStateException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    return try {
        Birthday(id, fields["name"] as? String ?: return null,
            BirthdayCalendar.valueOf(fields["calendar"] as? String ?: return null),
            fields["month"] as? Int ?: return null, fields["day"] as? Int ?: return null,
            fields["leapMonth"] as? Boolean ?: return null, fields["birthYear"] as? Int,
            fields["notes"] as? String ?: return null)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal class CalendarDisplaySettings(context: Context) {
    private val prefs = context.getSharedPreferences("x08e_calendar_display", Context.MODE_PRIVATE)
    enum class Option(val key: String, val label: String) {
        HOLIDAYS("chinaHolidays", "中国节假日与调休"),
        LUNAR("chineseLunar", "农历日期与传统节日"),
        BIRTHDAYS("birthdays", "生日"),
    }
    data class Display(val week: Boolean, val courses: Boolean, val options: Set<Option>)

    val week get() = prefs.getBoolean("week", false)
    val courses get() = prefs.getBoolean("courses", false)
    fun setWeek(value: Boolean) = prefs.edit().putBoolean("week", value).apply()
    fun setCourses(value: Boolean) = prefs.edit().putBoolean("courses", value).apply()
    fun display() = Display(week, courses, Option.entries.filterTo(mutableSetOf(), ::shows))
    fun save(display: Display): Boolean {
        val previous = display()
        fun write(value: Display) = prefs.edit().putBoolean("week", value.week).putBoolean("courses", value.courses)
            .also { editor -> Option.entries.forEach { editor.putBoolean(it.key, it in value.options) } }
        if (write(display).commit()) return true
        write(previous).apply()
        return false
    }

    fun shows(option: Option) = prefs.getBoolean(option.key, true)
    fun set(option: Option, show: Boolean) = prefs.edit().putBoolean(option.key, show).commit()
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.registerOnSharedPreferenceChangeListener(listener)
    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun dateInfo(date: LocalDate): CalendarDateInfo {
        val lunar = if (shows(Option.LUNAR)) ChineseLunarDates.fromGregorian(date) else null
        return CalendarDateInfo(if (shows(Option.HOLIDAYS)) ChinaHolidays.day(date) else null,
            lunar, lunar?.let { ChineseLunarDates.festival(date, it) })
    }
}

internal data class CalendarDateInfo(val official: ChinaDay?, val lunar: LunarDate?, val festival: String?) {
    val mark get() = official?.kind?.mark.orEmpty()
    val compact get() = festival ?: official?.name?.substringBefore('、') ?: lunar?.let {
        if (it.day == 1) it.monthLabel else it.dayLabel
    }.orEmpty()
    val details get() = listOfNotNull(official?.label, lunar?.let { "农历 ${it.monthLabel}${it.dayLabel}" }, festival)
        .joinToString(" · ")
}
