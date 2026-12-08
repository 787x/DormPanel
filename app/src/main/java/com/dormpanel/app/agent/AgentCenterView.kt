package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.widget.*
import android.view.View
import android.view.ViewGroup
import android.graphics.drawable.GradientDrawable
import com.dormpanel.agent.core.*
import com.dormpanel.app.appearance.*
import java.time.*
import kotlinx.coroutines.*

internal class AgentCenterState {
    var tab = 0
    var selected: AgentTaskRef? = null
    var filter = AgentFilter()
    var execution: String? = null
    var days = 30
    var archived = false
    val scroll = IntArray(5)
}

internal class AgentCenterView(
    context: Context, private val controller: AgentController, private val state: AgentCenterState,
    back: () -> Unit, appearance: AppearanceState,
) : LinearLayout(context), AppearanceAware {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private var request: Job? = null
    private var detailRequest: Job? = null
    private var ui = AgentUiState(controller.settings.value, controller.source.hosts.value)
    private var palette = PanelPalette.forMode(appearance.themeMode)
    private val title = context.agentLabel("AI 智能体中心", 28f)
    private val summary = context.agentLabel("", 17f)
    private val tools = context.agentRow()
    private val detail = context.agentColumn()
    private val tabs = context.agentRow()
    private var entries = emptyList<Entry>()
    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = entries[position].key.hashCode().toLong()
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? TextView) ?: context.agentLabel("", 18f).apply {
                minHeight = context.agentDp(56)
                gravity = android.view.Gravity.CENTER_VERTICAL
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            cell.text = getItem(position).text
            cell.setTextColor(palette.text)
            return cell
        }
    }
    private val left = ListView(context).apply {
        adapter = this@AgentCenterView.adapter
        setOnItemClickListener { _, _, position, _ -> entries[position].click() }
        dividerHeight = context.agentDp(2)
    }
    private val right = ScrollView(context).apply { addView(detail) }
    private var signature = ""
    private var selectedHost: String? = null
    private var selectedProject: Pair<String, String>? = null
    private var remoteTask: AgentTask? = null
    private var requestedTask: AgentTaskRef? = null
    private var statistics = emptyList<Entry>()
    private val projectHistory = linkedMapOf<String, List<AgentTask>>()
    private var alerts = emptyList<Pair<AgentHostState, AgentAlert>>()
    private var showAlerts = false
    private var search = ""
    private var historyEnd: Long? = null
    private val history = linkedMapOf<String, HistoryPage>()

    init {
        orientation = VERTICAL
        val pad = context.agentDp(16)
        setPadding(pad, pad, pad, pad)
        addView(context.agentRow().apply {
            addView(context.agentButton("返回", back))
            addView(title, LayoutParams(0, -2, 1f))
            addView(context.agentButton("AI 设置") { context.agentPreferences(scope, controller) })
        })
        addView(summary)
        addView(tabs.apply {
            listOf("实时任务", "项目", "历史", "统计", "主机").forEachIndexed { index, label ->
                addView(context.agentButton(label) { switch(index) }, LayoutParams(0, -2, 1f))
            }
        })
        addView(tools)
        addView(context.agentRow().apply {
            addView(this@AgentCenterView.left, LayoutParams(0, -1, 0.42f))
            addView(this@AgentCenterView.right, LayoutParams(0, -1, 0.58f))
        }, LayoutParams(-1, 0, 1f))
        applyAppearance(appearance)
        toolbar()
        render()
        left.post { left.setSelection(state.scroll[state.tab]) }
    }

    fun active(value: Boolean) {
        if (value && collector == null) collector = scope.launch {
            controller.ui.collect { update ->
                if (ui.settings.enabled && !update.settings.enabled) {
                    history.clear()
                    projectHistory.clear()
                    historyEnd = null
                    statistics = emptyList()
                    alerts = emptyList()
                    remoteTask = null
                    request?.cancel()
                    detailRequest?.cancel()
                    reset()
                }
                ui = update
                render()
            }
        }
        if (!value) {
            collector?.cancel()
            collector = null
            request?.cancel()
            detailRequest?.cancel()
            requestedTask = null
        }
    }

    override fun onDetachedFromWindow() {
        state.scroll[state.tab] = left.firstVisiblePosition
        scope.cancel()
        super.onDetachedFromWindow()
    }

    override fun applyAppearance(state: AppearanceState) {
        palette = PanelPalette.forMode(state.themeMode)
        title.setTextColor(palette.text)
        summary.setTextColor(palette.secondary)
        left.background = roundedSurface()
        right.background = roundedSurface()
        right.setPadding(context.agentDp(12), context.agentDp(4), context.agentDp(8), context.agentDp(4))
        adapter.notifyDataSetChanged()
        styleTabs()
        (0 until detail.childCount).forEach { (detail.getChildAt(it) as? TextView)?.setTextColor(palette.text) }
    }

    fun open(ref: AgentTaskRef?) {
        if (ref != null) {
            switch(0)
            select(ref)
        }
    }

    private fun reset() {
        signature = ""
        detail.removeAllViews()
        right.scrollTo(0, 0)
    }

    private fun switch(index: Int) {
        state.scroll[state.tab] = left.firstVisiblePosition
        request?.cancel()
        detailRequest?.cancel()
        requestedTask = null
        state.tab = index
        state.selected = null
        reset()
        toolbar()
        styleTabs()
        render()
        left.post { left.setSelection(state.scroll[index]) }
        if (index == 1 && projectHistory.isEmpty()) loadProjects()
    }

    private fun toolbar() {
        tools.removeAllViews()
        fun action(label: String, click: () -> Unit) { tools.addView(context.agentButton(label, click)) }
        when (state.tab) {
            0 -> action("筛选") { filters() }
            1 -> {
                action("筛选") { filters() }
                action("读取近期项目") { loadProjects() }
            }
            2 -> {
                action("筛选") { filters() }
                action(if (showAlerts) "刷新提醒记录" else "加载下一页") { if (showAlerts) loadAlerts() else loadHistory() }
                action(if (showAlerts) "任务历史" else "提醒记录") {
                    showAlerts = !showAlerts
                    state.selected = null
                    reset()
                    toolbar()
                    if (showAlerts) loadAlerts()
                    render()
                }
                if (!showAlerts) action("搜索已加载任务") {
                    val field = context.agentField("名称、项目或 Provider", search)
                    AlertDialog.Builder(context).setTitle("仅搜索已加载任务").setView(field)
                        .setNegativeButton("取消", null).setPositiveButton("应用") { _, _ ->
                            search = field.text.take(80).toString()
                            render()
                        }.show()
                }
            }
            3 -> {
                listOf("today" to "今日", "week" to "本周", "month" to "本月").forEach { (period, label) ->
                    action(label) { loadStats(AgentStatisticsQuery(period, ZoneId.systemDefault().id)) }
                }
                action("自定义") { customStats() }
            }
            4 -> action("添加主机") { context.editAgentHost(scope, controller, null) }
        }
    }

    private fun filters() {
        val form = context.agentColumn()
        val previous = state.filter
        val host = form.select("主机", (listOf(null, previous.host) + ui.settings.hosts.map { it.endpoint.hostId }).distinct(), previous.host) {
            if (it == null) "全部" else ui.settings.hosts.find { config -> config.endpoint.hostId == it }?.name?.takeIf(String::isNotBlank) ?: it
        }
        val providers = ui.tasks.map { it.task.provider }
        val provider = form.select("Provider", (listOf(null, previous.provider) + providers).distinct(), previous.provider) { it ?: "全部" }
        val projects = (ui.tasks + cachedProjects()).mapNotNull { row ->
            row.task.projectId?.let { (row.ref.host to it) to "${row.project} · ${row.hostName} · ${it.take(8)}" }
        }.toMap()
        val priorProject = previous.project?.let { id -> previous.host?.let { it to id } }
        val project = form.select("项目（选定后使用其所属主机）", (listOf(null, priorProject) + projects.keys).distinct(), priorProject) {
            if (it == null) "全部" else projects[it] ?: "项目 · ${it.second.take(8)}"
        }
        val execution = form.select("执行状态", agentExecutionStates, state.execution) { it?.let(::agentState) ?: "全部" }
        val days = form.select("历史时间范围", listOf(1, 7, 30, 90, 365), state.days) { "最近 $it 天" }
        val archive = form.check("历史仅显示已归档任务", state.archived)
        AlertDialog.Builder(context).setTitle("筛选").setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton("取消", null).setPositiveButton("应用") { _, _ ->
                val selected = project()
                state.filter = AgentFilter(selected?.first ?: host(), provider(), selected?.second)
                state.execution = execution()
                state.days = days()
                state.archived = archive.isChecked
                state.selected = null
                selectedProject = null
                history.clear()
                historyEnd = null
                request?.cancel()
                request = null
                reset()
                if (state.tab == 2) { if (showAlerts) loadAlerts() else loadHistory() }
                render()
            }.show()
    }

    private fun render() {
        val tasks = ui.tasks
        val config = ui.settings
        summary.text = when {
            !config.ready -> "正在读取配置"
            !config.enabled -> "AI 监控已关闭"
            config.hosts.isEmpty() -> "请在「主机」添加 Agent Bridge"
            else -> "已同步 ${ui.hosts.values.count { it.current }}/${config.hosts.size}   ·   确认活动 ${tasks.count { it.active }}   ·   确认等待 ${tasks.count { it.waiting }}   ·   观测缺失 ${tasks.count { it.priority == 4 }}"
        }
        when (state.tab) {
            0 -> {
                setRows(tasks.filter { state.filter.matches(it.task) && (state.execution == null || it.task.state == state.execution) }
                    .map(::taskEntry))
                if (state.selected == null) note("实时任务", if (tasks.isEmpty()) "暂无活动任务。\n${coverage()}" else coverage())
            }
            1 -> projects()
            2 -> renderHistory()
            3 -> {
                setRows(statistics)
                if (detail.childCount == 0) note("使用统计", "选择时间范围。查询状态按主机显示。")
            }
            4 -> hosts()
        }
        if (state.tab <= 2) state.selected?.let(::showTask)
    }

    private fun coverage() = ui.hosts.values.mapNotNull { host ->
        val snapshot = host.snapshot ?: return@mapNotNull null
        if (!snapshot.alertsOverflow && !snapshot.notificationsOverflow && !snapshot.alertCapacityPressure && snapshot.alertCoverageGaps == 0) null
        else "${ui.settings.hostName(host)} · 提醒覆盖缺口（请求 ${snapshot.alertCoverageGaps}）"
    }.joinToString("\n")

    private fun projects() {
        val groups = (ui.tasks + cachedProjects()).distinctBy { it.ref }
            .filter { it.task.projectId != null && state.filter.matches(it.task) }
            .groupBy { it.ref.host to checkNotNull(it.task.projectId) }
        setRows(groups.map { (key, values) ->
            val row = values.first()
            Entry("${key.first}|${key.second}", "${row.project} · ${row.hostName}\n确认活动 ${values.count { it.active }}") {
                state.selected = null
                selectedProject = key
                renderProject(key, values)
            }
        })
        val key = selectedProject
        if (state.selected == null && key != null && key in groups) renderProject(key, groups.getValue(key))
        else if (state.selected == null) note("项目", "按源主机及项目 ID 分组。列表覆盖已同步的近期任务。")
    }

    private fun cachedProjects() = projectHistory.flatMap { (endpoint, tasks) ->
        val host = ui.hosts[endpoint]
        tasks.map { AgentTaskUi(it, host, host?.let(ui.settings::hostName) ?: "主机 ${it.hostId.take(8)}") }
    }

    private fun loadProjects() {
        if (!ui.settings.enabled) return
        request?.cancel()
        request = scope.launch {
            val failures = mutableListOf<String>()
            for (config in matchingHosts()) {
                val endpoint = config.endpoint.endpointId
                try {
                    projectHistory[endpoint] = withContext(Dispatchers.Default) {
                        val rows = controller.source.tasks(endpoint, AgentTaskQuery(limit = 30)).getJSONArray("items")
                        (0 until rows.length()).map { AgentHistory.task(rows.getJSONObject(it), config.endpoint.hostId) }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failures += hostName(config)
                }
            }
            render()
            if (failures.isNotEmpty()) context.agentToast("近期项目部分不可用：${failures.joinToString()}")
        }
    }

    private fun renderProject(key: Pair<String, String>, tasks: List<AgentTaskUi>) {
        val row = tasks.first()
        if (!note(row.project, "${row.hostName} · ${key.second}\nProvider ${tasks.map { it.task.provider }.distinct().joinToString()}",
                "project|$key|${tasks.map { it.ref to it.status }}")) return
        tasks.take(40).forEach { item -> action("${item.name} · ${item.status}") { select(item.ref) } }
        action("查看项目历史") {
            state.filter = AgentFilter(host = key.first, project = key.second)
            state.execution = null
            showAlerts = false
            history.clear()
            historyEnd = null
            switch(2)
            request = null
            loadHistory()
        }
        val endpoint = row.host?.endpointId ?: return
        action("今日项目统计") {
            request = scope.agentAction(context, "项目统计未知") {
                val result = controller.queryStatistics(endpoint, AgentStatisticsQuery(zone = ZoneId.systemDefault().id))
                val groups = result.data.getJSONArray("groups")
                val lines = (0 until groups.length()).map(groups::getJSONObject).filter { it.optString("project") == key.second }
                    .map { "${it.optString("provider")}\n${statsText(it)}" }
                showMessage(row.project, (listOf(if (result.cached) "离线缓存" else "今日统计") +
                    lines.ifEmpty { listOf("当前结果未覆盖此项目") } +
                    listOfNotNull("分组覆盖不完整".takeIf { result.data.optBoolean("partialGroups") })).joinToString("\n\n"))
            }
        }
        action("当前工作区 Git") {
            request = scope.agentAction(context, "Git 信息不可用，请检查 Bridge 项目授权") {
                showMessage(row.project, gitText(controller.source.git(endpoint, key.second)))
            }
        }
    }

    private fun matchingHosts() = ui.settings.hosts.filter { it.enabled &&
        (state.filter.host == null || state.filter.host == it.endpoint.hostId) }

    private data class HistoryPage(val items: Map<String, AgentTask>, val next: String?, val done: Boolean, val error: Boolean = false)

    private fun loadHistory() {
        if (!ui.settings.enabled || request?.isActive == true) return
        val end = historyEnd ?: (System.currentTimeMillis() + 1).also { historyEnd = it }
        val filter = state.filter
        val query = AgentTaskQuery(filter.provider, filter.project, state.execution, end - state.days * 86_400_000L, end)
        request = scope.launch {
            for (host in matchingHosts()) {
                val id = host.endpoint.endpointId
                val page = history[id] ?: HistoryPage(emptyMap(), null, false)
                if (page.done) continue
                history[id] = try {
                    val (items, next) = withContext(Dispatchers.Default) {
                        val result = controller.source.tasks(id, query.copy(before = page.next))
                        val data = result.getJSONArray("items")
                        (0 until data.length()).map { AgentHistory.task(data.getJSONObject(it), host.endpoint.hostId) } to
                            result.optString("next").takeUnless { result.isNull("next") }
                    }
                    val all = page.items + items.associateBy { it.id }
                    HistoryPage(all, next, next == null || all.size >= 250)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    page.copy(error = true)
                }
                render()
            }
        }
    }

    private fun renderHistory() {
        if (showAlerts) {
            setRows(alerts.filterNot { controller.dismissed(it.first.hostId, it.second.id) }.map { (host, alert) ->
                Entry("${host.hostId}|${alert.id}", "${alertTitle(alert.kind)} · ${ui.settings.hostName(host)}\n${agentDate(alert.time)}") {
                    alertDetail(host, alert)
                }
            })
            if (detail.childCount == 0) note("提醒记录", coverage())
            return
        }
        val tasks = matchingHosts().flatMap { config ->
            val host = ui.hosts[config.endpoint.endpointId]
            history[config.endpoint.endpointId]?.items?.values.orEmpty().map {
                AgentTaskUi(it, host, host?.let(ui.settings::hostName) ?: config.name.ifBlank { config.endpoint.hostId })
            }
        }.filter { row ->
            controller.archived(row.ref) == state.archived &&
                listOf(row.name, row.project, row.task.provider).any { it.contains(search, ignoreCase = true) }
        }.sortedWith(compareByDescending<AgentTaskUi> { it.task.startedAt }.thenBy { it.ref.host }.thenBy { it.ref.task })
        setRows(tasks.map(::taskEntry))
        if (state.selected == null) note("历史任务", matchingHosts().joinToString("\n") { config ->
            val page = history[config.endpoint.endpointId]
            val status = when {
                page?.error == true -> "查询失败，可重试"
                page == null -> "未查询"
                page.items.size >= 250 -> "已达本机加载上限，请缩小范围"
                page.done -> "已到最后一页"
                else -> "可继续加载"
            }
            "${config.name.ifBlank { config.endpoint.hostId }} · $status"
        })
    }

    private fun loadAlerts() {
        if (!ui.settings.enabled) return
        request?.cancel()
        request = scope.launch {
            val results = mutableListOf<Pair<AgentHostState, AgentAlert>>()
            val errors = mutableListOf<String>()
            for (config in matchingHosts()) {
                val host = ui.hosts[config.endpoint.endpointId] ?: continue
                try {
                    val result = controller.source.alerts(host.endpointId)
                    val array = result.optJSONArray("items") ?: result.getJSONArray("alerts")
                    for (index in 0 until array.length()) {
                        val item = array.getJSONObject(index)
                        results += host to AgentAlert(item.getString("id"), item.getString("taskId"), item.getString("kind"),
                            item.getLong("time"), item.optBoolean("acknowledged"),
                            item.optString("requestId").takeUnless { item.isNull("requestId") })
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    errors += ui.settings.hostName(host)
                    results += host.snapshot?.alerts?.values.orEmpty().map { host to it }
                }
            }
            alerts = results.sortedByDescending { it.second.time }
            note("提醒记录", coverage() + if (errors.isEmpty()) "" else "\n${errors.joinToString()} 查询失败，可能显示离线缓存。")
            render()
        }
    }

    private fun alertDetail(host: AgentHostState, alert: AgentAlert) {
        reset()
        note(alertTitle(alert.kind), "${agentDate(alert.time)}\n${if (alert.acknowledged) "Bridge 已确认已读" else "Bridge 未确认已读"}")
        action("查看任务") { open(AgentTaskRef(host.hostId, alert.taskId)) }
        action("仅从本机隐藏") {
            scope.agentAction(context, "本机消除保存失败") {
                controller.dismiss(AgentDelivery(host.hostId, host.endpointId, alert.id, null, alert.kind, ""))
                note("已在本机消除", "Bridge 提醒与 Agent 请求仍保留。")
                render()
            }
        }
        if (!alert.acknowledged && ui.settings.hosts.any { it.endpoint.endpointId == host.endpointId && "acknowledge" in it.scopes }) {
            action("向 Bridge 确认已读") {
                scope.agentAction(context, "Bridge 未确认已读") {
                    controller.acknowledge(host.endpointId, alert.id)
                    val saved = alert.copy(acknowledged = true)
                    alerts = alerts.map { if (it.first.hostId == host.hostId && it.second.id == alert.id) it.first to saved else it }
                    alertDetail(host, saved)
                }
            }
        }
    }

    private fun loadStats(query: AgentStatisticsQuery) {
        if (!ui.settings.enabled) return
        request?.cancel()
        note("使用统计", "正在查询…")
        request = scope.launch {
            statistics = ui.settings.hosts.filter { it.enabled }.map { config ->
                val endpoint = config.endpoint.endpointId
                val name = ui.hosts[endpoint]?.let(ui.settings::hostName) ?: config.name.ifBlank { config.endpoint.hostId }
                val content = try {
                    val result = controller.queryStatistics(endpoint, query)
                    val groups = result.data.optJSONArray("groups")
                    buildString {
                        if (result.cached) appendLine("离线缓存")
                        appendLine(statsText(result.data.getJSONObject("total")))
                        if (result.data.optBoolean("partialGroups")) appendLine("分组覆盖不完整")
                        for (i in 0 until (groups?.length() ?: 0)) {
                            val row = checkNotNull(groups).getJSONObject(i)
                            val project = row.optString("project")
                            val label = ui.tasks.find { it.ref.host == config.endpoint.hostId && it.task.projectId == project }?.project
                                ?: if (row.isNull("project")) "项目未知" else "项目 ${project.take(8)}"
                            appendLine("\n${row.optString("provider")} · $label\n${statsText(row)}")
                        }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    "统计未知 · 查询失败或主机离线"
                }
                Entry(endpoint, name) { note(name, content) }
            }
            note("使用统计", "选择主机查看详情。各主机的查询状态单独显示。")
            render()
        }
    }

    private fun customStats() {
        val zone = ZoneId.systemDefault()
        val form = context.agentColumn()
        val today = LocalDate.now(zone).toString()
        val from = context.agentField("开始日期 YYYY-MM-DD", today)
        val to = context.agentField("结束日期（含） YYYY-MM-DD", today)
        form.addView(from)
        form.addView(to)
        AlertDialog.Builder(context).setTitle("自定义统计时间").setView(form).setNegativeButton("取消", null)
            .setPositiveButton("查询") { _, _ ->
                val query = runCatching {
                    val start = LocalDate.parse(from.text).atStartOfDay(zone).toInstant().toEpochMilli()
                    val end = LocalDate.parse(to.text).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    require(end - start in 1..366L * 86_400_000)
                    AgentStatisticsQuery("range", zone.id, start, end)
                }.getOrNull()
                if (query == null) context.agentToast("请输入有效日期，范围最长 366 天") else loadStats(query)
            }.show()
    }

    private fun hosts() {
        val configs = ui.settings.hosts
        setRows(configs.map { config -> Entry(config.endpoint.hostId, "${hostName(config)}\n${hostStatus(config)}") {
            selectedHost = config.endpoint.hostId
            hostDetail(config)
        } })
        configs.find { it.endpoint.hostId == selectedHost }?.let(::hostDetail) ?: note("主机管理", controller.issue.value.orEmpty())
    }

    private fun hostName(config: AgentHostConfig) = ui.hosts[config.endpoint.endpointId]?.let(ui.settings::hostName)
        ?: config.name.ifBlank { "主机 ${config.endpoint.hostId.take(8)}" }

    private fun hostStatus(config: AgentHostConfig) = when {
        !config.enabled -> "已停用"
        !ui.settings.enabled -> "全局已关闭"
        else -> (ui.hosts[config.endpoint.endpointId]?.connection ?: AgentConnection.UNCONFIGURED).title()
    }

    private fun hostDetail(config: AgentHostConfig) {
        val endpoint = config.endpoint
        val host = ui.hosts[endpoint.endpointId]
        val content = buildString {
            appendLine(hostStatus(config))
            appendLine(endpoint.url)
            appendLine("主机 ID ${endpoint.hostId}")
            appendLine("SHA-256 ${endpoint.sha256}")
            appendLine("授权 ${config.scopes.sorted().joinToString().ifBlank { "未配对或凭据不可读" }}")
            appendLine("最近同步 ${agentDate(host?.lastSynchronizedAt)}")
            host?.snapshot?.providers?.values.orEmpty().forEach { appendLine("${it.id} · ${it.state} · ${it.capabilities.joinToString()}") }
            append(coverage())
        }
        if (!note(hostName(config), content, "$content|${config.muted}")) return
        action("编辑、换证书或重新配对") { context.editAgentHost(scope, controller, config) }
        action("测试 TLS 与主机身份") {
            scope.agentAction(context, "连接测试失败，请检查地址、主机身份和证书") {
                controller.test(config)
                context.agentToast("TLS 与主机身份已核验")
            }
        }
        action("重新连接") { controller.reconnect(config) }
        action(if (config.enabled) "停用主机" else "启用主机") { changeHost(config) { it.copy(enabled = !it.enabled) } }
        action(if (config.muted) "恢复主机提醒" else "静音主机提醒") { changeHost(config) { it.copy(muted = !it.muted) } }
        action("解除本机绑定") {
            val revision = ui.settings.revision
            AlertDialog.Builder(context).setTitle("解除本机绑定")
                .setMessage("会断开连接并清理本机凭据及缓存。通过 Bridge clients 和 revoke 可以撤销主机授权。")
                .setNegativeButton("取消", null).setPositiveButton("解除绑定") { _, _ ->
                    scope.agentAction(context, "解绑失败，请重新检查主机配置") { controller.removeHost(endpoint.hostId, revision) }
                }.show()
        }
    }

    private fun changeHost(config: AgentHostConfig, transform: (AgentHostConfig) -> AgentHostConfig) {
        scope.agentAction(context, "配置保存失败") {
            controller.configure(ui.settings.revision) { value ->
                value.copy(hosts = value.hosts.map { if (it == config) transform(it) else it })
            }
        }
    }

    private data class Entry(val key: String, val text: String, val click: () -> Unit)
    private fun setRows(next: List<Entry>) {
        val changed = entries.size != next.size || entries.indices.any {
            entries[it].key != next[it].key || entries[it].text != next[it].text
        }
        entries = next
        if (changed) adapter.notifyDataSetChanged()
    }

    private fun roundedSurface() = GradientDrawable().apply {
        cornerRadius = context.agentDp(12).toFloat()
        setColor(palette.surface)
    }

    private fun styleTabs() {
        for (i in 0 until tabs.childCount) {
            val tab = tabs.getChildAt(i) as Button
            tab.isSelected = i == state.tab
            tab.textSize = 17f
            tab.setTextColor(if (i == state.tab) palette.accent else palette.text)
        }
    }

    private fun taskEntry(row: AgentTaskUi) = Entry("${row.ref.host}|${row.ref.task}",
        "${row.name}\n${row.status} · ${row.hostName} · ${row.task.provider}") { select(row.ref) }

    private fun select(ref: AgentTaskRef) {
        state.selected = ref
        requestedTask = null
        remoteTask = null
        detailRequest?.cancel()
        reset()
        showTask(ref)
    }

    private fun showTask(ref: AgentTaskRef) {
        val endpoint = ui.settings.hosts.find { it.endpoint.hostId == ref.host }?.endpoint?.endpointId
        val host = ui.hosts[endpoint]
        val live = host?.snapshot?.tasks?.get(ref.task)
        val task = live ?: remoteTask?.takeIf { it.hostId == ref.host && it.id == ref.task } ?: history[endpoint]?.items?.get(ref.task) ?: projectHistory[endpoint]?.find { it.id == ref.task }
        if (task != null) {
            val row = AgentTaskUi(task, host, host?.let(ui.settings::hostName) ?: "主机 ${ref.host.take(8)}")
            val text = taskText(row)
            val prior = controller.archived(ref)
            if (note(row.name, text, "$ref|$text|$prior")) action(if (prior) "移出本机归档" else "归档到本机") {
                scope.agentAction(context, "归档保存失败") {
                    controller.archive(ref, !prior)
                    render()
                }
            }
        } else note("任务详情", if (host?.current == true) "正在查询任务" else "当前无可用任务记录")
        if (live == null && host?.current == true && requestedTask != ref) {
            requestedTask = ref
            detailRequest = scope.launch {
                try {
                    remoteTask = withContext(Dispatchers.Default) { AgentHistory.task(controller.source.task(host.endpointId, ref.task), ref.host) }
                    if (state.selected == ref) showTask(ref)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (state.selected == ref && task == null) note("任务详情", "主机暂未返回此任务。")
                }
            }
        }
    }

    private fun note(title: String, body: String, key: String = "$title|$body"): Boolean {
        if (signature == key) return false
        signature = key
        val scroll = right.scrollY
        detail.removeAllViews()
        detail.addView(context.agentLabel(title, 25f).apply { setTextColor(palette.text) })
        if (body.isNotBlank()) detail.addView(context.agentLabel(body).apply { setTextColor(palette.text) })
        right.post { right.scrollTo(0, scroll) }
        return true
    }

    private fun action(label: String, click: () -> Unit) { detail.addView(context.agentButton(label, click)) }
    private fun showMessage(title: String, text: String) {
        AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton("关闭", null).show()
    }
}
