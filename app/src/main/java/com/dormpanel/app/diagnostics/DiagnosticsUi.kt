package com.dormpanel.app.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.schedule.dp
import com.dormpanel.app.schedule.scheduleButton
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel

internal fun openSystemNetworkSettings(canOpen: (Intent) -> Boolean, open: (Intent) -> Unit): Boolean =
    listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS).any { action ->
        val intent = Intent(action)
        try {
            if (!canOpen(intent)) false else {
                open(intent)
                true
            }
        } catch (_: RuntimeException) {
            false
        }
    }

internal fun showDiagnostics(
    context: Context,
    appearance: AppearanceState,
    snapshot: () -> DiagnosticSnapshot,
    links: Map<DiagnosticModule, List<Pair<String, () -> Unit>>>,
) {
    val palette = PanelPalette.forMode(appearance.themeMode)
    val dark = appearance.themeMode == ThemeMode.DARK
    fun statusColor(health: Health) = when (health) {
        Health.ERROR -> if (dark) 0xFFFFA8A8.toInt() else 0xFF9C2525.toInt()
        Health.NOTICE -> if (dark) 0xFFFFD18A.toInt() else 0xFF795000.toInt()
        Health.OK -> if (dark) 0xFFA6D9B3.toInt() else 0xFF23683D.toInt()
        else -> palette.secondary
    }

    fun style(dialog: AlertDialog) {
        dialog.matchActivityBrightness()
        dialog.window?.decorView?.let {
            it.setBackgroundColor(palette.surface)
            applyAppearanceTree(it, appearance)
        }
    }

    val content = context.scheduleColumn().apply {
        setPadding(context.dp(24), 0, context.dp(24), 0)
    }
    val overview = context.scheduleLabel("", 19f)
    val collected = context.scheduleLabel("", 14f)
    content.addView(overview)
    content.addView(collected)
    val modules = context.scheduleColumn()
    val scroll = ScrollView(context).apply {
        addView(modules)
        isFillViewport = true
    }
    content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    val dialog = AlertDialog.Builder(context).setTitle("设备状态与故障诊断")
        .setView(content).setNegativeButton("关闭", null).setNeutralButton("刷新", null)
        .setPositiveButton("复制脱敏报告", null).create()

    fun showSection(section: DiagnosticSection) {
        val details = context.scheduleColumn().apply { setPadding(context.dp(24), 0, context.dp(24), context.dp(12)) }
        section.rows.forEach { row ->
            details.addView(context.scheduleLabel(row.render(), 17f).apply {
                setPadding(0, context.dp(8), 0, context.dp(8))
            })
        }
        if (section.module == DiagnosticModule.NETWORK) {
            val feedback = context.scheduleLabel("无法打开系统网络设置，请从设备的系统界面进入 Wi-Fi 设置。", 16f)
            feedback.visibility = View.GONE
            details.addView(context.scheduleButton("系统网络设置") {
                val opened = openSystemNetworkSettings(
                    canOpen = { it.resolveActivity(context.packageManager) != null },
                    open = context::startActivity,
                )
                feedback.visibility = if (opened) View.GONE else View.VISIBLE
            })
            details.addView(feedback)
        }
        var sheet: AlertDialog? = null
        links[section.module].orEmpty().forEach { (label, open) ->
            details.addView(context.scheduleButton(label) {
                sheet?.dismiss()
                dialog.dismiss()
                open()
            })
        }
        sheet = AlertDialog.Builder(context).setTitle(section.module.title)
            .setView(ScrollView(context).apply { addView(details) })
            .setPositiveButton("返回", null).show()
        style(sheet)
    }

    fun tile(section: DiagnosticSection): View = context.scheduleColumn().apply {
        minimumHeight = context.dp(60)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
        setBackgroundColor(palette.background)
        isFocusable = true
        val status = "${section.module.title} · ${section.health.title}"
        val reason = section.highlight.detail.substringBefore('\n').substringBefore('。')
        contentDescription = "$status。$reason。查看详情"
        setOnClickListener { showSection(section) }
        addView(context.scheduleLabel(status, 17f).apply { setTextColor(statusColor(section.health)) })
        addView(context.scheduleLabel(reason, 14f).apply {
            setTextColor(palette.secondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
    }

    var current = snapshot()
    fun render() {
        val errors = current.modules.count { it.health == Health.ERROR }
        val notices = current.modules.count { it.health == Health.NOTICE }
        val unknown = current.modules.count { it.health == Health.UNKNOWN }
        overview.text = if (errors + notices == 0) "本次未发现故障或需注意的模块 · $unknown 项无法判断"
            else "$errors 项故障 · $notices 项需注意 · $unknown 项无法判断"
        collected.text = "采集于 ${diagnosticTime(current.capturedAt)} · 点击模块查看详情和设置"
        modules.removeAllViews()
        current.modules.chunked(2).forEach { pair ->
            val row = LinearLayout(context)
            for (section in pair) row.addView(tile(section), LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
            })
            if (pair.size == 1) row.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
            modules.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        scroll.scrollTo(0, 0)
    }

    dialog.show()
    style(dialog)
    val screen = context.resources.displayMetrics
    dialog.window?.setLayout((screen.widthPixels * 0.92).toInt().coerceAtMost(context.dp(1100)),
        (screen.heightPixels * 0.94).toInt())
    render()
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        current = snapshot()
        render()
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("DormPanel 脱敏诊断报告", current.report()))
        Toast.makeText(context, "已复制脱敏报告", Toast.LENGTH_SHORT).show()
    }
}
