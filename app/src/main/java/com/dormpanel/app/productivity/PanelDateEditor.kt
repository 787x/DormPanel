package com.dormpanel.app.productivity

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatButton
import androidx.core.graphics.ColorUtils
import com.dormpanel.app.appearance.AppearanceAware
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.schedule.ProductivityDate
import com.dormpanel.app.schedule.ProductivityDateEditor
import java.time.*
import java.time.format.DateTimeFormatter

internal class PanelDateEditor(parent: LinearLayout, private val original: ProductivityDate?, private val required: Boolean) :
    ProductivityDateEditor {
    private val context = parent.context
    private val zone = ZoneId.systemDefault()
    private val initial = original?.panelDeadlineTime(zone)
    private val initialDay = original?.onDate(zone)
    private var day = initialDay
    private var time = initial?.toLocalTime()
    private var picker: Dialog? = null
    private val dateButton = button(parent, "截止日期") { pickDate() }
    private val timeButton = button(parent, "截止时间") { pickTime() }
    private val clear = button(parent, "移除截止时间") {
        if (time != null) time = null else if (!required) day = null
        render()
    }

    init {
        render()
        parent.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { picker?.dismiss() }
        })
    }

    override fun value(): ProductivityDate? {
        val selectedDay = day
        require(!required || selectedDay != null) { "请选择日期" }
        if (selectedDay == initialDay && time == initial?.toLocalTime()) return original
        return selectedDay?.let { panelDeadline(it, time, zone) }
    }

    private fun pickDate() {
        val today = LocalDate.now(zone)
        val current = day ?: today
        fun apply(selected: LocalDate) { day = selected; render() }
        val dialog = DatePickerDialog(context, { _, year, month, date -> apply(LocalDate.of(year, month + 1, date)) },
            current.year, current.monthValue - 1, current.dayOfMonth)
        dialog.setButton(android.content.DialogInterface.BUTTON_NEUTRAL, "今天") { _, _ -> apply(today) }
        show(dialog)
    }

    private fun pickTime() {
        val now = ZonedDateTime.now(zone)
        val current = time ?: now.toLocalTime()
        show(TimePickerDialog(context, { _, hour, minute ->
            if (day == null) day = now.toLocalDate()
            time = LocalTime.of(hour, minute)
            render()
        }, current.hour, current.minute, android.text.format.DateFormat.is24HourFormat(context)))
    }

    private fun show(dialog: Dialog) {
        picker?.dismiss()
        picker = dialog
        dialog.setOnDismissListener { if (picker === dialog) picker = null }
        dialog.show()
    }

    private fun render() {
        dateButton.text = day?.let { "日期  $it" } ?: if (required) "选择日期" else "选择截止日期"
        timeButton.text = time?.let { "时间  ${clockLabel.format(it)}" } ?: "添加具体时间（可选）"
        dateButton.contentDescription = day?.let { "截止日期，$it" } ?: "截止日期"
        timeButton.contentDescription = time?.let { "截止时间，${clockLabel.format(it)}" } ?: "截止时间"
        clear.visibility = if (time != null || day != null && !required) View.VISIBLE else View.GONE
        clear.text = if (time != null) "仅保留日期" else "移除截止日期"
        clear.contentDescription = clear.text
    }

    private fun button(parent: LinearLayout, label: String, click: () -> Unit) = PickerButton(context).apply {
        contentDescription = label
        setOnClickListener { click() }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * resources.displayMetrics.density).toInt() })
    }

    private class PickerButton(context: Context) : AppCompatButton(context), AppearanceAware {
        init {
            isAllCaps = false
            textSize = 19f
            minimumHeight = (52 * resources.displayMetrics.density).toInt()
            applyAppearance(AppearanceState())
        }

        override fun applyAppearance(state: AppearanceState) {
            val palette = PanelPalette.forMode(state.themeMode)
            backgroundTintList = null
            setTextColor(palette.accent)
            val shape = GradientDrawable().apply {
                cornerRadius = 10 * resources.displayMetrics.density
                setColor(ColorUtils.blendARGB(palette.surface, palette.accent, 0.12f))
                setStroke(resources.displayMetrics.density.toInt().coerceAtLeast(1),
                    ColorUtils.blendARGB(palette.surface, palette.accent, 0.35f))
            }
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(palette.accent, 48)), shape, null)
        }
    }
}

private val clockLabel = DateTimeFormatter.ofPattern("HH:mm")

private fun ProductivityDate.panelDeadlineTime(zone: ZoneId): ZonedDateTime? =
    if (time == null) null else overdueBoundary(zone).minusMillis(1).atZone(zone)

internal fun ProductivityDate.panelDeadlineLabel(zone: ZoneId = ZoneId.systemDefault()): String =
    panelDeadlineTime(zone)?.let { "${it.toLocalDate()} ${clockLabel.format(it)}" } ?: date

internal fun panelDeadline(day: LocalDate, time: LocalTime?, zone: ZoneId): ProductivityDate {
    if (time == null) return ProductivityDate(day.toString())
    val offsets = zone.rules.getValidOffsets(day.atTime(time))
    require(offsets.isNotEmpty()) { "所选时间因夏令时切换而跳过，请选择其他时间" }
    val offset = offsets.first().id.let { if (it == "Z") "+00:00" else it }
    require(offset.length == 6) { "该日期的本地时区无法按分钟表示，请选择其他日期" }
    return ProductivityDate(day.toString(), clockLabel.format(time), offset)
}
