package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.ScrollView
import android.widget.LinearLayout
import com.dormpanel.agent.core.AgentHistory
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

internal const val AI_CARD = "ai_agent"
internal interface AgentNavigation {
    fun openAgent(ref: AgentTaskRef? = null)
    fun openTodoAgent(link: AgentTodoLink, text: String) = Unit
}

internal data class AgentCardConfig(
    val filter: AgentFilter = AgentFilter(), val single: Boolean = false, val elapsed: Boolean = false,
    val ended: Boolean = false, val statistics: Boolean = true,
) {
    fun encode() = JSONObject().put("host", filter.host).put("provider", filter.provider).put("project", filter.project)
        .put("single", single).put("elapsed", elapsed).put("ended", ended).put("statistics", statistics)

    companion object {
        fun decode(json: JSONObject): AgentCardConfig {
            val ids = setOf("host", "provider", "project")
            val flags = setOf("single", "elapsed", "ended", "statistics")
            require(json.keys().asSequence().all { it in ids || it in flags })
            fun identity(key: String) = if (!json.has(key)) null else AgentHistory.identity(json.get(key) as String)
            fun flag(key: String, default: Boolean = false) = if (!json.has(key)) default else json.get(key) as Boolean
            val host = identity("host")
            val project = identity("project")
            require(project == null || host != null) { "项目筛选需要明确源主机" }
            return AgentCardConfig(AgentFilter(host, identity("provider"), project),
                flag("single"), flag("elapsed"), flag("ended"), flag("statistics", true))
        }
    }
}

internal object AgentCardCatalog : CardCatalog {
    override val candidates = listOf(CardAddCandidate(AI_CARD, CardCategory.INFORMATION, AI_CARD,
        "AI 智能体", "显示活动、等待和近期任务", "{}"))
    override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
    override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
}

internal class AgentCardProvider(private val controller: AgentController, private val appearance: AppearanceController) : DashboardCardProvider {
    override val typeKey = AI_CARD
    override val displayMetadata = CardDisplayMetadata("AI 智能体", "显示活动、等待和近期任务")
    override val defaultSize = CardSize(2, 2)
    override val sizePolicy = ExplicitCardSizePolicy(listOf(CardSize(2, 1), defaultSize, CardSize(4, 2), CardSize(4, 3)))

    override fun createView(context: Context): View = AgentCardView(context, controller, appearance.state)
    override fun bind(view: View, card: PlacedCard, interactions: CardInteractionScope) {
        val target = view as AgentCardView
        target.bind(card, interactions)
    }
}

private class AgentCardView(
    context: Context, private val controller: AgentController, appearance: AppearanceState,
) : LinearLayout(context), AppearanceAware {
    private var job: Job? = null
    private var configuration: AgentCardConfig? = null
    private var size = CardSize(2, 2)
    private var target: AgentTaskRef? = null
    private var preview = false
    private var palette = PanelPalette.forMode(appearance.themeMode)
    private var lastRender: String? = null

    init {
        orientation = VERTICAL
        setPadding(context.agentDp(13), context.agentDp(8), context.agentDp(13), context.agentDp(8))
        applyAppearance(appearance)
    }

    fun bind(card: PlacedCard, interactions: CardInteractionScope) {
        val nextConfig = runCatching { AgentCardConfig.decode(JSONObject(card.configurationJson)) }.getOrNull()
        val visualOnly = !interactions.enabled || interactions.isResizePreview
        if (preview != visualOnly || card.size != size || configuration != nextConfig) {
            preview = visualOnly
            job?.cancel()
            job = null
        }
        configuration = nextConfig
        size = card.size
        interactions.claimFromDown(this)
        if (interactions.enabled) setOnClickListener {
            interactions.claimGesture()
            (context as? AgentNavigation)?.openAgent(target)
        } else { setOnClickListener(null); isClickable = false }
        render(controller.ui.value, controller.statistics.value)
        observe()
    }

    private fun render(state: AgentUiState, stats: Map<String, AgentStats>) {
        val config = configuration
        val shown = config?.let { filter ->
            (state.tasks + if (filter.ended) state.results else emptyList())
                .filter { filter.filter.matches(it.task) }
        }.orEmpty()
        val main = shown.firstOrNull()
        target = main?.ref?.takeIf { config?.single == true || size.columnSpan == 2 }
        val binding = config?.filter?.host
        val failed = state.hosts.values.filter { binding == null || it.hostId == binding }.firstOrNull { !it.current }
        val placeholder = when {
            preview -> "桌面卡片预览"
            config == null -> "配置无效，打开卡片设置"
            !state.settings.enabled -> "监控已关闭"
            binding != null && state.settings.hosts.none { it.endpoint.hostId == binding } -> "原主机已移除，请重新绑定"
            state.settings.hosts.isEmpty() -> "尚未配置主机"
            shown.isEmpty() -> failed?.connection?.title() ?: "暂无匹配任务"
            else -> null
        }
        val active = shown.count { it.active }
        val waiting = shown.count { it.waiting }
        val managed = shown.count { it.active && it.task.managed }
        val approvals = shown.filter { it.waiting && it.task.managed }.sumOf { row -> row.task.requests.count { it.kind == "PERMISSION" } }
        val queued = if (config?.filter?.project == null && config?.filter?.provider == null) {
            state.hosts.values.filter { it.current && (binding == null || it.hostId == binding) }
                .sumOf { it.snapshot?.managedQueued ?: 0 }
        } else 0
        val rows = shown.take(if (size.columnSpan == 2 || config?.single == true) 1 else if (size.rowSpan == 3) 5 else 3)
        val statsLabel = if (!preview && state.settings.enabled && config?.statistics == true && size.rowSpan == 3) statsLabel(state, stats, config) else null
        val key = listOf(size, active, waiting, managed, approvals, queued, placeholder, statsLabel, rows.map { row ->
            listOf(row.ref, row.name, row.status, row.hostName, row.project, row.task.actionLabel, row.task.plan, row.task.phase,
                row.elapsedSeconds?.div(5).takeIf { config?.elapsed == true })
        }).toString()
        if (key == lastRender) return
        lastRender = key
        removeAllViews()
        val mini = size.rowSpan == 1
        val heading = when {
            mini -> "AI 智能体"
            size.rowSpan == 3 -> "AI 任务概览"
            size.columnSpan == 4 -> "近期任务"
            else -> "主要任务"
        }
        val bar = context.agentRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.agentText(heading, if (mini) 14f else 17f, palette.text, true, 1), LayoutParams(0, -2, 1f))
            if (queued > 0) {
                addView(context.agentText("排队 $queued", 13f, palette.secondary, true))
                agentGap(5)
            }
            if (!mini && placeholder == null) {
                if (managed > 0 && size.columnSpan >= 4) {
                    addView(context.agentText("托管 $managed", 13f, palette.text, true))
                    agentGap(5)
                }
                addView(context.agentText("活动 $active", 13f, palette.text, true).apply { agentBadge(palette, AgentTone.ACTIVE) })
                agentGap(5)
                addView(context.agentText(if (approvals == 0) "等待 $waiting" else "审批 $approvals", 13f, palette.text, true).apply {
                    agentBadge(palette, if (waiting > 0) AgentTone.ATTENTION else AgentTone.NEUTRAL)
                })
            }
        }
        addView(bar)
        agentGap(if (mini) 3 else 7)
        if (placeholder != null) {
            if (statsLabel == null) {
                addView(context.agentText(placeholder, if (mini) 18f else 21f, palette.secondary, true, 2))
                return
            }
            addView(context.agentText(placeholder, 17f, palette.secondary, true, 2))
            agentGap(12)
            agentFacts(palette, "今日执行" to statsLabel.first, "统计范围" to statsLabel.second)
            return
        }
        if (mini && main != null) {
            addView(context.agentRow().apply {
                gravity = Gravity.CENTER_VERTICAL
                miniMetric(active, "活动", AgentTone.ACTIVE)
                agentGap(14)
                miniMetric(waiting, "等待", if (waiting > 0) AgentTone.ATTENTION else AgentTone.NEUTRAL)
            })
            agentGap(2)
            addView(context.agentText("${providerLabel(main.task.provider)} · ${main.compactStatus}", 13f, main.tone.color(palette), true, 1))
        } else if (size.columnSpan == 2 && main != null) {
            addView(context.agentText(main.name, 24f, palette.text, true, 2))
            addView(context.agentText("${providerLabel(main.task.provider)} · ${main.hostName}", 14f, palette.secondary, false, 1))
            agentGap(6)
            val status = context.agentText(main.compactStatus, 14f, palette.text, true, 1).apply { agentBadge(palette, main.tone) }
            addView(status, LayoutParams(-2, -2))
            agentGap(6)
            val action = main.task.actionLabel ?: main.task.phase ?: main.project
            addView(context.agentText(action, 17f, palette.text, false, 1))
            val plan = main.task.plan?.let { "计划 ${it.count { step -> step.status == "completed" }}/${it.size}" }
            val elapsed = main.elapsedSeconds?.takeIf { config?.elapsed == true }?.let { "$it 秒" }
            val footer = listOfNotNull(plan, elapsed).joinToString("  ·  ")
            if (footer.isNotEmpty()) addView(context.agentText(footer, 13f, palette.secondary, false, 1))
        } else {
            addView(context.agentRow().apply {
                addView(context.agentColumn().apply {
                    rows.forEach { row ->
                        addView(context.agentRow().apply {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(context.agentColumn().apply {
                                addView(context.agentText(row.name, 17f, palette.text, true, 1))
                                val elapsed = row.elapsedSeconds?.takeIf { config?.elapsed == true }?.let { " · $it 秒" }.orEmpty()
                                val action = row.task.actionLabel?.let { " · $it" }.orEmpty()
                                addView(context.agentText("${providerLabel(row.task.provider)} · ${row.hostName}$elapsed$action", 13f, palette.secondary, false, 1))
                            }, LayoutParams(0, -2, 1f))
                            agentGap(5)
                            addView(context.agentText(row.compactStatus, 13f, palette.text, true, 1).apply {
                                maxWidth = context.agentDp(136)
                                agentBadge(palette, row.tone)
                            })
                        }, LayoutParams(-1, context.agentDp(49)))
                    }
                }, LayoutParams(0, -2, 1f))
                if (statsLabel != null) {
                    agentGap(9)
                    addView(context.agentColumn().apply {
                        setPadding(context.agentDp(9), context.agentDp(8), context.agentDp(9), context.agentDp(8))
                        background = context.agentSurface(mixAgentColor(palette.surface, palette.accent, 0.10f), 10)
                        addView(context.agentText("今日执行", 14f, palette.secondary, true))
                        addView(context.agentText(statsLabel.first, 27f, palette.accent, true, 1))
                        addView(context.agentText(statsLabel.second, 13f, palette.secondary))
                    }, LayoutParams(context.agentDp(106), -2))
                }
            })
        }
    }

    private fun LinearLayout.miniMetric(number: Int, label: String, tone: AgentTone) {
        gravity = Gravity.CENTER_VERTICAL
        addView(context.agentText(number.toString(), 26f, tone.color(palette), true, 1))
        agentGap(5)
        addView(context.agentText(label, 14f, palette.secondary, false, 1))
    }

    private fun statsLabel(state: AgentUiState, stats: Map<String, AgentStats>, config: AgentCardConfig): Pair<String, String> {
        val filter = config.filter
        val endpoints = state.settings.hosts.filter { it.enabled && (filter.host == null || filter.host == it.endpoint.hostId) }
        val available = endpoints.mapNotNull { stats[it.endpoint.endpointId] }
        if (available.isEmpty()) return "未知" to "暂无统计"
        var executions = 0L
        var partial = false
        for (entry in available) {
            if (filter.project == null && filter.provider == null) {
                executions += entry.data.optJSONObject("total")?.optLong("executions") ?: 0
            } else {
                val groups = entry.data.optJSONArray("groups")
                partial = partial || entry.data.optBoolean("partialGroups")
                for (i in 0 until (groups?.length() ?: 0)) {
                    val row = groups?.optJSONObject(i) ?: continue
                    if ((filter.project == null || row.optString("project") == filter.project) &&
                        (filter.provider == null || row.optString("provider") == filter.provider)) executions += row.optLong("executions")
                }
            }
        }
        val label = "覆盖 ${available.size}/${endpoints.size} 台" +
            ("\n部分分组".takeIf { partial }.orEmpty()) +
            ("\n含缓存".takeIf { available.any { it.cached } }.orEmpty())
        return executions.toString() to label
    }

    private fun observe() {
        if (job != null || !isAttachedToWindow || preview) return
        job = CoroutineScope(Dispatchers.Main.immediate).launch {
            controller.visible.collectLatest { visible ->
                if (!visible) return@collectLatest
                launch { combine(controller.ui, controller.statistics, ::Pair).collect { (state, stats) -> render(state, stats) } }
                if (size.rowSpan == 3 && configuration?.statistics == true) {
                    controller.watchCardStatistics()
                }
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); observe() }
    override fun onDetachedFromWindow() { job?.cancel(); job = null; super.onDetachedFromWindow() }
    override fun applyAppearance(state: AppearanceState) {
        palette = PanelPalette.forMode(state.themeMode)
        background = context.agentSurface(palette.surface, 14)
        lastRender = null
        if (isAttachedToWindow) render(controller.ui.value, controller.statistics.value)
    }
}

internal fun Context.configureAgentCard(controller: AgentController, json: String, save: (String) -> Boolean) {
    val original = runCatching { AgentCardConfig.decode(JSONObject(json)) }.getOrDefault(AgentCardConfig())
    val state = AgentUiState(controller.settings.value, controller.source.hosts.value)
    val form = agentColumn()
    val hosts = state.settings.hosts.associate { it.endpoint.hostId to it.name.ifBlank { "主机 ${it.endpoint.hostId.take(8)}" } }
    val providers = state.tasks.map { it.task.provider } + state.hosts.values.flatMap { it.snapshot?.providers?.keys.orEmpty() }
    val projects = state.tasks.mapNotNull { row ->
        row.task.projectId?.let { (row.ref.host to it) to "${row.project} · ${row.hostName} · ${it.take(8)}" }
    }.toMap()
    val priorProject = original.filter.project?.let { checkNotNull(original.filter.host) to it }
    val host = form.select("主机", (listOf(null, original.filter.host) + hosts.keys).distinct(), original.filter.host) {
        if (it == null) "全部" else hosts[it] ?: "已移除主机 · $it"
    }
    val provider = form.select("Provider", (listOf(null, original.filter.provider) + providers).distinct(), original.filter.provider) { it ?: "全部" }
    val project = form.select("项目（选定后使用其所属主机）", (listOf(null, priorProject) + projects.keys).distinct(), priorProject) {
        if (it == null) "全部" else projects[it] ?: "未找到项目 · ${it.second.take(8)}"
    }
    val single = form.check("只显示主要任务", original.single)
    val elapsed = form.check("显示执行耗时", original.elapsed)
    val ended = form.check("显示已结束任务", original.ended)
    val summary = form.check("4×3 显示今日统计", original.statistics)
    AlertDialog.Builder(this).setTitle("AI 卡片设置").setView(ScrollView(this).apply { addView(form) })
        .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
            val selectedProject = project()
            val value = AgentCardConfig(AgentFilter(selectedProject?.first ?: host(), provider(), selectedProject?.second), single.isChecked, elapsed.isChecked,
                ended.isChecked, summary.isChecked)
            if (!save(value.encode().toString())) agentToast("卡片配置保存失败")
        }.show()
}
