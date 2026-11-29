package com.dormpanel.app.calendar

import java.time.LocalDate

internal data class LunarDate(val year: Int, val month: Int, val day: Int, val leap: Boolean) {
    val monthLabel get() = (if (leap) "闰" else "") + lunarMonths[month - 1] + "月"
    val dayLabel get() = lunarDays[day - 1]
}

private val lunarMonths = listOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
private val lunarDays = (1..30).map { day ->
    val digits = "一二三四五六七八九"
    when (day) {
        10 -> "初十"
        20 -> "二十"
        30 -> "三十"
        in 1..9 -> "初${digits[day - 1]}"
        in 11..19 -> "十${digits[day - 11]}"
        else -> "廿${digits[day - 21]}"
    }
}

internal object ChineseLunarDates {
    // The table uses East Asian civil dates (UTC+08:00). No device timezone or instant participates.
    private val first = LocalDate.of(1901, 1, 1)
    private val last = LocalDate.of(2100, 12, 31)
    val birthYears = (first.year - 1)..last.year

    private data class MonthStart(val date: LunarDate, val epochDay: Long)
    private data class Table(val months: List<MonthStart>, val qingming: IntArray) {
        val monthIndex = months.withIndex().associate { it.value.date to it.index }
    }

    private val table by lazy {
        // 1901-01-01 is day 11 of lunar month 11 in the HKO table.
        var month = LunarDate(1900, 11, 1, false)
        val months = mutableListOf(MonthStart(month, first.minusDays(10).toEpochDay()))
        val qingming = IntArray(last.year - first.year + 1)
        chineseLunarTable.lineSequence().forEach { row ->
            val fields = row.split(' ')
            val year = fields[0].toInt()
            qingming[year - first.year] = fields[1].toInt()
            fields.drop(2).forEach { field ->
                val start = LocalDate.of(year, field.substring(0, 2).toInt(), field.substring(2, 4).toInt())
                val leap = field.endsWith('L')
                val number = if (leap) month.month else month.month % 12 + 1
                month = LunarDate(if (number == 1 && !leap) year else month.year, number, 1, leap)
                months.add(MonthStart(month, start.toEpochDay()))
            }
        }
        Table(months, qingming)
    }

    fun fromGregorian(date: LocalDate): LunarDate? {
        if (date < first || date > last) return null
        val target = date.toEpochDay()
        val index = table.months.binarySearch { it.epochDay.compareTo(target) }
        val month = table.months[if (index >= 0) index else -index - 2]
        return month.date.copy(day = (target - month.epochDay).toInt() + 1)
    }

    fun toGregorian(date: LunarDate): LocalDate? {
        if (date.day !in 1..30 || date.year !in birthYears) return null
        val index = table.monthIndex[date.copy(day = 1)] ?: return null
        val epochDay = table.months[index].epochDay + date.day - 1
        if (table.months.getOrNull(index + 1)?.let { epochDay >= it.epochDay } == true) return null
        return LocalDate.ofEpochDay(epochDay).takeIf { it in first..last }
    }

    fun observedBirthday(date: LunarDate): LocalDate? {
        val observed = if (date.leap && !table.monthIndex.containsKey(date.copy(day = 1))) date.copy(leap = false) else date
        return toGregorian(observed) ?: if (date.day == 30) toGregorian(observed.copy(day = 29)) else null
    }

    fun festival(date: LocalDate, lunar: LunarDate): String? {
        if (date.monthValue == 4 && date.dayOfMonth == table.qingming[date.year - first.year]) return "清明节"
        val tomorrow = fromGregorian(date.plusDays(1))
        if (tomorrow?.month == 1 && tomorrow.day == 1 && !tomorrow.leap) return "除夕"
        if (lunar.leap) return null
        return when (lunar.month * 100 + lunar.day) {
            101 -> "春节"
            115 -> "元宵节"
            202 -> "龙抬头"
            505 -> "端午节"
            707 -> "七夕"
            715 -> "中元节"
            815 -> "中秋节"
            909 -> "重阳节"
            1208 -> "腊八节"
            else -> null
        }
    }
}
