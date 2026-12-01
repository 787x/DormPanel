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
    override val displayMetadata = CardDisplayMetadata("今日概览", "课程、日程、重点待办与家居状态")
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
        val rank: Int, val at: Instant? = null)
    private data class Render(val date: LocalDate, val rows: List<Row>, val notes: List<String>,
        val size: CardSize, val todo: String?, val enabled: Boolean)
    private var previous: Render? = null
    private val time = DateTimeFormatter.ofPattern("HH:mm")
    private val labels = mutableListOf<Pair<TextView, Int>>()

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
                    add(Row(section, badge, listOfNotNull(deadline, item.title).joinToString("  "), date, if (late) 20 else 50))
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
                    val location = course.entry.location.takeIf(String::isNotBlank)?.let { "  ·  $it" }.orEmpty()
                    val changed = if (course.thisWeekEdited || course.copiedFrom != null) "  ·  已调整" else ""
                    add(Row(TodaySection.COURSES, badge, "$start  ${course.entry.title}$location$changed", course.date,
                        when {
                            current -> 0
                            next && day == date && courseIsNext -> 10
                            next && day == date -> 24
                            next -> 35
                            course.end > snapshot.now -> 40
                            else -> 80
                        }, course.start))
                }
            }
            if (TodaySection.CALENDAR in config.sections) {
                notes += snapshot.agenda.status
                snapshot.agenda.items.forEach { event ->
                    val current = !event.allDay && event.hasStartTime && event.start <= snapshot.now && event.end?.let { it > snapshot.now } == true
                    val label = event.label(context, date, snapshot.zone, compact = true)
                    add(Row(TodaySection.CALENDAR, if (current) "进行中" else if (event == nextCalendar && !courseIsNext) "下一项" else "日程",
                        "$label  ${event.title}", date, when {
                            current -> if (snapshot.currentCourse == null) 5 else 25
                            event == nextCalendar -> if (courseIsNext) 24 else 10
                            event.allDay -> 55
                            else -> 75
                        }, event.start))
                }
            }
            if (TodaySection.TODO in config.sections)
                addWork(snapshot.todos[config.todo] ?: WorkWindow(emptyList(), "待办未选择来源"), TodaySection.TODO, 0)
            if (TodaySection.ACADEMICS in config.sections) addWork(snapshot.academics, TodaySection.ACADEMICS, 3)
            if (TodaySection.HOME in config.sections) {
                val label = when (snapshot.ha) {
                    HaConnectionState.CONNECTED -> "Home Assistant 已连接"
                    HaConnectionState.NOT_CONFIGURED -> "Home Assistant 未配置"
                    HaConnectionState.CONNECTING, HaConnectionState.SYNCING -> "Home Assistant 正在连接"
                    else -> "Home Assistant 离线"
                }
                if (snapshot.ha !in setOf(HaConnectionState.NOT_CONFIGURED, HaConnectionState.CONNECTED)) status(label)
                add(Row(TodaySection.HOME, "家居", label, date, 90))
            }
        }.sortedWith(compareBy<Row> { it.rank }.thenBy { it.at })
        val interesting = rows.any { it.section != TodaySection.HOME }
        val empty = if (!interesting && snapshot != null && config.sections.any { it != TodaySection.HOME })
            listOf(if (notes.isEmpty()) "暂无重点安排" else "当前没有可显示的安排 · 部分数据未就绪")
        else emptyList()
        val model = Render(date, rows, empty + notes.distinct(), card.size, config.todo, enabled)
        if (model == previous) return
        previous = model
        draw(model)
    }

    private fun draw(model: Render) {
        removeAllViews()
        labels.clear()
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(text("今日概览", 22f, 0).apply { typeface = Typeface.DEFAULT_BOLD }, LayoutParams(0, -2, 1f))
        header.addView(text("${model.date.monthValue}月${model.date.dayOfMonth}日", 15f, 1))
        addView(header, LayoutParams(-1, dp(34)))
        val columns = if (model.size.columnSpan >= 6) 2 else 1
        val rowCount = when (model.size.rowSpan) { 2 -> if (model.notes.isEmpty()) 3 else 2; 3 -> 4; 4 -> 6; else -> 10 }
        val limit = rowCount
        if (model.notes.isNotEmpty()) addView(text(model.notes.joinToString(" · "), 14f, 1).apply {
            contentDescription = model.notes.joinToString("，")
            if (model.enabled) setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(context).setTitle("今日信息状态")
                    .setMessage(model.notes.joinToString("\n")).setPositiveButton("关闭", null).show()
            }
        }, LayoutParams(-1, dp(48)))
        val body = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
        addView(body, LayoutParams(-1, 0, 1f))
        val (agenda, tasks) = model.rows.partition { it.section == TodaySection.COURSES || it.section == TodaySection.CALENDAR }
        val grouped = columns == 2 && agenda.isNotEmpty() && tasks.isNotEmpty()
        val selected = model.rows.take(limit * columns)
        for (columnIndex in 0 until columns) {
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                if (columnIndex > 0) setPadding(dp(16), 0, 0, 0)
            }
            body.addView(column, LayoutParams(0, -1, 1f))
            val rows = if (grouped) {
                val heading = if (columnIndex == 0) "课程与日程" else "待办、学业与家居"
                column.addView(text(heading, 15f, 1).apply { typeface = Typeface.DEFAULT_BOLD },
                    LayoutParams(-1, dp(28)))
                (if (columnIndex == 0) agenda else tasks).take(limit)
            } else selected.filterIndexed { index, _ -> index % columns == columnIndex }
            rows.forEach { row ->
                val view = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (model.enabled) {
                        val value = android.util.TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
                        setBackgroundResource(value.resourceId)
                        setOnClickListener { open(TodayLink(row.section, row.date, model.todo)) }
                    }
                    contentDescription = "${row.tag}，${row.title}"
                }
                view.addView(text(row.tag, 14f, if (row.rank <= 20) 2 else 1).apply {
                    if (row.rank <= 20) typeface = Typeface.DEFAULT_BOLD
                },
                    LayoutParams(dp(78), -2))
                view.addView(text(row.title, 17f, 0), LayoutParams(0, -2, 1f))
                column.addView(view, LayoutParams(-1, dp(48)))
            }
        }
        applyAppearance(appearance.state)
    }

    private fun text(value: String, size: Float, tone: Int) = TextView(context).apply {
        text = value
        textSize = size
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        labels += this to tone
    }

    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        labels.forEach { (view, tone) -> view.setTextColor(when (tone) { 2 -> palette.accent; 1 -> palette.secondary; else -> palette.text }) }
    }
}
