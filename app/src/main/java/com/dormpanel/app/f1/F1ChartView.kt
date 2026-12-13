package com.dormpanel.app.f1

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import com.dormpanel.app.appearance.PanelPalette
import kotlin.math.roundToInt

internal data class F1PlotPoint(val x: Int, val value: Double, val label: String = "", val marked: Boolean = false)
internal data class F1PlotSeries(val label: String, val points: List<F1PlotPoint>, val color: Int)

internal class F1ChartView(
    context: Context, private val palette: PanelPalette, private val range: IntRange,
    private val series: List<F1PlotSeries>, private val axis: String, private val format: (Double) -> String,
    private val ascendingDown: Boolean = false, private val timeline: Boolean = false,
    private val onSelected: (Int) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private val points = series.flatMap { it.points }.filter { it.x in range }
    private val low = if (ascendingDown && !timeline) 1.0 else points.minOfOrNull { it.value } ?: 0.0
    private val high = points.maxOfOrNull { it.value } ?: 1.0
    private var marker: Int? = null
    private val left get() = 68 * density
    private val right get() = width - 28 * density
    private val top get() = 24 * density
    private val bottom get() = height - 34 * density
    private fun x(value: Int) = left + (right - left) * (value - range.first) / (range.last - range.first).coerceAtLeast(1)
    private fun y(value: Double): Float {
        if (timeline) {
            return top + (bottom - top) * (value.toFloat() + .5f) / series.size.coerceAtLeast(1)
        }
        val fraction = if (high == low) .5 else ((value - low) / (high - low))
        return top + (bottom - top) * (if (ascendingDown) fraction else 1 - fraction).toFloat()
    }
    init {
        isFocusable = true
        isClickable = true
        contentDescription = "$axis · ${series.joinToString { it.label }}。点击或拖动查看记录"
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val ticks = if (timeline) series.indices.map { it.toDouble() to series[it].label.take(8) }
        else if (high == low) listOf(low to format(low))
        else if (ascendingDown) {
            val step = ((high - low).toInt() / 5).coerceAtLeast(1)
            (low.toInt()..high.toInt() step step).map { it.toDouble() to format(it.toDouble()) }
        } else (0..4).map { low + (high - low) * it / 4 }.map { it to format(it) }
        paint.strokeWidth = density
        for ((value, label) in ticks) {
            paint.color = blend(palette.background, palette.secondary, .35f)
            canvas.drawLine(left, y(value), right, y(value), paint)
            paint.color = palette.secondary
            canvas.drawText(label, 2 * density, y(value) + 4 * density, paint)
        }
        val step = ((range.last - range.first) / 8).coerceAtLeast(1)
        paint.color = palette.secondary
        for (i in range step step) canvas.drawText(i.toString(), x(i) - 7 * density, bottom + 15 * density, paint)
        canvas.drawText(axis, left, height - 2 * density, paint)
        for (line in series) {
            paint.color = line.color
            paint.strokeWidth = 2 * density
            var previous: F1PlotPoint? = null
            line.points.filter { it.x in range }.forEach { point ->
                val old = previous
                if (!timeline && old != null && old.x + 1 == point.x) {
                    canvas.drawLine(x(old.x), y(old.value), x(point.x), y(point.value), paint)
                }
                canvas.drawCircle(x(point.x), y(point.value), (if (timeline || point.marked) 5.5f else 2.2f) * density, paint)
                if (point.marked) {
                    paint.color = palette.background
                    canvas.drawCircle(x(point.x), y(point.value), 3 * density, paint)
                    paint.color = line.color
                }
                if (timeline) {
                    val pointX = x(point.x)
                    val labelWidth = paint.measureText(point.label)
                    val gap = 7 * density
                    val labelX = if (pointX + gap + labelWidth <= width - gap) pointX + gap else pointX - gap - labelWidth
                    canvas.drawText(point.label, labelX, y(point.value) - 4 * density, paint)
                }
                previous = point
            }
        }
        marker?.let {
            paint.color = palette.text
            paint.strokeWidth = density
            canvas.drawLine(x(it), top, x(it), bottom, paint)
        }
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                parent.requestDisallowInterceptTouchEvent(event.actionMasked != MotionEvent.ACTION_UP)
                val fraction = ((event.x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f)
                val next = range.first + ((range.last - range.first) * fraction).roundToInt()
                if (marker != next) { marker = next; onSelected(next); invalidate() }
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { parent.requestDisallowInterceptTouchEvent(false); return true }
        }
        return super.onTouchEvent(event)
    }
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
