package com.dormpanel.phone

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Spinner
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.dormpanel.agent.core.*
import com.dormpanel.app.schedule.*
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject

/** Owns the one Bridge repository shared by every Phone AI screen. */
internal class PhoneAgents(private val context: Context) {
    val presentation = PhoneAgentPresentation(context, this)
    val endpoints = AndroidAgentEndpoints(context)
    val credentials = AndroidAgentCredentials(context)
    val cache = AndroidAgentCache(context)
    private val operations = AndroidAgentOperations(context)
    val todoLinks = AndroidAgentTodoLinks(context, operations)
    val repository = AgentRepository(credentials, cache, operations).apply {
        completeTodo = todoLinks::restore
        validateRecoveryTodo = { link -> runCatching { todo(link) }.getOrNull() != null }
    }
    private var foreground = 0
    private val options = context.getSharedPreferences("phone_agent_options", Context.MODE_PRIVATE)
    var monitoring: Boolean
        get() = options.getBoolean("monitoring", true)
        set(value) {
            options.edit().putBoolean("monitoring", value).apply()
            if (value) resumeIfAllowed()
            else disconnect(clear = true)
        }
    var backgroundActive = false
    val canUseLan get() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(LAN_PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun acquire() {
        if (++foreground == 1) resumeIfAllowed()
    }

    fun resumeIfAllowed() {
        if (monitoring && canUseLan && foreground > 0) activate()
    }

    private fun activate() {
        presentation.start()
        endpoints.read().forEach(repository::enable)
    }

    fun release() {
        if (--foreground == 0) disconnect(clear = false)
    }

    private fun disconnect(clear: Boolean) {
        presentation.updateWidgets(if (clear) emptyMap() else repository.hosts.value, cached = true)
        presentation.stop()
        repository.hosts.value.keys.forEach {
            if (clear) presentation.remove(it)
            repository.disable(it)
        }
    }

    suspend fun pair(endpoint: AgentEndpoint, code: String) = withContext(Dispatchers.IO) {
        check(canUseLan)
        val saved = endpoints.read()
        require(saved.size < 8 && saved.none { it.hostId == endpoint.hostId })
        AgentPairing.verifyHost(endpoint)
        val credential = AgentPairing.pair(endpoint, code, "DormPanel-Phone")
        credentials.write(endpoint.endpointId, credential)
        endpoints.write(saved + endpoint)
    }

    suspend fun remove(endpoint: AgentEndpoint) {
        repository.disableAndJoin(endpoint.endpointId)
        withContext(Dispatchers.IO) {
            endpoints.write(endpoints.read().filterNot { it.endpointId == endpoint.endpointId })
            credentials.write(endpoint.endpointId, null)
            cache.removeEndpoint(endpoint.endpointId)
        }
        presentation.remove(endpoint.endpointId)
    }

    suspend fun productivity(dataset: String?): ProductivityView =
        suspendCancellableCoroutine<Result<ProductivityView>> { continuation ->
            PhoneProductivity.data.load(dataset) { continuation.resume(it) }
        }.getOrThrow()

    suspend fun todo(link: AgentTodoIntent): Pair<ProductivityView, ProductivityRecord.Task>? {
        val view = productivity(link.dataset)
        val item = view.content.tasks.firstOrNull { it.id == link.task && it.listId == link.owner } ?: return null
        val plan = view.content.plan(item.id)
        if (plan.ended || link.occurrence != plan.occurrence.takeUnless { plan.repeat == TodoRepeat.NONE }) return null
        return view to item
    }

    companion object {
        const val LAN_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}

class PhoneAgentActivity : AppCompatActivity() {
    private val agents get() = (application as PhoneApplication).agents
    private val source get() = agents.repository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var content: LinearLayout
    private var selected: String? = null
    private var detail: String? = null
    private var fromObservation = false
    private var section = "实时"
    private var todoDraft: AgentTodoIntent? = null
    private var refresh: Job? = null
    private var active = false
    private var modal: AlertDialog? = null
    private var detailRevision: Long? = null
    private val tabs = linkedMapOf<String, TextView>()
    private val dark get() = resources.configuration.uiMode and 0x30 == 0x20
    private val surface get() = if (dark) 0xff17242d.toInt() else 0xfff1f7f7.toInt()
    private val background get() = if (dark) 0xff101820.toInt() else 0xfffcfefe.toInt()
    private val ink get() = if (dark) 0xffebf4f8.toInt() else 0xff152933.toInt()
    private val muted get() = if (dark) 0xffadbec8.toInt() else 0xff4e6b74.toInt()
    private val accent get() = if (dark) 0xff93ded0.toInt() else 0xff00675f.toInt()
    private var afterLanPermission: (() -> Unit)? = null
    private val lanPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        val action = afterLanPermission
        afterLanPermission = null
        if (it) {
            agents.resumeIfAllowed()
            action?.invoke()
        } else message("未获局域网权限。可以在系统设置允许后重新连接。")
        render()
    }

    private fun withLan(action: () -> Unit) {
        if (agents.canUseLan) action()
        else {
            afterLanPermission = action
            lanPermission.launch(PhoneAgents.LAN_PERMISSION)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected = savedInstanceState?.getString("endpoint") ?: intent.getStringExtra("endpoint")
        detail = savedInstanceState?.getString("task") ?: intent.getStringExtra("observation")
        fromObservation = savedInstanceState?.getBoolean("fromObservation") ?: (detail != null)
        section = savedInstanceState?.getString("section") ?: "实时"
        val attachment = savedInstanceState ?: intent.extras
        val owner = attachment?.getString("todoOwner")
        val task = attachment?.getString("todoTask")
        if (owner != null && task != null) {
            todoDraft = AgentTodoIntent(attachment.getString("todoDataset"), owner, task,
                attachment.getInt("todoOccurrence", -1).takeIf { it >= 0 })
            if (savedInstanceState == null) section = "队列"
        }
        val page = column()
        page.setBackgroundColor(background)
        page.setPadding(dp(16), dp(12), dp(16), dp(24))
        ViewCompat.setOnApplyWindowInsetsListener(page) { view, insets ->
            val padded = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(padded.left + dp(16), padded.top + dp(12), padded.right + dp(16), padded.bottom + dp(24))
            insets
        }
        val links = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        links.addView(chip("‹ 返回课表") { finish() }, LinearLayout.LayoutParams(0, -2, 1f))
        links.addView(chip("主机与安全配对") { showHosts() })
        page.addView(links)
        page.addView(text("AI 智能体", 31f, ink, true).apply { setPadding(0, dp(14), 0, dp(14)) })
        val navigation = LinearLayout(this)
        for (label in listOf("实时", "队列", "历史", "统计")) {
            val tab = chip(label) {
                section = label
                detail = null
                render()
            }
            tabs[label] = tab
            navigation.addView(tab, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(5) })
        }
        page.addView(navigation)
        content = column()
        page.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(page)
        scope.launch {
            source.hosts.collectLatest {
                if (active) render()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("endpoint", selected)
        outState.putString("task", detail)
        outState.putBoolean("fromObservation", fromObservation)
        outState.putString("section", section)
        todoDraft?.let {
            outState.putString("todoDataset", it.dataset)
            outState.putString("todoOwner", it.owner)
            outState.putString("todoTask", it.task)
            it.occurrence?.let { value -> outState.putInt("todoOccurrence", value) }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        active = true
        render()
    }

    override fun onStop() {
        active = false
        modal?.dismiss()
        refresh?.cancel()
        content.removeAllViews()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun text(label: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = label
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun surface(color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun chip(label: String, action: () -> Unit) = text(label, 14f, accent, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(9), dp(4), dp(9), dp(4))
        isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(0x2846a99f), surface(Color.TRANSPARENT), null)
        setOnClickListener { action() }
    }

    private fun card(title: String, subtitle: String, action: (() -> Unit)? = null) {
        val row = column()
        row.setPadding(dp(14), dp(10), dp(14), dp(10))
        row.background = surface(surface)
        row.addView(text(title, 17f, ink, true))
        row.addView(text(subtitle, 13f, muted).apply { setPadding(0, dp(3), 0, 0) })
        if (action != null) {
            row.isFocusable = true
            row.background = RippleDrawable(ColorStateList.valueOf(0x2846a99f), surface(surface), null)
            row.setOnClickListener { action() }
        }
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun status(value: String) = when (value) {
        "queued" -> "排队中"
        "resource" -> "等待工作区"
        "dependency" -> "等待依赖"
        "running", "WORKING" -> "执行中"
        "waiting", "WAITING_USER" -> "等待处理"
        "succeeded", "COMPLETED" -> "已结束"
        "failed", "FAILED" -> "执行异常"
        "cancelled", "CANCELLED" -> "已取消"
        "THINKING" -> "处理中"
        "IDLE" -> "空闲"
        "unknown", "UNKNOWN" -> "状态未知"
        else -> value
    }

    private fun engine(id: String) = when (id) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "antigravity" -> "Antigravity"
        "custom" -> "自定义 Agent"
        else -> id
    }

    private fun LinearLayout.label(text: String, size: Float = 16f) {
        addView(text(text, size, ink, size >= 20f).apply {
            setPadding(0, dp(6), 0, dp(6))
            setTextIsSelectable(true)
        })
    }

    private fun dialog(title: String, body: View, submit: (() -> Unit)? = null) {
        if (!active) return
        modal?.dismiss()
        val scroll = ScrollView(this).apply {
            addView(body)
            setPadding(dp(20), 0, dp(20), dp(8))
        }
        modal = AlertDialog.Builder(this).setTitle(title).setView(scroll)
            .setNegativeButton("关闭", null).apply {
                if (submit != null) setPositiveButton("确认") { _, _ -> submit() }
            }.create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
    }

    private fun showHosts() {
        val list = column()
        agents.endpoints.read().forEach { endpoint ->
            list.addView(scheduleButton(endpoint.hostId) {
                selected = endpoint.endpointId
                detail = null
                modal?.dismiss()
                render()
            })
            list.addView(scheduleButton("移除此连接 · ${endpoint.hostId}") {
                dialog("移除此设备的连接？", column().apply {
                    label("此操作清除此设备的连接凭据和观察缓存。若要撤销授权，请在 Bridge 撤销配对设备。")
                }) {
                    runAction { agents.remove(endpoint) }
                }
            })
        }
        list.addView(scheduleButton("添加 Bridge 或 fnOS Hub") {
            withLan { pairDialog() }
        })
        if (!agents.canUseLan) list.addView(scheduleButton("授权局域网连接") { withLan {} })
        list.addView(scheduleButton(if (agents.presentation.enabled) "关闭 AI 系统通知" else "开启 AI 系统通知") {
            agents.presentation.enabled = !agents.presentation.enabled
            modal?.dismiss()
            if (agents.presentation.enabled && android.os.Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 32)
            }
        })
        list.addView(scheduleButton("通知筛选与免打扰") { showNotificationRules() })
        list.addView(scheduleButton(if (agents.backgroundActive) "停止后台监控" else "开启后台监控（2 小时）") {
            modal?.dismiss()
            val service = android.content.Intent(this, PhoneAgentMonitor::class.java)
            if (agents.backgroundActive) stopService(service)
            else if (agents.monitoring && agents.endpoints.read().isNotEmpty()) {
                withLan {
                    runCatching { startForegroundService(service) }.onFailure { message("系统暂时不允许启动后台监控。") }
                }
            } else message("请先启用 AI 监控并完成主机配对。")
        })
        list.addView(scheduleButton(if (agents.monitoring) "关闭 AI 监控" else "启用 AI 监控") {
            agents.monitoring = !agents.monitoring
            if (!agents.monitoring) stopService(android.content.Intent(this, PhoneAgentMonitor::class.java))
            modal?.dismiss()
            render()
        })
        dialog("智能体主机", list)
    }

    private fun pairDialog() {
            val body = column()
            val input = body.field("粘贴 Bridge 或 fnOS Hub 的短期配对 JSON")
            dialog("添加主机", body) {
                val parsed = runCatching {
                    val data = JSONObject(input.text.toString())
                    require(data.getInt("version") == AGENT_VERSION)
                    val endpoint = AgentEndpoint(UUID.randomUUID().toString(), data.getString("url"), data.getString("sha256"),
                        data.getString("hostId"))
                    require(endpoint.hub == (data.optInt("hubVersion") == 1))
                    endpoint to data.getString("code")
                }.getOrElse {
                    message("配对资料格式错误")
                    return@dialog
                }
                dialog("核对连接证书", column().apply {
                    label(parsed.first.url)
                    label(parsed.first.hostId)
                    label(parsed.first.sha256)
                    label("请与签发配对资料的 Bridge 或 fnOS Hub 核对 SHA-256 指纹。")
                }) {
                    runAction {
                        agents.pair(parsed.first, parsed.second)
                        agents.resumeIfAllowed()
                        selected = parsed.first.endpointId
                        detail = null
                    }
                }
            }
    }

    private fun showNotificationRules() {
        val view = column()
        val settings = agents.presentation
        fun toggle(label: String, enabled: Boolean, update: (Boolean) -> Unit) {
            view.addView(android.widget.CheckBox(this).apply {
                text = label
                isChecked = enabled
                setOnCheckedChangeListener { _, value -> update(value) }
            })
        }
        toggle("免打扰", settings.quiet) { settings.quiet = it }
        toggle("通知已取消的任务", settings.cancelled) { settings.cancelled = it }
        view.label("主机")
        agents.endpoints.read().forEach { endpoint ->
            val name = source.hosts.value[endpoint.endpointId]?.snapshot?.hostLabel ?: endpoint.hostId
            toggle(name, !settings.mutedHost(endpoint.hostId)) { settings.muteHost(endpoint.hostId, !it) }
        }
        view.label("Provider")
        val providers = source.hosts.value.values.flatMap { it.snapshot?.providers.orEmpty().keys }.toSet() +
            setOf("codex", "claude", "antigravity", "custom")
        providers.sorted().forEach { provider ->
            toggle(engine(provider), !settings.mutedProvider(provider)) { settings.muteProvider(provider, !it) }
        }
        dialog("通知筛选与免打扰", view)
    }

    private fun LinearLayout.field(hint: String, value: String = "") = EditText(this@PhoneAgentActivity).apply {
        this.hint = hint
        setText(value)
        addView(this)
    }

    private fun message(text: String) {
        if (active) dialog("AI 智能体", column().apply { label(text) })
    }

    private fun runAction(preserve: AlertDialog? = null, action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
                if (active) render()
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgentOperationPending) {
                message("回执待核对 · ${e.operationId}")
            } catch (_: Exception) {
                if (preserve?.isShowing == true) preserve.setTitle("操作未完成，请检查输入、连接和授权")
                else message("操作未完成，请检查主机连接和授权。")
            }
        }
    }

    private fun render() {
        refresh?.cancel()
        content.removeAllViews()
        for ((label, tab) in tabs) {
            val selectedTab = section == label
            tab.isSelected = selectedTab
            tab.background = RippleDrawable(ColorStateList.valueOf(0x2846a99f),
                surface(if (selectedTab) surface else Color.TRANSPARENT, 12), null)
        }
        if (detail == null) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!agents.monitoring) {
            content.label("AI 监控已关闭。可在主机管理中重新开启。")
            return
        }
        if (!agents.canUseLan) content.addView(scheduleButton("允许访问局域网") { withLan {} })
        val hosts = source.hosts.value
        val host = hosts[selected] ?: hosts.values.firstOrNull().takeIf { detail == null }
        if (host == null) {
            content.label(if (detail == null) "尚未连接 Bridge。请在主机管理中添加设备。" else "原任务主机尚不可用。")
            return
        }
        selected = host.endpointId
        val snapshot = host.snapshot
        val hostName = snapshot?.hostLabel ?: host.hostId
        if (!host.current || snapshot == null) {
            if (detail != null || host.connection == AgentConnection.AUTH_FAILED) modal?.dismiss()
            card(hostName, if (snapshot == null) "连接状态 · ${host.connection}" else "缓存状态 · ${host.connection}")
            return
        }
        if (detail != null && detailRevision != null && detailRevision != snapshot.controlRevision) modal?.dismiss()
        detailRevision = snapshot.controlRevision
        val online = snapshot.tasks.values.count { it.observation == AgentObservation.ACTIVE }
        val waiting = snapshot.waitingTasks.count { it.observation == AgentObservation.ACTIVE }
        val link = agents.endpoints.read().find { it.endpointId == host.endpointId }
        card(hostName, "活动 $online   ·   待处理 $waiting   ·   ${if (link?.hub == true) "fnOS Hub" else "Bridge 直连"}")
        if ("business_events" in agents.credentials.read(host.endpointId)?.scopes.orEmpty()) {
            content.addView(chip("查看 fnOS 业务操作") {
                runAction {
                    val events = source.businessEvents(host.endpointId)
                    dialog("fnOS 业务操作", column().apply {
                        if (events.items.isEmpty()) label("没有待处理或近期业务操作。")
                        events.items.sortedByDescending(AgentBusinessEvent::time).forEach {
                            label("${it.operation} · ${it.state} · ${it.id}")
                        }
                    })
                }
            })
        }
        val task = detail
        val tab = section
        val id = host.endpointId
        refresh = scope.launch {
            try {
                if (task != null) showTask(id, task)
                else when (tab) {
                    "实时" -> {
                        content.label("任务", 20f)
                        if (snapshot.tasks.isEmpty()) content.label("当前没有活动观测。")
                        snapshot.tasks.values.sortedWith(compareByDescending<AgentTask> { it.requests.isNotEmpty() }
                            .thenByDescending(AgentTask::updatedAt)).forEach { item ->
                            val state = if (item.observation == AgentObservation.ACTIVE) status(item.state) else "最后已知 · " + status(item.state)
                            card(item.title ?: engine(item.provider), "${engine(item.provider)} · $state") {
                                detail = item.id
                                fromObservation = true
                                render()
                            }
                        }
                        if (snapshot.providers.isNotEmpty()) content.label("Provider", 20f)
                        snapshot.providers.values.forEach { card(engine(it.id), it.state) }
                    }
                    "队列" -> queue(id)
                    "历史" -> {
                        val items = source.tasks(id).getJSONArray("items")
                        repeat(items.length()) { index ->
                            val row = items.getJSONObject(index)
                            val provider = engine(row.optString("provider"))
                            card(row.optString("taskTitle", provider), "$provider · ${status(row.optString("state"))}") {
                                detail = row.getString("taskId")
                                fromObservation = true
                                render()
                            }
                        }
                        val alerts = source.alerts(id).getJSONArray("items")
                        content.label("提醒记录 · ${alerts.length()}", 20f)
                        repeat(alerts.length()) { index ->
                            val alert = alerts.getJSONObject(index)
                            val alertId = alert.getString("id")
                            val shared = alertId in snapshot.sharedHandled
                            val text = "${alert.optString("provider")} · ${alert.optString("kind")}" +
                                if (shared) " · 协作范围已处理" else ""
                            content.addView(scheduleButton(text) {
                                val display = column()
                                display.addView(scheduleButton("查看任务") {
                                    modal?.dismiss()
                                    detail = alert.getString("taskId")
                                    fromObservation = true
                                    render()
                                })
                                val scopes = agents.credentials.read(id)?.scopes.orEmpty()
                                if (!alert.optBoolean("acknowledged") && "acknowledge" in scopes) {
                                    display.addView(scheduleButton("向 Bridge 确认已读") {
                                        runAction { source.acknowledge(id, alertId); message("Bridge 已确认本设备已读。") }
                                    })
                                }
                                if (!shared && "collaboration" in scopes) {
                                    display.addView(scheduleButton("在协作范围标记已处理") {
                                        runAction { source.shareAlert(id, alertId); message("已保存协作标记。") }
                                    })
                                }
                                dialog("提醒", display)
                            })
                        }
                    }
                    "统计" -> {
                        val facts = source.statistics(id, AgentStatisticsQuery(zone = java.util.TimeZone.getDefault().id))
                        content.label("今日执行", 20f)
                        val total = facts.getJSONObject("total")
                        card("${total.optInt("executions")} 次执行", "结束 ${total.optInt("ended")}   ·   失败 ${total.optInt("failed")}")
                        card(total.opt("tokens")?.takeUnless { it == JSONObject.NULL }?.toString() ?: "未知 Token 用量",
                            "Token 样本 ${total.optInt("tokenSamples")}   ·   部分样本 ${total.optInt("partialTokenSamples")}")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                content.label("暂时无法读取此页面，请检查当前授权。")
            }
        }
    }

    private fun openTaskButton(id: String, label: String, observation: Boolean = false) {
        content.addView(scheduleButton(label) { detail = id; fromObservation = observation; render() })
    }

    private suspend fun queue(endpoint: String) {
        val state = source.control(endpoint)
        todoDraft?.let { draft ->
            content.label("来自 Todo · ${draft.task}")
            val hosts = source.hosts.value.values.associateBy { it.hostId }
            agents.todoLinks.all().filterValues { it == draft }.keys.forEach { (hostId, taskId) ->
                val host = hosts[hostId]
                if (host != null) content.addView(scheduleButton("查看关联 AI 任务 · ${taskId.take(12)}") {
                    selected = host.endpointId
                    detail = taskId
                    fromObservation = false
                    render()
                })
            }
        }
        content.label("托管队列 · ${if (state.paused) "已暂停" else "并发 ${state.parallel}"}")
        state.projects.forEach { project ->
            content.label("${project.id} · ${project.scopes.sorted().joinToString()}")
            if ("task_control" in project.scopes) {
                content.addView(scheduleButton("新建任务 · ${project.id}") { create(endpoint, project, state) })
            }
            if ("session_content" in project.scopes || "git_write" in project.scopes) {
                project.workspaces.forEach { workspace ->
                    content.addView(scheduleButton("工作区 · $workspace") {
                        runAction {
                            val facts = source.controlWorkspace(endpoint, workspace, project.diff)
                            val panel = column()
                            panel.label(facts.toString(2))
                            val rows = facts.optJSONArray("managedWorktrees")
                            if ("git_write" in project.scopes && rows != null) for (index in 0 until rows.length()) {
                                val item = rows.getJSONObject(index)
                                if (item.optString("state") == "ready" && item.optString("id") == workspace) {
                                    panel.addView(scheduleButton("检查并移除受管工作区") {
                                        dialog("移除受管工作区", column().apply { label("Bridge 会核对占用及本地修改。") }) {
                                            runAction { send(endpoint, AgentControlCommand.WorktreeRemove(workspace)) }
                                        }
                                    })
                                }
                            }
                            dialog("工作区 · $workspace", panel)
                        }
                    })
                }
            }
            if ("git_write" in project.scopes && project.worktree) {
                content.addView(scheduleButton("新建 Git 工作区 · ${project.id}") {
                    runAction {
                        val facts = source.controlWorkspace(endpoint, project.id, false)
                        val refs = facts.optJSONArray("branches")
                        val names = listOfNotNull(project.base.takeIf(String::isNotBlank)) +
                            if (refs == null) emptyList() else List(refs.length()) { refs.getString(it) }
                        val form = column()
                        val base = form.choice("基于已授权仓库的本地引用", names.distinct(), project.base)
                        dialog("新建受管 Git 工作区", form) {
                            val selectedBase = base.selectedItem as? String ?: return@dialog
                            runAction { send(endpoint, AgentControlCommand.WorktreeCreate(project.id, selectedBase)) }
                        }
                    }
                })
            }
        }
        source.controlPage(endpoint, emptyMap()).items.forEach {
            openTaskButton(it.id, "${it.title ?: it.provider} · ${it.state}")
        }
        content.addView(scheduleButton("操作回执") { runAction { receiptList(endpoint) } })
        content.addView(scheduleButton("审计记录") {
            runAction { message(source.controlAudit(endpoint).toString(2)) }
        })
    }

    private fun receiptText(receipt: AgentControlReceipt) = listOfNotNull(
        receipt.operationId, receipt.action.ifBlank { null },
        when (receipt.state) {
            "received" -> "Bridge 已接收"
            "accepted" -> "Bridge 已接受操作"
            "dispatched" -> "已派送"
            "observed" -> "已观察生效"
            "rejected" -> "明确拒绝"
            "forbidden" -> "当前授权不可查询"
            "archived" -> "接收窗口已关闭，远端效果仍需核对"
            "retryNotAccepted" -> "本次重试未接收，原结果待核对"
            "notFound", "unknown" -> "结果待核对"
            else -> receipt.state
        }, receipt.target, receipt.reason, receipt.associationOutcome?.name
    ).joinToString("\n")

    private suspend fun receiptList(endpoint: String, before: String? = null, localOffset: Int = 0, local: Boolean = true) {
        val form = column()
        val query = form.field("原操作 UUIDv7")
        form.addView(scheduleButton("按 ID 核对") {
            runAction { inspectReceipt(endpoint, query.text.toString().trim()) }
        })
        form.addView(scheduleButton(if (local) "浏览 Bridge 回执" else "返回本机待核对") {
            runAction { receiptList(endpoint, local = !local) }
        })
        if (local) {
            val items = source.localControlOperations(endpoint)
            items.drop(localOffset).take(12).forEach { entry ->
                val suffix = when {
                    entry.recoveryError -> " · 原子日志待修复"
                    entry.disposition.stopped -> " · 仅核对"
                    entry.archived -> " · 归档"
                    else -> " · 待核对"
                }
                form.addView(scheduleButton(entry.id + suffix) { runAction { inspectReceipt(endpoint, entry.id) } })
            }
            if (localOffset + 12 < items.size)
                form.addView(scheduleButton("下一页") { runAction { receiptList(endpoint, localOffset = localOffset + 12) } })
            if (localOffset > 0)
                form.addView(scheduleButton("上一页") { runAction { receiptList(endpoint, localOffset = localOffset - 12) } })
        } else {
            val page = source.controlReceiptPage(endpoint, before)
            page.items.forEach { row ->
                form.addView(scheduleButton("${row.state} · ${row.operationId}") {
                    runAction { inspectReceipt(endpoint, row.operationId) }
                })
            }
            page.next?.let { next ->
                form.addView(scheduleButton("下一页") { runAction { receiptList(endpoint, next, local = false) } })
            }
        }
        dialog("命令回执", form)
    }

    private suspend fun inspectReceipt(endpoint: String, operation: String) {
        require(UUID.fromString(operation).toString() == operation)
        val receipt = try {
            source.controlReceipt(endpoint, operation)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        val entry = source.localControlOperations(endpoint).find { it.id == operation }
        val form = column()
        form.label(receipt?.let(::receiptText) ?: "$operation\n连接或授权待恢复，操作结果未知。")
        if (entry?.recoveryError == true) form.label("本机原子日志无法恢复，原操作身份仍保留。")
        if (entry != null && !entry.recoveryError) {
            entry.windowRemainingMillis?.let { form.label("距预计接收窗口关闭约 ${(it.coerceAtLeast(0) + 59_999) / 60_000} 分钟") }
            if (!entry.disposition.stopped && !entry.archived) {
                form.label("需要重试时，以原表单和完全相同的参数提交。共享操作日志会沿用原操作身份。")
                form.addView(scheduleButton("停止主动重试") {
                    dialog("停止主动重试", column().apply { label("后续相同参数只核对回执。远端仍可能收到迟到的原请求。") }) {
                        runAction { source.stopControlRetry(endpoint, operation); inspectReceipt(endpoint, operation) }
                    }
                })
            }
            val todo = entry.todo
            if (todo != null) {
                form.label("Todo · " + (todo.dataset ?: "本机") + " / " + todo.owner + " / " + todo.task + " · 期次 " + (todo.occurrence ?: "单次"))
                if (entry.target != null || entry.disposition.windowClosed) {
                    form.addView(scheduleButton("选择已有 AI 任务恢复关联") {
                        runAction { recoveryTasks(endpoint, entry) }
                    })
                }
                form.addView(scheduleButton("放弃本地 Todo 关联意图") {
                    dialog("放弃本地关联意图", column().apply { label("保留原命令的核对记录和已有远端任务。") }) {
                        runAction { message(source.recoverControlTodo(endpoint, operation).name) }
                    }
                })
            } else if (entry.archived && entry.disposition.windowClosed) {
                form.addView(scheduleButton("解除本机重试关联") {
                    dialog("确认已核对原操作", column().apply { label("此操作保留原记录。后续提交相同参数可以创建新操作。") }) {
                        runAction { source.detachControlRetry(endpoint, operation); receiptList(endpoint) }
                    }
                })
            }
        }
        form.addView(scheduleButton("回执列表") { runAction { receiptList(endpoint) } })
        dialog("核对操作", form)
    }

    private suspend fun recoveryTasks(endpoint: String, entry: AgentLocalOperation, before: String? = null) {
        require(entry.todo?.let { agents.todo(it) } != null) { "Todo 已失效" }
        val target = entry.target
        val page = if (target != null) AgentControlPage(listOf(source.controlTask(endpoint, target).task), 1, null)
        else source.controlPage(endpoint, buildMap { put("limit", "12"); before?.let { put("before", it) } })
        val form = column()
        page.items.forEach { task ->
            form.addView(scheduleButton("${task.title ?: task.provider} · ${task.id}") {
                dialog("恢复到此已有任务", column().apply { label(task.id) }) {
                    runAction { message(source.recoverControlTodo(endpoint, entry.id, task.id).name) }
                }
            })
        }
        page.next?.let { next ->
            form.addView(scheduleButton("下一页") { runAction { recoveryTasks(endpoint, entry, next) } })
        }
        dialog("恢复 Todo 关联", form)
    }

    private fun LinearLayout.choice(label: String, values: List<String>, selected: String? = null) =
        Spinner(this@PhoneAgentActivity).also { spinner ->
            label(label, 14f)
            spinner.adapter = ArrayAdapter(this@PhoneAgentActivity, android.R.layout.simple_spinner_dropdown_item, values)
            spinner.setSelection(values.indexOf(selected).coerceAtLeast(0))
            addView(spinner)
        }

    private fun Spinner.onChoice(change: () -> Unit) {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = change()
        }
    }

    private fun create(endpoint: String, project: AgentControlProject, control: AgentControlSnapshot,
        existing: AgentManagedTask? = null) {
        val form = column()
        val workspace = form.choice("工作区", project.workspaces, existing?.workspace)
        val provider = form.choice("Provider", project.providers, existing?.provider)
        if (existing != null) {
            workspace.isEnabled = false
            provider.isEnabled = false
        }
        val title = form.field("任务标题", existing?.title.orEmpty())
        val prompt = form.field("任务指令")
        val priority = form.choice("优先级", (-5..5).map(Int::toString), "0")
        val model = form.choice("模型", listOf("主机默认"))
        val effort = form.choice("推理等级", listOf("主机默认"))
        val start = form.choice("执行方式", listOf("加入队列", "资源空闲时直接执行"))
        val mode = form.choice("依赖满足条件", listOf("前序执行成功", "前序已人工验收"))
        val dependencies = column().also(form::addView)
        var checks = emptyMap<String, CheckBox>()
        fun models() = control.providers[provider.selectedItem as? String]?.models.orEmpty()
        fun Spinner.options(values: List<String>) {
            adapter = ArrayAdapter(this@PhoneAgentActivity, android.R.layout.simple_spinner_dropdown_item, values)
        }
        provider.onChoice { model.options(listOf("主机默认") + models().map { it.id }) }
        model.onChoice {
            effort.options(listOf("主机默认") + models().getOrNull(model.selectedItemPosition - 1)?.efforts.orEmpty())
        }
        workspace.onChoice {
            dependencies.removeAllViews()
            checks = control.tasks.filter { it.workspace == workspace.selectedItem && it.id != existing?.id }.take(16)
                .associate { task -> task.id to CheckBox(this).apply {
                    text = "依赖 ${task.title ?: task.id.take(8)} · ${status(task.state)}"
                    dependencies.addView(this)
                } }
        }
        var todo = todoDraft
        val association = TextView(this).apply { text = todo?.task.orEmpty(); form.addView(this) }
        form.addView(scheduleButton("选择 Todo") {
            runAction { chooseTodo(keepForm = true) { item -> todo = item; association.text = item.task } }
        })
        form.addView(scheduleButton("取消此次 Todo 关联") { todo = null; association.text = "" })
        dialog(if (existing == null) "新建托管任务" else "继续托管会话", form) {
            val submitting = modal
            val depends = checks.filterValues { it.isChecked }.keys.toList()
            if (title.text.isBlank() || prompt.text.isBlank() || depends.size > 8) {
                prompt.error = "请填写标题和指令，并选择至多 8 项依赖"
                return@dialog
            }
            val work = workspace.selectedItem as? String ?: return@dialog
            val engine = provider.selectedItem as? String ?: return@dialog
            runAction(preserve = submitting) {
                require(todo?.let { agents.todo(it) != null } != false)
                send(endpoint, AgentControlCommand.Create(work, engine, title.text.toString(), prompt.text.toString(),
                    priority.selectedItem.toString().toInt(), existing?.session, depends,
                    models().getOrNull(model.selectedItemPosition - 1)?.id,
                    (effort.selectedItem as? String)?.takeIf { effort.selectedItemPosition > 0 },
                    if (mode.selectedItemPosition == 0) "success" else "verified",
                    if (start.selectedItemPosition == 0) "queue" else "immediate"), todo)
            }
        }
    }

    private fun showObserved(endpoint: String, task: AgentTask) {
        val provider = engine(task.provider)
        val host = source.hosts.value[endpoint]
        val observation = when (task.observation) {
            AgentObservation.ACTIVE -> if (host?.current == true) "正在观察" else "最后已知活动"
            AgentObservation.STALE -> "观测已过期"
            AgentObservation.HISTORICAL -> "历史记录"
            AgentObservation.TERMINAL -> "本轮已结束"
        }
        card(task.title ?: provider, listOfNotNull(provider, status(task.state), observation).joinToString(" · "))
        content.label("被动观察 · 主机 ${task.hostId} · 项目 ${task.projectLabel ?: task.projectId ?: "未公开"}")
        val age = task.observationAgeMillis()
        val duration = (task.endedAt ?: task.observedAt ?: task.updatedAt) - task.startedAt
        content.label("最近观测 ${age?.let { "${it / 1000} 秒前" } ?: "时间未知"} · 已记录耗时 ${duration.coerceAtLeast(0) / 1000} 秒")
        content.label("动作 ${task.actionLabel ?: "未公开"} · 阶段 ${task.phase ?: "未知"} · 验证 ${task.verification}")
        content.label("证据 ${task.confidence} · 来源 ${task.origin}")
        if (task.requests.isNotEmpty() || task.wait != null || task.requestsOverflow) {
            content.label(if (observation == "正在观察") "等待原 Agent 处理" else "最后已知的等待请求", 19f)
            task.requests.forEach { request ->
                content.label("${request.kind} · ${request.id}" + if (request.ambiguous) "（待核对）" else "")
            }
            if (task.requestsOverflow) content.label("部分请求未纳入观测")
        }
        content.label("计划", 19f)
        if (task.plan.isNullOrEmpty()) content.label("未提供计划")
        task.plan.orEmpty().forEach { step -> content.label("${step.title ?: step.id} · ${step.status}") }
        val activity = task.details().optJSONArray("activity")
        content.label("最近活动", 19f)
        if (activity == null || activity.length() == 0) content.label("未提供活动记录")
        if (activity != null) for (index in activity.length() - 1 downTo maxOf(0, activity.length() - 12)) {
            val row = activity.optJSONObject(index) ?: continue
            val parts = listOf("type", "tool", "label").mapNotNull { key -> row.optString(key).takeIf(String::isNotBlank) }
            val time = row.optLong("time").takeIf { it > 0 }?.let {
                java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))
            }
            content.label((parts + listOfNotNull(time)).joinToString(" · "))
        }
        content.label("文件访问", 19f)
        if (task.files.isEmpty()) content.label("未提供文件信息")
        task.files.forEach { file -> content.label("${file.access} · ${file.label ?: "名称未公开"}") }
        content.label("结果 · ${task.resultSummary ?: "未提供摘要"}")
        content.label("Token ${task.tokens ?: "未知"}" + if (task.tokensPartial) "（部分覆盖）" else "")
    }

    private suspend fun showTask(endpoint: String, id: String) {
        content.addView(scheduleButton("返回任务列表") { detail = null; render() })
        if (fromObservation) {
            val observed = source.observedTask(endpoint, id)
            if (!observed.managed) {
                showObserved(endpoint, observed)
                return
            }
        }
        val data = if (fromObservation) source.managedObservation(endpoint, id) else source.controlTask(endpoint, id)
        val task = data.task
        val state = source.control(endpoint)
        val project = state.projects.firstOrNull { it.id == task.project }
        content.label(task.title ?: task.provider, 22f)
        content.label("${engine(task.provider)} · ${status(task.state)} · ${task.reason.orEmpty()}")
        if (project != null && "task_control" in project.scopes) {
            if (task.state in setOf("queued", "resource", "dependency")) {
                taskAction(endpoint, task.id, "取消排队", AgentControlCommand.TaskAction.CANCEL)
                content.addView(scheduleButton("调整优先级") {
                    val form = column()
                    val value = form.field("优先级", task.priority.toString())
                    dialog("调整优先级", form) {
                        runAction { send(endpoint, AgentControlCommand.Priority(task.id, value.text.toString().toInt())) }
                    }
                })
            }
            val provider = state.providers[task.provider]
            if (task.state in setOf("running", "waiting") && provider?.interrupt == true)
                taskAction(endpoint, task.id, "中断执行", AgentControlCommand.TaskAction.INTERRUPT)
            if (task.state in setOf("running", "waiting") && provider?.steer == true) {
                content.addView(scheduleButton("补充指令") {
                    val form = column()
                    val prompt = form.field("指令")
                    dialog("补充指令", form) {
                        runAction { send(endpoint, AgentControlCommand.Steer(task.id, prompt.text.toString())) }
                    }
                })
            }
            if (task.state in setOf("succeeded", "failed", "cancelled")) {
                content.addView(scheduleButton("继续会话") { create(endpoint, project, state, task) })
            }
            if (task.state == "succeeded" && !task.verified)
                taskAction(endpoint, task.id, "确认业务验收", AgentControlCommand.TaskAction.VERIFY)
        }
        data.requests.forEach { request ->
            content.addView(scheduleButton(if (request.kind == "permission") "查看权限请求" else "填写用户输入") {
                runAction { review(endpoint, task.id, request) }
            })
        }
        val host = source.hosts.value[endpoint]?.hostId ?: error("Host changed")
        val link = agents.todoLinks.linked(host, task.id)
        if ("collaboration" in agents.credentials.read(endpoint)?.scopes.orEmpty()) {
            content.addView(scheduleButton("协作 Todo 关联") {
                runAction { showSharedTodo(endpoint, task.id, link) }
            })
        }
        if (project != null && "task_control" in project.scopes && task.state in setOf("failed", "cancelled")) {
            taskAction(endpoint, task.id, "重试已终结任务", AgentControlCommand.TaskAction.RETRY)
        }
        if (link == null) content.addView(scheduleButton("关联已有 Todo") {
            runAction { chooseTodo { item ->
                runAction {
                    require(agents.todo(item) != null)
                    withContext(Dispatchers.IO) { agents.todoLinks.replace(host, task.id, item) }
                }
            } }
        }) else {
            content.addView(scheduleButton("查看关联 Todo") {
                runAction {
                    val (view, item) = agents.todo(link) ?: error("Todo changed")
                    dialog("关联 Todo", column().apply { label(item.text) }, if (item.completed) null else {
                        {
                            saveProductivity(view, ProductivityEdit.SetTaskCompleted(item.id, true, link.occurrence))
                        }
                    })
                }
            })
            content.addView(scheduleButton("解除本机关联") {
                dialog("解除 Todo 关联", column().apply { label(link.task) }) {
                    runAction { withContext(Dispatchers.IO) { agents.todoLinks.replace(host, task.id, null) } }
                }
            })
        }
        data.messages.lastOrNull { it.role == "assistant" && it.text.isNotBlank() }?.let { result ->
            content.addView(scheduleButton("保存回复") {
                runAction {
                    val view = agents.productivity(PhoneProductivity.dataset(PhoneProductivity.mode()))
                    val resultForm = column()
                    val title = resultForm.field("标题", task.title ?: "AI 回复")
                    val text = resultForm.field("正文", result.text)
                    val copy = resultForm.field("另存用途（可选，为同一位置保存独立记录）")
                    fun save(list: String?) {
                        val draft = modal
                        runAction(preserve = draft) {
                            saveAgentResult(view, host, task.id, list, copy.text.toString().trim(),
                                title.text.toString(), text.text.toString())
                        }
                    }
                    resultForm.addView(scheduleButton("保存为备忘") { save(null) })
                    view.content.lists.take(32).forEach { list ->
                        resultForm.addView(scheduleButton("保存为 Todo · ${list.name}") { save(list.id) })
                    }
                    dialog("保存 AI 回复", resultForm)
                }
            })
        }
        data.messages.forEach { content.label("${it.role}\n${it.text}") }
    }

    private suspend fun chooseTodo(keepForm: Boolean = false, done: (AgentTodoIntent) -> Unit) {
        val dataset = PhoneProductivity.dataset(PhoneProductivity.mode())
        val view = agents.productivity(dataset)
        val choices = view.content.tasks.filter { !view.content.plan(it.id).ended }.take(64)
        if (keepForm) {
            if (!active) return
            if (choices.isEmpty()) {
                modal?.setTitle("当前数据来源没有可选择的 Todo")
                return
            }
            AlertDialog.Builder(this).setTitle("选择 Todo")
                .setItems(choices.map { it.text.take(96) }.toTypedArray()) { _, index ->
                    val item = choices[index]
                    val plan = view.content.plan(item.id)
                    done(AgentTodoIntent(dataset, item.listId, item.id, plan.occurrence.takeUnless { plan.repeat == TodoRepeat.NONE }))
                }.setNegativeButton("关闭", null).show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            return
        }
        val form = column()
        for (item in choices) {
            form.addView(scheduleButton(item.text.take(96)) {
                modal?.dismiss()
                val plan = view.content.plan(item.id)
                done(AgentTodoIntent(dataset, item.listId, item.id, plan.occurrence.takeUnless { plan.repeat == TodoRepeat.NONE }))
            })
        }
        if (choices.isEmpty()) form.label("当前数据来源没有可选择的 Todo。")
        dialog("选择 Todo", form)
    }

    private suspend fun showSharedTodo(endpoint: String, task: String, local: AgentTodoIntent?) {
        val row = source.sharedTodo(endpoint, task)
        val form = column()
        val shared = row.link
        if (shared != null) {
            val found = runCatching { agents.todo(shared) }.getOrNull()
            form.label(found?.second?.text ?: "共享待办 · ${shared.task}")
            form.addView(scheduleButton("解除共享关联") {
                runAction {
                    val result = source.saveSharedTodo(endpoint, task, row.revision, null)
                    message(if (result.conflict) "修订已变化，请重新读取。" else "已保存解除标记。")
                }
            })
        } else form.label("当前没有共享关联。")
        if (local?.dataset != null) form.addView(scheduleButton("共享本机已关联的待办") {
            runAction {
                require(agents.todo(local) != null)
                val result = source.saveSharedTodo(endpoint, task, row.revision, local)
                message(if (result.conflict) "修订已变化，请重新读取。" else "已保存共享关联。")
            }
        })
        dialog("协作 Todo · 修订 ${row.revision}", form)
    }

    private suspend fun saveAgentResult(view: ProductivityView, host: String, task: String, list: String?, copy: String,
        title: String, text: String) {
        require(text.isNotBlank() && copy.length <= 80)
        val version = checkNotNull(view.version)
        val dataset = PhoneProductivity.dataset(PhoneProductivity.mode())
        require(dataset == null || dataset == version.datasetId)
        val latest = agents.productivity(dataset)
        require(latest.version?.datasetId == version.datasetId && latest.writeBlock == null)
        val suffix = if (copy.isEmpty()) "" else "|copy:$copy"
        val id = UUID.nameUUIDFromBytes("agent-result|$host|$task|${version.datasetId}|${list.orEmpty()}$suffix"
            .encodeToByteArray()).toString()
        fun exists(current: ProductivityView) = current.version?.datasetId == version.datasetId &&
            (current.content.tasks.any { it.id == id } || current.content.memos.any { it.id == id })
        if (exists(latest)) {
            message("此回复已保存到该位置，已保留现有记录。")
            return
        }
        require(list == null || latest.content.lists.any { it.id == list })
        val record = if (list == null) ProductivityRecord.Memo(id, title, text)
        else ProductivityRecord.Task(id, list, text, false,
            (latest.content.tasks.filter { it.listId == list }.maxOfOrNull { it.position } ?: -1) + 1)
        val outcome = suspendCancellableCoroutine<Result<Unit>> { continuation ->
            PhoneProductivity.data.save(checkNotNull(latest.version), listOf(ProductivityEdit.Create(record)),
                { continuation.resume(it) })
        }
        if (outcome.isSuccess || exists(agents.productivity(dataset))) message("已保存。")
        else error("保存结果待核对，请保留原保存位置及用途后重试。")
    }

    private fun saveProductivity(view: ProductivityView, edit: ProductivityEdit) {
        val version = view.version ?: run { message("数据来源当前不可写。"); return }
        PhoneProductivity.data.save(version, listOf(edit), { result ->
            message(if (result.isSuccess) "已保存。" else "写入结果待核对，请重新读取当前数据。")
        })
    }

    private suspend fun review(endpoint: String, id: String, request: AgentControlRequest) {
        val current = source.controlTask(endpoint, id).requests.singleOrNull {
            it.id == request.id && it.fingerprint == request.fingerprint
        } ?: error("Expired")
        val form = column()
        form.label("请求有效期至 " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(current.expires)))
        if (current.kind == "permission") {
            form.label(current.description)
            if (current.canApprove) form.addView(scheduleButton("允许本次请求") {
                modal?.dismiss()
                runAction { send(endpoint, AgentControlCommand.Decide(id, current, true)) }
            })
            form.addView(scheduleButton("拒绝请求") {
                modal?.dismiss()
                runAction { send(endpoint, AgentControlCommand.Decide(id, current, false)) }
            })
            dialog("确认权限请求", form)
        } else {
            val answers = current.questions.associate { question ->
                form.label(question.text)
                question.options.forEach { form.label(it + " " + question.descriptions[it].orEmpty()) }
                val group = if (question.multiple) null else android.widget.RadioGroup(this).also(form::addView)
                val choices = question.options.associateWith { value ->
                    val option = if (group == null) android.widget.CheckBox(this) else android.widget.RadioButton(this)
                    option.text = value
                    option.id = View.generateViewId()
                    (group ?: form).addView(option)
                    option
                }
                val custom = if (question.custom) form.field("自定义选项") else null
                question.id to { choices.filterValues { it.isChecked }.keys.toList() +
                    listOfNotNull(custom?.text?.toString()?.takeIf(String::isNotBlank)) }
            }
            form.addView(scheduleButton("拒绝提供输入") {
                modal?.dismiss()
                runAction { send(endpoint, AgentControlCommand.Answer(id, current, null)) }
            })
            dialog("提交用户输入", form) {
                runAction { send(endpoint, AgentControlCommand.Answer(id, current, answers.mapValues { it.value() })) }
            }
        }
    }

    private fun taskAction(endpoint: String, id: String, label: String, action: AgentControlCommand.TaskAction) {
        content.addView(scheduleButton(label) {
            dialog(label, column().apply { label(id) }) {
                runAction { send(endpoint, AgentControlCommand.Task(id, action)) }
            }
        })
    }

    private suspend fun send(endpoint: String, command: AgentControlCommand, todo: AgentTodoIntent? = null) {
        val result = source.sendControl(endpoint, "", command, todo)
        message("${result.action} · ${result.state}\n${result.operationId}\n${result.reason.orEmpty()}")
    }
}
