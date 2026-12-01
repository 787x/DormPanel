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

internal const val TODO_UNAVAILABLE_WARNING = "当前无法提供待办提醒，已选来源均不可读取。"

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
    fun deadline(label: String, value: DeadlineReminder, twoStages: Boolean = false,
        onToggle: (Boolean) -> Unit = {}): () -> DeadlineReminder {
        val on = toggle("${label}提醒", value.enabled)
        on.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        val first = lead("$label · 第一阶段", value.lead, supported, optional = false)
        val second = if (twoStages) lead("$label · 第二阶段", value.second, supported) else null
        val dateAt = field("${label}仅日期事项的提醒时间 HH:mm", value.dateAt.toString())
        return {
            DeadlineReminder(on.isChecked, supported[first.selectedItemPosition],
                second?.let { supported.getOrNull(it.selectedItemPosition - 1) }, parsePanelTime(dateAt.text.toString()))
        }
    }
    val selected = settings.todoSources.toMutableSet()
    var choices: List<TodoReminderSource>? = null
    var todoEnabled = settings.todo.enabled
    val sourceLabel = context.scheduleLabel("", 16f)
    val unavailableLabel = context.scheduleLabel("", 16f)
    val sourceOptions = context.scheduleColumn().apply { visibility = View.GONE }
    fun readableCount() = choices.orEmpty().count { it.id in selected && it.availability == TodoReminderAvailability.READABLE }
    fun describeSources() {
        val readable = readableCount()
        val snapshot = choices
        sourceLabel.text = "已选择 ${selected.size} 个待办来源 · 当前可读取 ${if (snapshot == null) "核对中" else readable}"
        unavailableLabel.text = buildList {
            if (todoEnabled && snapshot != null && readable == 0) add(TODO_UNAVAILABLE_WARNING)
            snapshot.orEmpty().filter { it.id in selected && it.availability != TodoReminderAvailability.READABLE }
                .forEach { add("${it.label} · ${it.availability.reason}") }
        }.joinToString("\n")
        unavailableLabel.visibility = if (unavailableLabel.text.isEmpty()) View.GONE else View.VISIBLE
    }
    val todo = deadline("待办", settings.todo, onToggle = { todoEnabled = it; describeSources() })
    panel.addView(sourceLabel)
    panel.addView(unavailableLabel)
    fun renderChoices() {
        describeSources()
        if (sourceOptions.visibility != View.VISIBLE) return
        sourceOptions.removeAllViews()
        val snapshot = choices
        if (snapshot.isNullOrEmpty()) sourceOptions.addView(context.scheduleLabel(
            if (snapshot == null) "正在读取待办来源…" else "没有可选择的待办来源，请先创建任务。", 16f))
        for (choice in snapshot.orEmpty()) sourceOptions.addView(CheckBox(context).apply {
            text = if (choice.availability == TodoReminderAvailability.READABLE) choice.label
                else "${choice.label} · ${choice.availability.reason}"
            minHeight = context.dp(48)
            isChecked = choice.id in selected
            setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(choice.id) else selected.remove(choice.id)
                describeSources()
            }
        })
        applyAppearanceTree(sourceOptions, appearance.state)
    }
    var loadGeneration = 0
    fun refreshSources() {
        val request = ++loadGeneration
        runtime.todoChoices(selected.toSet()) { result ->
            if (request == loadGeneration && sourceLabel.isAttachedToWindow) {
                choices = result
                renderChoices()
            }
        }
    }
    panel.addView(context.scheduleButton("选择待办提醒来源") {
        sourceOptions.visibility = if (sourceOptions.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        renderChoices()
        if (sourceOptions.visibility == View.VISIBLE) refreshSources()
    })
    panel.addView(sourceOptions)
    describeSources()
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
    val refresh = Runnable { refreshSources() }
    val subscription = runtime.observeTodoChoices {
        sourceLabel.removeCallbacks(refresh)
        sourceLabel.postDelayed(refresh, 250)
    }
    dialog.setOnDismissListener {
        subscription.close()
        sourceLabel.removeCallbacks(refresh)
    }
    sourceLabel.post(refresh)
    fun save(next: ReminderSettings) {
        if (!runtime.update(next)) {
            error.text = "保存失败，请重试"
            return
        }
        dialog.dismiss()
        if (next.enabled && Build.VERSION.SDK_INT >= 33 && !allowed) requestPermission()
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
            next
        }.onFailure { error.text = it.message ?: "提醒设置无效" }.onSuccess {
            if (it.enabled && it.todo.enabled && readableCount() == 0) {
                val message = if (choices == null) "待办来源尚未核对。设置可以保留，提醒需等来源可读取后才能运行。"
                    else "$TODO_UNAVAILABLE_WARNING 可以保留所选来源，恢复后会重新核对。"
                AlertDialog.Builder(context).setTitle("待办提醒暂不可用").setMessage(message)
                    .setNegativeButton("返回检查", null)
                    .setPositiveButton("仍然保存") { _, _ -> save(it) }.show().matchActivityBrightness()
            } else save(it)
        }
    }
}
