package com.dormpanel.app.schedule

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

fun interface ProductivityDateEditor {
    fun value(): ProductivityDate?
}

typealias ProductivityDateEditorFactory = (LinearLayout, ProductivityDate?, Boolean) -> ProductivityDateEditor

class ProductivityDateFields(private val parent: LinearLayout, date: ProductivityDate?, required: Boolean = false) : ProductivityDateEditor {
    private val day = input(if (required) "日期 YYYY-MM-DD" else "截止日期 YYYY-MM-DD（可留空）", date?.date)
    private val time = input("具体时间 HH:mm（可留空）", date?.time)
    private val offset = input("具体时间的 UTC 偏移，例如 +08:00", date?.offset)

    private fun input(label: String, value: String?) = EditText(parent.context).apply {
        hint = label
        setSingleLine(true)
        minimumHeight = productivityTouchHeight(context)
        setText(value.orEmpty())
        this@ProductivityDateFields.parent.addView(this)
    }

    override fun value(): ProductivityDate? {
        val day = day.text.toString().trim()
        val time = time.text.toString().trim().ifEmpty { null }
        val offset = offset.text.toString().trim().ifEmpty { null }
        require(day.isNotEmpty() || time == null && offset == null) { "具体时间需要日期" }
        return day.takeUnless(String::isEmpty)?.let { ProductivityDate(it, time, offset) }
    }
}

class TodoPlanFields(parent: LinearLayout, plan: TodoPlan,
    dateEditor: ProductivityDateEditorFactory = ::ProductivityDateFields) {
    private val date = dateEditor(parent, plan.anchor, false)
    private val priority = parent.productivitySelect("优先级", TodoPriority.entries.map { it.label }, plan.priority.ordinal)
    private val repeat = parent.productivitySelect("重复", TodoRepeat.entries.map { it.label }, plan.repeat.ordinal)

    fun value() = TodoPlan(date.value(), TodoPriority.entries[priority.selectedItemPosition], TodoRepeat.entries[repeat.selectedItemPosition])
}

internal fun productivityTouchHeight(context: Context) = (48 * context.resources.displayMetrics.density).toInt()

internal fun LinearLayout.productivitySelect(label: String, choices: List<String>, selected: Int) =
    Spinner(context, Spinner.MODE_DIALOG).apply {
        val name = TextView(context).apply { text = label }
        this@productivitySelect.addView(name)
        contentDescription = label
        prompt = label
        minimumHeight = productivityTouchHeight(context)
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, choices)
        setSelection(selected.coerceAtLeast(0))
        this@productivitySelect.addView(this)
    }
