package com.dormpanel.app.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.agent.core.AgentObservation

internal enum class AgentTone {
    NEUTRAL, ACTIVE, ATTENTION, ERROR, COMPLETE;

    fun color(palette: PanelPalette): Int {
        val dark = palette.background == Color.BLACK
        return when (this) {
            NEUTRAL -> palette.secondary
            ACTIVE -> palette.accent
            ATTENTION -> if (dark) 0xFFF8CB78.toInt() else 0xFF805000.toInt()
            ERROR -> if (dark) 0xFFFFACA6.toInt() else 0xFFA32222.toInt()
            COMPLETE -> if (dark) 0xFF8DDCB5.toInt() else 0xFF176542.toInt()
        }
    }
}

internal val AgentTaskUi.tone get() = when {
    waiting -> AgentTone.ATTENTION
    active -> AgentTone.ACTIVE
    task.endedAt == null -> AgentTone.NEUTRAL
    task.state == "FAILED" -> AgentTone.ERROR
    task.state == "COMPLETED" -> AgentTone.COMPLETE
    else -> AgentTone.NEUTRAL
}

internal val AgentTaskUi.compactStatus: String
    get() = when {
        waiting -> {
            val kinds = task.requests.map { it.kind }.toSet()
            when {
                kinds.size > 1 -> "多个待处理请求"
                ("PERMISSION" in kinds) || task.wait == "PERMISSION" -> "等待权限"
                ("INPUT" in kinds) || task.wait == "INPUT" -> "等待输入"
                else -> status
            }
        }
        task.endedAt != null || active -> status
        task.observation == AgentObservation.HISTORICAL -> "历史 · ${agentState(task.state)}"
        else -> "${agentState(task.state)} · 陈旧"
    }

internal fun alertTone(kind: String) = when (kind) {
    "PERMISSION", "INPUT" -> AgentTone.ATTENTION
    "FAILED", "OFFLINE" -> AgentTone.ERROR
    "COMPLETED" -> AgentTone.COMPLETE
    else -> AgentTone.NEUTRAL
}

internal fun mixAgentColor(base: Int, tint: Int, amount: Float): Int {
    fun blend(start: Int, end: Int) = (start + (end - start) * amount).toInt()
    return Color.rgb(blend(Color.red(base), Color.red(tint)), blend(Color.green(base), Color.green(tint)),
        blend(Color.blue(base), Color.blue(tint)))
}

internal fun Context.agentSurface(fill: Int, radius: Int = 12, border: Int? = null) = GradientDrawable().apply {
    cornerRadius = agentDp(radius).toFloat()
    setColor(fill)
    if (border != null) setStroke(agentDp(1), border)
}

internal fun Context.agentText(value: String, size: Float, color: Int, strong: Boolean = false, lines: Int? = null) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (strong) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        if (lines != null) {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

internal fun TextView.agentBadge(palette: PanelPalette, tone: AgentTone) {
    val ink = tone.color(palette)
    setTextColor(ink)
    background = context.agentSurface(mixAgentColor(palette.surface, ink, 0.14f), 8)
    setPadding(context.agentDp(9), context.agentDp(4), context.agentDp(9), context.agentDp(4))
}

internal fun Button.agentButtonStyle(palette: PanelPalette, selected: Boolean = false) {
    val ink = if (selected) palette.accent else palette.text
    val fill = mixAgentColor(palette.surface, ink, if (selected) 0.16f else 0.04f)
    textSize = 16f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setTextColor(ink)
    background = RippleDrawable(ColorStateList.valueOf(mixAgentColor(fill, ink, 0.28f)),
        context.agentSurface(fill, 9, palette.accent.takeIf { selected }), null)
    setPadding(context.agentDp(14), 0, context.agentDp(14), 0)
}

internal fun LinearLayout.agentGap(dp: Int) {
    val size = context.agentDp(dp)
    addView(android.widget.Space(context), if (orientation == LinearLayout.HORIZONTAL) size else 1,
        if (orientation == LinearLayout.VERTICAL) size else 1)
}

internal fun providerLabel(id: String) = when (id) {
    "codex" -> "Codex"
    "claude" -> "Claude Code"
    "antigravity" -> "Antigravity"
    "custom" -> "自定义 Agent"
    else -> id
}

internal fun planState(status: String) = when (status) {
    "pending" -> "待执行"
    "in_progress" -> "进行中"
    "completed" -> "已完成"
    "failed" -> "执行异常"
    "skipped" -> "已跳过"
    else -> "状态未知"
}
