package com.dormpanel.app.f1

import android.widget.LinearLayout

internal fun F1CenterView.standings(body: LinearLayout) = with(ui) {
    val kind = selection.kind?.takeIf { it in f1BoardKinds } ?: F1Kind.DRIVERS_TABLE
    val tools = row()
    f1BoardKinds.forEach {
        tools.addView(button(it.resultLabel, it == kind) { go(selection.copy(kind = it), remember = false) })
    }
    val rounds = roundList.filter { it.round != null }
    tools.addView(button(boardRound?.let { "R$it 后 ▾" } ?: "最新积分 ▾") {
        choose("积分榜时间点", listOf("最新发布") + rounds.map { "R${it.round} · ${it.label}" }) {
            boardRound = rounds.getOrNull(it - 1)?.round
            trend = null
            render()
        }
    })
    body.addView(tools)
    val state = data(F1Query(kind, year, boardRound))
    val actual = state.snapshot?.lastRound
    val rows = state.rows.sortedBy { it.data.f1Int("position") ?: Int.MAX_VALUE }
    body.addView(text(listOfNotNull(actual?.let { "R$it 后" }, status(state)).joinToString(" · "), 13f, true))
    if (state.availability == F1Availability.HIDDEN) {
        body.addView(text("榜单可能含未确认的计分场次，或缺少可核对的赛程范围。", 16f))
        body.addView(button("管理防剧透范围") { go(F1Destination(F1Section.SETTINGS, year)); spoilerReviewYear = year; render() })
    }
    if (rows.isEmpty()) return@with
    val priorRound = rounds.mapNotNull(F1GrandPrix::round).lastOrNull { actual != null && it < actual }
    val previous = priorRound?.let { data(F1Query(kind, year, it), allowBoardFallback = false).rows }.orEmpty()
        .associateBy(F1Row::objectId)
    val lastRace = actual?.let { data(F1Query(F1Kind.RESULTS, year, it)).rows }.orEmpty()
        .groupBy { if (kind == F1Kind.DRIVERS_TABLE) it.driverId() else it.teamId() }
    val compare = trend
    body.addView(button(if (compare == null) "比较累计积分趋势" else "修改比较对象 · ${compare.size}") {
        val choices = rows.mapNotNull { item -> item.objectId()?.let { it to item.name() } }
        multiSelect("比较 ${kind.resultLabel}", choices, compare ?: choices.take(3).map { it.first }.toSet()) {
            trend = it.takeIf { ids -> ids.isNotEmpty() }
            render()
        }
    })
    if (compare != null) {
        val trendRounds = rounds.filter { actual != null && checkNotNull(it.round) <= actual }.takeLast(30)
        val history = trendRounds.associate { gp -> checkNotNull(gp.round) to data(F1Query(kind, year, gp.round), allowBoardFallback = false).rows }
        val graph = compare.mapIndexed { index, id ->
            val label = rows.firstOrNull { it.objectId() == id }?.name(true) ?: id
            val points = history.mapNotNull { (round, values) -> values.firstOrNull { it.objectId() == id }?.points()
                ?.let { F1PlotPoint(round, it.toDouble(), it.toPlainString()) } }
            F1PlotSeries(label, points, f1SeriesColor(index, palette))
        }
        val readout = text("逐站累计积分 · ${history.count { it.value.isNotEmpty() }}/${history.size} 站有可显示快照", 14f, true)
        if (graph.any { it.points.isNotEmpty() }) {
            val bounds = history.keys.minOrNull()!!..history.keys.maxOrNull()!!
            body.addView(F1ChartView(context, palette, bounds, graph, "分站轮次", { value -> value.toInt().toString() }) { round ->
                readout.text = "R$round · " + graph.joinToString("    ") { line ->
                    "${line.label} ${line.points.firstOrNull { it.x == round }?.label ?: "—"}"
                }
            }, LinearLayout.LayoutParams(-1, dp(212)))
        }
        body.addView(readout)
    }
    val weights = listOf(.55f, 1.55f, 1.5f, .65f, .7f, .7f, .6f, .7f, .95f)
    body.addView(tableRow(listOf("排名", kind.resultLabel, "车队", "积分", "距榜首", "距上名", "胜场", "较上站", "本站正赛"),
        weights, header = true))
    val top = rows.firstOrNull()?.points()
    val list = column()
    rows.forEachIndexed { index, item ->
        val points = item.points()
        val prior = rows.getOrNull(index - 1)?.points()
        val rank = item.data.f1Int("position")
        val delta = rank?.let { previous[item.objectId()]?.data?.f1Int("position")?.minus(it)?.f1Delta() }
        val finish = lastRace[item.objectId()].orEmpty().take(3).joinToString(" / ") { it.rankText() }.ifEmpty { "—" }
        list.addView(tableRow(listOf(item.rankText(), item.name(), item.teamName(), points?.toPlainString() ?: "—",
            points?.let { top?.minus(it)?.toPlainString() } ?: "—",
            points?.let { prior?.minus(it)?.toPlainString() } ?: "—", item.data.f1Text("wins") ?: "—",
            delta ?: "—", finish), weights, highlighted = item.isFollowed(prefs)) {
            item.objectId()?.let { go(F1Destination(F1Section.PEOPLE, year,
                kind = if (kind == F1Kind.DRIVERS_TABLE) F1Kind.DRIVERS else F1Kind.TEAMS, objectId = it)) }
        })
    }
    body.addView(scroll(list), LinearLayout.LayoutParams(-1, 0, 1f))
}
