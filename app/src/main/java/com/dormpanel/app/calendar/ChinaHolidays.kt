package com.dormpanel.app.calendar

import java.time.DayOfWeek
import java.time.LocalDate

internal enum class ChinaDayKind(val mark: String, val label: String) {
    HOLIDAY("休", "放假"), MAKEUP("班", "调休补班"), WORKDAY("", "普通工作日"),
    WEEKEND("", "普通周末"), UNKNOWN("", "应用未收录该年度官方放假调休安排"),
}

internal data class ChinaDay(val kind: ChinaDayKind, val name: String? = null) {
    val label get() = name?.let { "$it · ${kind.label}" } ?: kind.label
}

internal object ChinaHolidays {
    data class Notice(val year: Int, val version: String, val source: String, val exceptions: Map<LocalDate, ChinaDay>)

    val notices = listOf(
        notice(2025, "国办发明电〔2024〕12号",
            "https://www.gov.cn/gongbao/2024/issue_11726/material/gwygb202433.pdf") {
            holiday("元旦", "01-01")
            holiday("春节", "01-28", "02-04", "01-26", "02-08")
            holiday("清明节", "04-04", "04-06")
            holiday("劳动节", "05-01", "05-05", "04-27")
            holiday("端午节", "05-31", "06-02")
            holiday("国庆节、中秋节", "10-01", "10-08", "09-28", "10-11")
        },
        notice(2026, "国办发明电〔2025〕7号",
            "https://zwfw.gansu.gov.cn/huixian/zczx/tzgg/art/2025/art_715c16a75e4d4c289c295e77772c7274.html") {
            holiday("元旦", "01-01", "01-03", "01-04")
            holiday("春节", "02-15", "02-23", "02-14", "02-28")
            holiday("清明节", "04-04", "04-06")
            holiday("劳动节", "05-01", "05-05", "05-09")
            holiday("端午节", "06-19", "06-21")
            holiday("中秋节", "09-25", "09-27")
            holiday("国庆节", "10-01", "10-07", "09-20", "10-10")
        },
        notice(2027, "国办发明电〔2026〕10号",
            "https://www.forestry.gov.cn/lyj/1/szxx/20261105/695102.html") {
            holiday("元旦", "01-01", "01-03")
            holiday("春节", "02-05", "02-13", "01-31", "02-14")
            holiday("清明节", "04-03", "04-05")
            holiday("劳动节", "05-01", "05-05", "05-08")
            holiday("端午节", "06-09")
            holiday("中秋节", "09-15")
            holiday("国庆节", "10-01", "10-07", "09-26", "10-09")
        },
    ).associateBy { it.year }

    fun day(date: LocalDate): ChinaDay {
        val notice = notices[date.year] ?: return ChinaDay(ChinaDayKind.UNKNOWN)
        return notice.exceptions[date] ?: ChinaDay(
            if (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) ChinaDayKind.WEEKEND
            else ChinaDayKind.WORKDAY,
        )
    }

    private fun notice(year: Int, version: String, source: String, build: NoticeBuilder.() -> Unit) =
        Notice(year, version, source, NoticeBuilder(year).apply(build).days.toMap())

    private class NoticeBuilder(private val year: Int) {
        val days = mutableMapOf<LocalDate, ChinaDay>()

        fun holiday(name: String, start: String, end: String = start, vararg makeup: String) {
            val first = LocalDate.parse("$year-$start")
            val last = LocalDate.parse("$year-$end")
            require(first <= last)
            repeat((last.toEpochDay() - first.toEpochDay()).toInt() + 1) { index ->
                check(days.put(first.plusDays(index.toLong()), ChinaDay(ChinaDayKind.HOLIDAY, name)) == null)
            }
            makeup.forEach {
                check(days.put(LocalDate.parse("$year-$it"), ChinaDay(ChinaDayKind.MAKEUP, name)) == null)
            }
        }
    }
}
