package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.view.MotionEvent
import com.dormpanel.app.navigation.SwipeDirection
import com.dormpanel.app.ui.PageInteraction
import com.dormpanel.app.ui.PageReturnHeader
import android.widget.*
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.graphics.Typeface
import android.graphics.Color
import com.dormpanel.agent.core.*
import com.dormpanel.app.appearance.*
import java.time.*
import kotlinx.coroutines.*

internal class AgentCenterState {
    var notificationTarget: AgentNoticeTarget? = null
    var notificationHost: Pair<String, String>? = null
    var tab = 0
    var selected: AgentTaskRef? = null
    var filter = AgentFilter()
    var execution: String? = null
    var days = 30
    var archived = false
    val managedDraft = ManagedDraft()
    val scroll = IntArray(5)
}

internal class AgentCenterView(
    context: Context, private val controller: AgentController, private val state: AgentCenterState,
    back: () -> Unit, appearance: AppearanceState,
) : LinearLayout(context), AppearanceAware, PageInteraction {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private var request: Job? = null
    private var detailRequest: Job? = null
    private var managedDialog: AlertDialog? = null
    private var ui = controller.currentUi()
    private var palette = PanelPalette.forMode(appearance.themeMode)
    private val title = context.agentLabel("AI 智能体中心", 28f)
    private val returnHeader = PageReturnHeader(context, title)
    private val summary = context.agentLabel("", 17f)
    private val tools = context.agentRow().apply { gravity = Gravity.CENTER_VERTICAL }
    private val metrics = context.agentRow()
    private val metricTitles = listOf("已同步主机", "确认活动", "等待处理", "观测缺失")
    private val metricValues = metricTitles.map { context.agentText("", 30f, palette.text, true) }
    private val headerButtons = mutableListOf<Button>()
    private val detail = context.agentColumn()
    private val tabs = context.agentRow()
    private var entries = emptyList<Entry>()
    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = entries[position].key.hashCode().toLong()
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? EntryCell) ?: EntryCell(context)
            val entry = getItem(position)
            cell.bind(entry, palette, entry.key == selectedEntry)
            return cell
        }
    }
    private val left = ListView(context).apply {
        adapter = this@AgentCenterView.adapter
        setOnItemClickListener { _, _, position, _ ->
            val entry = entries[position]
            selectedEntry = entry.key
            entry.click()
            this@AgentCenterView.adapter.notifyDataSetChanged()
        }
        divider = null
        clipToPadding = false
        setPadding(context.agentDp(7), context.agentDp(7), context.agentDp(7), context.agentDp(7))
    }
    private val right = ScrollView(context).apply { addView(detail) }
    private var selectedEntry = state.selected?.let { "${it.host}|${it.task}" }
    private var signature = ""
    private var detailAppearanceChanged = false
    private var selectedHost: String? = state.notificationHost?.second
    private var selectedProject: Pair<String, String>? = null
    private var remoteTask: AgentTask? = null
    private var requestedTask: AgentTaskRef? = null
    private var statistics = emptyList<Entry>()
    private data class OpenStatistics(val endpoint: String, val name: String, val host: String, val result: AgentStats)
    private var openStatistics: OpenStatistics? = null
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
            gravity = Gravity.CENTER_VERTICAL
            addView(context.agentButton("返回", back).also(headerButtons::add))
            agentGap(12)
            addView(returnHeader, LayoutParams(0, -2, 1f))
            addView(context.agentButton("托管任务") { managed() }.also(headerButtons::add))
            addView(context.agentButton("fnOS 操作") { businessEvents() }.also(headerButtons::add))
            addView(context.agentButton("AI 设置") { context.agentPreferences(scope, controller, palette) }.also(headerButtons::add))
        })
        agentGap(10)
        addView(metrics.apply {
            metricTitles.forEachIndexed { index, label ->
                if (index > 0) agentGap(10)
                addView(context.agentColumn().apply {
                    setPadding(context.agentDp(14), context.agentDp(7), context.agentDp(14), context.agentDp(7))
                    addView(metricValues[index])
                    addView(context.agentText(label, 14f, palette.secondary, true))
                }, LayoutParams(0, -2, 1f))
            }
        })
        addView(summary)
        agentGap(10)
        tabs.apply {
            listOf("实时任务", "项目", "历史", "统计", "主机").forEachIndexed { index, label ->
                if (index > 0) agentGap(6)
                addView(context.agentButton(label) { switch(index) }, LayoutParams(0, context.agentDp(48), 1f))
            }
        }
        addView(context.agentRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(tabs, LayoutParams(0, -2, 1f))
            agentGap(16)
            addView(tools, LayoutParams(-2, -2))
        })
        agentGap(10)
        addView(context.agentRow().apply {
            addView(this@AgentCenterView.left, LayoutParams(0, -1, 0.36f))
            agentGap(12)
            addView(this@AgentCenterView.right, LayoutParams(0, -1, 0.64f))
        }, LayoutParams(-1, 0, 1f))
        applyAppearance(appearance)
        toolbar()
        render()
        left.post { left.setSelection(state.scroll[state.tab]) }
    }

    private fun businessEvents() {
        val routes = ui.settings.hosts.filter { it.enabled && "business_events" in it.scopes }
        if (routes.isEmpty()) {
            note("fnOS 业务操作", "移动端配对时可选择共享脱敏业务事件。")
            return
        }
        scope.agentAction(context, "无法读取 fnOS 业务记录") {
            val events = routes.mapNotNull {
                runCatching { controller.source.businessEvents(it.endpoint.endpointId) }.getOrNull()
            }.distinctBy(AgentBusinessEvents::source)
            if (events.isEmpty()) note("fnOS 业务操作", "原授权来源暂不可用。")
            else {
                val list = events.flatMap(AgentBusinessEvents::items).sortedByDescending(AgentBusinessEvent::time)
                note("fnOS 业务操作", list.joinToString("\n") {
                    "${agentDate(it.time)} · ${it.operation} · ${it.state}"
                }.ifEmpty { "没有待处理或近期业务操作。" })
            }
        }
    }

    fun active(value: Boolean) {
        if (value && collector == null) {
            val current = controller.currentUi()
            invalidateBindings(current)
            ui = current
            render()
            collector = scope.launch {
                controller.ui.collect { update ->
                    invalidateBindings(update)
                    ui = update
                    render()
                }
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

    fun closeManaged() {
        managedDialog?.dismiss()
        managedDialog = null
    }

    private fun activeBindings(state: AgentUiState) =
        if (!state.settings.enabled) emptyMap() else state.settings.hosts.filter {
            it.enabled && "observe" in it.scopes &&
                state.hosts[it.endpoint.endpointId]?.connection != AgentConnection.AUTH_FAILED
        }.associate { it.endpoint.endpointId to it }

    private fun invalidateBindings(next: AgentUiState) {
        val before = activeBindings(ui)
        val after = activeBindings(next)
        val retired = before.filter { (id, config) ->
            val replacement = after[id]
            replacement == null || replacement.endpoint.hostId != config.endpoint.hostId || replacement.scopes != config.scopes ||
                ui.bindings[id]?.let { old -> next.bindings[id]?.let { it != old } } == true
        }
        if (retired.isEmpty()) return
        val hosts = retired.values.mapTo(hashSetOf()) { it.endpoint.hostId }
        request?.cancel()
        request = null
        detailRequest?.cancel()
        detailRequest = null
        history.keys.removeAll(retired.keys)
        if (history.isEmpty()) historyEnd = null
        projectHistory.keys.removeAll(retired.keys)
        alerts = alerts.filterNot { it.first.endpointId in retired }
        statistics = statistics.filterNot { it.key in retired }
        openStatistics = openStatistics?.takeUnless { it.endpoint in retired }
        if (state.selected?.host in hosts) state.selected = null
        if (remoteTask?.hostId in hosts) remoteTask = null
        requestedTask = null
        selectedProject = selectedProject?.takeUnless { it.first in hosts }
        if (selectedHost in hosts) selectedHost = null
        if (state.notificationHost?.first in retired) state.notificationHost = null
        selectedEntry = null
        reset()
    }

    override fun onDetachedFromWindow() {
        state.scroll[state.tab] = left.firstVisiblePosition
        managedDialog?.dismiss()
        scope.cancel()
        super.onDetachedFromWindow()
    }

    override fun shouldObservePageSwipe(event: MotionEvent) = returnHeader.accepts(event)
    override fun setHorizontalReturn(direction: SwipeDirection?) = returnHeader.setDirection(direction)

    override fun applyAppearance(state: AppearanceState) {
        palette = PanelPalette.forMode(state.themeMode)
        title.apply {
            textSize = 29f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
        }
        returnHeader.style(palette)
        summary.setTextColor(palette.secondary)
        left.background = context.agentSurface(palette.surface, 14)
        right.background = context.agentSurface(palette.surface, 14)
        right.setPadding(context.agentDp(20), context.agentDp(16), context.agentDp(20), context.agentDp(14))
        headerButtons.forEach { it.agentButtonStyle(palette) }
        for (index in 0 until tools.childCount) (tools.getChildAt(index) as? Button)?.agentButtonStyle(palette)
        updateMetrics()
        adapter.notifyDataSetChanged()
        styleTabs()
        if (detail.childCount > 0) {
            detailAppearanceChanged = true
            recolorDetail(detail)
            this.state.selected?.let(::showTask)
        }

    }

    fun openHost(endpoint: String, host: String) {
        state.notificationHost = endpoint to host
        selectedHost = host
        switch(4)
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
        openStatistics = null
        state.selected = null
        selectedEntry = null
        reset()
        toolbar()
        styleTabs()
        render()
        left.post { left.setSelection(state.scroll[index]) }
        if (index == 1 && projectHistory.isEmpty()) loadProjects()
    }

    private fun toolbar() {
        tools.removeAllViews()
        fun action(label: String, click: () -> Unit) {
            if (tools.childCount > 0) tools.agentGap(7)
            tools.addView(context.agentButton(label, click).apply { agentButtonStyle(palette) }, LayoutParams(-2, context.agentDp(48)))
        }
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
        updateMetrics()
        summary.text = when {
            !config.ready -> "正在读取配置"
            !config.enabled -> "AI 监控已关闭"
            config.hosts.isEmpty() -> "请在「主机」添加 Agent Bridge"
            else -> ""
        }
        summary.visibility = if (summary.text.isEmpty()) View.GONE else View.VISIBLE
        when (state.tab) {
            0 -> {
                setRows(tasks.filter { state.filter.matches(it.task) && (state.execution == null || it.task.state == state.execution) }
                    .map(::taskEntry))
                if (state.selected == null) {
                    val first = tasks.firstOrNull { state.filter.matches(it.task) && (state.execution == null || it.task.state == state.execution) }
                    if (first != null) select(first.ref)
                    else note("暂无匹配任务", coverage().ifBlank { "当前未观测到匹配的任务，可调整筛选。" })
                }
            }
            1 -> projects()
            2 -> renderHistory()
            3 -> {
                setRows(statistics.map { entry ->
                    if (entry.status != "统计未知" && ui.hosts[entry.key]?.current != true)
                        entry.copy(status = "离线缓存", tone = AgentTone.NEUTRAL)
                    else entry
                })
                if (detail.childCount == 0) note("使用统计", "选择时间范围。查询状态按主机显示。")
                openStatistics?.let(::showSelectedStatistics)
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
            val count = values.count { it.active }
            Entry("${key.first}|${key.second}", "${row.project}\n${row.hostName}", "活动 $count",
                if (count > 0) AgentTone.ACTIVE else AgentTone.NEUTRAL) {
                state.selected = null
                selectedProject = key
                renderProject(key, values)
            }
        })
        val key = selectedProject
        if (state.selected != null) return
        if (key != null && key in groups) renderProject(key, groups.getValue(key))
        else note("项目", "从左侧选择项目查看当前任务、统计与工作区状态。")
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
        if (!replaceDetail("project|$key|${tasks.map { it.ref to it.status }}") {
            val providers = tasks.map { providerLabel(it.task.provider) }.distinct().joinToString(" · ")
            agentDetailHeader(row.project, "${row.hostName}  ·  $providers", palette)
            agentGap(12)
            agentFacts(palette, "确认活动" to tasks.count { it.active }.toString(),
                "等待处理" to tasks.count { it.waiting }.toString(), "近期记录" to tasks.size.toString())
            agentGap(13)
        }) return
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
        detail.agentGap(14)
        detail.agentSection("近期任务", palette) {
            tasks.take(40).forEach { item ->
                action("${providerLabel(item.task.provider)} · ${item.name} · ${item.status}") { select(item.ref) }
            }
            addView(context.agentText("项目 ID  ${key.second}", 14f, palette.secondary))
        }
    }

    private fun matchingHosts() = activeBindings(ui).values.filter {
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
        if (ui.settings.hosts.any { it.endpoint.endpointId == host.endpointId && "collaboration" in it.scopes }) {
            if (alert.id in host.snapshot?.sharedHandled.orEmpty()) note("协作范围已处理", "Provider 请求状态由 Bridge 单独维护。")
            else action("在协作范围标记已处理") {
                scope.agentAction(context, "协作标记待核对") {
                    controller.source.shareAlert(host.endpointId, alert.id)
                    note("已保存协作标记", "Provider 请求状态由 Bridge 单独维护。")
                }
            }
        }
    }

    private fun loadStats(query: AgentStatisticsQuery) {
        if (!ui.settings.enabled) return
        request?.cancel()
        openStatistics = null
        note("使用统计", "正在查询…")
        request = scope.launch {
            statistics = activeBindings(ui).values.map { config ->
                val endpoint = config.endpoint.endpointId
                val name = ui.hosts[endpoint]?.let(ui.settings::hostName) ?: config.name.ifBlank { config.endpoint.hostId }
                val result = try {
                    controller.queryStatistics(endpoint, query)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                val source = when {
                    result == null -> "统计未知"
                    result.cached -> "缓存结果"
                    else -> "上次查询"
                }
                val tone = if (result != null && !result.cached) AgentTone.COMPLETE else AgentTone.NEUTRAL
                Entry(endpoint, name, source, tone) {
                    if (result == null) note(name, "统计未知 · 查询失败或主机离线")
                    else {
                        val selected = OpenStatistics(endpoint, name, config.endpoint.hostId, result)
                        openStatistics = selected
                        showSelectedStatistics(selected)
                    }
                }
            }
            note("使用统计", "选择主机查看详情。各主机的查询状态单独显示。")
            render()
        }
    }

    private fun showSelectedStatistics(entry: OpenStatistics) {
        val cached = ui.hosts[entry.endpoint]?.current != true
        showStatistics(entry.endpoint, entry.name, if (cached) "离线缓存" else if (entry.result.cached) "缓存结果" else "上次查询", entry.host, entry.result)
    }

    private fun showStatistics(endpoint: String, name: String, source: String, hostId: String, result: AgentStats) {
        val data = result.data
        replaceDetail("$endpoint|$source|$data") {
            agentDetailHeader(name, "$source · 获取于 ${agentDate(result.fetchedWallTime)}\n${agentDate(data.optLong("start"))} 至 ${agentDate(data.optLong("end"))}", palette)
            agentGap(12)
            val total = data.getJSONObject("total")
            agentFacts(palette, "执行次数" to total.optLong("executions").toString(),
                "确认活动" to total.optLong("observedActive").toString(),
                "异常" to total.optLong("failed").toString())
            agentGap(12)
            agentSection("汇总", palette) {
                addView(context.agentText(statsText(total), 16f, palette.text))
                if (total.has("managedExecutions")) {
                    val managed = total.getLong("managedExecutions")
                    val observed = (total.optLong("executions") - managed).coerceAtLeast(0)
                    addView(context.agentText("托管 $managed 次 · 被动观察 $observed 次", 16f, palette.text))
                }
            }
            val groups = data.optJSONArray("groups")
            if (data.optBoolean("partialGroups")) addView(context.agentText("分组覆盖不完整", 15f, AgentTone.ATTENTION.color(palette), true))
            if (groups != null && groups.length() > 0) {
                agentGap(14)
                agentSection("Provider 与项目", palette) {
                    for (i in 0 until groups.length()) {
                        val row = groups.getJSONObject(i)
                        val project = row.optString("project")
                        val label = ui.tasks.find { it.ref.host == hostId && it.task.projectId == project }?.project
                            ?: if (row.isNull("project")) "项目未知" else "项目 ${project.take(8)}"
                        addView(context.agentText("${providerLabel(row.optString("provider"))} · $label", 18f, palette.text, true))
                        addView(context.agentText(statsText(row), 15f, palette.secondary))
                        agentGap(11)
                    }
                }
            }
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
        setRows(configs.map { config -> Entry(config.endpoint.hostId, "${hostName(config)}\n${config.endpoint.url}", hostStatus(config), hostTone(config)) {
            selectedHost = config.endpoint.hostId
            state.notificationHost = config.endpoint.endpointId to config.endpoint.hostId
            hostDetail(config)
        } })
        configs.find { it.endpoint.hostId == selectedHost && (state.notificationHost == null || state.notificationHost?.first == it.endpoint.endpointId) }?.let(::hostDetail) ?: note("主机管理", controller.issue.value.orEmpty())
    }

    private fun hostName(config: AgentHostConfig) = ui.hosts[config.endpoint.endpointId]?.let(ui.settings::hostName)
        ?: config.name.ifBlank { "主机 ${config.endpoint.hostId.take(8)}" }

    private fun hostStatus(config: AgentHostConfig) = when {
        !config.enabled -> "已停用"
        !ui.settings.enabled -> "全局已关闭"
        else -> (ui.hosts[config.endpoint.endpointId]?.connection ?: AgentConnection.UNCONFIGURED).title()
    }

    private fun hostTone(config: AgentHostConfig): AgentTone {
        if (!config.enabled || !ui.settings.enabled) return AgentTone.NEUTRAL
        return when (ui.hosts[config.endpoint.endpointId]?.connection) {
            AgentConnection.ONLINE -> AgentTone.COMPLETE
            AgentConnection.CONNECTING, AgentConnection.SYNCHRONIZING -> AgentTone.ACTIVE
            AgentConnection.RECONNECTING, AgentConnection.OFFLINE -> AgentTone.ATTENTION
            AgentConnection.AUTH_FAILED, AgentConnection.TLS_FAILED, AgentConnection.CACHE_FAILED, AgentConnection.INCOMPATIBLE -> AgentTone.ERROR
            else -> AgentTone.NEUTRAL
        }
    }

    private fun hostDetail(config: AgentHostConfig) {
        val endpoint = config.endpoint
        val host = ui.hosts[endpoint.endpointId]
        val providers = host?.snapshot?.providers
        val scopeLabel = config.scopes.sorted().joinToString().ifBlank { "未配对或凭据不可读" }
        val warning = coverage()
        val key = listOf(endpoint, hostName(config), hostStatus(config), config.muted, scopeLabel,
            host?.lastSynchronizedAt?.div(10_000), providers, warning).toString()
        if (!replaceDetail(key) {
            agentDetailHeader(hostName(config), endpoint.url, palette)
            agentGap(10)
            addView(context.agentText(hostStatus(config), 15f, palette.text, true).apply {
                agentBadge(palette, hostTone(config))
            }, LayoutParams(-2, -2))
            agentGap(10)
            agentFacts(palette, "最近同步" to agentDate(host?.lastSynchronizedAt), "设备授权" to scopeLabel)
            agentGap(12)
            addView(context.agentRow().apply {
                addView(context.agentButton("编辑连接") { context.editAgentHost(scope, controller, config) }.apply { agentButtonStyle(palette) })
                agentGap(8)
                addView(context.agentButton("测试连接") {
                    scope.agentAction(context, "连接测试失败，请检查地址、主机身份和证书") {
                        controller.test(config)
                        context.agentToast("TLS 与主机身份已核验")
                    }
                }.apply { agentButtonStyle(palette) })
                agentGap(8)
                addView(context.agentButton("重新连接") { controller.reconnect(config) }.apply { agentButtonStyle(palette) })
            })
            agentGap(13)
            agentSection("Provider 采集", palette) {
                if (providers.isNullOrEmpty()) addView(context.agentText("暂无采集状态", 15f, palette.secondary))
                providers?.values.orEmpty().forEach {
                    addView(context.agentText("${providerLabel(it.id)}  ·  ${it.state}", 16f, palette.text, true))
                    if (it.capabilities.isNotEmpty()) addView(context.agentText(it.capabilities.joinToString(" · "), 14f, palette.secondary))
                    agentGap(5)
                }
            }
            if (warning.isNotBlank()) addView(context.agentText(warning, 14f, AgentTone.ATTENTION.color(palette)))
            agentGap(13)
            agentSection("可信连接", palette) {
                addView(context.agentText("主机 ID  ${endpoint.hostId}", 14f, palette.secondary))
                addView(context.agentText("SHA-256  ${endpoint.sha256}", 14f, palette.secondary))
            }
        }) return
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
                check(config in value.hosts)
                value.copy(hosts = value.hosts.map { if (it == config) transform(it) else it })
            }
        }
    }

    private data class Entry(
        val key: String, val text: String, val status: String = "", val tone: AgentTone = AgentTone.NEUTRAL,
        val click: () -> Unit,
    )

    private class EntryCell(context: Context) : LinearLayout(context) {
        private val heading = context.agentText("", 19f, Color.WHITE, true, 2)
        private val caption = context.agentText("", 14f, Color.WHITE, false, 2)
        private val badge = context.agentText("", 13f, Color.WHITE, true, 2).apply { maxWidth = context.agentDp(152) }
        init {
            orientation = VERTICAL
            setPadding(context.agentDp(12), context.agentDp(8), context.agentDp(10), context.agentDp(8))
            addView(heading)
            addView(context.agentRow().apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(caption, LayoutParams(0, -2, 1f))
                addView(badge)
            })
        }
        fun bind(entry: Entry, palette: PanelPalette, selected: Boolean) {
            val lines = entry.text.split('\n', limit = 2)
            heading.text = lines.first()
            heading.setTextColor(palette.text)
            caption.text = lines.getOrElse(1) { "" }
            caption.setTextColor(palette.secondary)
            badge.text = entry.status
            badge.visibility = if (entry.status.isEmpty()) View.GONE else View.VISIBLE
            badge.agentBadge(palette, entry.tone)
            background = context.agentSurface(
                mixAgentColor(palette.surface, if (selected) palette.accent else palette.text, if (selected) 0.14f else 0.025f),
                10, palette.accent.takeIf { selected })
        }
    }
    private fun setRows(next: List<Entry>) {
        val changed = entries.size != next.size || entries.indices.any {
            entries[it].key != next[it].key || entries[it].text != next[it].text ||
                entries[it].status != next[it].status || entries[it].tone != next[it].tone
        }
        entries = next
        if (changed) adapter.notifyDataSetChanged()
    }

    private fun updateMetrics() {
        val visible = ui.settings.ready && ui.settings.enabled && ui.settings.hosts.isNotEmpty()
        metrics.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        val values = listOf(
            "${ui.hosts.values.count { it.current }} / ${ui.settings.hosts.size}",
            ui.tasks.count { it.active }.toString(), ui.tasks.count { it.waiting }.toString(),
            ui.tasks.count { it.priority == 4 }.toString(),
        )
        val tones = listOf(AgentTone.COMPLETE, AgentTone.ACTIVE, AgentTone.ATTENTION, AgentTone.NEUTRAL)
        metricValues.forEachIndexed { index, value ->
            val tile = value.parent as LinearLayout
            val ink = tones[index].color(palette)
            if (value.text.toString() != values[index]) value.text = values[index]
            if (value.currentTextColor != ink || tile.background == null) {
                value.setTextColor(ink)
                (tile.getChildAt(1) as TextView).setTextColor(palette.secondary)
                tile.background = context.agentSurface(mixAgentColor(palette.surface, ink, 0.08f), 12)
            }
        }
    }

    private fun styleTabs() {
        var index = 0
        for (i in 0 until tabs.childCount) {
            val tab = tabs.getChildAt(i) as? Button ?: continue
            val selected = index++ == state.tab
            tab.isSelected = selected
            tab.agentButtonStyle(palette, selected)
        }
    }

    private fun taskEntry(row: AgentTaskUi) = Entry("${row.ref.host}|${row.ref.task}",
        "${row.name}\n${providerLabel(row.task.provider)} · ${row.hostName}", row.compactStatus, row.tone) { select(row.ref) }

    private fun select(ref: AgentTaskRef) {
        state.selected = ref
        selectedEntry = "${ref.host}|${ref.task}"
        adapter.notifyDataSetChanged()
        requestedTask = null
        remoteTask = null
        detailRequest?.cancel()
        reset()
        showTask(ref)
    }

    private fun showTask(ref: AgentTaskRef) {
        val endpoint = activeBindings(ui).values.find { it.endpoint.hostId == ref.host }?.endpoint?.endpointId
        val host = ui.hosts[endpoint]
        val live = host?.snapshot?.let { it.tasks[ref.task] ?: it.recentResults[ref.task] }
        val task = live ?: remoteTask?.takeIf { it.hostId == ref.host && it.id == ref.task } ?: history[endpoint]?.items?.get(ref.task) ?: projectHistory[endpoint]?.find { it.id == ref.task }
        if (task != null) {
            val row = AgentTaskUi(task, host, host?.let(ui.settings::hostName) ?: "主机 ${ref.host.take(8)}")
            val prior = controller.archived(ref)
            val key = "$ref|${task.details()}|${row.status}|${row.elapsedSeconds?.div(5)}|$prior"
            replaceDetail(key) {
                agentTaskDetails(row, palette)
                if (task.managed && host?.current == true) action("会话、审批与控制") {
                    managed(ManagedTarget(host.endpointId, ref.task, observation = true))
                }
                agentGap(14)
                action(if (prior) "移出本机归档" else "归档到本机") {
                    scope.agentAction(context, "归档保存失败") {
                        controller.archive(ref, !prior)
                        render()
                    }
                }
            }
        } else note("任务详情", if (host?.current == true) "正在查询任务" else "当前无可用任务记录")
        if (live == null && host?.current == true && requestedTask != ref) {
            requestedTask = ref
            detailRequest = scope.launch {
                try {
                    remoteTask = withContext(Dispatchers.Default) { AgentHistory.task(controller.source.task(host.endpointId, ref.task), ref.host) }
                    currentCoroutineContext().ensureActive()
                    if (state.selected == ref) showTask(ref)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (state.selected == ref && task == null) note("任务详情", "主机暂未返回此任务。")
                }
            }
        }
    }

    fun managed(target: ManagedTarget? = null) {
        managedDialog?.dismiss()
        managedDialog = context.openManagedAgent(scope, controller, palette, state.managedDraft, target)
    }

    private fun note(title: String, body: String, key: String = "$title|$body"): Boolean = replaceDetail(key) {
        agentDetailHeader(title, "", palette)
        if (body.isNotBlank()) {
            agentGap(11)
            body.split("\n\n").forEach { section ->
                val lines = section.lines().filter(String::isNotBlank)
                lines.forEachIndexed { index, line ->
                    val size = if (lines.size > 1 && index == 0) 17f else 15f
                    addView(context.agentText(line, size, if (index == 0) palette.text else palette.secondary, index == 0))
                }
                agentGap(8)
            }
        }
    }

    private inline fun replaceDetail(key: String, renderBody: LinearLayout.() -> Unit): Boolean {
        if (signature == key && !detailAppearanceChanged) return false
        signature = key
        detailAppearanceChanged = false
        val scroll = right.scrollY
        detail.removeAllViews()
        detail.renderBody()
        right.post { right.scrollTo(0, scroll) }
        return true
    }

    private fun recolorDetail(group: ViewGroup) {
        for (index in 0 until group.childCount) when (val child = group.getChildAt(index)) {
            is Button -> child.agentButtonStyle(palette)
            is TextView -> child.setTextColor(if (child.textSize / resources.displayMetrics.scaledDensity < 17f) palette.secondary else palette.text)
            is ViewGroup -> recolorDetail(child)
        }
    }

    private fun action(label: String, click: () -> Unit) {
        detail.agentGap(6)
        detail.addView(context.agentButton(label, click).apply { agentButtonStyle(palette) }, LayoutParams(-2, -2))
    }
    private fun showMessage(title: String, text: String) {
        AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton("关闭", null).show()
    }
}
