package com.dormpanel.app.today

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import com.dormpanel.app.appearance.*
import com.dormpanel.app.schedule.*
import java.time.*

internal fun showReminderSettings(context: Context, appearance: AppearanceController,
    runtime: ReminderRuntime, requestPermission: () -> Unit) {
    val settings = runtime.settings()
    val panel = context.scheduleColumn().apply { setPadding(context.dp(24), 0, context.dp(24), context.dp(8)) }
    fun toggle(label: String, initial: Boolean) = Switch(context).apply {
        text = label
        textSize = 18f
        minHeight = context.dp(48)
        isChecked = initial
        panel.addView(this)
    }
    fun field(label: String, value: String, parent: LinearLayout = panel) = EditText(context).apply {
        hint = label
        contentDescription = label
        setText(value)
        setSingleLine(true)
        minHeight = context.dp(48)
        parent.addView(this, if (parent == panel) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
    }
    fun lead(label: String, value: Int?, choices: List<Int> = ReminderSettings.allowedLead, optional: Boolean = true): Spinner {
        val row = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        panel.addView(row)
        row.addView(context.scheduleLabel(label, 18f), LinearLayout.LayoutParams(0, -2, 1f))
        return Spinner(context).apply {
            contentDescription = label
            minimumHeight = context.dp(48)
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                (if (optional) listOf("关闭") else emptyList()) + choices.map {
                    when (it) { 0 -> "到期时"; 1440 -> "提前 1 天"; else -> "提前 $it 分钟" }
                })
            setSelection(choices.indexOf(value) + if (optional) 1 else 0)
            row.addView(this, LinearLayout.LayoutParams(context.dp(176), -2))
        }
    }
    val enabled = toggle("启用系统提醒", settings.enabled)
    val course = lead("课程提醒", settings.courseLead)
    val calendar = lead("有开始时间的日程", settings.calendarLead)
    val allDay = field("全天提醒时间 HH:mm（留空关闭）", settings.allDay?.toString().orEmpty())
    val supported = DeadlineReminder.allowed
    fun deadline(label: String, value: DeadlineReminder, twoStages: Boolean = false): () -> DeadlineReminder {
        val on = toggle("${label}提醒", value.enabled)
        val first = lead("$label · 第一阶段", value.lead, supported, optional = false)
        val second = if (twoStages) lead("$label · 第二阶段", value.second, supported) else null
        val dateAt = field("${label}仅日期事项的提醒时间 HH:mm", value.dateAt.toString())
        return {
            DeadlineReminder(on.isChecked, supported[first.selectedItemPosition],
                second?.let { supported.getOrNull(it.selectedItemPosition - 1) }, parsePanelTime(dateAt.text.toString()))
        }
    }
    val todo = deadline("待办", settings.todo)
    val selected = settings.todoSources.toMutableSet()
    val sourceLabel = context.scheduleLabel("已选择 ${selected.size} 个待办来源", 16f)
    panel.addView(sourceLabel)
    val sourceOptions = context.scheduleColumn().apply { visibility = View.GONE }
    panel.addView(context.scheduleButton("选择待办提醒来源") {
        if (sourceOptions.visibility == View.VISIBLE) {
            sourceOptions.visibility = View.GONE
        } else {
            sourceOptions.removeAllViews()
            sourceOptions.addView(context.scheduleLabel("正在读取待办来源…", 16f))
            sourceOptions.visibility = View.VISIBLE
            runtime.todoChoices { choices ->
                if (!sourceOptions.isAttachedToWindow) return@todoChoices
                val available = choices.map { it.first }.toSet()
                val options = choices + selected.filter { it !in available }.map { it to "来源暂不可用 · $it" }
                sourceOptions.removeAllViews()
                if (options.isEmpty()) sourceOptions.addView(context.scheduleLabel("没有可选择的待办来源。", 16f))
                for ((key, description) in options) sourceOptions.addView(CheckBox(context).apply {
                    text = description
                    minHeight = context.dp(48)
                    isChecked = key in selected
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(key) else selected.remove(key)
                        sourceLabel.text = "已选择 ${selected.size} 个待办来源"
                    }
                })
                applyAppearanceTree(sourceOptions, appearance.state)
            }
        }
    })
    panel.addView(sourceOptions)
    val homework = deadline("作业", settings.homework)
    val exam = deadline("考试", settings.exam, twoStages = true)
    panel.addView(context.scheduleLabel("仅日期事项按设置时间提醒。提前 1 天会使用前一民用日的同一时间。", 15f))
    val quiet = toggle("启用静默时段", settings.quiet != null)
    val quietRow = LinearLayout(context)
    panel.addView(quietRow)
    val quietFrom = field("静默开始", settings.quiet?.start?.toString() ?: "22:00", quietRow)
    val quietUntil = field("静默结束", settings.quiet?.end?.toString() ?: "07:00", quietRow)
    quietRow.visibility = if (quiet.isChecked) View.VISIBLE else View.GONE
    quiet.setOnCheckedChangeListener { _, isChecked -> quietRow.visibility = if (isChecked) View.VISIBLE else View.GONE }
    val allowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
    val disabled = runtime.disabledChannels()
    panel.addView(context.scheduleLabel(if (allowed) "系统已允许通知。" else "系统通知已关闭，允许通知后才能接收提醒。", 16f))
    if (disabled.isNotEmpty()) panel.addView(context.scheduleLabel("关闭的通知类别：${disabled.joinToString("、")}", 16f))
    if (!allowed || disabled.isNotEmpty()) {
        panel.addView(context.scheduleButton("打开系统通知设置") {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        })
    }
    if (runtime.schedulingUnavailable())
        panel.addView(context.scheduleLabel("系统闹钟调度失败，提醒暂不可用。重新打开应用后会再次尝试。", 16f))
    panel.addView(context.scheduleLabel("提醒时间可能因设备休眠和系统省电策略延后。过期提醒会自动跳过。", 15f))
    val error = context.scheduleLabel("", 16f)
    panel.addView(error)
    val dialog = AlertDialog.Builder(context).setTitle("系统提醒")
        .setView(ScrollView(context).apply { addView(panel) }).setNegativeButton("取消", null)
        .setPositiveButton("保存", null).show()
    dialog.matchActivityBrightness()
    dialog.window?.decorView?.let {
        it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
        applyAppearanceTree(it, appearance.state)
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        runCatching {
            val allDayAt = allDay.text.toString().trim().takeIf(String::isNotEmpty)?.let(::parsePanelTime)
            val quietTime = if (quiet.isChecked) TimeWindow(DayOfWeek.entries.toSet(),
                parsePanelTime(quietFrom.text.toString()), parsePanelTime(quietUntil.text.toString())) else null
            val next = ReminderSettings(enabled.isChecked, ReminderSettings.allowedLead.getOrNull(course.selectedItemPosition - 1),
                ReminderSettings.allowedLead.getOrNull(calendar.selectedItemPosition - 1), allDayAt, quietTime,
                todo(), homework(), exam(), selected.toSet())
            require(!next.enabled || next.courseLead != null || next.calendarEnabled || next.productivityEnabled) { "请至少启用一个提醒类别" }
            require(!next.enabled || !next.todo.enabled || next.todoSources.isNotEmpty()) { "请至少选择一个待办来源" }
            check(runtime.update(next)) { "保存失败，请重试" }
            next
        }.onFailure { error.text = it.message ?: "提醒设置无效" }.onSuccess {
            dialog.dismiss()
            if (it.enabled && Build.VERSION.SDK_INT >= 33 && !allowed) requestPermission()
        }
    }
}
