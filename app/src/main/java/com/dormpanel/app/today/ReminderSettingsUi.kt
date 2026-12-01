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
    fun lead(label: String, value: Int?): Spinner {
        val row = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        panel.addView(row)
        row.addView(context.scheduleLabel(label, 18f), LinearLayout.LayoutParams(0, -2, 1f))
        return Spinner(context).apply {
            contentDescription = label
            minimumHeight = context.dp(48)
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf("关闭") + ReminderSettings.allowedLead.map { "提前 $it 分钟" })
            setSelection(ReminderSettings.allowedLead.indexOf(value) + 1)
            row.addView(this, LinearLayout.LayoutParams(context.dp(176), -2))
        }
    }
    val enabled = toggle("启用课程与日程提醒", settings.enabled)
    val course = lead("课程提醒", settings.courseLead)
    val calendar = lead("有开始时间的日程", settings.calendarLead)
    val allDay = field("全天提醒时间 HH:mm（留空关闭）", settings.allDay?.toString().orEmpty())
    val quiet = toggle("启用静默时段", settings.quiet != null)
    val quietRow = LinearLayout(context)
    panel.addView(quietRow)
    val quietFrom = field("静默开始", settings.quiet?.start?.toString() ?: "22:00", quietRow)
    val quietUntil = field("静默结束", settings.quiet?.end?.toString() ?: "07:00", quietRow)
    quietRow.visibility = if (quiet.isChecked) View.VISIBLE else View.GONE
    quiet.setOnCheckedChangeListener { _, isChecked -> quietRow.visibility = if (isChecked) View.VISIBLE else View.GONE }
    val allowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
    if (!allowed) {
        panel.addView(context.scheduleLabel("系统通知已关闭，允许通知后才能接收提醒。", 16f))
        panel.addView(context.scheduleButton("打开系统通知设置") {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        })
    }
    panel.addView(context.scheduleLabel("提醒时间可能因设备休眠和系统省电策略延后。过期提醒会自动跳过。", 15f))
    val error = context.scheduleLabel("", 16f)
    panel.addView(error)
    val dialog = AlertDialog.Builder(context).setTitle("课程与日程提醒")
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
                ReminderSettings.allowedLead.getOrNull(calendar.selectedItemPosition - 1), allDayAt, quietTime)
            require(!next.enabled || next.courseLead != null || next.calendarEnabled) { "请至少启用一个提醒类别" }
            check(runtime.update(next)) { "保存失败，请重试" }
            next
        }.onFailure { error.text = it.message ?: "提醒设置无效" }.onSuccess {
            dialog.dismiss()
            if (it.enabled && Build.VERSION.SDK_INT >= 33 && !allowed) requestPermission()
        }
    }
}
