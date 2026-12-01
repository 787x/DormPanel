package com.dormpanel.app.today

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.schedule.label
import java.time.*
import java.time.format.DateTimeFormatter

internal class TodayCardProvider(private val appearance: AppearanceController, private val today: TodayController) : DashboardCardProvider {
    companion object { const val TYPE = "today_overview" }
    override val typeKey = TYPE
    override val displayMetadata = CardDisplayMetadata("今日概览", "课程、日程、重点待办、天气与家居状态")
    override val defaultConfigurationJson = TodayConfig().encode().toString()
    override val defaultSize = CardSize(4, 3)
    override val sizePolicy = ExplicitCardSizePolicy(listOf(CardSize(3, 2), defaultSize, CardSize(6, 3), CardSize(6, 4), CardSize(8, 6)))

    override fun createView(context: Context): View = TodayCardView(context, appearance)
    override fun bind(view: View, card: PlacedCard, interactions: CardInteractionScope) {
        (view as TodayCardView).update(card, today.config(card), today.snapshot, interactions.enabled)
    }

    val catalog = object : CardCatalog {
        override val candidates = listOf(CardAddCandidate(TYPE, CardCategory.INFORMATION, TYPE,
            displayMetadata.name, displayMetadata.description, defaultConfigurationJson))
        override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
        override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
    }
}

internal data class TodayLink(val section: TodaySection, val date: LocalDate, val todo: String? = null)

internal class TodayCardView(context: Context, private val appearance: AppearanceController) : LinearLayout(context), AppearanceAware {
    var open: (TodayLink) -> Unit = {}
    private data class Row(val section: TodaySection, val tag: String, val title: String, val date: LocalDate,
        val rank: Int, val at: Instant? = null, val whenLabel: String? = null, val detail: String? = null)
    private data class Render(val date: LocalDate, val rows: List<Row>, val notes: List<String>,
        val size: CardSize, val todo: String?, val enabled: Boolean, val weather: TodayWeather?)
    private var previous: Render? = null
    private val time = DateTimeFormatter.ofPattern("HH:mm")
    private val labels = mutableListOf<LabelStyle>()

    init { orientation = VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(8)) }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    fun update(card: PlacedCard, config: TodayConfig, snapshot: TodaySnapshot?, enabled: Boolean) {
        tag = card.id
        val date = snapshot?.date ?: LocalDate.now()
        val notes = mutableListOf<String>()
        val rows = if (snapshot == null) {
            notes += "正在读取今日信息"
            emptyList()
        } else buildList {
            fun status(text: String?) { if (!text.isNullOrBlank()) notes += text }
            fun fmt(instant: Instant) = time.format(instant.atZone(snapshot.zone))
            fun addWork(work: WorkWindow, section: TodaySection, days: Long) {
                status(work.issue)
                snapshot.relevant(work, days).forEach { item ->
                    val late = item.overdue(snapshot.now, snapshot.zone)
                    val deadline = item.due?.let {
                        if (it.time == null) it.onDate(snapshot.zone).let { day ->
                            if (day == date) "今天" else "${day.monthValue}/${day.dayOfMonth}"
                        } else it.overdueBoundary(snapshot.zone).minusMillis(1).atZone(snapshot.zone).let { due ->
                            val at = time.format(due)
                            if (due.toLocalDate() == date) at else "${due.monthValue}/${due.dayOfMonth} $at"
                        }
                    }
                    val badge = when {
                        late -> "逾期"
                        item.high -> "高优先级"
                        item.academicKind == com.dormpanel.app.schedule.AcademicKind.EXAM -> "考试"
                        else -> if (section == TodaySection.TODO) "待办" else "截止"
                    }
                    add(Row(section, badge, item.title, date, if (late) 20 else 50, whenLabel = deadline))
                }
            }
            val nextCalendar = if (TodaySection.CALENDAR in config.sections)
                snapshot.agenda.items.firstOrNull { !it.allDay && it.hasStartTime && it.start > snapshot.now }
            else null
            val nextCourse = snapshot.nextCourse.takeIf { TodaySection.COURSES in config.sections }
            val courseIsNext = nextCourse != null && (nextCalendar == null || nextCourse.start <= nextCalendar.start)
            if (TodaySection.COURSES in config.sections) {
                status(snapshot.courseIssue)
                snapshot.adjustment?.let {
                    val name = it.label.ifBlank { if (it.mode == "none") "今日停课" else "今日调课" }
                    add(Row(TodaySection.COURSES, "课表变更", name, date, 30))
                }
                val requested = (listOfNotNull(snapshot.currentCourse, snapshot.nextCourse) + snapshot.courses).distinct()
                requested.forEach { course ->
                    val current = course.start <= snapshot.now && snapshot.now < course.end
                    val next = course == snapshot.nextCourse
                    val day = course.start.atZone(snapshot.zone).toLocalDate()
                    val prefix = when (day) {
                        date -> ""
                        date.plusDays(1) -> "明日 "
                        else -> "${day.monthValue}/${day.dayOfMonth} "
                    }
                    val start = prefix + fmt(course.start)
                    val badge = when {
                        current -> "正在上课"
                        next -> "下一节"
                        else -> "课程"
                    }
                    val detail = listOfNotNull(course.entry.location.takeIf(String::isNotBlank),
                        "已调整".takeIf { course.thisWeekEdited || course.copiedFrom != null }).joinToString(" · ").ifBlank { null }
                    add(Row(TodaySection.COURSES, badge, course.entry.title, course.date,
                        when {
                            current -> 0
                            next && day == date && courseIsNext -> 10
                            next && day == date -> 24
                            next -> 35
                            course.end > snapshot.now -> 40
                            else -> 80
                        }, course.start, start, detail))
                }
            }
            if (TodaySection.CALENDAR in config.sections) {
                notes += snapshot.agenda.status
                snapshot.agenda.items.forEach { event ->
                    val current = !event.allDay && event.hasStartTime && event.start <= snapshot.now && event.end?.let { it > snapshot.now } == true
                    val label = event.label(context, date, snapshot.zone, compact = true)
                    add(Row(TodaySection.CALENDAR, if (current) "进行中" else if (event == nextCalendar && !courseIsNext) "下一项" else "日程",
                        event.title, date, when {
                            current -> if (snapshot.currentCourse == null) 5 else 25
                            event == nextCalendar -> if (courseIsNext) 24 else 10
                            event.allDay -> 55
                            else -> 75
                        }, event.start, label, event.source))
                }
            }
            if (TodaySection.TODO in config.sections)
                addWork(snapshot.todos[config.todo] ?: WorkWindow(emptyList(), "待办未选择来源"), TodaySection.TODO, 0)
            if (TodaySection.ACADEMICS in config.sections) addWork(snapshot.academics, TodaySection.ACADEMICS, 3)
            if (TodaySection.HOME in config.sections) {
                val label = when (snapshot.ha) {
                    HaConnectionState.CONNECTED -> "HA 已连接"
                    HaConnectionState.NOT_CONFIGURED -> "HA 未配置"
                    HaConnectionState.CONNECTING, HaConnectionState.SYNCING -> "HA 正在连接"
                    else -> "HA 离线"
                }
                if (snapshot.ha !in setOf(HaConnectionState.NOT_CONFIGURED, HaConnectionState.CONNECTED)) status(label)
                add(Row(TodaySection.HOME, "家居", label, date, 90))
            }
        }.sortedWith(compareBy<Row> { it.rank }.thenBy { it.at })
        val interesting = rows.any { it.section != TodaySection.HOME }
        val empty = if (!interesting && snapshot != null && config.sections.any { it != TodaySection.HOME && it != TodaySection.WEATHER })
            listOf(if (notes.isEmpty()) "暂无重点安排" else "当前没有可显示的安排 · 部分数据未就绪")
        else emptyList()
        val weather = snapshot?.weather?.takeIf { TodaySection.WEATHER in config.sections }
        val model = Render(date, rows, empty + notes.distinct(), card.size, config.todo, enabled, weather)
        if (model == previous) return
        previous = model
        draw(model)
    }

    private fun draw(model: Render) {
        removeAllViews()
        labels.clear()
        blocks.clear()
        val compact = model.size.rowSpan == 2
        val wide = model.size.columnSpan >= 6
        val expanded = model.size.rowSpan >= 4
        setPadding(dp(if (compact) 12 else 18), dp(10), dp(if (compact) 12 else 18), dp(10))

        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("今日概览", if (compact) 25f else if (expanded) 34f else 29f, bold = true),
            if (model.weather == null) LayoutParams(0, -2, 1f) else LayoutParams(-2, -2))
        model.weather?.let { summary ->
            val abbreviated = compact || !wide
            header.addView(label(summary.label(abbreviated), if (compact) 15f else 18f, secondary = true).apply {
                gravity = Gravity.CENTER
                contentDescription = "天气，${summary.label(compact = false)}"
            }, LayoutParams(0, -1, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        }
        val day = "${model.date.monthValue}月${model.date.dayOfMonth}日"
        val weekday = model.date.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.SIMPLIFIED_CHINESE)
        header.addView(label("$day  $weekday", if (compact) 16f else 19f, secondary = true))
        addView(header, LayoutParams(-1, dp(if (compact) 34 else 47)))

        val body = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
        addView(body, LayoutParams(-1, 0, 1f))
        val (agenda, work) = model.rows.partition { it.section == TodaySection.COURSES || it.section == TodaySection.CALENDAR }
        val grouped = wide && agenda.isNotEmpty() && work.any { it.section != TodaySection.HOME }
        val limit = when {
            compact -> if (model.notes.isEmpty()) 3 else 2
            model.size.rowSpan == 3 -> 4
            model.size.rowSpan == 4 -> 5
            else -> 8
        }
        val columns = when {
            grouped -> listOf(agenda.take(limit), work.take(limit))
            wide && model.rows.size > 3 -> model.rows.take(limit * 2).chunked((model.rows.size.coerceAtMost(limit * 2) + 1) / 2)
            else -> listOf(model.rows.take(limit))
        }
        columns.forEachIndexed { index, rows ->
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                if (index > 0) setPadding(dp(12), 0, 0, 0)
            }
            val weight = if (grouped && index == 0) 1.12f else 1f
            body.addView(column, LayoutParams(0, -1, weight))
            if (grouped) {
                val heading = if (index == 0) "课程与日程" else "待办与学业"
                column.addView(label(heading, 17f, secondary = true, bold = true), LayoutParams(-1, dp(26)))
            }
            rows.forEach { row ->
                column.addView(itemView(row, model, compact, expanded),
                    LayoutParams(-1, 0, 1f).apply { topMargin = dp(if (compact) 4 else 6) })
            }
            if (rows.size == 1 && !compact) column.addView(View(context), LayoutParams(-1, 0, 0.8f))
        }
        if (model.notes.isNotEmpty()) {
            val message = model.notes.first() + if (model.notes.size > 1) "  ·  另有 ${model.notes.size - 1} 条状态 ›" else ""
            addView(label(message, if (compact) 16f else 17f, secondary = true).apply {
                contentDescription = model.notes.joinToString("，")
                if (model.enabled) setOnClickListener {
                    androidx.appcompat.app.AlertDialog.Builder(context).setTitle("今日信息状态")
                        .setMessage(model.notes.joinToString("\n")).setPositiveButton("关闭", null).show()
                }
            }, LayoutParams(-1, dp(48)))
        }
        applyAppearance(appearance.state)
    }

    private fun itemView(row: Row, model: Render, compact: Boolean, expanded: Boolean): LinearLayout {
        val tone = when {
            row.tag == "逾期" -> Tone.LATE
            row.tag == "正在上课" || row.tag == "进行中" -> Tone.ACTIVE
            row.tag == "高优先级" -> Tone.PRIORITY
            row.section == TodaySection.COURSES -> Tone.COURSE
            row.section == TodaySection.CALENDAR -> Tone.CALENDAR
            row.section == TodaySection.TODO || row.section == TodaySection.ACADEMICS -> Tone.WORK
            else -> Tone.HOME
        }
        val titleSize = when {
            compact -> 22f
            expanded && row.rank <= 20 -> 30f
            expanded -> 27f
            row.rank <= 20 -> 27f
            else -> 24f
        }
        val view = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (compact) 8 else 12), 0, dp(8), 0)
            contentDescription = listOfNotNull(row.tag, row.title, row.whenLabel, row.detail).joinToString("，")
            if (model.enabled) {
                isFocusable = true
                setOnClickListener { open(TodayLink(row.section, row.date, model.todo)) }
            }
        }
        blocks += Triple(view, tone, model.enabled)
        val badge = label(row.tag, if (compact) 15f else 17f, tone = tone, bold = true)
        val timing = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        timing.addView(badge)
        if (row.whenLabel != null) timing.addView(label(row.whenLabel,
            if (compact) 16f else if (expanded) 20f else 18f, secondary = true, bold = true))
        view.addView(timing, LayoutParams(dp(if (compact) 88 else if (expanded) 109 else 95), -1))
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), 0, 0, 0)
        }
        content.addView(label(row.title, titleSize, bold = row.rank <= 20))
        if (!compact && row.detail != null)
            content.addView(label(row.detail, if (expanded) 19f else 16f, secondary = true))
        view.addView(content, LayoutParams(0, -1, 1f))
        return view
    }

    private enum class Tone(val light: Int, val dark: Int) {
        ACTIVE(0xff007257.toInt(), 0xff80dec0.toInt()),
        COURSE(0xff205f9e.toInt(), 0xff9bc5ff.toInt()),
        CALENDAR(0xff6244a1.toInt(), 0xffcfb7ff.toInt()),
        WORK(0xff6a500d.toInt(), 0xffebcb81.toInt()),
        PRIORITY(0xff8b4c08.toInt(), 0xffffbd80.toInt()),
        LATE(0xff9e3338.toInt(), 0xffffa5aa.toInt()),
        HOME(0xff47575b.toInt(), 0xffb5c6c9.toInt());

        fun color(darkMode: Boolean) = if (darkMode) dark else light
    }

    private data class LabelStyle(val view: TextView, val secondary: Boolean, val tone: Tone?)
    private val blocks = mutableListOf<Triple<View, Tone, Boolean>>()

    private fun label(value: String, size: Float, secondary: Boolean = false, tone: Tone? = null, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            if (bold) typeface = Typeface.DEFAULT_BOLD
            labels += LabelStyle(this, secondary, tone)
        }

    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        val dark = state.themeMode == ThemeMode.DARK
        labels.forEach { (view, secondary, tone) ->
            view.setTextColor(tone?.color(dark) ?: if (secondary) palette.secondary else palette.text)
        }
        blocks.forEach { (view, tone, enabled) ->
            val color = tone.color(dark)
            val fill = androidx.core.graphics.ColorUtils.blendARGB(palette.surface, color, if (dark) 0.12f else 0.09f)
            val surface = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(fill)
            }
            view.background = if (enabled) android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(color, 46)),
                surface, null
            ) else surface
        }
    }
}
