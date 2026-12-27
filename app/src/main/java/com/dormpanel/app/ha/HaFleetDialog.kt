package com.dormpanel.app.ha

import android.content.Context
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog

/** One draft per dialog. Saving rechecks the same revision as the phone editor. */
internal class HaFleetDialog(private val context: Context, private val backend: DashboardBackend) {
    private val initial = backend.fleet
    private var draft = initial
    private var editing = draft.selected
    private val panel = column()
    private lateinit var dialog: AlertDialog
    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(20, 10, 20, 10)
    }
    private fun message(value: String) = Toast.makeText(context, value, Toast.LENGTH_LONG).show()
    private fun label(value: String) = panel.addView(TextView(context).apply {
        text = value
        textSize = 18f
        setPadding(8, 12, 8, 6)
    })
    private fun row(vararg items: Pair<String, () -> Unit>) {
        panel.addView(LinearLayout(context).apply {
            items.forEach { (title, action) ->
                addView(Button(context).apply {
                    text = title
                    isAllCaps = false
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        })
    }
    fun show() {
        dialog = AlertDialog.Builder(context).setTitle("HA 服务器管理")
            .setView(ScrollView(context).apply { addView(panel) })
            .setNegativeButton("取消", null).setPositiveButton("保存并应用", null).show()
        dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * .86).toInt(),
            (context.resources.displayMetrics.heightPixels * .92).toInt())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching {
                backend.saveFleet(initial.review(draft.json(true)))
            }.onSuccess { dialog.dismiss() }.onFailure { message("保存失败，请检查名称、地址、凭据或重新打开配置") }
        }
        render()
    }
    private fun form(title: String, names: List<Pair<String,String>>, choices: List<String> = emptyList(),
                     selected: Int = 0, secret: Boolean = false, save: (List<String>, Int) -> Unit) {
        val view = column()
        val inputs = names.mapIndexed { i, (hint, value) ->
            EditText(context).apply {
                this.hint = hint
                isSingleLine = true
                if (secret && i == 1) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                    isSaveEnabled = false
                }
                setText(value)
                view.addView(this)
            }
        }
        val spinner = Spinner(context)
        if (choices.isNotEmpty()) {
            spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, choices)
            spinner.setSelection(selected.coerceAtLeast(0))
            view.addView(spinner)
        }
        val editor = AlertDialog.Builder(context).setTitle(title).setView(view)
            .setNegativeButton("取消", null).setPositiveButton("确定", null).create()
        if (secret) editor.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        editor.show()
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching {
                save(inputs.map { it.text.toString().trim() }, spinner.selectedItemPosition)
                editor.dismiss()
                render()
            }.onFailure { message("请检查输入内容") }
        }
    }
    private fun change(server: HaServer) {
        draft = draft.copy(servers = draft.servers.map { if (it.id == server.id) server else it })
    }
    private fun render() {
        panel.removeAllViews()
        label("当前 · ${initial.current?.name ?: "未选择"}  ${backend.liveAddress?.url.orEmpty()}  ${backend.ha.status.state}")
        if (backend.routeProblem.isNotBlank()) label(backend.routeProblem)
        backend.hiddenCards().takeIf { it > 0 }?.let { label("有 $it 张卡片暂无空位，腾出空间后点击保存并应用找回") }
        draft.servers.forEach { server ->
            row((if (server.id == editing) "▸ " else "") + server.name to { editing = server.id; render() },
                (if (server.id == draft.selected && draft.mode == BackendMode.HOME_ASSISTANT) "已选用" else "切换到此服务器") to {
                    editing = server.id
                    draft = draft.copy(selected = editing, mode = BackendMode.HOME_ASSISTANT)
                    render()
                })
        }
        row("＋ 添加服务器" to {
            form("新服务器", listOf("服务器名称" to "")) { values, _ ->
                require(values.first().isNotBlank())
                editing = haId()
                val server = HaServer(editing, values.first(), haId(), emptyList(), emptyList(), HaConnectionSettings())
                draft = draft.copy(servers = draft.servers + server)
                if (draft.selected.isEmpty()) draft = draft.copy(selected = editing, mode = BackendMode.HOME_ASSISTANT)
            }
        })
        val server = draft.servers.find { it.id == editing } ?: return
        label("编辑 · ${server.name}")
        row("重命名" to {
            form("服务器名称", listOf("名称" to server.name)) { values, _ -> change(server.copy(name = values.first())) }
        }, "删除服务器" to {
            form("删除 ${server.name} 的地址和凭据？关联卡片将隐藏。", emptyList()) { _, _ ->
                val rest = draft.servers - server
                editing = rest.firstOrNull()?.id.orEmpty()
                draft = draft.copy(servers = rest, selected = if (server.id == draft.selected) editing else draft.selected)
            }
        })
        label("访问地址 · 从上到下依次尝试")
        val addresses = server.addresses
        fun address(item: HaAddress?) {
            form("地址与凭据", listOf("http://host:8123" to item?.url.orEmpty()),
                server.keys.map { it.name } + "停用并解除绑定", server.keys.indexOfFirst { it.id == item?.key }.let { if (item != null && it < 0) server.keys.size else it }) { values, index ->
                val key = server.keys.getOrNull(index)
                val a = HaAddress(HaEndpoint.parse(values.first()).base, key?.id.orEmpty(), key != null && (item?.enabled != false || item.key.isEmpty()), item?.id ?: haId())
                change(server.copy(addresses = if (item == null) addresses + a else addresses.map { if (it == item) a else it }))
            }
        }
        addresses.forEachIndexed { index, a ->
            label("${index+1} · ${a.url}   ${server.keys.find { it.id == a.key }?.name ?: "未绑定"}")
            row("编辑" to { address(a) }, "↑" to {
                if (index > 0) change(server.copy(addresses = addresses.toMutableList().apply { add(index-1, removeAt(index)) }))
                render()
            }, (if (a.enabled) "停用" else "启用") to {
                if (a.key.isBlank()) address(a) else {
                    change(server.copy(addresses = addresses.map { if (it == a) it.copy(enabled = !it.enabled) else it }))
                    render()
                }
            }, "移除" to { change(server.copy(addresses = addresses - a)); render() })
        }
        row("＋ 添加地址" to { address(null) })
        label("凭据 · 更新令牌会影响所有引用地址")
        fun credential(item: HaKey?) {
            form("凭据", listOf("名称" to item?.name.orEmpty(), "访问令牌（编辑时留空保留原值）" to ""), secret = true) { v, _ ->
                val key = HaKey(item?.id ?: haId(), v[0], v[1].ifBlank { item?.token.orEmpty() })
                require(key.name.isNotEmpty() && key.token.isNotEmpty())
                change(server.copy(keys = if (item == null) server.keys + key else server.keys.map { if (it == item) key else it }))
            }
        }
        server.keys.forEach { key ->
            val used = addresses.filter { it.key == key.id }
            label(key.name + " · " + used.joinToString { it.url }.ifBlank { "未使用" })
            row("重命名 / 更新" to { credential(key) }, "删除 / 换绑" to {
                val rest = server.keys - key
                form("删除 ${key.name}，影响 ${used.size} 个地址", emptyList(),
                    listOf("停用关联地址") + rest.map { "换绑到 " + it.name }) { _, index ->
                    val replacement = rest.getOrNull(index - 1)
                    change(server.copy(keys = rest, addresses = addresses.map {
                        if (it.key != key.id) it else it.copy(key = replacement?.id.orEmpty(), enabled = it.enabled && replacement != null)
                    }))
                }
            })
        }
        row("＋ 添加凭据" to { credential(null) })
    }
}
