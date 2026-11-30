package com.dormpanel.app.dashboard.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import com.dormpanel.app.data.*
import java.text.NumberFormat
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

internal fun historyNumber(value: Double): String = NumberFormat.getNumberInstance().apply {
    maximumFractionDigits = 2
}.format(value)

internal class SensorHistoryPanel(context: Context, private val compact: Boolean) :
    LinearLayout(context), AppearanceAware {
    private val heading = TextView(context).apply {
        textSize = if (compact) 13f else 16f
        maxLines = if (compact) 2 else 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val summary = TextView(context).apply { textSize = if (compact) 12f else 15f; maxLines = 1 }
    private val chart = SensorHistoryChart(context)
    private var source: HaCardData? = null
    private var scope: String? = null
    private var id: String? = null
    private var range = HistoryRange.DAY
    private var cancel: (() -> Unit)? = null
    private var model: HistoryResult? = null

    init {
        orientation = VERTICAL
        addView(heading)
        addView(chart, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(summary)
        chart.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        render()
    }

    fun bind(source: HaCardData?, id: String?, range: HistoryRange = HistoryRange.DAY) {
        if (this.source === source && this.scope == source?.scope && this.id == id && this.range == range) return
        cancel?.invoke()
        cancel = null
        this.source = source
        scope = source?.scope
        this.id = id
        this.range = range
        model = null
        render()
        subscribeIfVisible()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        subscribeIfVisible()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) subscribeIfVisible() else unsubscribe()
    }

    override fun onDetachedFromWindow() {
        unsubscribe()
        super.onDetachedFromWindow()
    }

    private fun subscribeIfVisible() {
        val source = source ?: return
        val id = id ?: return
        if (!isAttachedToWindow || windowVisibility != VISIBLE || cancel != null) return
        cancel = source.history(id, range) {
            model = it
            render()
        }
    }

    private fun unsubscribe() {
        cancel?.invoke()
        cancel = null
    }

    fun refreshHistory() { id?.let { source?.refreshHistory(it, range) } }

    private fun render() {
        val title = if (compact) range.label else id?.let { source?.entity(it)?.name }.orEmpty()
        val status = when (model?.status) {
            HistoryStatus.LOADING -> R.string.ha_history_loading
            HistoryStatus.READY -> null
            HistoryStatus.EMPTY -> R.string.ha_history_empty
            HistoryStatus.STALE -> R.string.ha_history_stale
            HistoryStatus.OFFLINE -> R.string.ha_offline
            HistoryStatus.AUTH -> R.string.ha_history_auth
            HistoryStatus.DENIED -> R.string.ha_history_denied
            HistoryStatus.RECORDER -> R.string.ha_history_recorder
            HistoryStatus.TIMEOUT -> R.string.ha_timed_out
            HistoryStatus.TOO_LARGE -> R.string.ha_history_large
            HistoryStatus.RATE_LIMITED -> R.string.ha_history_rate_limited
            HistoryStatus.FAILED -> R.string.ha_history_failed
            null -> R.string.ha_history_no_binding
        }
        val history = model?.history
        val unitNote = if (history?.unitChanged == true) context.getString(R.string.ha_history_unit) else null
        val cached = if (history != null && model?.status !in setOf(HistoryStatus.READY, HistoryStatus.STALE))
            context.getString(R.string.ha_history_stale) else null
        heading.text = listOfNotNull(title.ifBlank { null }, status?.let(context::getString), cached, unitNote).joinToString(" · ")
        chart.series = history
        val low = history?.points?.minOfOrNull { it.value }
        val high = history?.points?.maxOfOrNull { it.value }
        summary.text = if (history != null && low != null && high != null)
            context.getString(R.string.ha_history_extrema, historyNumber(low), historyNumber(high), history.unit).trimEnd() else ""
        summary.visibility = if (summary.text.isEmpty()) GONE else VISIBLE
    }

    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        heading.setTextColor(palette.secondary)
        summary.setTextColor(palette.secondary)
        chart.applyAppearance(state)
    }
}

private class SensorHistoryChart(context: Context) : View(context), AppearanceAware {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val density = resources.displayMetrics.density
    var series: SensorHistory? = null
        set(value) {
            if (field != value) {
                field = value
                val seconds = value?.let { it.end.epochSecond - it.start.epochSecond } ?: 0
                val format = when {
                    seconds > 86_400 -> "M/d"
                    seconds >= 86_400 -> "M/d HH:mm"
                    else -> "HH:mm"
                }
                val formatter = DateTimeFormatter.ofPattern(format).withZone(ZoneId.systemDefault())
                leftLabel = value?.let { formatter.format(it.start) }.orEmpty()
                rightLabel = value?.let { formatter.format(it.end) }.orEmpty()
                invalidate()
            }
        }
    private var leftLabel = ""
    private var rightLabel = ""
    private var palette = PanelPalette.forMode(ThemeMode.DARK)

    override fun applyAppearance(state: AppearanceState) {
        palette = PanelPalette.forMode(state.themeMode)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val history = series ?: return
        if (history.points.isEmpty() || width <= 0 || height < 12 * density) return
        val low = history.points.minOf { it.value }
        val high = history.points.maxOf { it.value }
        val scale = maxOf(abs(low), abs(high), java.lang.Double.MIN_NORMAL)
        val minimum = low / scale
        val amplitude = high / scale - minimum
        val showTicks = height >= 44 * density && width >= 80 * density
        val top = 4 * density
        val bottom = height - if (showTicks) 18 * density else 4 * density
        val left = 3 * density
        val right = width - left
        paint.color = palette.secondary
        paint.strokeWidth = density
        canvas.drawLine(left, bottom, right, bottom, paint)
        if (showTicks) {
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
            canvas.drawText(leftLabel, left, height - 2 * density, paint)
            canvas.drawText(rightLabel, right - paint.measureText(rightLabel), height - 2 * density, paint)
        }
        paint.color = palette.accent
        paint.strokeWidth = 2 * density
        val span = history.end.toEpochMilli() - history.start.toEpochMilli()
        path.reset()
        var segment = -1
        history.points.forEach { point ->
            val x = left + (right - left) * (point.at.toEpochMilli() - history.start.toEpochMilli()) / span
            val ratio = if (amplitude <= 0.0) 0.5 else (point.value / scale - minimum) / amplitude
            val y = bottom - (bottom - top) * ratio.toFloat()
            if (segment != point.segment) {
                path.moveTo(x, y)
                if (!point.boundary) canvas.drawCircle(x, y, 2 * density, paint)
                segment = point.segment
            } else path.lineTo(x, y)
        }
        paint.style = Paint.Style.STROKE
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }
}
