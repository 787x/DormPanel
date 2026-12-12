package com.dormpanel.app.f1

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.dashboard.card.CardDisplayMetadata
import com.dormpanel.app.dashboard.card.CardInteractionScope
import com.dormpanel.app.dashboard.card.DashboardCardProvider
import com.dormpanel.app.dashboard.card.DashboardCardView
import com.dormpanel.app.dashboard.catalog.CardAddCandidate
import com.dormpanel.app.dashboard.catalog.CardCatalog
import com.dormpanel.app.dashboard.catalog.CardCategory
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.ExplicitCardSizePolicy
import com.dormpanel.app.dashboard.model.PlacedCard
import org.json.JSONArray
import org.json.JSONObject

private fun sizes(vararg pairs: Pair<Int, Int>) = pairs.map { CardSize(it.first, it.second) }

internal enum class F1CardType(val title: String, val summary: String, val sizes: List<CardSize>) {
    OVERVIEW("智能概览", "下一场、周末时间表与最近成绩", sizes(4 to 3, 3 to 2, 3 to 3, 4 to 2, 4 to 4)),
    COUNTDOWN("赛事倒计时", "下一场或指定场次的本地倒计时", sizes(2 to 2, 2 to 1, 3 to 1, 4 to 1)),
    WEEKEND("周末时间表", "按当地日期查看练习、排位、冲刺和正赛", sizes(4 to 2, 2 to 2, 2 to 3, 3 to 2, 4 to 3)),
    DRIVERS("车手积分榜", "车手积分、排名与分站变化", sizes(4 to 3, 2 to 2, 2 to 3, 3 to 3, 4 to 2, 4 to 4)),
    TEAMS("车队积分榜", "车队积分、排名与分站变化", sizes(4 to 3, 2 to 2, 2 to 3, 3 to 3, 4 to 2, 4 to 4)),
    RESULTS("上站成绩", "最近发布的正赛、排位或冲刺成绩", sizes(4 to 2, 2 to 2, 3 to 2, 4 to 3)),
    DRIVER("关注车手", "指定车手的赛季排名和近期表现", sizes(2 to 3, 2 to 2, 3 to 2, 4 to 2)),
    TEAM("关注车队", "指定车队的赛季排名和近期表现", sizes(2 to 3, 2 to 2, 3 to 2, 4 to 2)),
    LINK("快捷入口", "打开 F1 中心", sizes(1 to 1, 2 to 1));

    val type get() = "f1_${name.lowercase(java.util.Locale.ROOT)}"
    val nameForDisplay get() = "F1 $title"
    val board get() = if (this == TEAMS || this == TEAM) F1Kind.TEAMS_TABLE else F1Kind.DRIVERS_TABLE
    companion object {
        fun fromType(type: String) = entries.firstOrNull { it.type == type }
    }
}

internal data class F1CardConfig(
    val target: F1Target? = null, val year: Int? = null, val event: String? = null,
    val session: F1SessionType = F1SessionType.RACE, val sessions: Set<F1SessionType> = F1SessionType.entries.toSet(),
    val result: F1Kind? = null, val objectId: String? = null, val section: F1Section = F1Section.OVERVIEW,
    val leaderGap: Boolean = true,
) {
    fun json() = JSONObject().put("target", target?.name).put("year", year).put("event", event)
        .put("session", session.name).put("sessions", JSONArray(sessions.map { it.name }))
        .put("result", result?.name).put("object", objectId).put("section", section.name).put("leaderGap", leaderGap)

    val needsBindingYear get() = event != null && year == null
    fun bindEvent(gp: F1GrandPrix) = copy(year = gp.season, event = gp.id)

    fun bindingProblem(season: F1Season?): String? {
        if (needsBindingYear) return "旧分站绑定 · 请确认赛季"
        val id = event ?: return if (target == F1Target.FIXED) "请选择固定分站" else null
        if (season == null) return "固定赛季赛程待公布"
        if (id in season.cancelled) return "固定分站已取消"
        val gp = season.rounds.firstOrNull { it.id == id } ?: return "固定分站不在赛程中"
        if (target == F1Target.FIXED && gp.sessions.none { it.type == session }) {
            val knownFormat = gp.sessions.any { it.type == F1SessionType.FP3 } || gp.hasSprint()
            return if (season.feed == F1Feed.CALENDAR_F1 || gp.provisional || !knownFormat)
                "固定场次待公布" else "固定场次不存在 · 请重选"
        }
        return null
    }

    companion object {
        fun read(raw: String) = runCatching { validate(JSONObject(raw)) }.getOrDefault(F1CardConfig())

        fun validate(json: JSONObject): F1CardConfig {
            val keys = setOf("target", "year", "event", "session", "sessions", "result", "object", "section", "leaderGap")
            require(json.keys().asSequence().all { it in keys })
            fun id(key: String) = json.f1Text(key)?.also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,140}"))) }
            val year = json.f1Int("year")?.also { require(it in 1950..2200) }
            val session = json.f1Text("session")?.let(F1SessionType::valueOf) ?: F1SessionType.RACE
            val sessions = json.optJSONArray("sessions")?.let { array ->
                require(array.length() <= F1SessionType.entries.size)
                List(array.length()) { F1SessionType.valueOf(array.getString(it)) }.toSet()
            } ?: F1SessionType.entries.toSet()
            return F1CardConfig(json.f1Text("target")?.let(F1Target::valueOf), year, id("event"), session, sessions,
                json.f1Text("result")?.let(F1Kind::valueOf)?.also { require(it in f1ResultKinds) }, id("object"),
                json.enum("section", F1Section.OVERVIEW), json.optBoolean("leaderGap", true))
        }
    }
}

internal object F1CardCatalog : CardCatalog {
    override val candidates = F1CardType.entries.map {
        CardAddCandidate(it.type, CardCategory.INFORMATION, it.type, it.nameForDisplay, it.summary, "{}")
    }
    override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
    override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
}

internal class F1CardProvider(
    private val type: F1CardType, private val appearance: AppearanceController, private val repository: F1Repository,
) : DashboardCardProvider {
    override val typeKey = type.type
    override val displayMetadata = CardDisplayMetadata(type.nameForDisplay, type.summary)
    override val sizePolicy = ExplicitCardSizePolicy(type.sizes)
    override val defaultSize = type.sizes.first()
    override fun createView(context: Context) = F1CardView(context, appearance, type, repository)
    override fun bind(view: View, card: PlacedCard, interactions: CardInteractionScope) =
        (view as F1CardView).bind(card, interactions)
}

@SuppressLint("ViewConstructor")
internal class F1CardView(
    context: Context, appearance: AppearanceController, private val type: F1CardType,
    private val repository: F1Repository,
) : DashboardCardView(context, appearance) {
    private val ui = F1Ui(context, PanelPalette.forMode(appearance.state.themeMode))
    private val subscription = F1Subscriptions(repository, ::refresh)
    private val calendar get() = repository.calendar
    private val prefs get() = repository.preferences
    private lateinit var config: F1CardConfig
    private var destination = F1Destination()
    private var demand = false
    private val queries = linkedSetOf<F1Query>()
    private val years = linkedSetOf<Int>()
    private val tick = Runnable { refresh() }
    private val now get() = repository.now()
    private val small get() = card.size.columnSpan <= 2
    private val flat get() = card.size.rowSpan == 1
    private val capacity get() = when {
        height <= 0 -> card.size.rowSpan * 2
        else -> ((height / resources.displayMetrics.density - 58) / if (small) 26 else 29).toInt().coerceIn(2, 8)
    }
    init {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(12.dp, 6.dp, 12.dp, 6.dp)
    }
    override fun onBound(previous: PlacedCard?) {
        config = F1CardConfig.read(card.configurationJson)
        updateSubscription()
    }
    override fun primaryAction() {
        if (type in setOf(F1CardType.DRIVER, F1CardType.TEAM) && config.objectId == null) secondaryAction()
        else interactions.openF1(destination)
    }
    override fun secondaryAction() = interactions.configureF1(card.id)

    fun setDemand(active: Boolean) {
        if (demand == active) return
        demand = active
        updateSubscription()
        if (active) refresh()
    }

    private fun updateSubscription() {
        if (demand && isAttachedToWindow && interactions.enabled && !interactions.isResizePreview && type != F1CardType.LINK) {
            subscription.activate()
        } else {
            subscription.release()
            removeCallbacks(tick)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateSubscription()
        refresh()
    }

    override fun onDetachedFromWindow() {
        subscription.release()
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) post { refresh() }
    }

    override fun applyAppearance(state: AppearanceState) {
        val next = PanelPalette.forMode(state.themeMode)
        if (next != ui.palette) {
            ui.palette = next
            refresh()
        }
    }

    override fun render() = with(ui) {
        removeCallbacks(tick)
        removeAllViews()
        queries.clear()
        years.clear()
        if (type == F1CardType.LINK) {
            destination = F1Destination(config.section)
            addView(heading(if (small && card.size.columnSpan == 1) "F1" else "F1 中心", 23f).apply {
                gravity = Gravity.CENTER
                setTextColor(red)
            }, LayoutParams(-1, -2))
            contentDescription = "打开 F1 中心"
            return@with
        }
        if (config.needsBindingYear || config.target == F1Target.FIXED && config.event == null) {
            destination = F1Destination(F1Section.SETTINGS)
            addView(heading(config.bindingProblem(null).orEmpty(), 17f))
            subscription.bind(emptySet(), emptySet())
            return@with
        }
        val year = config.year ?: calendar.currentYear
        years += year
        if (type in setOf(F1CardType.COUNTDOWN, F1CardType.WEEKEND, F1CardType.OVERVIEW) && config.event == null && year == calendar.currentYear) {
            years += year + 1
        }
        if (type in setOf(F1CardType.OVERVIEW, F1CardType.RESULTS) && year == calendar.currentYear) years += year - 1
        val rounds = years.sorted().flatMap { calendar.season(it)?.rounds.orEmpty() }
        val target = if (config.event != null) F1Target.FIXED else config.target ?: prefs.target
        val event = config.event?.let { "$year/$it" }
        val projection = f1RaceProjection(rounds.filter { it.season >= year }, now, target, calendar.settings, event, config.session)
        val currentDate = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val weekendNow = projection.weekend
        val next = projection.next
        val featured = projection.featured
        val explicitTarget = target != F1Target.ANY || config.target != null
        val crossEvent = type == F1CardType.OVERVIEW && explicitTarget && next != null && next.gp != featured
        val visible = if (type != F1CardType.OVERVIEW) next
            else if (explicitTarget) next
            else next?.takeIf { it.gp == featured } ?: projection.planned
        val bindingProblem = config.bindingProblem(calendar.season(year))
        if (!flat) addView(text(if (crossEvent) "F1 · 下一目标" else type.nameForDisplay, 13f, true, 1).apply {
            setTextColor(red)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        var boundary: Long? = null
        when (type) {
            F1CardType.COUNTDOWN, F1CardType.OVERVIEW -> {
                val gp = visible?.gp
                destination = F1Destination(if (type == F1CardType.OVERVIEW && config.event == null && !crossEvent) F1Section.OVERVIEW else F1Section.SCHEDULE,
                    gp?.season ?: year, gp?.id ?: config.event)
                if (visible == null) {
                    addView(heading(when {
                        bindingProblem != null -> bindingProblem
                        target == F1Target.CALENDAR -> "没有已选的未来场次"
                        explicitTarget && target != F1Target.FIXED -> scheduleStatus(year, "暂无${target.label.removePrefix("下一场")}安排")
                        else -> scheduleStatus(year, "没有可用的下一场次")
                    }, if (flat) 17f else 22f))
                } else {
                    val start = visible.session.start
                    val remain = f1Countdown(start, now)
                    val label = listOfNotNull(config.year?.toString().takeIf { config.event != null }, visible.gp.label, visible.session.type.shortLabel).joinToString(" · ")
                    if (flat && card.size.columnSpan >= 3) {
                        val line = row()
                        line.addView(number(remain, 28f).apply { setTextColor(red) })
                        line.addView(text("  $label", 16f, lines = 1), LayoutParams(0, -2, 1f))
                        addView(line)
                    } else {
                        addView(heading(if (crossEvent) visible.gp.label else label,
                            if (flat) 13f else if (small) 18f else 22f).apply { if (crossEvent) maxLines = 1 })
                        addView(number(remain, if (flat) 25f else if (small) 31f else 39f).apply { setTextColor(red) })
                    }
                    val timing = if (crossEvent) "${visible.session.type.shortLabel} · " else ""
                    addView(text(timing + visible.time(prefs.time) +
                        if (gp?.provisional == true) " · 日期暂定" else "", 13f, true, 1))
                    boundary = start?.toEpochMilli()?.minus(now.toEpochMilli())?.takeIf { it > 0 }
                    val queryKind = when (visible.session.type) {
                        F1SessionType.RACE -> F1Kind.RESULTS
                        F1SessionType.QUALIFYING -> F1Kind.QUALIFYING
                        F1SessionType.SPRINT -> F1Kind.SPRINT
                        else -> null
                    }
                    if (start != null && start <= now && queryKind != null) {
                        val waiting = visible.gp.query(queryKind)?.let { state(it, waiting = true) }
                        addView(text(f1PlannedResult(waiting), 13f, true, 1))
                    }
                }
                if (type == F1CardType.OVERVIEW) {
                    if (crossEvent && featured != null) addView(text("本周末 · ${featured.label}", 13f, true, 1))
                    if (featured != null && card.size.rowSpan >= 3) {
                        addView(text(listOfNotNull(featured.round?.let { "R$it/${calendar.season(featured.season)?.rounds?.size ?: "—"}" },
                            featured.circuit, featured.location).joinToString(" · "), 13f, true, 1))
                        if (card.size.rowSpan == 4) addView(text("${featured.weekendStart} 至 ${featured.race.date}", 13f, true, 1))
                        weekend(featured, next?.takeIf { it.gp == featured }?.session, if (card.size.rowSpan == 4) 4 else 2)
                        if (!crossEvent && next != null && next.gp != featured) addView(text(
                            "下一目标 · ${next.gp.label} · ${next.session.type.shortLabel} · ${f1Countdown(next.session.start, now)}",
                            13f, true, 1))
                    }
                    val recent = if (config.event == null && !(crossEvent && card.size.rowSpan == 2)) latestResults(year, if (weekendNow == null) F1Kind.RESULTS else null) else null
                    if (recent != null) {
                        val (race, result, _) = recent
                        val winner = result.rows.firstOrNull { it.data.f1Int("position") == 1 }
                        addView(text("${race.label} · ${winner?.let { "P1 ${it.name()}" } ?: result.availability.label}", 14f, true, 1))
                    }
                    if (card.size.rowSpan >= 4 || next == null && card.size.rowSpan >= 3) {
                        val previousCompleted = calendar.season(year)?.rounds.orEmpty().none { it.race.date < currentDate } &&
                            calendar.season(year - 1) != null
                        val season = if (previousCompleted) year - 1 else year
                        val board = state(F1Query(F1Kind.DRIVERS_TABLE, season))
                        val first = board.rows.firstOrNull { it.data.f1Int("position") == 1 }
                        if (first != null) {
                            val champion = repository.seasonChampion(F1Query(F1Kind.DRIVERS_TABLE, season), board) { state(it, allowBoardFallback = false) }
                            addView(text(boardStatus(season, board, compact = true), 13f, true, 2))
                            addView(text("$season ${boardLeaderLabel(board, champion != null)} · ${first.name()}  ${first.points() ?: "—"} 分",
                                15f, lines = 1))
                        }
                    }
                }
            }
            F1CardType.WEEKEND -> {
                val gp = if (config.event != null) rounds.firstOrNull { it.id == config.event && it.season == year }
                    else next?.gp ?: rounds.firstOrNull { it.season == year && it.race.day(prefs.time.displayZone(it).zone) >=
                        now.atZone(prefs.time.displayZone(it).zone).toLocalDate() }
                destination = F1Destination(F1Section.SCHEDULE, gp?.season ?: year, gp?.id ?: config.event)
                if (gp == null) addView(heading(bindingProblem ?: scheduleStatus(year, "分站待公布或绑定已失效"), 19f))
                else {
                    addView(heading(if (config.event != null) "$year · ${gp.label}" else gp.label, if (small) 18f else 22f))
                    val visible = if (height > 0) ((height / resources.displayMetrics.density - 66) / 25).toInt().coerceIn(2, 7)
                        else (capacity - 1).coerceAtLeast(2)
                    weekend(gp, next?.takeIf { it.gp == gp }?.session, visible)
                }
            }
            F1CardType.DRIVERS, F1CardType.TEAMS -> renderBoard(year)
            F1CardType.RESULTS -> renderResults(year)
            F1CardType.DRIVER, F1CardType.TEAM -> followed(year)
            F1CardType.LINK -> Unit
        }
        if (calendar.stale(year) && type in setOf(F1CardType.OVERVIEW, F1CardType.WEEKEND, F1CardType.COUNTDOWN) && !flat) {
            addView(text("赛程缓存已过期", 11f, true, 1))
        }
        subscription.bind(years, queries)
        if (demand && interactions.enabled && type in setOf(F1CardType.COUNTDOWN, F1CardType.OVERVIEW, F1CardType.WEEKEND)) {
            postDelayed(tick, minOf(boundary ?: Long.MAX_VALUE, 60_000 - now.toEpochMilli() % 60_000).coerceAtLeast(250))
        }
    }

    private fun scheduleStatus(year: Int, other: String) = when {
        calendar.loading(year) -> "正在加载赛程"
        !repository.online && calendar.season(year) == null -> "离线 · 无赛程缓存"
        calendar.failed(year) && !calendar.unavailable(year) -> "赛程暂不可用"
        else -> other
    }

    private fun state(query: F1Query, waiting: Boolean = false, allowBoardFallback: Boolean = true): F1DataState {
        queries += query
        queries += repository.boardEvidence(query)
        val state = repository.state(query, waiting)
        if (!allowBoardFallback || state.availability != F1Availability.HIDDEN) return state
        val fallback = repository.fallbackBoard(query) ?: return state
        queries += fallback
        val safe = repository.state(fallback)
        return if (safe.rows.isEmpty()) state else safe.copy(safeHistory = true)
    }

    private fun weekend(gp: F1GrandPrix, next: F1Session?, count: Int) = with(ui) {
        val zone = prefs.time.displayZone(gp).zone
        val relevant = gp.orderedSessions(zone).filter { it.type in config.sessions }
        val picked = if (relevant.size <= count) relevant else {
            val soon = relevant.filter { it.start?.isAfter(now) != false } + relevant
            (listOfNotNull(next?.takeIf { it in relevant }, relevant.firstOrNull { it.type == F1SessionType.RACE }) + soon)
                .distinct().take(count).sortedBy { it.sortTime(zone) }
        }
        var date: java.time.LocalDate? = null
        picked.forEach { session ->
            val day = session.day(zone)
            val whenText = F1Weekend(gp, session).time(prefs.time)
            val time = if (day == date && session.start != null) whenText.substringAfter(' ') else whenText
            date = day
            val row = tableRow(listOf(session.type.shortLabel, time), listOf(.38f, .62f),
                highlighted = session == next || session.type == F1SessionType.RACE).apply { minimumHeight = dp(24) }
            addView(row)
        }
        if (picked.isEmpty()) addView(text("没有已发布的所选场次", 15f, true))
    }

    private fun renderBoard(year: Int) = with(ui) {
        val state = state(F1Query(type.board, year))
        destination = F1Destination(F1Section.STANDINGS, year, kind = type.board)
        addView(text(boardStatus(year, state, compact = true), 13f, true, 2))
        val rows = state.rows.sortedBy { it.data.f1Int("position") ?: Int.MAX_VALUE }
        val top = rows.firstOrNull()?.points()
        val priorRound = state.snapshot?.lastRound?.let { last ->
            calendar.season(year)?.rounds?.mapNotNull(F1GrandPrix::round)?.lastOrNull { it < last }
        }
        val detail = card.size.columnSpan >= 3 && card.size.rowSpan >= 3
        val previous = if (detail && priorRound != null) state(F1Query(type.board, year, priorRound), allowBoardFallback = false).rowsAtRound(priorRound).associateBy(F1Row::objectId) else emptyMap()
        rows.take(if (card.size.rowSpan >= 3) capacity.coerceAtMost(7) else 3).forEachIndexed { index, item ->
            val values = listOf(item.rankText(), item.name(small), item.points()?.toPlainString() ?: "—")
            val weights = listOf(.15f, .61f, .24f)
            val points = item.points()
            val guide = if (config.leaderGap) top else rows.getOrNull(index - 1)?.points()
            val gap = if (points != null && guide != null) (guide - points).toPlainString() else "—"
            val move = item.data.f1Int("position")?.let { previous[item.objectId()]?.data?.f1Int("position")?.minus(it)?.f1Delta() }
            val color = f1TeamColor(item.teamId() ?: item.data.f1Objects("Constructors").lastOrNull()?.f1Text("constructorId"), year, palette)
            addView(tableRow(if (detail) values + listOf("差 $gap", "${item.data.f1Text("wins") ?: "—"} 胜", move ?: "—") else values,
                if (detail) weights + listOf(.24f, .19f, .17f) else weights, highlighted = item.isFollowed(prefs)).apply {
                minimumHeight = dp(if (small) 24 else 27)
                (getChildAt(0) as android.widget.TextView).setTextColor(color)
            })
            if (detail && points != null && top != null && top.signum() > 0) {
                addView(bar(points.toFloat() / top.toFloat(), color), LayoutParams(-1, dp(2)))
            }
        }
    }

    private data class Recent(val gp: F1GrandPrix, val state: F1DataState, val kind: F1Kind)
    private fun latestResults(year: Int, kind: F1Kind?): Recent? {
        val candidates = (kind?.let(::listOf) ?: f1ResultKinds).flatMap { choice ->
            repository.recentRounds(year, choice, 2).mapNotNull { gp ->
                if (gp.season > year || gp.season < year - 1 || gp.season < year && year != calendar.currentYear) null
                else gp.query(choice)?.let { Triple(gp, choice, it) }
            }
        }.sortedByDescending { (gp, choice, _) ->
            val target = when (choice) {
                F1Kind.SPRINT -> F1SessionType.SPRINT
                F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
                else -> F1SessionType.RACE
            }
            gp.sessions.first { it.type == target }.sortTime(java.time.ZoneId.systemDefault())
        }
        val pending = candidates.map { (gp, choice, query) ->
            Recent(gp, state(query, gp.race.date >= now.atZone(java.time.ZoneId.systemDefault()).toLocalDate().minusDays(2)), choice)
        }
        return pending.firstOrNull { it.state.rows.isNotEmpty() || it.state.availability == F1Availability.HIDDEN } ?: pending.firstOrNull()
    }

    private fun renderResults(year: Int) = with(ui) {
        val result = latestResults(year, config.result)
        destination = F1Destination(F1Section.RESULTS, result?.gp?.season ?: year, result?.gp?.id, result?.kind ?: config.result)
        if (result == null) {
            addView(heading(scheduleStatus(year, "等待可查询的分站成绩"), 20f))
            return@with
        }
        val (gp, state, kind) = result
        addView(heading("${gp.label} · ${kind.resultLabel}", if (small) 18f else 21f))
        if (state.availability != F1Availability.READY) addView(text(status(state), 13f, true, 1))
        val rows = state.rows.sortedBy { it.data.f1Int("position") ?: Int.MAX_VALUE }
        val podium = rows.take(3)
        if (!small && podium.isNotEmpty()) {
            val strip = row()
            podium.forEachIndexed { index, item ->
                val block = column()
                block.addView(number("P${item.rankText()}", if (index == 0) 24f else 21f).apply { setTextColor(red) })
                block.addView(text(item.name(short = card.size.columnSpan == 3), 16f, lines = 1))
                block.addView(text(item.time() ?: item.teamName(), 12f, true, 1))
                within(strip, block)
            }
            addView(strip)
        } else podium.forEach { item ->
            addView(text("${item.rankText()}   ${item.name(true)}   ${item.time() ?: item.points() ?: "—"}", 15f, lines = 1))
        }
        if (card.size.rowSpan >= 3) {
            rows.firstOrNull { it.data.optJSONObject("FastestLap")?.f1Int("rank") == 1 }?.let {
                addView(text("最快圈 · ${it.name(true)}  ${it.fastest() ?: "—"}", 14f, true, 1))
            }
            rows.filter { it !in podium && it.isFollowed(prefs) }.take(2).forEach {
                addView(text("关注 · ${it.name(true)}  P${it.rankText()}  ${it.points() ?: "—"} 分", 14f, true, 1))
            }
        }
    }

    private fun followed(year: Int) = with(ui) {
        val id = config.objectId
        val driver = type == F1CardType.DRIVER
        val identityType = if (driver) F1Kind.DRIVERS else F1Kind.TEAMS
        destination = F1Destination(F1Section.PEOPLE, year, kind = identityType, objectId = id)
        if (id == null) {
            addView(heading("点按选择${identityType.resultLabel}", 20f))
            return@with
        }
        val board = state(F1Query(type.board, year))
        val person = board.rows.firstOrNull { it.objectId() == id }
        val profile = state(F1Query(identityType, year)).rows.firstOrNull {
            it.data.f1Text(if (driver) "driverId" else "constructorId") == id
        }?.data
        val label = person?.name(small) ?: profile?.let { if (driver) it.driverLabel(small) else it.f1Text("name") } ?: id
        addView(heading(label, if (small) 20f else 24f))
        if (person == null) {
            addView(text(if (board.rows.isNotEmpty()) "${boardStatus(year, board, compact = true)} · 无此绑定" else status(board), 14f, true, 2))
            addView(text("长按可重新选择", 12f, true, 1))
            return@with
        }
        addView(text(boardStatus(year, board, compact = true), 13f, true, 2))
        addView(number("P${person.rankText()}   ${person.points() ?: "—"}分", if (small) 25f else 33f))
        val highest = board.rows.firstOrNull { it.data.f1Int("position") == 1 }?.points()
        val gap = person.points()?.let { highest?.minus(it) }
        val team = if (driver) person.teamName() else ""
        addView(text(listOfNotNull(team.takeIf(String::isNotEmpty), person.data.f1Text("wins")?.let { "$it 胜" },
            gap?.let { "距榜首 $it 分" }).joinToString(" · "), 14f, true, 2))
        val filter = if (driver) F1Filter.DRIVER else F1Filter.TEAM
        val recent = repository.recentRounds(year, F1Kind.RESULTS, 1).firstOrNull { it.season == year }
        val latest = recent?.round?.let { state(F1Query(F1Kind.RESULTS, year, it, mapOf(filter to id))) }
        val record = latest?.rows.orEmpty().sortedBy { it.data.f1Int("position") }
        if (record.isNotEmpty()) addView(text(record.take(2).joinToString(" · ") {
            if (driver) listOfNotNull(it.data.f1Text("number")?.let { n -> "#$n" }, "R${it.round ?: "—"} 正赛 P${it.rankText()}").joinToString("  ")
            else "${it.name(true)} P${it.rankText()}"
        }, 14f, lines = 1))
        if (card.size.rowSpan >= 3 || card.size.columnSpan >= 4) {
            val history = state(F1Query(F1Kind.RESULTS, year, filters = mapOf(filter to id))).rows
            val byRound = history.groupBy(F1Row::round).entries.sortedByDescending { it.key }.take(3)
            if (byRound.isNotEmpty()) {
                val podiums = history.count { it.rankText().toIntOrNull() in 1..3 }
                addView(text("正赛样本 ${history.groupBy(F1Row::round).size} 站 · $podiums 次领奖台", 13f, true, 1))
                byRound.forEach { (round, records) ->
                    val label = records.sortedBy { it.data.f1Int("position") }.take(2).joinToString(" · ") {
                        if (driver) "P${it.rankText()}" else "${it.name(true)} P${it.rankText()}"
                    }
                    addView(text("R${round ?: "—"}  $label", 14f, lines = 1))
                }
            }
        }
    }
}
