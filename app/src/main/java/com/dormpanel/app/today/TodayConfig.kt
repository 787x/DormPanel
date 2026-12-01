package com.dormpanel.app.today

import com.dormpanel.app.productivity.ProductivityLayoutSource
import org.json.JSONArray
import org.json.JSONObject

internal enum class TodaySection(val label: String) {
    COURSES("课程"), CALENDAR("日程"), TODO("待办"), ACADEMICS("作业／考试"), HOME("家居"), WEATHER("天气")
}

internal data class TodayConfig(val sections: Set<TodaySection> = TodaySection.entries.toSet(), val todo: String? = null) {
    fun encode() = JSONObject().put("sections", JSONArray(TodaySection.entries.filter { it in sections }.map { it.name }))
        .apply { todo?.let { put("todo", it) } }

    companion object {
        fun decode(value: JSONObject): TodayConfig {
            require(value.keys().asSequence().all { it == "sections" || it == "todo" })
            // Layouts saved before the weather section used an empty object for the old defaults.
            if (value.length() == 0) return TodayConfig(TodaySection.entries.toSet() - TodaySection.WEATHER)
            val sections = value.getJSONArray("sections")
            require(sections.length() in 1..TodaySection.entries.size)
            val selected = (0 until sections.length()).map { TodaySection.valueOf(sections.get(it) as String) }.toSet()
            require(selected.size == sections.length())
            return TodayConfig(selected, value.opt("todo")?.let { checkedTodoSource(it as String) })
        }
    }
}

internal fun checkedTodoSource(value: String): String = value.also {
    require(Regex("local:[a-zA-Z0-9_-]{1,100}").matches(it) || ProductivityLayoutSource.target(it) != null) {
        "待办来源无效"
    }
}
