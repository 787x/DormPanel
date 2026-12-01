package com.dormpanel.app.productivity

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import androidx.core.graphics.ColorUtils
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.schedule.TodoPlan
import com.dormpanel.app.schedule.TodoPriority
import com.dormpanel.app.schedule.TodoRepeat
import java.time.Instant
import java.time.ZoneId

internal fun styledTodo(
    title: String, plan: TodoPlan, completed: Boolean, mode: ThemeMode,
    now: Instant, zone: ZoneId, stacked: Boolean,
): CharSequence {
    val palette = PanelPalette.forMode(mode)
    val dark = mode == ThemeMode.DARK
    val overdue = if (dark) 0xffffa5aa.toInt() else 0xff9e3338.toInt()
    val priority = if (dark) 0xffffbe82.toInt() else 0xff824609.toInt()
    val result = SpannableStringBuilder(title)
    if (title.isNotEmpty()) {
        result.setSpan(StyleSpan(Typeface.BOLD), 0, result.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (completed) {
            result.setSpan(StrikethroughSpan(), 0, result.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            result.setSpan(ForegroundColorSpan(palette.secondary), 0, result.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    var first = true
    fun field(text: String, color: Int, badge: Boolean = false) {
        result.append(if (first && stacked) "\n" else "  ·  ")
        first = false
        val start = result.length
        result.append(if (badge) " $text " else text)
        fun span(value: Any) = result.setSpan(value, start, result.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        val foreground = if (completed) palette.secondary else color
        span(RelativeSizeSpan(0.78f))
        span(ForegroundColorSpan(foreground))
        if (badge) {
            span(StyleSpan(Typeface.BOLD))
            span(BackgroundColorSpan(ColorUtils.blendARGB(palette.surface, foreground, 0.14f)))
        }
    }

    plan.due()?.let { due ->
        val late = !completed && due.overdue(now, zone)
        if (late) field("逾期", overdue, badge = true)
        field("截止 ${due.panelDeadlineLabel(zone)}", if (late) overdue else palette.secondary)
    }
    when (plan.priority) {
        TodoPriority.HIGH -> field("高优先级", priority, badge = true)
        TodoPriority.LOW -> field("低优先级", palette.secondary)
        TodoPriority.NORMAL -> Unit
    }
    if (plan.repeat != TodoRepeat.NONE) field(plan.repeat.label, palette.secondary)
    return result
}
