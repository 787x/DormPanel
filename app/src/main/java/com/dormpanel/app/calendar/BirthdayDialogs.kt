package com.dormpanel.app.calendar

import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.schedule.dp
import com.dormpanel.app.schedule.scheduleButton
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel
import java.time.LocalDate
import java.util.UUID

internal class BirthdayDialogs(
    private val context: Context, private val appearance: AppearanceController, private val store: BirthdayStore,
) {
    private var open: AlertDialog? = null
    private val themed get() = calendarDialogContext(context, appearance.state.themeMode)
    private val rules = "公历 2 月 29 日在平年按 2 月 28 日。农历小月的三十按廿九，" +
        "没有同名闰月的年份按普通月。农历按东八区日期计算。"

    fun close() { open?.dismiss(); open = null }

    private fun show(builder: AlertDialog.Builder): AlertDialog {
        close()
        return builder.show().also {
            open = it
            it.applyCalendarAppearance(appearance)
            for (button in listOf(-1, -2, -3)) it.getButton(button)?.minimumHeight = context.dp(48)
        }
    }

    fun display(settings: CalendarDisplaySettings, date: LocalDate) {
        val ctx = themed
        val body = ctx.scheduleColumn()
        CalendarDisplaySettings.Option.entries.forEach { option ->
            body.addView(CheckBox(ctx).apply {
                text = option.label
                textSize = 18f
                minimumHeight = context.dp(48)
                isChecked = settings.shows(option)
                setOnCheckedChangeListener { _, checked ->
                    if (!settings.set(option, checked)) storageError()
                }
            })
        }
        body.addView(ctx.scheduleButton("生日管理") { manage(date) })
        show(AlertDialog.Builder(ctx).setTitle("日历显示").setView(body).setPositiveButton("关闭", null))
    }

    fun manage(date: LocalDate) {
        val ctx = themed
        val records = store.records()
        val builder = AlertDialog.Builder(ctx).setTitle("生日管理")
            .setPositiveButton("添加生日") { _, _ -> edit(date, null, true) }
            .setNegativeButton("关闭", null)
        if (records.isEmpty()) builder.setMessage("还没有生日。")
        else builder.setItems(records.map { "${it.name} · ${it.dateLabel}" }.toTypedArray()) { _, index ->
            details(records[index].id, date, fromManager = true)
        }
        show(builder)
    }

    fun details(id: String, date: LocalDate, occurrence: BirthdayOccurrence? = null, fromManager: Boolean = false) {
        val record = store.records().firstOrNull { it.id == id } ?: return
        val ctx = themed
        val body = ctx.scheduleColumn()
        body.addView(ctx.scheduleLabel(buildString {
            append(record.dateLabel)
            record.birthYear?.let { append("\n出生年份 ${it}年") }
            occurrence?.let {
                append("\n本次 ∙ ${it.date}")
                it.age?.let { age -> append(" · ${age}岁") }
            }
            if (record.notes.isNotBlank()) append("\n").append(record.notes)
        }, 18f))
        body.addView(ctx.scheduleLabel(rules, 16f))
        show(AlertDialog.Builder(ctx).setTitle("${record.name}的生日").setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton("编辑") { _, _ -> edit(date, record, fromManager) }
            .setNeutralButton("删除") { _, _ -> confirmDelete(record, date, occurrence, fromManager) }
            .setNegativeButton(if (fromManager) "返回管理" else "关闭") { _, _ -> if (fromManager) manage(date) })
    }

    private fun confirmDelete(record: Birthday, date: LocalDate,
        occurrence: BirthdayOccurrence?, fromManager: Boolean,
    ) {
        show(AlertDialog.Builder(themed).setTitle("删除生日")
            .setMessage("删除「${record.name}」的生日记录？")
            .setNegativeButton("取消") { _, _ -> details(record.id, date, occurrence, fromManager) }
            .setPositiveButton("确认删除") { _, _ ->
                if (!store.delete(record.id)) storageError()
                if (fromManager) manage(date)
            })
    }

    private fun edit(date: LocalDate, record: Birthday?, fromManager: Boolean) {
        val ctx = themed
        val body = ctx.scheduleColumn().apply { isFocusableInTouchMode = true }
        fun field(label: String, value: String, max: Int, number: Boolean = false, multiline: Boolean = false) =
            EditText(ctx).apply {
                hint = label
                contentDescription = label
                minimumHeight = ctx.dp(48)
                inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or
                    if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                filters = arrayOf(InputFilter.LengthFilter(max))
                setSingleLine(!multiline)
                setText(value)
            }
        val name = field("姓名", record?.name.orEmpty(), 80)
        val lunar = CheckBox(ctx).apply {
            text = "采用农历（取消勾选为公历）"
            isChecked = record?.calendar == BirthdayCalendar.LUNAR
            minimumHeight = ctx.dp(48)
        }
        val leap = CheckBox(ctx).apply {
            text = "闰月"
            isChecked = record?.leapMonth == true
            minimumHeight = ctx.dp(48)
            visibility = if (lunar.isChecked) android.view.View.VISIBLE else android.view.View.GONE
        }
        lunar.setOnCheckedChangeListener { _, checked ->
            leap.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
        }
        val month = field("月份", (record?.month ?: date.monthValue).toString(), 2, number = true)
        val day = field("日期", (record?.day ?: date.dayOfMonth).toString(), 2, number = true)
        val year = field("出生年份（可选）", record?.birthYear?.toString().orEmpty(), 4, number = true)
        val notes = field("备注（可选）", record?.notes.orEmpty(), 500, multiline = true)
        val dates = LinearLayout(ctx)
        listOf("月" to month, "日" to day, "出生年份（可选）" to year).forEach { (label, field) ->
            val column = ctx.scheduleColumn()
            column.addView(ctx.scheduleLabel(label, 16f))
            column.addView(field)
            dates.addView(column, LinearLayout.LayoutParams(0, -2, if (field == year) 2f else 1f))
        }
        val error = ctx.scheduleLabel("", 16f)
        listOf(name, lunar, leap, dates, notes, ctx.scheduleLabel(rules, 16f), error).forEach { body.addView(it) }
        body.requestFocus()
        val dialog = show(AlertDialog.Builder(ctx).setTitle(if (record == null) "添加生日" else "编辑生日")
            .setView(ScrollView(ctx).apply { addView(body) })
            .setNegativeButton("取消") { _, _ -> if (fromManager) manage(date) }
            .setPositiveButton("保存", null))
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val result = runCatching {
                val rawYear = year.text.toString()
                Birthday(record?.id ?: UUID.randomUUID().toString(), name.text.toString().trim(),
                    if (lunar.isChecked) BirthdayCalendar.LUNAR else BirthdayCalendar.GREGORIAN,
                    month.text.toString().toIntOrNull() ?: 0, day.text.toString().toIntOrNull() ?: 0,
                    lunar.isChecked && leap.isChecked, if (rawYear.isBlank()) null else rawYear.toInt(),
                    notes.text.toString())
            }
            result.onSuccess {
                if (store.save(it)) {
                    dialog.dismiss()
                    if (fromManager) manage(date)
                } else error.text = "无法保存生日，请重试。"
            }.onFailure { error.text = it.message ?: "生日日期无效。" }
        }
    }

    private fun storageError() = Toast.makeText(context, "无法保存更改，请重试。", Toast.LENGTH_LONG).show()
}
