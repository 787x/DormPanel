package com.dormpanel.app.f1

import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog

internal fun F1CenterView.results(body: LinearLayout) = with(ui) {
    val gp = preferredRound()
    val header = row()
    header.addView(button(gp?.label?.plus(" ▾") ?: "选择分站") { racePicker("选择分站") {
        go(selection.copy(event = it.id), remember = false)
    } })
    header.addView(text(gp?.let { "  ${it.race.date} · ${it.circuit}" } ?: "  ${scheduleState(year)}", 14f, true))
    body.addView(header)
    if (gp == null) return@with
    val modes = f1ResultKinds.filter { it != F1Kind.SPRINT || gp.hasSprint() || gp.formatNeedsEvidence() || year in 2021..2023 } +
        listOf(F1Kind.LAPS, F1Kind.PIT).filter { year >= it.earliest }
    val kind = selection.kind?.takeIf { it in modes } ?: F1Kind.RESULTS
    val tabs = row()
    modes.forEach {
        tabs.addView(button(it.resultLabel, kind == it && !lapsMode) {
            go(selection.copy(kind = it), remember = false)
            lapsMode = false
            render()
        })
        if (it == F1Kind.LAPS) tabs.addView(button("圈速分析", kind == it && lapsMode) {
            go(selection.copy(kind = it), remember = false)
            lapsMode = true
            render()
        })
    }
    body.addView(tabs, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5); bottomMargin = dp(7) })
    val query = gp.query(kind)
    if (query == null) {
        body.addView(text("该赛程尚无 Jolpica 分站身份，成绩与分析暂不可查询。", 17f, true))
        return@with
    }
    val sessionType = when (kind) {
        F1Kind.QUALIFYING -> F1SessionType.QUALIFYING
        F1Kind.SPRINT -> F1SessionType.SPRINT
        else -> F1SessionType.RACE
    }
    val session = gp.sessions.firstOrNull { it.type == sessionType }
    val state = data(query, waiting = session?.day(deviceZone)?.let { it >= today.minusDays(2) } == true)
    body.addView(text(status(state), 13f, true))
    val resultKind = kind.publicationKind ?: kind
    val resultState = if (prefs.spoilers && resultKind != kind) {
        gp.query(resultKind)?.let { data(it, waiting = true) }
    } else state
    if (state.availability == F1Availability.HIDDEN || resultState?.availability == F1Availability.HIDDEN) {
        if (resultState?.canReveal == true) body.addView(revealButton(gp, resultKind))
        else body.addView(text("需取得已发布的${resultKind.resultLabel}成绩才能揭晓", 15f, true))
        return@with
    }
    if (state.rows.isEmpty()) {
        if (state.availability == F1Availability.EMPTY && year < calendar.currentYear) {
            body.addView(text("该分站暂无所选数据的历史记录。", 16f, true))
        }
        return@with
    }
    if (kind in f1ResultKinds) resultTable(body, state.rows, kind) else analysis(body, gp, state.rows, kind)
}

private fun F1CenterView.resultTable(body: LinearLayout, rows: List<F1Row>, kind: F1Kind) = with(ui) {
    val qualifying = kind == F1Kind.QUALIFYING
    val options = if (qualifying) listOf("成绩排名", "关注优先") else listOf("成绩排名", "实际发车位", "本场积分", "关注优先")
    val sort = resultOrder.coerceIn(options.indices)
    val toolbar = row()
    toolbar.addView(button("排序 · ${options[sort]}") { choose("结果排序", options) { resultOrder = it; render() } })
    toolbar.addView(text(if (qualifying) "  排位赛排名与正赛实际发车位分别记录" else "  发车位 0 依上游记录显示", 13f, true))
    body.addView(toolbar)
    val columns = if (qualifying) listOf("排名", "车手", "车队", "Q1", "Q2", "Q3", "末节差距")
        else listOf("排名", "车手", "车队", "发车", "变化", "圈数", "用时 / 差距", "积分", "最快圈", "状态")
    val weights = if (qualifying) listOf(.55f, 1.55f, 1.3f, .9f, .9f, .9f, 1.1f)
        else listOf(.55f, 1.45f, 1.15f, .5f, .5f, .5f, 1.05f, .55f, .85f, 1.15f)
    body.addView(tableRow(columns, weights, header = true))
    val list = column()
    val phases = listOf("Q1", "Q2", "Q3")
    val peaks = if (qualifying) phases.associateWith { phase ->
        rows.mapNotNull { f1Millis(it.data.f1Text(phase)) }.minOrNull()
    } else emptyMap()
    val ranked = rows.sortedBy { it.data.f1Int("position") ?: Int.MAX_VALUE }
    val sorted = when (options[sort]) {
        "关注优先" -> ranked.sortedByDescending { it.isFollowed(prefs) }
        "实际发车位" -> ranked.sortedBy { it.data.f1Int("grid")?.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
        "本场积分" -> ranked.sortedByDescending { it.points() }
        else -> ranked
    }
    sorted.forEach { item ->
        val name = item.name()
        val number = item.data.f1Text("number")
        val identity = listOfNotNull(number?.let { "#$it" }, name).joinToString(" ")
        val row = listOf(item.rankText(), identity, item.teamName()) + if (qualifying) {
            phases.map { phase ->
                val value = item.data.f1Text(phase) ?: return@map "—"
                val gap = f1Millis(value)?.let { lap -> peaks[phase]?.let(lap::minus) }
                if (gap == null) value else "$value\n+${gap.f1Seconds()}"
            } + f1QualifyingGap(item, rows)
        } else {
            listOf(item.data.f1Text("grid") ?: "—", item.movement()?.f1Delta() ?: "—",
                item.data.f1Text("laps") ?: "—", item.time() ?: "—", item.points()?.toPlainString() ?: "—",
                item.fastest() ?: "—", item.data.f1Text("status") ?: "—")
        }
        list.addView(tableRow(row, weights, highlighted = item.isFollowed(prefs)) {
            item.driverId()?.let { go(F1Destination(F1Section.PEOPLE, year, kind = F1Kind.DRIVERS, objectId = it)) }
        })
    }
    body.addView(scroll(list), LinearLayout.LayoutParams(-1, 0, 1f))
}

internal fun F1CenterView.multiSelect(title: String, choices: List<Pair<String, String>>, selected: Set<String>,
                                     max: Int = 8, onSelect: (Set<String>) -> Unit) {
    if (choices.isEmpty()) return
    val draft = selected.intersect(choices.map { it.first }.toSet()).toMutableSet()
    val dialog = AlertDialog.Builder(context).setTitle("$title（最多 $max 项）")
        .setMultiChoiceItems(choices.map { it.second }.toTypedArray(),
            choices.map { it.first in draft }.toBooleanArray()) { source, index, checked ->
            val id = choices[index].first
            if (!checked) draft -= id
            else if (draft.size < max) draft += id
            else (source as AlertDialog).listView.setItemChecked(index, false)
        }.setPositiveButton("应用") { _, _ -> onSelect(draft) }.setNegativeButton("取消", null).show()
    track(dialog)
}

private fun F1CenterView.analysis(body: LinearLayout, gp: F1GrandPrix, rows: List<F1Row>, kind: F1Kind) = with(ui) {
    val result = gp.query(F1Kind.RESULTS)?.let { data(it).rows }.orEmpty()
    val identities = result.associateBy { it.driverId() }
    val grouped = rows.mapNotNull { it.driverId()?.let { id -> id to it } }.groupBy({ it.first }, { it.second })
    val available = (result.mapNotNull { it.driverId() } + grouped.keys).distinct().filter { it in grouped }
    val preferred = available.filter { it in prefs.drivers }
    val selected = chartDrivers ?: (preferred + available).distinct().take(if (kind == F1Kind.PIT) 6 else 4).toSet()
    fun label(id: String) = identities[id]?.name(true) ?: id
    val highest = rows.maxOfOrNull { it.lap ?: it.data.f1Int("lap") ?: 1 } ?: 1
    val range = chartRange?.let { it.first.coerceIn(1, highest)..it.last.coerceIn(1, highest) } ?: (1..highest)
    val pit = kind == F1Kind.PIT
    val laps = kind == F1Kind.LAPS && lapsMode
    val pitData = if (laps) gp.query(F1Kind.PIT)?.let { data(it) } else null
    val pitLaps = pitData?.rows.orEmpty().groupBy { it.driverId() }.mapValues { (_, stops) ->
        stops.mapNotNull { it.data.f1Int("lap") }.toSet()
    }
    val options = row()
    options.addView(button("比较车手 ▾") {
        multiSelect("比较车手", available.map { it to label(it) }, selected) { chartDrivers = it; render() }
    })
    options.addView(button("圈数 ${range.first}–${range.last} ▾") {
        choose("起始圈", (1..highest).map { "第 $it 圈" }) { start ->
            val endings = (start + 1..highest).toList()
            choose("结束圈", endings.map { "第 $it 圈" }) { end -> chartRange = start + 1..endings[end]; render() }
        }
    })
    if (laps && pitLaps.isNotEmpty()) options.addView(button("过滤进出站相关圈", removePitLaps) {
        removePitLaps = !removePitLaps
        render()
    })
    body.addView(options)
    val explanation = when {
        pit -> "按圈排列的进站记录 · 时长为上游报告的进站持续时间"
        laps -> "圆环标出进站记录所在圈及下一圈 · 统计仅采用已记录的单圈"
        else -> "逐圈记录的排名 · 无记录的圈数保留空档"
    }
    body.addView(text(explanation, 13f, true))
    if (laps && pitLaps.isEmpty()) pitData?.let { body.addView(text("进站标记 · ${status(it)}", 12f, true)) }
    val compared = available.filter { it in selected }
    val series = compared.mapIndexed { index, id ->
        val points = grouped[id].orEmpty().mapNotNull { item ->
            val lap = item.lap ?: item.data.f1Int("lap") ?: return@mapNotNull null
            val stops = pitLaps[id].orEmpty()
            val marked = lap in stops || lap - 1 in stops
            if (laps && removePitLaps && marked) return@mapNotNull null
            val value = when {
                pit -> index.toDouble()
                laps -> f1Millis(item.data.f1Text("time"))?.toDouble()
                else -> item.data.f1Int("position")?.toDouble()
            } ?: return@mapNotNull null
            val event = when {
                pit -> "#${item.data.f1Text("stop") ?: "—"}  ${item.data.f1Text("duration") ?: "时长缺失"}"
                laps -> item.data.f1Text("time").orEmpty() + if (marked) " · 进出站相关" else ""
                else -> "P${value.toInt()}"
            }
            F1PlotPoint(lap, value, event, laps && marked)
        }
        F1PlotSeries(label(id), points.sortedBy { it.x }, f1SeriesColor(index, palette))
    }
    if (series.isEmpty()) {
        body.addView(text("选择车手以查看分析", 16f))
        return@with
    }
    val selectionValue = text("点击或拖动图表查看指定圈记录", 14f, true, 3)
    val axisValue: (Double) -> String = if (laps) { v -> String.format(java.util.Locale.ROOT, "%.1fs", v / 1000) }
        else { v -> "P${v.toInt()}" }
    body.addView(F1ChartView(context, palette, range, series, "圈数", axisValue,
        ascendingDown = !laps, timeline = pit) { lap ->
        val matching = series.flatMap { line -> line.points.filter { it.x == lap }.map { line.label to it } }
        val fastest = if (laps) matching.minOfOrNull { it.second.value } else null
        selectionValue.text = "第 $lap 圈 · " + matching.joinToString("    ") { (label, point) ->
            "$label ${point.label}" + if (fastest != null) " (+${(point.value - fastest).toLong().f1Seconds()})" else ""
        }.ifEmpty { "所选车手在本圈无记录" }
    }, LinearLayout.LayoutParams(-1, 0, 1f))
    body.addView(selectionValue)
    val summaries = column()
    val weights = if (pit) listOf(1.3f, .7f, 1.5f, 2.5f) else listOf(1.3f, .6f, 1f, 1f, 1f)
    if (pit || laps) summaries.addView(tableRow(if (pit) listOf("车手", "进站", "时长合计", "逐次耗时")
        else listOf("车手", "样本", "最快", "平均", "中位数"), weights, header = true))
    series.forEachIndexed { index, line ->
        val sample = line.points.filter { it.x in range }
        val values = when {
            pit -> {
                val stops = grouped[compared[index]].orEmpty().filter { it.data.f1Int("lap") in range }
                val durations = stops.mapNotNull { f1Millis(it.data.f1Text("duration")) }
                listOf(line.label, sample.size.toString(), if (durations.isEmpty()) "—" else
                    "${durations.sum().f1Seconds()} (${durations.size}/${stops.size})",
                    sample.joinToString(" · ") { "L${it.x} ${it.label}" })
            }
            laps -> {
                val times = sample.map { it.value }.sorted()
                val mid = times.takeIf { it.isNotEmpty() }?.let { (it[it.lastIndex / 2] + it[it.size / 2]) / 2 }
                listOf(line.label, sample.size.toString(), times.firstOrNull()?.toLong()?.f1Seconds() ?: "—",
                    times.average().takeIf(Double::isFinite)?.toLong()?.f1Seconds() ?: "—", mid?.toLong()?.f1Seconds() ?: "—")
            }
            else -> emptyList()
        }
        if (values.isNotEmpty()) summaries.addView(tableRow(values, weights).apply { getChildAt(0).let {
            (it as android.widget.TextView).setTextColor(line.color)
        } })
    }
    if (laps || pit) body.addView(scroll(summaries), LinearLayout.LayoutParams(-1, dp(if (series.size > 4) 148 else 112)))
    else {
        val legend = row()
        series.forEach { line ->
            legend.addView(text("● ${line.label}    ", 15f, lines = 1).apply { setTextColor(line.color) })
        }
        body.addView(legend)
    }
}
