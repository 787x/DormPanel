package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import com.dormpanel.agent.core.AgentHistory
import com.dormpanel.agent.core.AgentStatisticsQuery
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.model.*
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

internal const val AI_CARD = "ai_agent"
internal interface AgentNavigation { fun openAgent(ref: AgentTaskRef? = null) }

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
) : TextView(context), AppearanceAware {
    private var job: Job? = null
    private var configuration: AgentCardConfig? = null
    private var size = CardSize(2, 2)
    private var target: AgentTaskRef? = null
    private var preview = false

    init {
        setPadding(context.agentDp(12), context.agentDp(9), context.agentDp(12), context.agentDp(8))
        ellipsize = android.text.TextUtils.TruncateAt.END
        applyAppearance(appearance)
    }

    fun bind(card: PlacedCard, interactions: CardInteractionScope) {
        configuration = runCatching { AgentCardConfig.decode(JSONObject(card.configurationJson)) }.getOrNull()
        size = card.size
        val visualOnly = !interactions.enabled || interactions.isResizePreview
        if (preview != visualOnly) {
            preview = visualOnly
            job?.cancel()
            job = null
        }
        interactions.claimFromDown(this)
        if (interactions.enabled) setOnClickListener {
            interactions.claimGesture()
            (context as? AgentNavigation)?.openAgent(target)
        } else { setOnClickListener(null); isClickable = false }
        textSize = if (size.rowSpan <= 1) 16f else 19f
        maxLines = when (size.rowSpan) { 1 -> 3; 2 -> 7; else -> 12 }
        render(controller.ui.value, controller.statistics.value)
        observe()
    }

    private fun render(state: AgentUiState, stats: Map<String, AgentStats>) {
        val config = configuration
        val shown = config?.let { filter ->
            state.tasks.filter { filter.filter.matches(it.task) && (filter.ended || it.priority < 5) }
        }.orEmpty()
        val main = shown.firstOrNull()
        target = main?.ref?.takeIf { config?.single == true || size.columnSpan == 2 }
        val binding = config?.filter?.host
        val failed = state.hosts.values.filter { binding == null || it.hostId == binding }.firstOrNull { !it.current }
        val content = when {
            preview -> "AI 智能体\n桌面卡片预览"
            config == null -> "AI 智能体\n配置无效，打开卡片设置"
            !state.settings.enabled -> "AI 智能体\n监控已关闭"
            binding != null && state.settings.hosts.none { it.endpoint.hostId == binding } -> "AI 智能体\n原主机已移除，请重新绑定"
            state.settings.hosts.isEmpty() -> "AI 智能体\n尚未配置主机"
            shown.isEmpty() -> "AI 智能体\n${failed?.connection?.title() ?: "暂无匹配任务，检查筛选或主机状态"}"
            else -> buildString {
                appendLine("AI · 活动 ${shown.count { it.active }} · 等待 ${shown.count { it.waiting }}")
                val max = if (size.columnSpan == 2 || config.single) 1 else if (size.rowSpan == 3) 5 else 3
                shown.take(max).forEach { row ->
                    val elapsed = if (config.elapsed) row.elapsedSeconds?.let { " · $it 秒" }.orEmpty() else ""
                    appendLine("${row.task.provider} · ${row.status}$elapsed · ${row.task.actionLabel ?: row.name}")
                }
                if (size == CardSize(2, 2) && main != null) {
                    appendLine("${main.hostName} · ${main.project}")
                    main.task.phase?.let(::appendLine)
                    main.task.plan?.let { appendLine("计划 ${it.count { step -> step.status == "completed" }}/${it.size} 步") }
                }
                if (size.rowSpan == 3 && config.statistics) {
                    val endpoints = state.settings.hosts.filter { it.enabled && (binding == null || binding == it.endpoint.hostId) }
                    val available = endpoints.mapNotNull { stats[it.endpoint.endpointId] }
                    var executions = 0L
                    var coveragePartial = false
                    for (entry in available) {
                        if (config.filter.project == null && config.filter.provider == null) {
                            executions += entry.data.optJSONObject("total")?.optLong("executions") ?: 0
                        } else {
                            val groups = entry.data.optJSONArray("groups")
                            coveragePartial = coveragePartial || entry.data.optBoolean("partialGroups")
                            for (i in 0 until (groups?.length() ?: 0)) {
                                val row = groups?.optJSONObject(i) ?: continue
                                if ((config.filter.project == null || row.optString("project") == config.filter.project) &&
                                    (config.filter.provider == null || row.optString("provider") == config.filter.provider)) executions += row.optLong("executions")
                            }
                        }
                    }
                    if (available.isEmpty()) appendLine("今日统计未知")
                    else appendLine("今日执行 $executions · 数据 ${available.size}/${endpoints.size} 台" +
                        (" · 部分分组".takeIf { coveragePartial }.orEmpty()) + (" · 含缓存".takeIf { available.any { it.cached } }.orEmpty()))
                }
            }.trimEnd()
        }
        if (text.toString() != content) {
            text = android.text.SpannableString(content).apply {
                val headingEnd = content.indexOf('\n').takeIf { it >= 0 } ?: content.length
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, headingEnd, 0)
            }
        }
    }

    private fun observe() {
        if (job != null || !isAttachedToWindow || preview) return
        job = CoroutineScope(Dispatchers.Main.immediate).launch {
            controller.visible.collectLatest { visible ->
                if (!visible) return@collectLatest
                launch { combine(controller.ui, controller.statistics, ::Pair).collect { (state, stats) -> render(state, stats) } }
                if (size.rowSpan == 3 && configuration?.statistics == true) {
                    controller.source.hosts.map { hosts -> hosts.values.filter { it.current }.map { it.endpointId }.sorted() }
                        .distinctUntilChanged().collectLatest { endpoints ->
                            for (endpoint in endpoints) {
                                try { controller.queryStatistics(endpoint, AgentStatisticsQuery(zone = ZoneId.systemDefault().id)) }
                                catch (error: Exception) { currentCoroutineContext().ensureActive() }
                            }
                        }
                }
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); observe() }
    override fun onDetachedFromWindow() { job?.cancel(); job = null; super.onDetachedFromWindow() }
    override fun applyAppearance(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        setTextColor(palette.text)
        background = GradientDrawable().apply {
            cornerRadius = context.agentDp(14).toFloat()
            setColor(palette.surface)
        }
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
