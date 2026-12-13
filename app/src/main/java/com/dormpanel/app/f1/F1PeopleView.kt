package com.dormpanel.app.f1

import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject

internal fun F1CenterView.people(body: LinearLayout) = with(ui) {
    val kind = selection.kind?.takeIf { it == F1Kind.TEAMS } ?: F1Kind.DRIVERS
    val drivers = kind == F1Kind.DRIVERS
    val filter = if (drivers) F1Filter.DRIVER else F1Filter.TEAM
    val key = if (drivers) "driverId" else "constructorId"
    val favorites = if (drivers) prefs.drivers else prefs.teams
    fun name(value: JSONObject) = if (drivers) value.driverLabel() else value.f1Text("name") ?: "—"
    val state = data(F1Query(kind, year))
    val entries = state.rows.map(F1Row::data)
    val current = selection.objectId
    val controls = row()
    listOf(F1Kind.DRIVERS, F1Kind.TEAMS).forEach {
        controls.addView(button(it.resultLabel, it == kind) {
            go(F1Destination(F1Section.PEOPLE, year, kind = it), remember = false)
        })
    }
    controls.addView(button(if (directorySearch.isBlank()) "搜索" else "搜索 · $directorySearch") {
        val input = EditText(context).apply { setSingleLine(); setText(directorySearch); selectAll() }
        track(AlertDialog.Builder(context).setTitle("搜索 ${kind.resultLabel}").setView(input)
            .setPositiveButton("筛选") { _, _ -> directorySearch = input.text.toString().trim(); render() }
            .setNeutralButton("清除") { _, _ -> directorySearch = ""; render() }.setNegativeButton("取消", null).show())
    })
    controls.addView(button("仅关注", favoritesOnly) { favoritesOnly = !favoritesOnly; render() })
    body.addView(controls)
    val split = row().apply { gravity = Gravity.TOP; setPadding(0, dp(8), 0, 0) }
    val list = panel("$year · ${kind.resultLabel}")
    list.addView(text(status(state), 13f, true))
    val matched = entries.filter {
        (!favoritesOnly || it.f1Text(key) in favorites) &&
            listOfNotNull(name(it), it.f1Text("nationality"), it.f1Text("code"), it.f1Text(key)).any { field ->
                field.contains(directorySearch, ignoreCase = true)
            }
    }
    val pickedId = current ?: matched.firstOrNull()?.f1Text(key)
    matched.forEach { item ->
        val id = item.f1Text(key) ?: return@forEach
        list.addView(button((if (id in favorites) "★  " else "") + name(item), pickedId == id) {
            go(selection.copy(kind = kind, objectId = id), remember = false)
        }, LinearLayout.LayoutParams(-1, -2))
    }
    if (favoritesOnly) (favorites - entries.mapNotNull { it.f1Text(key) }.toSet()).forEach { id ->
        list.addView(button("$id · 本季无档案", id == pickedId) { go(selection.copy(objectId = id), remember = false) },
            LinearLayout.LayoutParams(-1, -2))
    }
    within(split, scroll(list), .35f)
    val profile = panel()
    val value = entries.firstOrNull { it.f1Text(key) == pickedId }
    val person = value ?: pickedId?.let { id -> data(F1Query(kind, filters = mapOf(filter to id))).rows.firstOrNull()?.data }
    if (pickedId == null) profile.addView(heading("选择车手或车队"))
    else {
        profile.addView(heading(person?.let(::name) ?: pickedId, 26f))
        profile.addView(text(listOfNotNull(person?.f1Text("nationality"), person?.f1Text("dateOfBirth"),
            person?.f1Text("code")).joinToString(" · "), 15f, true))
        profile.addView(button(if (pickedId in favorites) "取消关注" else "添加关注", pickedId in favorites) {
            val next = if (pickedId in favorites) favorites - pickedId else favorites + pickedId
            repository.update(if (drivers) prefs.copy(drivers = next) else prefs.copy(teams = next))
            render()
        })
        if (value == null) profile.addView(text("$year 赛季无参赛档案或资料尚未加载", 15f, true))
        profileData(profile, pickedId, drivers)
    }
    within(split, scroll(profile), .65f)
    body.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
}

private fun F1CenterView.profileData(profile: LinearLayout, id: String, driver: Boolean) = with(ui) {
    val filter = if (driver) F1Filter.DRIVER else F1Filter.TEAM
    val kind = if (driver) F1Kind.DRIVERS_TABLE else F1Kind.TEAMS_TABLE
    val state = data(F1Query(kind, year))
    val standing = state.rows.firstOrNull { it.objectId() == id }
    val results = data(F1Query(F1Kind.RESULTS, year, filters = mapOf(filter to id)))
    val qualifiers = if (results.rows.isNotEmpty()) data(F1Query(F1Kind.QUALIFYING, year, filters = mapOf(filter to id))) else null
    val races = results.rows.sortedByDescending(F1Row::round)
    val total = races.mapNotNull { it.round }.distinct().size
    profile.addView(heading("$year 赛季", 19f))
    profile.addView(text(if (standing == null) "积分榜 · ${status(state)}" else
        "P${standing.rankText()}   ${standing.points() ?: "—"} 分   ${standing.data.f1Text("wins") ?: "—"} 胜 · ${standing.teamName()}", 18f))
    if (standing != null) profile.addView(text(boardStatus(year, state), 13f, true, 2))
    if (driver && standing != null) {
        val top = state.rows.firstOrNull { it.data.f1Int("position") == 1 }?.points()
        standing.points()?.let { points -> top?.let { profile.addView(text("距榜首 ${it - points} 分", 14f, true)) } }
    }
    if (races.isEmpty()) profile.addView(text("正赛 · ${status(results)}", 15f, true))
    else {
        val associated = if (driver) races.mapNotNull { it.data.f1Text("number")?.let { n -> "#$n · ${it.teamName()}" } }
        else races.map(F1Row::name)
        profile.addView(text((if (driver) "分站车号及车队 · " else "赛季车手阵容 · ") +
            associated.distinct().joinToString(" / "), 15f))
        val podiums = races.count { (it.rankText().toIntOrNull() ?: Int.MAX_VALUE) in 1..3 }
        val retirements = races.count {
            it.data.f1Text("positionText") == "R" || it.data.f1Text("status") == "Retired"
        }
        val qualifying = qualifiers?.rows?.takeIf { it.isNotEmpty() }?.count { it.data.f1Int("position") == 1 }
        profile.addView(text("正赛样本 $total 站 / ${races.size} 条 · 领奖台 $podiums · 记录为退赛 $retirements" +
            (qualifying?.let { " · 排位第一 $it" } ?: ""), 14f, true))
        if (!driver) {
            val contributions = races.groupBy(F1Row::name).mapNotNull { (name, rows) ->
                val points = rows.mapNotNull(F1Row::points)
                if (points.isEmpty()) null else "$name ${points.reduce(java.math.BigDecimal::add)}"
            }
            profile.addView(text("车手正赛积分贡献 · ${contributions.joinToString(" / ")}", 14f, true))
        }
        val weights = listOf(.45f, 1.75f, 1.3f, .6f, .7f)
        profile.addView(tableRow(listOf("站", "分站", if (driver) "车队" else "车手", "名次", "正赛积分"), weights, header = true))
        races.forEach { item ->
            profile.addView(tableRow(listOf(item.round?.toString() ?: "—", item.race ?: "—",
                if (driver) item.teamName() else item.name(), item.rankText(), item.points()?.toPlainString() ?: "—"), weights) {
                val related = roundList.firstOrNull { it.round == item.round }
                related?.let { go(F1Destination(F1Section.RESULTS, year, it.id, F1Kind.RESULTS)) }
            })
        }
        val first = races.mapNotNull(F1Row::round).minOrNull()
        val last = races.mapNotNull(F1Row::round).maxOrNull()
        if (first != null && last != null) {
            val points = races.groupBy { it.driverId() }.entries.take(6).mapIndexed { i, (_, values) ->
                F1PlotSeries(values.first().name(true), values.mapNotNull { item ->
                    val round = item.round ?: return@mapNotNull null
                    item.rankText().toIntOrNull()?.let { F1PlotPoint(round, it.toDouble(), "P$it") }
                }.distinctBy(F1PlotPoint::x).sortedBy(F1PlotPoint::x), f1SeriesColor(i, palette))
            }
            val selected = text("完赛排名趋势 · 选择分站查看记录", 14f, true)
            profile.addView(selected)
            profile.addView(F1ChartView(context, palette, first..last, points, "分站轮次", { v -> "P${v.toInt()}" },
                ascendingDown = true) { round ->
                selected.text = "R$round · " + points.joinToString("    ") {
                    "${it.label} ${it.points.firstOrNull { point -> point.x == round }?.label ?: "—"}"
                }
            }, LinearLayout.LayoutParams(-1, dp(210)))
        }
        if (driver) {
            val lastTeam = races.firstOrNull()?.teamId()
            if (lastTeam != null) profile.addView(button("最近参赛车队 · 队友分站对比") {
                go(F1Destination(F1Section.PEOPLE, year, kind = F1Kind.TEAMS, objectId = lastTeam))
            })
        }
    }
    profile.addView(button("累计积分趋势") { go(F1Destination(F1Section.STANDINGS, year, kind = kind)) })
    profile.addView(button("生涯 / 历史赛绩") {
        historyMode = if (driver) 2 else 3
        historyComparison = listOf(id)
        go(F1Destination(F1Section.HISTORY, year))
    })
}
