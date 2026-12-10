package com.dormpanel.app.lan

import android.content.Context
import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.card.DashboardCardRegistry
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.dashboard.card.HaCardIcon
import com.dormpanel.app.dashboard.card.WeatherCardConfiguration
import com.dormpanel.app.dashboard.card.WeatherCardMetric
import com.dormpanel.app.dashboard.card.isSwitchCard
import com.dormpanel.app.dashboard.card.isWeatherCard
import com.dormpanel.app.dashboard.catalog.CardAddCandidate
import com.dormpanel.app.dashboard.catalog.CardCatalog
import com.dormpanel.app.dashboard.layout.LayoutFailureReason
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.DashboardGridPolicy
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.ha.DashboardBackend
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.data.HistoryRange
import com.dormpanel.app.productivity.ProductivityLayoutSource
import com.dormpanel.app.schedule.AndroidProductivity
import com.dormpanel.app.schedule.ProductivityBindings
import com.dormpanel.app.schedule.ProductivityTarget
import com.dormpanel.app.schedule.ProductivityView
import com.dormpanel.app.today.*
import com.dormpanel.app.agent.*
import org.json.JSONArray
import org.json.JSONObject

internal class DashboardManagement(
    private val context: Context,
    private val holder: DashboardStateHolder,
    private val registry: DashboardCardRegistry,
    private val catalog: CardCatalog,
    private val today: TodayController,
    private val backend: DashboardBackend,
    private val productivity: AndroidProductivity,
    private val bindings: ProductivityBindings,
    private val agent: AgentController? = null,
) : SourcedManagementModule {
    private val grid = DashboardGridPolicy.definition

    override fun read(target: String, done: (Result<JSONObject>) -> Unit) {
        portalRequire(target.isEmpty(), "桌面请求格式无效")
        sources { available, shared ->
            done(checkedInput {
                val catalog = candidates()
                val weather = weatherChoices()
                JSONObject().put("dashboard", true).put("version", holder.editVersion.orEmpty())
                    .put("columns", grid.columns).put("rows", grid.rows)
                    .put("detail", when {
                        holder.state.storageError -> "桌面存储异常，请在 X08E 核对"
                        holder.editVersion == null -> "桌面状态尚未可写，请稍后重新读取"
                        else -> "条件隐藏卡片仍占用网格。"
                    }).put("catalog", options(catalog.mapValues { it.value.displayName }))
                    .put("sources", options(available))
                    .put("entities", options(today.switchChoices().toMap()))
                    .put("scope", backend.haCards.scope)
                    .put("weatherSources", options(weather.mapValues { it.value.first }))
                    .put("historyRanges", options(HistoryRange.entries.associate { it.name to it.name }))
                    .put("sections", options(TodaySection.entries.associate { it.name to it.label }))
                    .put("agentHosts", options(agent?.settings?.value?.hosts.orEmpty()
                        .associate { it.endpoint.hostId to it.name.ifBlank { "主机 ${it.endpoint.hostId.take(8)}" } }))
                    .put("agentProviders", options(agent?.source?.hosts?.value.orEmpty().values
                        .flatMap { it.snapshot?.providers?.keys.orEmpty() }.associateWith { it }))
                    .put("agentProjects", options(agent?.source?.hosts?.value.orEmpty().values
                        .flatMap { it.snapshot?.tasks?.values.orEmpty() }.mapNotNull {
                            it.projectId?.let { id -> "${it.hostId}|$id" to "${it.projectLabel ?: "项目"} · ${it.hostId.take(8)} · ${id.take(8)}" }
                        }.toMap()))
                    .put("cards", JSONArray(holder.state.cards.map { cardJson(it, catalog, available, weather.keys, shared) }))
            })
        }
    }

    override fun prepare(target: String, version: String, key: String, value: String,
        done: (Result<ReviewedPortalOperations.Operation>) -> Unit) {
        portalRequire(target.isEmpty(), "桌面请求格式无效")
        sources { available, shared ->
            done(checkedInput {
                val data = JSONObject(value)
                if (key == "productivityBinding") return@checkedInput prepareBinding(version, data, shared)
                val id = AndroidProductivity.id()
                val plan = plan(version, key, data, id, available)
                ReviewedPortalOperations.Operation(plan.title, plan.impact) { finish ->
                    sources { current, _ ->
                        checkedInput {
                            portalRequire(plan(version, key, data, id, current) == plan, "桌面配置或来源已变化")
                        }.fold({
                            holder.savePortalEdit(version, plan.cards) {
                                val message = when (it.exceptionOrNull()) {
                                    null -> "桌面布局已保存"
                                    is com.dormpanel.app.dashboard.persistence.DashboardRevisionConflict -> "桌面存储版本已变化，请重新读取"
                                    is UnsupportedOperationException -> "此设备存储不支持受版本保护的布局修改"
                                    else -> "桌面存储写入失败，请检查设备"
                                }
                                finish(it.isSuccess, message)
                            }
                        }, { finish(false, it.message.orEmpty()) })
                    }
                    null
                }
            })
        }
    }

    private data class Plan(val title: String, val impact: String, val cards: List<PlacedCard>)

    private fun prepareBinding(layoutVersion: String, data: JSONObject, shared: ProductivityView?): ReviewedPortalOperations.Operation {
        data.requireKeys("id", "previous", "source")
        portalRequire(layoutVersion.isNotEmpty() && holder.editVersion == layoutVersion, "桌面已变化，请重新读取")
        val card = holder.state.cards.firstOrNull { it.id == data.get("id") }
            ?: throw SettingsEntryError("", "卡片已删除")
        portalRequire(ProductivityLayoutSource.supports(card.providerType), "此卡片不支持效率来源")
        val binding = ProductivityLayoutSource.binding(card)
        val before = binding.read(bindings)
        portalRequire(before.orEmpty() == data.get("previous"), "卡片绑定已变化")
        val next = (data.get("source") as String).ifEmpty { null }
        val available = sharedChoices(card, shared)
        val expected = shared?.version
        portalRequire(next == null || next in available && expected != null, "所选来源当前不可核验")
        val name = next?.let(available::get) ?: "本机"
        return ReviewedPortalOperations.Operation("切换卡片数据来源", "${label(card)} → $name\n保留原清单和备忘正文。") { finish ->
            portalRequire(holder.state.cards.firstOrNull { it.id == card.id } == card && binding.read(bindings) == before,
                "卡片或当前绑定已变化")
            holder.guardPortalBinding(layoutVersion, { done ->
                AndroidProductivity.work(done) {
                    if (next == null) binding.setIf(bindings, before, null)
                    else requireNotNull(productivity.shared).withProductivityBinding(checkNotNull(expected)) {
                        binding.setIf(bindings, before, next)
                    }
                }
            }, { saved ->
                finish(saved.isSuccess, if (saved.isSuccess) "卡片来源已保存" else "卡片来源保存失败或共享身份已变化")
            })
            null
        }
    }

    private fun plan(version: String, key: String, data: JSONObject, newId: String, sources: Map<String, String>): Plan {
        portalRequire(version.isNotEmpty() && holder.editVersion == version, "桌面已变化或正在保存，请重新读取")
        if (key == "add") {
            data.requireKeys("candidate")
            val candidate = candidates()[data.get("candidate") as String]
                ?: throw SettingsEntryError("", "卡片目录已变化，请重新读取")
            return Plan("添加卡片", candidate.displayName, checkedCards(holder.previewAdd(candidate, newId)))
        }
        val id = data.get("id") as String
        val card = holder.state.cards.firstOrNull { it.id == id } ?: throw SettingsEntryError("", "卡片已不存在")
        val title = label(card)
        val impact: String
        val edit = when (key) {
            "delete" -> {
                data.requireKeys("id")
                impact = "从桌面删除 $title"
                null
            }
            "placement" -> {
                data.requireKeys("id", "column", "row", "width", "height")
                val next = card.copy(column = data.get("column") as Int, row = data.get("row") as Int,
                    size = CardSize(data.get("width") as Int, data.get("height") as Int))
                portalRequire(next.column in 0 until grid.columns && next.row in 0 until grid.rows &&
                    next.size.columnSpan in 1..grid.columns && next.size.rowSpan in 1..grid.rows, "卡片超出网格")
                impact = "$title · 第 ${next.row + 1} 行第 ${next.column + 1} 列 · ${next.size.columnSpan} × ${next.size.rowSpan}"
                next
            }
            "visibility" -> {
                data.requireKeys("id", "rule")
                val rule = data.get("rule").let { if (it === JSONObject.NULL) null else VisibilityRule.decode(it as JSONObject) }
                val previous = visibility(card)?.conditions.orEmpty()
                rule?.conditions?.forEach { condition ->
                    val source = when (condition) {
                        is Condition.Work -> condition.todo
                        is Condition.Deadline -> condition.todo
                        else -> null
                    }
                    portalRequire(source == null || source in sources || condition in previous, "待办来源已失效，请重新选择")
                    if (condition is Condition.Entity && condition !in previous) {
                        portalRequire(condition.scope == backend.haCards.scope &&
                            today.switchChoices().any { it.first == condition.id }, "当前 HA 实体无法核对，请重新选择")
                    }
                }
                impact = "$title · " + (rule?.let { "${if (it.all) "全部" else "任一"}条件成立时显示\n" +
                    it.conditions.joinToString("\n", transform = ::conditionLabel) } ?: "清除显示条件")
                card.copy(visibilityRuleJson = rule?.encode()?.toString())
            }
            "agentCard" -> {
                data.requireKeys("id", "config")
                portalRequire(card.providerType == AI_CARD, "此卡片不支持 AI 设置")
                val config = AgentCardConfig.decode(data.getJSONObject("config"))
                impact = "$title · 主机 ${config.filter.host ?: "全部"} · Provider ${config.filter.provider ?: "全部"} · 项目 ${config.filter.project ?: "全部"}"
                card.copy(configurationJson = config.encode().toString())
            }
            "today" -> {
                data.requireKeys("id", "config")
                portalRequire(card.providerType == TodayCardProvider.TYPE, "此卡片不支持今日概览设置")
                val config = TodayConfig.decode(data.getJSONObject("config"))
                portalRequire(config.todo == null || config.todo in sources, "待办来源已失效，请重新选择")
                impact = "$title · ${config.sections.joinToString("、") { it.label }}\n待办来源 ${sources[config.todo] ?: "未选择"}"
                card.copy(configurationJson = config.encode().toString())
            }
            "bind" -> {
                data.requireKeys("id", "candidate")
                val candidate = candidates()[data.get("candidate") as String]
                portalRequire(candidate != null && candidate.providerType == card.providerType, "卡片来源已变化")
                impact = "$title → ${checkNotNull(candidate).displayName}"
                card.copy(configurationJson = candidate.configurationJson)
            }
            "weatherCard" -> {
                data.requireKeys("id", "source", "name", "metric")
                portalRequire(card.providerType.isWeatherCard(), "卡片类型无效")
                val source = data.get("source") as String
                val name = (data.get("name") as String).trim()
                val metric = (data.get("metric") as String).takeIf { it.isNotEmpty() }?.let(WeatherCardMetric::valueOf)
                portalRequire(name.length <= 80 && name.none(Char::isISOControl), "天气卡片名称无效")
                val candidate = weatherChoices()[source]
                portalRequire(source.isEmpty() || candidate != null, "天气地点或来源已变化，请重新选择")
                impact = "$title · ${candidate?.first ?: "跟随默认地点"}" + name.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                card.copy(configurationJson = candidate?.second?.copy(displayName = name.ifEmpty { null }, metric = metric)
                    ?.encode() ?: "{}")
            }
            "haCard" -> {
                data.requireKeys("id", "name", "icon", "range", "confirm")
                val kind = HaCardKind.forType(card.providerType) ?: throw SettingsEntryError("", "卡片类型无效")
                val previous = HaCardConfiguration.decode(kind, card.configurationJson)
                    ?: throw SettingsEntryError("", "请先重新绑定卡片来源")
                val name = (data.get("name") as String).trim()
                val next = previous.copy(name = name, icon = HaCardIcon.valueOf(data.get("icon") as String),
                    range = HistoryRange.valueOf(data.get("range") as String), confirm = data.get("confirm") as Boolean)
                impact = "$title · ${previous.entityId}" + if (kind == HaCardKind.HISTORY) " · ${next.range.name}"
                    else " · ${next.name.ifBlank { "默认名称" }}" + if (kind == HaCardKind.SCRIPT) {
                        if (next.confirm) "\n在 X08E 启动脚本前需确认" else "\n在 X08E 启动此脚本时关闭额外确认"
                    } else ""
                card.copy(configurationJson = next.encode(kind))
            }
            else -> throw SettingsEntryError("", "桌面操作无效")
        }
        return Plan("修改桌面", impact, checkedCards(holder.previewCardEdit(id) { edit }))
    }

    private fun checkedCards(result: LayoutMutationResult): List<PlacedCard> = when (result) {
        is LayoutMutationResult.Success -> result.cards
        is LayoutMutationResult.Failure -> throw SettingsEntryError("", when (result.reason) {
            LayoutFailureReason.OVERLAP, LayoutFailureReason.NO_SPACE -> "所选位置与其他卡片重叠，或可用空间不足"
            LayoutFailureReason.OUT_OF_BOUNDS -> "卡片超出网格"
            LayoutFailureReason.UNSUPPORTED_SIZE -> "此卡片不支持所选尺寸"
            else -> "卡片配置或布局无效"
        })
    }

    private fun sources(done: (Map<String, String>, ProductivityView?) -> Unit) {
        productivity.load(null) { result ->
            val current = holder.state.cards.filter { card -> card.providerType == "todo" &&
                runCatching { ProductivityLayoutSource.binding(card).read(bindings) == null }.getOrDefault(false) }
            val view = result.getOrNull()
            val shared = view?.version?.datasetId?.let { dataset ->
                view.content.lists.associate { "$dataset/${it.id}" to "共享 · ${it.name}" }
            }.orEmpty()
            done(current.associate { "local:${it.id}" to "本机待办 · 第 ${it.row + 1} 行第 ${it.column + 1} 列" } + shared, view)
        }
    }

    private fun candidates(): Map<String, CardAddCandidate> = catalog.candidates.take(500).associateBy {
        JSONArray(listOf(it.providerType, it.candidateId, it.configurationJson)).toString().toByteArray().sha256()
    }

    private fun weatherKey(config: WeatherCardConfiguration.Bound) =
        WeatherCardConfiguration.Bound(config.placeId, config.source).encode().toByteArray().sha256()

    private fun weatherChoices(): Map<String, Pair<String, WeatherCardConfiguration.Bound>> {
        val places = backend.weatherServices.places
        return places.places.filterNot { places.isTemporary(it.id) }.flatMap { place ->
            place.sources.map { source ->
                val config = WeatherCardConfiguration.Bound(place.id, source)
                val name = when (source) {
                    is com.dormpanel.app.weather.WeatherSourceRef.HomeAssistant -> "Home Assistant"
                    is com.dormpanel.app.weather.WeatherSourceRef.QWeather -> "和风坐标"
                    is com.dormpanel.app.weather.WeatherSourceRef.QWeatherCity -> "和风城市"
                }
                weatherKey(config) to ("${place.name} · $name" to config)
            }
        }.toMap()
    }

    private fun label(card: PlacedCard) = registry.provider(card.providerType)?.displayMetadata?.name(context) ?: card.providerType
    private fun visibility(card: PlacedCard) = card.visibilityRuleJson?.let { runCatching { VisibilityRule.decode(JSONObject(it)) }.getOrNull() }

    private fun sharedChoices(card: PlacedCard, view: ProductivityView?): Map<String, String> {
        val dataset = view?.version?.datasetId ?: return emptyMap()
        if (view.writeBlock != null) return emptyMap()
        return when (card.providerType) {
            "todo" -> view.content.lists.associate { ProductivityTarget(dataset, it.id).encode() to "共享 · ${it.name}" }
            "memo" -> view.content.memos.associate { ProductivityTarget(dataset, it.id).encode() to "共享 · ${it.title}" }
            else -> emptyMap()
        }
    }

    private fun cardJson(card: PlacedCard, catalog: Map<String, CardAddCandidate>, sources: Map<String, String>,
        weatherKeys: Set<String>, shared: ProductivityView?): JSONObject {
        val snapshot = today.visibleSnapshot()
        val rule = visibility(card)
        val results = rule?.conditions?.map { condition ->
            val evaluation = snapshot?.explain(condition) ?: ConditionEvaluation(Match.UNKNOWN, "当前没有首页条件快照")
            JSONObject().put("label", conditionLabel(condition)).put("match", evaluation.match.label)
                .put("reason", evaluation.reason.orEmpty())
        }
        val config = if (card.providerType == TodayCardProvider.TYPE) {
            runCatching { TodayConfig.decode(JSONObject(card.configurationJson)) }.getOrNull()
        } else null
        val kind = HaCardKind.forType(card.providerType)
        val ha = kind?.let { HaCardConfiguration.decode(it, card.configurationJson) }
        val bindings = if (kind != null || card.providerType.isSwitchCard()) {
            catalog.filterValues { it.providerType == card.providerType }.mapValues { it.value.displayName }
        } else emptyMap()
        val availableSizes = registry.sizePolicy(card.providerType)
            ?.legalSizes(CardSize(grid.columns, grid.rows)).orEmpty()
        val weather = if (card.providerType.isWeatherCard()) WeatherCardConfiguration.decode(card.configurationJson) else null
        val productivityCard = ProductivityLayoutSource.supports(card.providerType)
        val binding = if (productivityCard) runCatching { ProductivityLayoutSource.binding(card).read(this.bindings) } else null
        val sharedOptions = if (productivityCard) sharedChoices(card, shared) else emptyMap()
        return JSONObject().put("id", card.id).put("label", label(card)).put("column", card.column)
            .put("row", card.row).put("width", card.size.columnSpan).put("height", card.size.rowSpan)
            .put("rule", rule?.encode() ?: JSONObject.NULL).put("today", config?.encode() ?: JSONObject.NULL)
            .put("agent", if (card.providerType == AI_CARD) runCatching {
                AgentCardConfig.decode(JSONObject(card.configurationJson)).encode()
            }.getOrDefault(JSONObject()) else JSONObject.NULL)
            .put("weather", weather?.let {
                val stored = it as? WeatherCardConfiguration.Bound
                JSONObject().put("source", stored?.let(::weatherKey).orEmpty()).put("name", stored?.displayName.orEmpty())
                    .put("metric", stored?.metric?.name.orEmpty())
            } ?: JSONObject.NULL)
            .put("ha", ha?.let {
                JSONObject().put("kind", kind.name).put("name", it.name).put("icon", it.icon.name)
                    .put("confirm", it.confirm).put("range", it.range.name)
            } ?: JSONObject.NULL)
            .put("productivity", binding?.takeIf { it.isSuccess }?.let {
                JSONObject().put("source", it.getOrNull().orEmpty()).put("choices", options(sharedOptions))
            } ?: JSONObject.NULL)
            .put("issues", when {
                card.visibilityRuleJson != null && rule == null -> "显示条件配置异常"
                card.providerType == TodayCardProvider.TYPE && config == null -> "今日概览配置异常"
                config?.todo != null && config.todo !in sources -> "待办来源暂不可核验，请重新绑定"
                weather == WeatherCardConfiguration.Invalid -> "天气卡片配置异常"
                weather is WeatherCardConfiguration.Bound && weatherKey(weather) !in weatherKeys -> "天气来源暂不可核验"
                kind != null && ha == null -> "HA 卡片配置异常，请重新绑定"
                ha != null && ha.scope != backend.haCards.scope -> "HA 来源已变化，请重新绑定"
                binding?.isFailure == true -> "效率卡片配置异常"
                binding?.getOrNull()?.let { it !in sharedOptions } == true -> "效率来源暂不可核验，请重新绑定"
                else -> ""
            }).put("result", if (rule == null) "" else rule.result {
                snapshot?.evaluate(it) ?: Match.UNKNOWN
            }.label)
            .put("evaluations", JSONArray(results.orEmpty())).put("bindings", options(bindings))
            .put("sizes", JSONArray(availableSizes.map { "${it.columnSpan}x${it.rowSpan}" }))
    }

    private fun conditionLabel(condition: Condition): String = when (condition) {
        is Condition.Hours -> "按星期与时段 · ${condition.window.days.joinToString { "周" + "一二三四五六日"[it.value - 1] }} · ${condition.window.start}–${condition.window.end}"
        is Condition.Course -> "课程开始前 ${condition.leadMinutes} 分钟"
        is Condition.Work -> if (condition.academic) "有作业或考试" else "所选清单有待办"
        is Condition.Deadline -> "${condition.kind.label} · ${condition.range.labelFor(condition.kind)}"
        is Condition.Connection -> "Home Assistant ${if (condition.connected) "已连接" else "未连接"}"
        is Condition.Entity -> "${condition.id} · ${if (condition.on) "开启" else "关闭"}"
    }

    private fun options(items: Map<String, String>) = JSONArray(items.map {
        JSONObject().put("id", it.key).put("label", it.value)
    })
}
