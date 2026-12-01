package com.dormpanel.app.productivity

import android.graphics.Typeface
import android.text.Layout
import android.text.TextPaint
import android.text.TextUtils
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
    now: Instant, zone: ZoneId, stacked: Boolean, compact: Boolean = false,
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
        result.append(if (first && stacked) "\n" else if (compact) "\u2009·\u2009" else "  ·  ")
        first = false
        val start = result.length
        result.append(if (badge && !compact) " $text " else text)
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
        val label = due.panelDeadlineLabel(zone)
        val deadline = if (compact) {
            val date = due.onDate(zone)
            val year = if (date.year == now.atZone(zone).year) "" else "${date.year}/"
            "$year${date.monthValue}/${date.dayOfMonth}" + label.substringAfter(' ', "").let {
                if (it.isEmpty()) "" else " $it"
            }
        } else "截止 $label"
        field(deadline, if (late) overdue else palette.secondary)
    }
    when (plan.priority) {
        TodoPriority.HIGH -> field(if (compact) "高优" else "高优先级", priority, badge = true)
        TodoPriority.LOW -> field(if (compact) "低优" else "低优先级", palette.secondary)
        TodoPriority.NORMAL -> Unit
    }
    if (plan.repeat != TodoRepeat.NONE) field(plan.repeat.label, palette.secondary)
    return result
}

private val taskWhitespace = Regex("\\s+")

/** Fit a complete task on one preview line, shortening the title first. */
internal fun compactTodo(title: String, plan: TodoPlan, mode: ThemeMode, now: Instant, zone: ZoneId,
    paint: TextPaint, width: Float): CharSequence {
    val styled = styledTodo(title.replace(taskWhitespace, " ").trim(), plan, false, mode, now, zone,
        stacked = true, compact = true)
    val split = styled.indexOf('\n')
    if (split < 0) return TextUtils.ellipsize(styled, paint, width, TextUtils.TruncateAt.END)
    val name = styled.subSequence(0, split)
    val metadata = styled.subSequence(split + 1, styled.length)
    val gap = "  "
    val gapWidth = paint.measureText(gap)
    val titleMinimum = minOf(Layout.getDesiredWidth(name, paint), paint.measureText("任务名…"))
    val metadataWidth = (width - gapWidth - titleMinimum).coerceAtLeast(0f)
    val fitted = TextUtils.ellipsize(metadata, paint, metadataWidth, TextUtils.TruncateAt.END)
    val remaining = (width - gapWidth - Layout.getDesiredWidth(fitted, paint)).coerceAtLeast(0f)
    return SpannableStringBuilder().append(TextUtils.ellipsize(name, paint, remaining, TextUtils.TruncateAt.END))
        .append(gap).append(fitted)
}
