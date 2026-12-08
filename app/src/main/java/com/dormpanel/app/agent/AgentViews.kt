package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.*
import com.dormpanel.app.appearance.PanelPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun Context.agentDp(value: Int) = (value * resources.displayMetrics.density).toInt()
internal fun Context.agentColumn() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.agentRow() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
internal fun Context.agentLabel(value: String, size: Float = 18f) = TextView(this).apply {
    text = value
    textSize = size
    setPadding(agentDp(8), agentDp(5), agentDp(8), agentDp(5))
}
internal fun Context.agentButton(value: String, click: () -> Unit) = Button(this).apply {
    text = value
    isAllCaps = false
    minimumHeight = agentDp(48)
    setOnClickListener { click() }
}
internal fun Context.agentField(label: String, value: String = "") = EditText(this).apply {
    hint = label
    setText(value)
    maxLines = 1
    setSingleLine()
    contentDescription = label
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
}
internal fun LinearLayout.check(label: String, value: Boolean) = CheckBox(context).apply {
    text = label
    isChecked = value
    addView(this)
}
internal fun <T> LinearLayout.select(label: String, values: List<T>, selected: T, render: (T) -> String): () -> T {
    addView(context.agentLabel(label, 15f))
    val spinner = Spinner(context)
    spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values.map(render))
    spinner.setSelection(values.indexOf(selected).coerceAtLeast(0))
    addView(spinner)
    return { values[spinner.selectedItemPosition.coerceAtLeast(0)] }
}
internal fun Context.agentToast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

internal fun CoroutineScope.agentAction(context: Context, fail: String, operation: suspend () -> Unit) = launch {
    try { operation() }
    catch (error: Exception) {
        if (error is CancellationException) throw error
        context.agentToast(fail)
    }
}

internal fun Context.editAgentHost(scope: CoroutineScope, controller: AgentController, old: AgentHostConfig?) {
    val revision = controller.settings.value.revision
    val body = agentColumn()
    val material = agentField("粘贴 Bridge 配对 JSON")
    val name = agentField("本机显示名称", old?.name.orEmpty())
    val address = agentField("HTTPS 地址", old?.endpoint?.url.orEmpty())
    val source = agentField("Host ID", old?.endpoint?.hostId.orEmpty())
    val fingerprint = agentField("证书 SHA-256（64 位）", old?.endpoint?.sha256.orEmpty())
    val code = agentField("短期配对码（本机输入）").apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    material.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    val explanation = agentLabel("在 Bridge 运行 pair 获得查看权限。pair --ack 还允许确认提醒已读。请从受信来源核对地址、主机标识和指纹。", 16f)
    body.addView(explanation)
    body.addView(material)
    body.addView(agentButton("导入并查看连接材料") {
        try {
            val json = JSONObject(material.text.toString())
            address.setText(json.getString("url"))
            source.setText(json.getString("hostId"))
            fingerprint.setText(json.getString("sha256"))
            code.setText(json.getString("code"))
            material.text.clear()
        } catch (_: Exception) { agentToast("配对材料格式有误") }
    })
    listOf(name, address, source, fingerprint, code).forEach(body::addView)
    val dialog = AlertDialog.Builder(this).setTitle(if (old == null) "添加 Agent Bridge" else "管理可信连接")
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("取消", null).setPositiveButton("核对", null).create()
    dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val url = address.text.toString().trim()
            val host = source.text.toString().trim()
            val pin = fingerprint.text.toString().trim()
            val secret = code.text.toString().trim()
            val label = name.text.toString().trim()
            AlertDialog.Builder(this).setTitle("确认可信主机")
                .setMessage("$url\n\n主机 $host\n\nSHA-256\n$pin")
                .setNegativeButton("返回", null).setPositiveButton("已核对，保存") { _, _ ->
                    val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    submit.isEnabled = false
                    scope.launch {
                        try {
                            controller.saveHost(old?.endpoint?.hostId, label, url, pin, host, secret, revision)
                            dialog.dismiss()
                            agentToast(if (secret.isBlank()) "连接配置已保存" else "配对成功，授权已保存在本机")
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            android.util.Log.w("DormPanelAgent", "主机配置保存失败：${error.javaClass.simpleName}")
                            agentToast("保存失败。请检查主机身份、指纹、配对码和网络。配对码已用过时请重新生成。")
                        } finally { submit.isEnabled = true }
                    }
                }.show()
        }
    }
    dialog.show()
}

internal val agentKinds = listOf("PERMISSION", "INPUT", "COMPLETED", "FAILED", "CANCELLED", "OFFLINE")

internal fun Context.agentPreferences(scope: CoroutineScope, controller: AgentController, palette: PanelPalette) {
    val old = controller.settings.value
    val body = agentColumn().apply {
        setPadding(agentDp(18), agentDp(10), agentDp(18), agentDp(9))
    }
    val display = agentColumn()
    val rules = agentColumn()
    val enabled = body.check("启用 AI 智能体监控", old.enabled).apply {
        textSize = 17f
    }
    body.agentGap(8)
    body.addView(agentRow().apply {
        addView(display, LinearLayout.LayoutParams(0, -2, 1f))
        agentGap(20)
        addView(rules, LinearLayout.LayoutParams(0, -2, 1f))
    })
    fun LinearLayout.heading(title: String) {
        addView(agentText(title, 19f, palette.accent, true))
        agentGap(5)
    }
    display.heading("显示与提示")
    val island = display.select("灵动岛", IslandMode.entries, old.island) { it.label }
    val leftIsland = display.check("灵动岛靠左显示", old.leftIsland)
    val popup = display.check("顶部提醒卡片", old.popup)
    val edge = display.check("屏幕边缘光", old.edge)
    val notification = display.check("发送静音系统通知", old.notification)
    val delay = display.select("提醒与结束状态停留", listOf(5, 12, 30), old.islandSeconds) { "$it 秒" }
    display.agentGap(7)
    display.heading("提示音")
    val sound = display.check("提示音", old.sound)
    val tones = com.dormpanel.app.today.ReminderTone.entries
    val volumes = com.dormpanel.app.today.ReminderVolume.entries
    val tone = display.select("音效", tones, tones[old.tone]) { it.label }
    val volume = display.select("音量", volumes, volumes[old.volume]) { it.label }
    val blackout = display.check("黑屏时允许发声", old.blackoutSound)
    rules.heading("提醒类别")
    val kinds = agentKinds.associateWith { rules.check(alertTitle(it), it in old.kinds) }
    val merge = rules.check("合并普通结束提示", old.mergeCompletions)
    rules.agentGap(7)
    rules.heading("勿扰时段")
    val hours = (0..23).toList()
    val quietStart = rules.select("起始（与结束相同则关闭）", hours, old.quietStart) { "$it:00" }
    val quietEnd = rules.select("结束", hours, old.quietEnd) { "$it:00" }
    val ids = (controller.source.hosts.value.values.flatMap { it.snapshot?.providers?.keys.orEmpty() } +
        old.mutedProviders).distinct().sorted()
    if (ids.isNotEmpty()) {
        rules.agentGap(7)
        rules.heading("Provider 提醒")
    }
    val mute = ids.associateWith { rules.check("屏蔽 ${providerLabel(it)} 提醒", it in old.mutedProviders) }
    AlertDialog.Builder(this).setTitle("AI 设置").setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
            val next = old.copy(enabled = enabled.isChecked, island = island(), popup = popup.isChecked, edge = edge.isChecked,
                sound = sound.isChecked, notification = notification.isChecked, blackoutSound = blackout.isChecked,
                kinds = kinds.filterValues { it.isChecked }.keys, quietStart = quietStart(), quietEnd = quietEnd(),
                tone = tone().ordinal, volume = volume().ordinal, mutedProviders = mute.filterValues { it.isChecked }.keys,
                islandSeconds = delay(), mergeCompletions = merge.isChecked, leftIsland = leftIsland.isChecked)
            scope.agentAction(this, "AI 设置保存失败，请重新打开设置") { controller.configure(old.revision) { next } }
        }.show()
}
