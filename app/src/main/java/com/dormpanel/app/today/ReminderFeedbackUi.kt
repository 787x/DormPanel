package com.dormpanel.app.today

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.R
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.schedule.dp
import com.dormpanel.app.schedule.scheduleButton
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel
import java.time.ZoneId

internal class ReminderCard(
    private val layer: FrameLayout,
    private val appearance: AppearanceController,
    private val viewEvents: (List<ReminderEvent>) -> Boolean,
    private val dismissEvents: (List<ReminderEvent>) -> Boolean,
    private val onVisibilityChanged: () -> Unit = {},
) {
    private val context = layer.context
    private var events = emptyList<ReminderEvent>()
    private var card: LinearLayout? = null
    private var edge: ValueAnimator? = null
    private val expire = Runnable { hide(animate = true) }
    private val bounds = Rect()

    val showing get() = card != null

    fun contains(x: Float, y: Float) = card?.getGlobalVisibleRect(bounds) == true &&
        bounds.contains(x.toInt(), y.toInt())

    fun show(incoming: List<ReminderEvent>, preview: Boolean = false): Boolean {
        if (incoming.isEmpty() || !layer.isAttachedToWindow) return false
        val newCard = card == null || events.isEmpty() || preview
        val group = (if (newCard) incoming else events + incoming).distinctBy { it.id }
        if (newCard && card != null) hide()
        events = group
        val root = card ?: context.scheduleColumn().also {
            it.id = R.id.reminder_card
            it.isClickable = true
            it.elevation = context.dp(8).toFloat()
            val width = minOf(context.dp(354), context.resources.displayMetrics.widthPixels - context.dp(48))
            layer.addView(it, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = context.resources.getDimensionPixelSize(R.dimen.system_top_edge_gesture_zone) + context.dp(18)
                marginEnd = context.dp(24)
            })
            card = it
        }
        val palette = PanelPalette.forMode(appearance.state.themeMode)
        val border = GradientDrawable().apply {
            setColor(palette.surface)
            cornerRadius = context.dp(20).toFloat()
            setStroke(context.dp(1), palette.accent)
        }
        root.background = border
        root.setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(10))
        root.removeAllViews()
        val first = group.first()
        val multiple = group.size > 1
        val zone = ZoneId.systemDefault()
        val caption = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        caption.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_schedule_reminder)
            imageTintList = ColorStateList.valueOf(palette.accent)
        }, LinearLayout.LayoutParams(context.dp(23), context.dp(23)).apply { marginEnd = context.dp(9) })
        val category = when {
            preview -> "预览 · ${first.kind.label}提醒"
            multiple -> "你有 ${group.size} 项新提醒"
            else -> "${first.kind.label}提醒"
        }
        caption.addView(label(category, 17f, palette.accent, 1, bold = true))
        root.addView(caption)
        val title = label(first.title.ifBlank { "无标题" }, 24f, palette.text, 2, bold = true)
        root.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        val detail = listOf(first.timing(zone), first.detail).filter { it.isNotBlank() }.joinToString(" · ")
        root.addView(label(detail, 16f, palette.secondary, 2))
        if (multiple) {
            val next = group[1]
            val extra = if (group.size > 2) " 等 ${group.size - 1} 项" else ""
            root.addView(label("${next.kind.label} · ${next.title}$extra", 15f, palette.secondary, 1))
        }
        val actions = LinearLayout(context).apply { gravity = Gravity.END }
        actions.addView(context.scheduleButton("知道了") {
            if (events !== group) return@scheduleButton
            if (preview || dismissEvents(group)) hide(animate = true)
            else Toast.makeText(context, "保存已读状态失败，请重试", Toast.LENGTH_SHORT).show()
        }.apply { setTextColor(palette.text); backgroundTintList = ColorStateList.valueOf(palette.surface) })
        actions.addView(context.scheduleButton(if (multiple) "查看记录" else "查看") {
            if (events !== group) return@scheduleButton
            if (preview || viewEvents(group)) hide(animate = true)
            else Toast.makeText(context, "保存已读状态失败，请重试", Toast.LENGTH_SHORT).show()
        }.apply { setTextColor(palette.surface); backgroundTintList = ColorStateList.valueOf(palette.accent) })
        root.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        if (newCard) {
            root.alpha = 0f
            root.translationY = -context.dp(8).toFloat()
            root.animate().alpha(1f).translationY(0f).setDuration(240).start()
            edge = ValueAnimator.ofArgb(palette.accent, (palette.accent and 0x00FFFFFF) or 0x42000000).apply {
                duration = 260
                addUpdateListener { border.setStroke(context.dp(2), it.animatedValue as Int) }
                start()
            }
            root.announceForAccessibility("$category，${first.title}")
            // A burst can update the contents without extending the lifetime of the card.
            layer.postDelayed(expire, 10_000)
        } else {
            edge?.cancel()
            border.setStroke(context.dp(2), (palette.accent and 0x00FFFFFF) or 0x42000000)
        }
        onVisibilityChanged()
        return true
    }

    private fun label(text: String, size: Float, color: Int, lines: Int, bold: Boolean = false): TextView =
        context.scheduleLabel(text, size).apply {
            setTextColor(color)
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun hide(animate: Boolean = false) {
        layer.removeCallbacks(expire)
        edge?.cancel()
        edge = null
        events = emptyList()
        val root = card ?: return
        root.animate().withEndAction(null).cancel()
        if (animate) {
            // Keep the fading view owned so pause/blackout can remove it immediately.
            root.animate().alpha(0f).setDuration(220).withEndAction {
                layer.removeView(root)
                if (card === root) card = null
                onVisibilityChanged()
            }.start()
        } else {
            layer.removeView(root)
            card = null
            onVisibilityChanged()
        }
    }
}

internal fun showReminderRecords(
    context: android.content.Context,
    appearance: AppearanceController,
    runtime: ReminderRuntime,
    ids: Set<String>? = null,
    open: (ReminderEvent) -> Unit,
): AlertDialog {
    val content = context.scheduleColumn().apply { setPadding(context.dp(22), 0, context.dp(22), context.dp(8)) }
    val scroll = android.widget.ScrollView(context).apply { addView(content) }
    val dialog = AlertDialog.Builder(context).setTitle("提醒记录").setView(scroll)
        .setNegativeButton("关闭", null).setNeutralButton("清理记录", null).show()
    dialog.matchActivityBrightness()
    var limit = 20
    var selected = ids
    val error = context.scheduleLabel("", 17f).apply {
        accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    fun showError() {
        error.text = "操作保存失败，请重试"
        Toast.makeText(context, error.text, Toast.LENGTH_SHORT).show()
    }
    fun render() {
        content.removeAllViews()
        val records = runtime.records()
        val warning = runtime.journalWarning()
        if (warning != null) {
            content.addView(context.scheduleLabel(warning, 18f))
            content.addView(context.scheduleButton("重试提醒存储") {
                runtime.retryJournal()
                if (runtime.journalWarning() == null) error.text = ""
                render()
            })
        }
        content.addView(error)
        val filtered = records.orEmpty().filter { selected?.contains(it.id) != false }
        val unread = records.orEmpty().count { !it.read }
        content.addView(context.scheduleLabel(
            if (records == null) "提醒记录暂不可读取" else "未读 $unread 项 · 最近 ${records.size} 项", 18f))
        if (selected != null) content.addView(context.scheduleButton("查看全部记录") { selected = null; render() })
        if (filtered.isEmpty() && records != null) content.addView(context.scheduleLabel("暂无提醒", 17f))
        for (event in filtered.take(limit)) {
            val zone = ZoneId.systemDefault()
            val fired = event.fired.atZone(zone)
            val title = context.scheduleLabel(
                "${if (event.read) "已读" else "未读"} · ${event.kind.label}   ${event.title}", 19f).apply {
                setPadding(0, context.dp(10), 0, 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                if (!event.read) setTypeface(typeface, Typeface.BOLD)
            }
            content.addView(title)
            content.addView(context.scheduleLabel(
                listOf(event.timing(zone), event.detail,
                    "提醒于 ${fired.toLocalDate()} ${fired.toLocalTime().withSecond(0).withNano(0)}")
                    .filter { it.isNotBlank() }.joinToString(" · "), 15f).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val actions = LinearLayout(context)
            actions.addView(context.scheduleButton("查看事项") {
                if (!runtime.acknowledge(setOf(event.id))) showError()
                else {
                    dialog.dismiss()
                    open(event)
                }
            })
            if (!event.read) actions.addView(context.scheduleButton("标为已读") {
                error.text = ""
                if (!runtime.acknowledge(setOf(event.id))) showError()
            })
            content.addView(actions)
        }
        if (filtered.size > limit) content.addView(context.scheduleButton("显示更多") { limit += 20; render() })
        val state = appearance.state
        dialog.window?.decorView?.setBackgroundColor(PanelPalette.forMode(state.themeMode).surface)
        applyAppearanceTree(content, state)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = records?.isNotEmpty() == true
    }
    val updates = runtime.observeRecords(::render)
    dialog.setOnDismissListener { updates.close() }
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        val clear = runtime.records().orEmpty().mapTo(hashSetOf()) { it.id }
        AlertDialog.Builder(context).setTitle("清理提醒记录")
            .setMessage("清理当前保存的提醒记录。已经触发的提醒仍会去重。")
            .setNegativeButton("取消", null).setPositiveButton("清理") { _, _ ->
                if (!runtime.clearRecords(clear)) showError()
            }.show().matchActivityBrightness()
    }
    render()
    return dialog
}
