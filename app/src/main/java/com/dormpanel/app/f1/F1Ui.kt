package com.dormpanel.app.f1

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.PanelPalette
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class F1Ui(val context: Context, var palette: PanelPalette) {
    val red get() = if (Color.luminance(palette.background) < .35f) 0xffff6965.toInt() else 0xffa51d23.toInt()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun text(value: CharSequence, size: Float = 16f, secondary: Boolean = false, lines: Int = Int.MAX_VALUE) =
        TextView(context).apply {
            text = value
            textSize = size
            maxLines = lines
            if (lines != Int.MAX_VALUE) ellipsize = TextUtils.TruncateAt.END
            setTextColor(if (secondary) palette.secondary else palette.text)
            includeFontPadding = false
            setPadding(0, dp(3), 0, dp(3))
        }
    fun number(value: String, size: Float) = text(value, size, lines = 1).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        fontFeatureSettings = "tnum"
    }
    fun heading(value: String, size: Float = 20f) = text(value, size, lines = 2).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    fun button(title: String, selected: Boolean = false, action: () -> Unit) = Button(context).apply {
        text = title
        textSize = 15f
        isAllCaps = false
        minHeight = dp(44)
        minimumHeight = dp(44)
        minWidth = dp(44)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        setTextColor(if (selected) red else palette.text)
        background = shape(if (selected) blend(palette.surface, red, .12f) else palette.surface, 9)
        setOnClickListener { action() }
    }
    fun shape(color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    fun panel(title: String? = null) = column().apply {
        background = shape(palette.surface)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        title?.let { addView(heading(it, 17f)) }
    }
    fun scroll(view: View) = ScrollView(context).apply {
        isFillViewport = false
        addView(view)
    }
    fun within(row: LinearLayout, view: View, weight: Float = 1f, gap: Int = 8) {
        row.addView(view, LinearLayout.LayoutParams(0, -1, weight).apply {
            if (row.childCount > 0) marginStart = dp(gap)
        })
    }
    fun tableRow(values: List<String>, weights: List<Float>, header: Boolean = false, highlighted: Boolean = false,
                 action: (() -> Unit)? = null) = row().apply {
        minimumHeight = dp(if (header) 34 else 42)
        if (header || highlighted) background = shape(blend(palette.surface, red, if (highlighted) .12f else .06f), 5)
        values.zip(weights).forEachIndexed { index, (value, weight) ->
            addView(text(value, if (header) 13f else 16f, secondary = header, lines = 2).apply {
                fontFeatureSettings = "tnum"
                if (index == 0) setPadding(dp(8), dp(3), 0, dp(3))
            }, LinearLayout.LayoutParams(0, -2, weight))
        }
        action?.let { setOnClickListener { it() }; isFocusable = true }
    }
    fun choose(title: String, options: List<String>, select: (Int) -> Unit) = AlertDialog.Builder(context)
        .setTitle(title).setItems(options.toTypedArray()) { _, which -> select(which) }.setNegativeButton("取消", null).show()

    fun link(label: String, url: String) = button(label) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    fun bar(fraction: Float, color: Int = red): View = FrameLayout(context).apply {
        minimumHeight = dp(4)
        background = shape(blend(palette.surface, palette.text, .12f), 4)
        val fill = View(context).apply { background = shape(color, 4) }
        addView(fill, FrameLayout.LayoutParams(0, -1))
        addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                fill.layoutParams = fill.layoutParams.apply { width = ((right - left) * fraction.coerceIn(0f, 1f)).toInt() }
            }
        }
    }

    fun status(state: F1DataState) = buildString {
        append(state.availability.label)
        state.refresh?.let { append(" · ").append(it.label) }
        state.scoring?.let { append(" · ").append(it.label()) }
        if (state.scoringConflict) append(" · 计分差异未确认")
        state.snapshot?.let { append(" · ").append(it.at.atZone(ZoneId.systemDefault()).format(updateTime)) }
        state.retryAt?.takeIf { it != java.time.Instant.MAX }?.let {
            append(" · ").append(it.atZone(ZoneId.systemDefault()).format(updateTime)).append(" 后重试")
        }
    }

    fun boardStatus(year: Int, state: F1DataState, compact: Boolean = false): String {
        if (state.rows.isEmpty()) return status(state)
        return listOfNotNull(
            year.toString(), state.snapshot?.lastRound?.let { "R$it 后" } ?: "截止轮次未知",
            "防剧透".takeIf { state.safeHistory },
            state.availability.label.takeUnless { state.availability == F1Availability.READY },
            "缓存过期".takeIf { state.stale && state.availability != F1Availability.STALE },
            "计分差异未确认".takeIf { state.scoringConflict }
                ?: state.scoring?.let { if (compact) it.compactLabel() else it.label() },
        ).joinToString(" · ")
    }

    private companion object {
        val updateTime = DateTimeFormatter.ofPattern("MM-dd HH:mm")
    }
}

internal fun blend(background: Int, foreground: Int, ratio: Float) = Color.rgb(
    (Color.red(background) * (1 - ratio) + Color.red(foreground) * ratio).toInt(),
    (Color.green(background) * (1 - ratio) + Color.green(foreground) * ratio).toInt(),
    (Color.blue(background) * (1 - ratio) + Color.blue(foreground) * ratio).toInt(),
)

internal fun f1SeriesColor(index: Int, palette: PanelPalette): Int {
    val hues = floatArrayOf(2f, 199f, 145f, 40f, 275f, 326f, 174f, 23f)
    return Color.HSVToColor(floatArrayOf(hues[index % hues.size], .79f,
        if (Color.luminance(palette.background) < .35f) .96f else .58f))
}

internal fun f1TeamColor(id: String?, year: Int?, palette: PanelPalette): Int {
    val hue = if (year in 2024..2025) when (id) {
        "ferrari" -> 0f
        "mclaren" -> 29f
        "mercedes" -> 170f
        "red_bull" -> 227f
        "aston_martin" -> 151f
        "williams" -> 210f
        "alpine" -> 329f
        "haas" -> 355f
        "sauber" -> 103f
        "rb" -> 240f
        else -> null
    } else null
    return if (hue == null) palette.secondary else Color.HSVToColor(floatArrayOf(hue, .76f,
        if (Color.luminance(palette.background) < .35f) .96f else .55f))
}

private fun F1ScoringState.compactLabel() =
    if (confirmation == F1ScoringConfirmation.CONFIRMED) "计分已确认" else "计分未确认"

private fun F1ScoringState.label(): String = when (execution) {
    F1ScoringExecution.MANUAL -> "等待手动检查 · ${compactLabel()}"
    F1ScoringExecution.QUEUED -> "待查榜单 · ${compactLabel()}"
    F1ScoringExecution.RUNNING -> "正在检查榜单 · ${compactLabel()}"
    F1ScoringExecution.RESPONSE -> "已取得榜单 · ${compactLabel()}"
    F1ScoringExecution.BACKOFF -> "榜单检查退避 · ${compactLabel()}"
    F1ScoringExecution.COMPLETE -> "已完成检查 · ${compactLabel()}"
    F1ScoringExecution.FAILED -> "榜单检查失败 · ${compactLabel()}"
}

internal fun boardLeaderLabel(state: F1DataState, champion: Boolean): String =
    if (champion) "年度冠军"
    else state.snapshot?.lastRound?.let { "截至 R$it 的积分榜首" } ?: "赛季积分榜首"
