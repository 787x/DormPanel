package com.dormpanel.app.schedule

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Button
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

class TodoPlanFields(private val parent: LinearLayout, private val plan: TodoPlan,
    dateEditor: ProductivityDateEditorFactory = ::ProductivityDateFields) {
    private val date = if (plan.rule.zone != null) ProductivityDateFields(parent, plan.anchor)
        else dateEditor(parent, plan.anchor, false)
    private val priority = parent.productivitySelect("优先级", TodoPriority.entries.map { it.label }, plan.priority.ordinal)
    private val repeat = parent.productivitySelect("重复", TodoRepeat.entries.map { it.label }, plan.repeat.ordinal)

    private fun input(label: String, value: String) = EditText(parent.context).apply {
        hint = label
        contentDescription = label
        setSingleLine(true)
        minimumHeight = productivityTouchHeight(context)
        setText(value)
        this@TodoPlanFields.parent.addView(this)
    }
    private val interval = input("间隔 N（1–365）", plan.rule.interval.toString())
    private val weekdays = "一二三四五六日".mapIndexed { index, day -> CheckBox(parent.context).apply {
        text = "星期$day"
        minHeight = productivityTouchHeight(context)
        isChecked = plan.rule.weekdays and (1 shl index) != 0
        this@TodoPlanFields.parent.addView(this)
    } }
    private val monthEnd = CheckBox(parent.context).apply {
        text = "每月最后一天"
        minHeight = productivityTouchHeight(context)
        isChecked = plan.rule.monthEnd
        this@TodoPlanFields.parent.addView(this)
    }
    private val until = input("截至日期 YYYY-MM-DD（含当天）", plan.rule.until.orEmpty())
    private val count = input("结束次数（日期与次数任选一项）", plan.rule.count?.toString().orEmpty())
    private val zone = input("固定当地时间的 IANA 时区，例如 Asia/Shanghai（留空按 UTC 偏移）", plan.rule.zone.orEmpty())

    init {
        fun updateOptions() {
            val frequency = TodoRepeat.entries[repeat.selectedItemPosition.coerceAtLeast(0)]
            for (field in listOf(interval, until, count, zone)) {
                field.visibility = if (frequency == TodoRepeat.NONE) View.GONE else View.VISIBLE
            }
            weekdays.forEach { it.visibility = if (frequency == TodoRepeat.WEEKLY) View.VISIBLE else View.GONE }
            monthEnd.visibility = if (frequency == TodoRepeat.MONTHLY) View.VISIBLE else View.GONE
        }
        repeat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateOptions()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        updateOptions()
        parent.addView(TextView(parent.context).apply {
            text = "每周可勾选多个星期，留空按起始日。结束日期和次数均留空时永不结束。修改日期或重复规则后从第一期开始。"
        })
        val preview = TextView(parent.context).apply { text = plan.label(false) }
        parent.addView(Button(parent.context).apply {
            text = "预览当前及下期"
            setOnClickListener {
                preview.text = runCatching { plan.edited(value()).label(false).ifEmpty { "无截止日期" } }
                    .getOrElse { it.message ?: "规则无效" }
            }
        })
        parent.addView(preview)
    }

    fun value(): TodoPlan {
        val frequency = TodoRepeat.entries[repeat.selectedItemPosition]
        fun EditText.optional() = text.toString().trim().ifEmpty { null }
        fun String.number() = toIntOrNull() ?: error("请输入有效正整数")
        val anchor = date.value()
        val rule = if (frequency == TodoRepeat.NONE) TodoRecurrence() else TodoRecurrence(
            interval.optional()?.number() ?: error("请输入重复间隔"),
            if (frequency == TodoRepeat.WEEKLY) weekdays.indices.sumOf { if (weekdays[it].isChecked) 1 shl it else 0 } else 0,
            frequency == TodoRepeat.MONTHLY && monthEnd.isChecked,
            until.optional(), count.optional()?.number(), zone.optional())
        return TodoPlan(anchor, TodoPriority.entries[priority.selectedItemPosition], frequency, rule = rule)
    }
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
