package com.dormpanel.app.f1

import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog

internal fun F1CenterView.history(body: LinearLayout) = with(ui) {
    val header = row()
    listOf("赛季与冠军", "赛道档案", "车手生涯", "车队历史").forEachIndexed { i, label ->
        header.addView(button(label, i == historyMode) {
            if (historyMode != i) historyComparison = emptyList()
            historyMode = i
            render()
        })
    }
    body.addView(header)
    val sections = row().apply { gravity = Gravity.TOP; setPadding(0, dp(8), 0, 0) }
    when (historyMode) {
        1 -> circuitHistory(sections)
        2, 3 -> careerHistory(sections, historyMode == 2)
        else -> seasonHistory(sections)
    }
    body.addView(sections, LinearLayout.LayoutParams(-1, 0, 1f))
}

private fun F1CenterView.seasonHistory(sections: LinearLayout) = with(ui) {
    val years = data(F1Query(F1Kind.SEASONS))
    val list = panel("历史赛季")
    list.addView(text(status(years), 13f, true))
    years.rows.mapNotNull { it.data.f1Int("season") }.distinct().sortedDescending().forEach { season ->
        list.addView(button(season.toString(), season == year) {
            go(selection.copy(year = season), remember = false)
        }, LinearLayout.LayoutParams(-1, -2))
    }
    within(sections, scroll(list), .28f)
    val detail = panel("$year 赛季")
    if (year >= calendar.currentYear) detail.addView(text("查看最新已发布的积分榜与赛绩。", 14f, true))
    f1BoardKinds.forEach { kind ->
        val query = F1Query(kind, year)
        val state = data(query)
        val top = state.rows.firstOrNull { it.data.f1Int("position") == 1 }
        val champion = repository.seasonChampion(query, state) { data(it, allowBoardFallback = false) }
        detail.addView(heading("${kind.resultLabel} · ${boardLeaderLabel(state, champion != null)}", 19f))
        if (top != null) detail.addView(text("${top.name()}   ${top.points()?.toPlainString() ?: "—"} 分", 24f))
        detail.addView(text(boardStatus(year, state), 14f, true, 2))
        detail.addView(button("完整${kind.resultLabel}积分榜") { go(F1Destination(F1Section.STANDINGS, year, kind = kind)) })
    }
    detail.addView(button("全年赛历与分站成绩") { go(F1Destination(F1Section.SCHEDULE, year)) })
    detail.addView(button("历史车手与车队目录") { go(F1Destination(F1Section.PEOPLE, year)) })
    within(sections, scroll(detail), .72f)
}

private fun F1CenterView.circuitHistory(sections: LinearLayout) = with(ui) {
    val circuits = data(F1Query(F1Kind.CIRCUITS))
    val list = panel("赛道目录")
    list.addView(text(status(circuits), 13f, true))
    val entries = circuits.rows.map { it.data }.sortedBy { it.f1Text("circuitName") }
    val chosen = historyCircuit ?: entries.firstOrNull()?.f1Text("circuitId")
    entries.forEach { circuit ->
        val id = circuit.f1Text("circuitId") ?: return@forEach
        list.addView(button(circuit.f1Text("circuitName") ?: id, chosen == id) {
            historyCircuit = id
            render()
        }, LinearLayout.LayoutParams(-1, -2))
    }
    within(sections, scroll(list), .36f)
    val circuit = entries.firstOrNull { it.f1Text("circuitId") == chosen }
    val detail = panel(circuit?.f1Text("circuitName") ?: "选择赛道")
    if (chosen != null && circuit != null) {
        val location = circuit.optJSONObject("Location")
        if (location != null) {
            detail.addView(text(listOfNotNull(location.f1Text("locality"), location.f1Text("country")).joinToString(" · "), 18f))
            val coordinates = listOfNotNull(location.f1Text("lat"), location.f1Text("long"))
            if (coordinates.size == 2) detail.addView(text(coordinates.joinToString(", "), 14f, true))
        }
        val filters = mapOf(F1Filter.CIRCUIT to chosen)
        val archive = data(F1Query(F1Kind.RACES, filters = filters))
        detail.addView(heading("$year 分站记录", 18f))
        f1ResultKinds.take(2).forEach { kind ->
            val state = data(F1Query(kind, year, filters = filters))
            val leaders = state.rows.filter { it.rankText() == "1" }
            val fastest = state.rows.filter { it.data.optJSONObject("FastestLap")?.f1Int("rank") == 1 }
            if (leaders.isEmpty()) detail.addView(text("${kind.resultLabel} · ${status(state)}", 14f, true))
            leaders.forEach { detail.addView(text("R${it.round} · ${if (kind == F1Kind.RESULTS) "分站冠军" else "排位第一"} · ${it.name()}", 15f)) }
            fastest.forEach { detail.addView(text("R${it.round} · 最快圈 · ${it.name()} ${it.fastest() ?: "—"}", 15f)) }
        }
        detail.addView(heading("历史举办记录", 18f))
        detail.addView(text(status(archive), 13f, true))
        val weights = listOf(.85f, .55f, 1.8f, 1.1f)
        detail.addView(tableRow(listOf("赛季", "站", "大奖赛", "日期"), weights, header = true))
        archive.rows.sortedWith(compareByDescending<F1Row> { it.season }.thenByDescending { it.round }).forEach { row ->
            detail.addView(tableRow(listOf(row.season?.toString() ?: "—", row.round?.toString() ?: "—",
                row.race ?: "—", row.data.f1Text("date") ?: "—"), weights) {
                row.season?.let { season ->
                    racePickerFromHistory(season, row)
                }
            })
        }

    }
    within(sections, scroll(detail), .64f)
}

private fun F1CenterView.racePickerFromHistory(season: Int, row: F1Row) {
    val gp = calendar.season(season)?.rounds?.firstOrNull { it.round == row.round }
    if (gp != null) go(F1Destination(F1Section.RESULTS, season, gp.id, F1Kind.RESULTS))
    else {
        val id = row.race?.let(::grandPrixId)
        go(F1Destination(F1Section.RESULTS, season, id, F1Kind.RESULTS))
    }
}

private fun F1CenterView.careerHistory(sections: LinearLayout, driver: Boolean) = with(ui) {
    val kind = if (driver) F1Kind.DRIVERS else F1Kind.TEAMS
    val filter = if (driver) F1Filter.DRIVER else F1Filter.TEAM
    val idKey = if (driver) "driverId" else "constructorId"
    val catalog = data(F1Query(kind))
    val labels = catalog.rows.mapNotNull { item ->
        item.data.f1Text(idKey)?.let { it to if (driver) item.data.driverLabel() else item.data.f1Text("name").orEmpty() }
    }.sortedBy { it.second }
    val panel = panel(if (driver) "历史车手对比" else "历史车队对比")
    panel.addView(button("搜索并选择比较对象") {
        val input = EditText(context).apply { setSingleLine() }
        track(AlertDialog.Builder(context).setTitle("搜索历史档案").setView(input).setPositiveButton("搜索") { _, _ ->
            val term = input.text.toString().trim()
            val matching = labels.filter { it.second.contains(term, true) || it.first.contains(term, true) }
            val options = matching.take(70)
            choose("选择比较对象", options.map { it.second }) {
                historyComparison = (historyComparison + options[it].first).distinct().takeLast(3)
                render()
            }
        }.setNegativeButton("取消", null).show())
    })
    panel.addView(text(status(catalog), 13f, true))
    if (prefs.spoilers) panel.addView(text("防剧透期间按已揭晓的正赛统计。可在设置中批量确认历史场次。", 14f, true))
    if (historyComparison.isEmpty()) {
        panel.addView(text("最多并列比较三个对象的上游正赛记录。", 16f))
    } else {
        val columns = row().apply { gravity = Gravity.TOP }
        historyComparison.forEach { id ->
            val part = column()
            part.addView(heading(labels.firstOrNull { it.first == id }?.second ?: id, 21f))
            part.addView(button("移除此比较对象") { historyComparison = historyComparison - id; render() })
            val result = careerData(F1Query(F1Kind.RESULTS, filters = mapOf(filter to id)))
            val finishStates = data(F1Query(F1Kind.STATUS, filters = mapOf(filter to id)))
            val rows = result.rows
            part.addView(text(if (result.availability == F1Availability.HIDDEN && rows.isNotEmpty())
                "部分记录受保护 · 以下为已揭晓样本" else status(result), 13f, true))
            if (rows.isNotEmpty()) {
                val events = rows.map { it.season to it.round }.distinct().size
                val wins = rows.count { it.rankText() == "1" }
                val podiums = rows.count { it.rankText().toIntOrNull() in 1..3 }
                part.addView(text("正赛 · $events 站 · $wins 胜 · $podiums 次领奖台", 16f))
                val statuses = finishStates.rows.take(4).mapNotNull {
                    val state = it.data.f1Text("status")
                    val count = it.data.f1Text("count")
                    if (state != null && count != null) "$state $count" else null
                }
                if (statuses.isNotEmpty()) part.addView(text(statuses.joinToString(" · "), 13f, true))
                rows.groupBy(F1Row::season).entries.sortedByDescending { it.key }.forEach { (season, records) ->
                    if (season != null) part.addView(button("$season · ${records.map(F1Row::round).distinct().size} 站") {
                        go(F1Destination(F1Section.PEOPLE, season, kind = kind, objectId = id))
                    }, LinearLayout.LayoutParams(-1, -2))
                }
            }
            within(columns, part)
        }
        panel.addView(columns, LinearLayout.LayoutParams(-1, -2))
    }
    within(sections, scroll(panel))
}

internal fun F1CenterView.settings(body: LinearLayout) = with(ui) {
    val frame = row().apply { gravity = Gravity.TOP }
    val left = panel("显示与更新")
    left.addView(button("时间 · ${prefs.time.label}") {
        choose("场次时间显示", F1TimeMode.entries.map { it.label }) {
            repository.update(prefs.copy(time = F1TimeMode.entries[it])); render()
        }
    }, LinearLayout.LayoutParams(-1, -2))
    left.addView(button("默认倒计时 · ${prefs.target.label}") {
        val options = F1Target.entries.filter { it != F1Target.FIXED }
        choose("默认倒计时", options.map { it.label }) { repository.update(prefs.copy(target = options[it])); render() }
    }, LinearLayout.LayoutParams(-1, -2))
    left.addView(button("刷新策略 · ${prefs.refresh.label}") {
        choose("刷新策略", F1RefreshMode.entries.map { it.label }) {
            repository.update(prefs.copy(refresh = F1RefreshMode.entries[it])); render()
        }
    }, LinearLayout.LayoutParams(-1, -2))
    left.addView(text("仅手动模式适用于 F1 中心和卡片。已启用的日历与提醒继续维护赛程。", 14f, true))
    left.addView(button("防剧透 · ${if (prefs.spoilers) "已开启" else "已关闭"}", prefs.spoilers) {
        choose("选择防剧透保护范围", listOf("从当前赛事开始 · 复核此前成绩", "保护全部未确认场次", "关闭防剧透")) {
            if (it == 0) configureSpoilerStart()
            else {
                repository.update(prefs.copy(spoilers = it == 1,
                    protectFrom = if (it == 1) null else prefs.protectFrom))
                render()
            }
        }
    }, LinearLayout.LayoutParams(-1, -2))
    if (prefs.spoilers) addSpoilerControls(left)
    if (prefs.revealed.isNotEmpty()) left.addView(button("重置已揭晓场次") {
        track(AlertDialog.Builder(context).setTitle("重新保护全部未确认场次？").setPositiveButton("重置") { _, _ ->
            repository.update(prefs.copy(revealed = emptySet(), protectFrom = null)); render()
        }.setNegativeButton("取消", null).show())
    })
    left.addView(button("关注车手与车队") { go(F1Destination(F1Section.PEOPLE, year)) })
    left.addView(button("收藏分站 · ${prefs.grandsPrix.size}") { go(F1Destination(F1Section.SCHEDULE, year)) })
    left.addView(button("日历叠加与筛选") { calendarDialogs.settings(calendar, deviceZone) })
    val reminders = calendar.settings.reminders
    left.addView(button("赛事提醒 · ${reminders.mode.label}") {
        choose("赛事提醒", F1ReminderMode.entries.map { it.label }) {
            calendar.update(calendar.settings.copy(reminders = reminders.copy(mode = F1ReminderMode.entries[it])))
            render()
        }
    })
    if (reminders.mode == F1ReminderMode.ENABLED) {
        left.addView(button("提醒场次 · ${reminders.types.size} 项") {
            multiSelect("选择提醒场次", F1SessionType.entries.map { it.name to it.label },
                reminders.types.map { it.name }.toSet(), F1SessionType.entries.size) { types ->
                calendar.update(calendar.settings.copy(reminders = reminders.copy(types = types.map(F1SessionType::valueOf).toSet())))
                render()
            }
        })
        left.addView(button("提前 ${reminders.lead} 分钟") {
            choose("提醒提前时间", F1ReminderOptions.leads.map { if (it == 0) "准时" else "$it 分钟" }) {
                calendar.update(calendar.settings.copy(reminders = reminders.copy(lead = F1ReminderOptions.leads[it])))
                render()
            }
        })
        left.addView(text("沿用日历分站筛选，只对有确定开始时间的场次设提醒。", 14f, true))
    }
    openReminders?.let { left.addView(button("打开提醒总设置", action = it)) }
    within(frame, scroll(left))
    val right = panel("数据与缓存")
    val status = repository.diagnostics
    leaseYear(calendar.currentYear)
    val schedule = calendar.season(calendar.currentYear)
    right.addView(text("赛程 · ${scheduleState(calendar.currentYear)}", 16f))
    right.addView(text("赛程最近成功 · ${schedule?.updatedAt?.atZone(deviceZone)?.toLocalDateTime() ?: "—"}", 14f, true))
    right.addView(text("其他数据 · Jolpica F1", 16f))
    right.addView(text("最近成功 · ${status.lastSuccess?.atZone(deviceZone)?.toLocalDateTime() ?: "—"}", 14f, true))
    right.addView(text("最近错误 · ${status.lastError ?: "—"}", 14f, true))
    right.addView(text("缓存 · ${status.cacheBytes?.let { "${it / 1024} KiB" } ?: "尚未统计"}", 14f, true))
    calendar.refreshStatus(calendar.currentYear)?.let { right.addView(text(it.label, 13f, true)) }
    right.addView(button("刷新当前赛程") {
        refreshFeedback = if (calendar.refresh(calendar.currentYear)) "已提交刷新" else "刷新目标已取消"
        render()
    })
    right.addView(button("刷新本赛季赛事数据") { refreshSettingsData() })
    if (showRefreshStatus) {
        val season = calendar.currentYear
        f1BoardKinds.forEach { kind ->
            right.addView(text("${kind.resultLabel}积分榜 · ${status(data(F1Query(kind, season)))}", 13f, true))
        }
        listOf(F1Kind.DRIVERS, F1Kind.TEAMS).forEach { kind ->
            right.addView(text("${kind.resultLabel}资料 · ${status(data(F1Query(kind, season)))}", 13f, true))
        }
        repository.recentRounds(season, F1Kind.RESULTS, 1).firstOrNull { it.season == season }
            ?.query(F1Kind.RESULTS)?.let { right.addView(text("最近正赛 · ${status(data(it, waiting = true))}", 13f, true)) }
    }
    if (repository.scoringLedgerCorrupt) {
        right.addView(heading("F1 计分记录损坏", 17f))
        right.addView(text("防剧透开启时，部分积分榜会保持隐藏。可清理赛事数据缓存，再重新加载。关注、揭晓及其他设置会保留。", 14f, true))
    }
    right.addView(button("清理赛事数据缓存") {
        track(AlertDialog.Builder(context).setTitle("清理 F1 成绩和资料缓存？")
            .setMessage("清理后，离线查询可能需要等待下次联网加载。保留日历缓存、布局、关注和提醒设置。")
            .setPositiveButton("清理") { _, _ -> repository.clearCache { render() } }
            .setNegativeButton("取消", null).show())
    })
    right.addView(link("Jolpica F1 数据与使用条款", "https://github.com/jolpica/jolpica-f1/blob/main/TERMS.md"))
    right.addView(link("CC BY-NC-SA 4.0", "https://creativecommons.org/licenses/by-nc-sa/4.0/"))
    right.addView(link("CalendarF1 赛程来源", "https://calendarf1.com"))
    within(frame, scroll(right))
    body.addView(frame, LinearLayout.LayoutParams(-1, -1))
}

private fun F1CenterView.configureSpoilerStart() {
    val currentYear = calendar.currentYear
    val schedule = calendar.season(currentYear)
    val projection = f1RaceProjection(schedule?.rounds.orEmpty(), now, F1Target.ANY, calendar.settings)
    val weekend = projection.weekend?.takeIf { schedule?.feed == F1Feed.JOLPICA && !it.provisional }
    if (weekend == null) {
        track(AlertDialog.Builder(context).setTitle("当前比赛周末尚无法确定")
            .setMessage("可先保护全部未确认场次。赛程更新并进入比赛周末后，可重新选择起点及复核此前成绩。")
            .setPositiveButton("保护全部未确认场次") { _, _ ->
                repository.update(prefs.copy(spoilers = true, protectFrom = null))
                render()
            }.setNegativeButton("返回", null).show())
        return
    }
    val start = weekend.weekendStart.atStartOfDay(deviceZone).toInstant()
    track(AlertDialog.Builder(context).setTitle("从 ${weekend.label} 开始保护")
        .setMessage("${weekend.weekendStart} 起的场次逐场保护。此前成绩仍需明确确认。接下来可检查本赛季已发布的场次，勾选已经观看的场次。")
        .setPositiveButton("保存并检查历史场次") { _, _ ->
            if (repository.update(prefs.copy(spoilers = true, protectFrom = start))) {
                spoilerReviewYear = currentYear
                render()
                requestRefresh()
                render()
            }
        }.setNegativeButton("取消", null).show())
}

private fun F1CenterView.addSpoilerControls(panel: LinearLayout) = with(ui) {
    val cutoff = prefs.protectFrom
    val scope = cutoff?.atZone(deviceZone)?.toLocalDate()?.let { "从 $it 开始保护" } ?: "保护全部未确认场次"
    panel.addView(text("$scope · 已揭晓 ${prefs.revealed.size} 场", 14f))
    if (cutoff != null) panel.addView(text("起点之前的成绩仍需确认。当前周末的场次逐场揭晓，未来场次在发布前受保护。", 13f, true))
    panel.addView(button("检查赛季或批量确认历史成绩 ▾") {
        val options = (1950..calendar.currentYear).reversed().toList()
        choose("选择要检查的历史场次", options.map(Int::toString)) {
            spoilerReviewYear = options[it]
            render()
        }
    })
    val year = spoilerReviewYear ?: return@with
    leaseYear(year)
    val statuses = f1ResultKinds.filter { year >= it.earliest }.map { kind ->
        kind to data(F1Query(kind, year))
    }
    val eligible = repository.publishedSessions(year, cutoff).filter { (gp, kind) ->
        gp.publicationKey(kind) !in prefs.revealed
    }
    val published = repository.publishedSessions(year).filter { (gp, kind) ->
        gp.publicationKey(kind) !in prefs.revealed
    }
    panel.addView(text("$year · ${published.size} 场已发布待揭晓 · ${eligible.size} 场可批量确认", 14f))
    statuses.forEach { (kind, state) ->
        if (state.rows.isEmpty() && state.availability != F1Availability.HIDDEN) {
            panel.addView(text("${kind.resultLabel} · ${status(state)}", 12f, true))
        }
    }
    if (published.isNotEmpty()) panel.addView(button("查看尚未揭晓的场次") {
        choose("尚未揭晓 · $year", published.map { (gp, kind) -> "${gp.label} · ${kind.resultLabel}" }) {
            val (gp, kind) = published[it]
            go(F1Destination(F1Section.RESULTS, year, gp.id, kind))
        }
    })
    if (eligible.isNotEmpty()) panel.addView(button("批量确认已观看 · ${eligible.size} 场") {
        val options = eligible.map { (gp, kind) -> gp.publicationKey(kind) to "${gp.label} · ${kind.resultLabel}" }
        multiSelect("勾选已观看的场次 · $year", options, emptySet(), options.size) { selected ->
            if (!repository.revealPublished(year, selected, cutoff)) refreshFeedback = "未记录揭晓，请核对成绩发布状态"
            render()
        }
    })
    panel.addView(button("刷新待确认场次") { requestRefresh(); render() })
}
