package com.dormpanel.app.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

internal fun showDiagnostics(context: Context, snapshot: () -> String, links: Map<String, () -> Unit>) {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), 0) }
    val actions = LinearLayout(context)
    val dialog = AlertDialog.Builder(context).setTitle("设备状态与故障诊断")
        .setView(content).setNegativeButton("关闭", null).setNeutralButton("刷新", null)
        .setPositiveButton("复制脱敏报告", null).create()
    links.forEach { (label, open) ->
        actions.addView(Button(context).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { dialog.dismiss(); open() }
        })
    }
    content.addView(HorizontalScrollView(context).apply { addView(actions) })
    val report = TextView(context).apply {
        text = snapshot()
        textSize = 17f
        setTextIsSelectable(true)
        setPadding(0, dp(12), 0, dp(12))
    }
    content.addView(ScrollView(context).apply { addView(report) }, LinearLayout.LayoutParams(-1, 0, 1f))
    dialog.show()
    val screen = context.resources.displayMetrics
    dialog.window?.setLayout((screen.widthPixels * 0.88).toInt().coerceAtMost(dp(1100)), (screen.heightPixels * 0.88).toInt())
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { report.text = snapshot() }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("DormPanel 脱敏诊断报告", report.text))
        Toast.makeText(context, "已复制脱敏报告", Toast.LENGTH_SHORT).show()
    }
}
