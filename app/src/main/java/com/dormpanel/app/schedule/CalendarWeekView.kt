package com.dormpanel.app.schedule

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.doOnLayout
import com.dormpanel.app.appearance.AppearanceAware
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.icloud.stripe
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

internal fun CalendarPageEntry.timeLabel(context: Context, date: LocalDate, zone: ZoneId) = when (this) {
    is CalendarPageEntry.Event -> item.label(context, date, zone)
    is CalendarPageEntry.Course -> context.occurrenceTime(item, zone)
}

internal fun CalendarPageEntry.sourceLabel(context: Context) = when (this) {
    is CalendarPageEntry.Event -> item.source
    is CalendarPageEntry.Course -> context.scheduleText("课程", "Class")
}

internal class CalendarEntryButton(
    context: Context, private val entry: CalendarPageEntry, label: String, compact: Boolean, click: () -> Unit,
) : androidx.appcompat.widget.AppCompatButton(context), AppearanceAware {
    init {
        text = label
        textSize = if (compact) 14f else 18f
        maxLines = if (compact) 2 else 4
        ellipsize = TextUtils.TruncateAt.END
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = context.dp(48)
        includeFontPadding = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(context.dp(5), context.dp(3), context.dp(4), context.dp(3))
        setOnClickListener { click() }
    }

    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        setTextColor(palette.text)
        when (entry) {
            is CalendarPageEntry.Event -> {
                backgroundTintList = android.content.res.ColorStateList.valueOf(palette.surface)
                foreground = stripe(entry.item.color ?: palette.accent, context.dp(3))
            }
            is CalendarPageEntry.Course -> {
                backgroundTintList = null
                background = courseBackground(context, entry.item, true, state)
            }
        }
    }
}

internal class CalendarWeekView(
    context: Context, days: List<CalendarPageDay>, selected: LocalDate, today: LocalDate,
    locale: Locale, zone: ZoneId, offset: Int?,
    select: (LocalDate) -> Unit, open: (LocalDate, CalendarPageEntry) -> Unit,
    choose: (LocalDate, List<CalendarPageEntry>) -> Unit,
) : LinearLayout(context), AppearanceAware {
    private val scroll = ScrollView(context)
    val scrollOffset get() = scroll.scrollY
    private val dateButtons = mutableListOf<Pair<LocalDate, Button>>()
    private val columns = mutableListOf<TimelineColumn>()
    private val selectedDate = selected
    private val todayDate = today

    init {
        orientation = VERTICAL
        val rulerWidth = context.dp(62)
        val touchHeight = context.dp(48)
        val hourHeight = context.dp(88)
        val height = hourHeight * 24
        val headings = LinearLayout(context)
        val untimed = LinearLayout(context).apply {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
        }
        val timeline = LinearLayout(context)
        headings.addView(View(context), LayoutParams(rulerWidth, 1))
        val spansByDay = days.map { day -> day.entries.map { it to day.timeSpan(it, zone) } }
        val hasUntimed = spansByDay.any { entries -> entries.any { it.second == null } }
        if (hasUntimed) untimed.addView(context.scheduleLabel(context.scheduleText("全天\n待定", "All day\nTBD"), 13f),
            LayoutParams(rulerWidth, LayoutParams.WRAP_CONTENT))
        val ruler = FrameLayout(context)
        repeat(24) { hour ->
            ruler.addView(context.scheduleLabel(context.scheduleTime(hour * 60), 13f).apply {
                maxLines = 1
                setPadding(context.dp(4), paddingTop, context.dp(4), paddingBottom)
            }, FrameLayout.LayoutParams(-1, -2).apply { topMargin = hour * hourHeight })
        }
        timeline.addView(ruler, LayoutParams(rulerWidth, height))
        days.zip(spansByDay).forEach { (day, entries) ->
            val date = day.date
            val weekday = date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            val info = day.info
            val mark = info?.mark.orEmpty().let { if (it.isEmpty()) "" else " $it" }
            val caption = listOf(weekday, info?.compact.orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
            val heading = context.scheduleButton("${date.monthValue}/${date.dayOfMonth}$mark\n$caption") { select(date) }.apply {
                narrow()
                ellipsize = TextUtils.TruncateAt.END
                textSize = 15f
                contentDescription = scheduleDate(date)
                androidx.core.view.ViewCompat.setStateDescription(this, listOfNotNull(weekday, info?.details).joinToString(" · "))
            }
            dateButtons += date to heading
            headings.addView(heading, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (hasUntimed) {
                val withoutTime = entries.mapNotNull { (entry, span) -> entry.takeIf { span == null } }
                val cell = when (withoutTime.size) {
                    0 -> View(context)
                    1 -> entryButton(date, withoutTime.single(), zone, open, showStatus = true)
                    else -> groupButton(date, withoutTime, null, choose)
                }
                val cellHeight = if (withoutTime.isEmpty()) 1 else LayoutParams.WRAP_CONTENT
                untimed.addView(cell, LayoutParams(0, cellHeight, 1f).apply { marginEnd = context.dp(2) })
            }
            val column = TimelineColumn(context, hourHeight)
            columns += column
            val spans = entries.mapNotNull { it.second }
            calendarBlockGroups(spans, height, touchHeight).forEach { group ->
                if (group.size <= 2) {
                    val row = LinearLayout(context)
                    val top = group.first().top
                    group.forEach { block ->
                        val cell = FrameLayout(context)
                        cell.addView(entryButton(date, block.span.entry, zone, open),
                            FrameLayout.LayoutParams(-1, block.bottom - block.top).apply { topMargin = block.top - top })
                        row.addView(cell, LayoutParams(0, -1, 1f).apply { marginEnd = context.dp(2) })
                    }
                    column.addView(row, FrameLayout.LayoutParams(-1, group.maxOf { it.bottom } - top).apply { topMargin = top })
                } else {
                    val top = group.first().top
                    val start = context.scheduleTime(group.first().span.startMinute.toInt().coerceAtMost(1439))
                    val block = groupButton(date, group.map { it.span.entry }, start, choose).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        setPadding(paddingLeft, context.dp(5), paddingRight, paddingBottom)
                    }
                    column.addView(block, FrameLayout.LayoutParams(-1, group.maxOf { it.bottom } - top)
                        .apply { topMargin = top; marginEnd = context.dp(2) })
                }
            }
            timeline.addView(column, LayoutParams(0, height, 1f))
        }
        addView(headings)
        if (hasUntimed) addView(untimed)
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(timeline)
        addView(scroll, LayoutParams(-1, 0, 1f))
        val firstEvent = spansByDay.asSequence().flatten().mapNotNull { it.second?.startMinute }.minOrNull() ?: 480f
        // Include the ruler label before the first event, even when it starts off the hour.
        val initial = (firstEvent / 60).toInt() * hourHeight
        scroll.doOnLayout { scroll.scrollTo(0, offset ?: initial) }
    }

    private fun Button.narrow() {
        minWidth = 0
        minimumWidth = 0
        setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
        maxLines = 2
    }

    private fun entryButton(date: LocalDate, entry: CalendarPageEntry, zone: ZoneId,
        open: (LocalDate, CalendarPageEntry) -> Unit, showStatus: Boolean = false,
    ): Button {
        val time = entry.timeLabel(context, date, zone)
        val label = when (entry) {
            is CalendarPageEntry.Course -> "${entry.sourceLabel(context)} · ${entry.title}"
            is CalendarPageEntry.Event -> entry.title
        }
        val caption = if (showStatus) {
            // Give the status its own line. The title may ellipsize and remains available in details.
            val status = if ((entry as? CalendarPageEntry.Event)?.item?.allDay == true)
                context.scheduleText("全天", "All day") else time
            "$status\n$label"
        } else label
        return CalendarEntryButton(context, entry, caption, true) { open(date, entry) }.apply {
            contentDescription = "${scheduleDate(date)} · $time · ${entry.sourceLabel(context)} · ${entry.title}"
        }
    }

    private fun groupButton(date: LocalDate, items: List<CalendarPageEntry>, start: String?,
        choose: (LocalDate, List<CalendarPageEntry>) -> Unit): Button {
        val count = context.scheduleText("${items.size} 项", "${items.size} items")
        val birthday = if (start == null && items.any { (it as? CalendarPageEntry.Event)?.item is CalendarAgendaItem.Birthday }) " · 生" else ""
        return context.scheduleButton(if (start == null) count + birthday else "$start\n$count") {
            choose(date, items)
        }.apply { narrow(); contentDescription = "${scheduleDate(date)} · $count" }
    }

    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        for (i in 0 until childCount) applyAppearanceTree(getChildAt(i), state)
        val ruleColor = (palette.secondary and 0xffffff) or 0x33000000
        columns.forEach { it.setRuleColor(ruleColor) }
        dateButtons.forEach { (date, button) ->
            button.isSelected = date == selectedDate
            if (date == selectedDate || date == todayDate) button.setTextColor(palette.accent)
            if (date == selectedDate) button.backgroundTintList =
                android.content.res.ColorStateList.valueOf((palette.accent and 0xffffff) or 0x33000000)
        }
    }

    private class TimelineColumn(context: Context, private val hourHeight: Int) : FrameLayout(context) {
        private val rule = Paint().apply { strokeWidth = context.dp(1).toFloat() }
        init { setWillNotDraw(false) }

        fun setRuleColor(color: Int) {
            rule.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawLine(0f, 0f, 0f, height.toFloat(), rule)
            repeat(24) { hour ->
                val y = (hour * hourHeight).toFloat()
                canvas.drawLine(0f, y, width.toFloat(), y, rule)
            }
        }
    }
}
