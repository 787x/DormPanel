package com.dormpanel.app.productivity

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.widget.ScrollView
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel
import java.time.Instant
import java.time.ZoneId

internal fun showSavedLocalTodo(activity: AppCompatActivity, owner: String, appearance: AppearanceController,
    openSettings: () -> Unit): AlertDialog {
    val list = activity.scheduleColumn()
    list.addView(activity.scheduleLabel("正在读取本机待办…", 18f))
    val dialog = AlertDialog.Builder(activity).setTitle("已保存的本机待办")
        .setView(ScrollView(activity).apply { addView(list) })
        .setNegativeButton("关闭", null).setNeutralButton("提醒设置") { _, _ -> openSettings() }.show()
    dialog.matchActivityBrightness()
    dialog.window?.decorView?.let {
        it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
        applyAppearanceTree(it, appearance.state)
    }
    val store = ProductivityStores.create(activity)
    dialog.setOnDismissListener { store.close() }
    store.readReminderTodos(setOf(owner), discover = false) { result ->
        store.close()
        if (!dialog.isShowing) return@readReminderTodos
        val source = result.fold({ it[owner] ?: Result.success(null) }, { Result.failure(it) })
        val todos = source.getOrNull()
        list.removeAllViews()
        val message = when {
            source.isFailure -> "待办暂时无法读取。关闭后可重新打开通知或在提醒设置中检查来源。"
            todos == null -> "本机待办记录已不存在。可在提醒设置中取消该来源。"
            todos.isEmpty() -> "这个本机来源目前没有待办任务。"
            else -> "此来源仍保存在本机。可在提醒设置中管理它的通知。"
        }
        list.addView(activity.scheduleLabel(message, 18f))
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        for (task in todos.orEmpty()) list.addView(activity.scheduleLabel("").apply {
            text = styledTodo(task.text, task.plan, task.completed, appearance.state.themeMode, now, zone, stacked = true)
        })
        applyAppearanceTree(list, appearance.state)
    }
    return dialog
}
