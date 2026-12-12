package com.dormpanel.app.f1

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.time.format.DateTimeFormatter

internal fun F1CenterView.overview(body: LinearLayout) = with(ui) {
    val current = year == calendar.currentYear
    if (current) {
        leaseYear(year - 1)
        leaseYear(year + 1)
    }
    val upcoming = roundList + (if (current) calendar.season(year + 1)?.rounds.orEmpty() else emptyList())
    val target = prefs.target.takeUnless { it == F1Target.FIXED } ?: F1Target.ANY
    val projection = f1RaceProjection(upcoming, now, target, calendar.settings)
    val next = projection.next
    val latestRace = repository.recentRounds(year, F1Kind.RESULTS, 2)
    val ongoingWeekend = projection.weekend
    val currentOrNext = projection.featured ?: preferredRound()
    val progressCount = roundList.count { it.race.day(deviceZone) < today }
    val past = !current || roundList.isNotEmpty() && progressCount == roundList.size
    val overview = column()
    val top = row().apply { gravity = Gravity.TOP }
    val hero = panel(if (ongoingWeekend != null) "比赛周末" else if (next != null) "下一站" else "赛季安排")
    hero.addView(heading(currentOrNext?.label ?: "赛程待公布", 27f))
    if (currentOrNext != null) {
        hero.addView(text(listOfNotNull(currentOrNext.round?.let { "R$it" }, currentOrNext.circuit,
            currentOrNext.location).joinToString(" · "), 14f, true, 2))
        hero.addView(text("${currentOrNext.weekendStart} 至 ${currentOrNext.race.date}", 14f, true))
        hero.setOnClickListener { go(F1Destination(F1Section.SCHEDULE, currentOrNext.season, currentOrNext.id)) }
    }
    val nextHere = next?.takeIf { it.gp == currentOrNext }
    val planned = projection.planned
    if (nextHere != null) {
        hero.addView(number(f1Countdown(nextHere.session.start, now), 38f).apply { setTextColor(red) })
        hero.addView(text("${nextHere.session.type.shortLabel} · ${nextHere.time(prefs.time)}", 16f))
    } else if (planned != null) {
        val kind = f1ResultKinds.single { it.resultSession == planned.session.type }
        val state = planned.gp.query(kind)?.let { data(it, waiting = true) }
        hero.addView(heading("${planned.session.type.shortLabel} · ${f1PlannedResult(state)}", 22f))
        hero.addView(text(planned.time(prefs.time), 16f))
    } else {
        hero.addView(heading(if (current && past) "下一赛季赛程待公布" else scheduleState(year), 19f))
    }
    if (next != null && nextHere == null) {
        hero.addView(button("下一目标 · ${next.gp.label} · ${next.session.type.shortLabel} · ${f1Countdown(next.session.start, now)}") {
            go(F1Destination(F1Section.SCHEDULE, next.gp.season, next.gp.id))
        })
    }
    if (roundList.isNotEmpty()) {
        hero.addView(text("$year 赛季 · $progressCount / ${roundList.size} 站已过计划日期", 13f, true))
        hero.addView(bar(progressCount.toFloat() / roundList.size), LinearLayout.LayoutParams(-1, dp(4)))
    }
    within(top, hero, 1.12f)
    val weekend = panel("场次时间表")
    if (currentOrNext == null) weekend.addView(text(scheduleState(year), 15f, true))
    else {
        addWeekend(weekend, currentOrNext, next?.takeIf { it.gp == currentOrNext }?.session)
        weekend.setOnClickListener { go(F1Destination(F1Section.SCHEDULE, currentOrNext.season, currentOrNext.id)) }
    }
    within(top, weekend)
    overview.addView(top, LinearLayout.LayoutParams(-1, -2))
    val lower = row().apply { gravity = Gravity.TOP }
    val previousSeason = year - 1
    f1BoardKinds.forEach { kind ->
        val currentData = data(F1Query(kind, year))
        val boardYear = if (current && currentData.rows.isEmpty() && currentData.availability in
            setOf(F1Availability.EMPTY, F1Availability.WAITING) && roundList.none { it.race.day(deviceZone) < today }) previousSeason else year
        val state = if (boardYear == year) currentData else data(F1Query(kind, boardYear))
        val panel = panel("$boardYear ${kind.resultLabel}积分榜")
        if (past && state.lastRoundMatches(calendar.season(boardYear)) && state.rows.isNotEmpty()) {
            panel.addView(text("冠军 · ${state.rows.firstOrNull { it.data.f1Int("position") == 1 }?.name() ?: "—"}", 15f))
        }
        panel.addView(text(boardStatus(boardYear, state), 13f, true, 2))
        summaryRows(panel, state, 5, showStatus = false)
        panel.setOnClickListener { go(F1Destination(F1Section.STANDINGS, boardYear, kind = kind)) }
        within(lower, panel)
    }
    val result = panel("最近成绩")
    val chosen = latestRace.mapNotNull { gp -> gp.query(F1Kind.RESULTS)?.let {
        gp to data(it, waiting = gp.race.day(deviceZone) >= today.minusDays(2))
    } }
    val preferred = chosen.firstOrNull { (_, state) -> state.rows.isNotEmpty() || state.availability == F1Availability.HIDDEN }
        ?: chosen.firstOrNull()
    if (preferred != null) {
        val (gp, state) = preferred
        result.addView(text(gp.label, 14f, true, 1))
        val pending = chosen.firstOrNull()?.takeIf { it.first != gp && it.second.rows.isEmpty() }
        if (pending != null) result.addView(text("${pending.first.label} · ${pending.second.availability.label}", 12f, true, 1))
        summaryRows(result, state, 3)
        result.setOnClickListener { go(F1Destination(F1Section.RESULTS, gp.season, gp.id, F1Kind.RESULTS)) }
    } else result.addView(text("暂无已关联分站的成绩", 15f, true))
    within(lower, result)
    overview.addView(lower, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    if (prefs.drivers.isNotEmpty() || prefs.teams.isNotEmpty()) {
        val favorites = panel("关注")
        val boards = row()
        f1BoardKinds.forEach { kind ->
            val ids = if (kind == F1Kind.DRIVERS_TABLE) prefs.drivers else prefs.teams
            if (ids.isEmpty()) return@forEach
            val state = data(F1Query(kind, year))
            val section = column()
            section.addView(text("${kind.resultLabel} · ${boardStatus(year, state)}", 13f, true, 2))
            section.addView(text(state.rows.filter { it.isFollowed(prefs) }.take(3).joinToString("    ") {
                "${it.name(true)} · P${it.rankText()} · ${it.points() ?: "—"} 分"
            }.ifEmpty { "暂无可展示的关注对象积分" }, 15f))
            within(boards, section)
        }
        favorites.addView(boards)
        favorites.setOnClickListener { go(F1Destination(F1Section.PEOPLE, year)) }
        overview.addView(favorites, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
    val coming = upcoming.filter { gp -> gp != currentOrNext && gp.race.day(deviceZone) >= today }.take(3)
    if (coming.isNotEmpty()) {
        val nextRounds = row()
        coming.forEach { gp ->
            val block = panel(gp.label)
            block.addView(text(listOfNotNull(gp.round?.let { "R$it" }, gp.race.date.toString(), gp.location)
                .joinToString(" · "), 14f, true, 1))
            block.setOnClickListener { go(F1Destination(F1Section.SCHEDULE, gp.season, gp.id)) }
            within(nextRounds, block)
        }
        overview.addView(nextRounds, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
    body.addView(scroll(overview), LinearLayout.LayoutParams(-1, -1))
}

internal fun F1DataState.lastRoundMatches(season: F1Season?) =
    !safeHistory && scoring?.confirmation != F1ScoringConfirmation.UNCONFIRMED &&
        snapshot?.lastRound != null && season?.boardScope(snapshot.lastRound) != null &&
        snapshot.lastRound == season.rounds.mapNotNull(F1GrandPrix::round).maxOrNull()

internal fun F1CenterView.summaryRows(panel: LinearLayout, state: F1DataState, count: Int, showStatus: Boolean = true) = with(ui) {
    if (showStatus && state.availability != F1Availability.READY) panel.addView(text(status(state), 13f, true, 2))
    state.rows.sortedBy { it.data.f1Int("position") ?: Int.MAX_VALUE }.take(count).forEach {
        val row = tableRow(listOf(it.rankText(), it.name(), it.points()?.toPlainString() ?: it.time().orEmpty()),
            listOf(.17f, .58f, .25f), highlighted = it.isFollowed(prefs))
        panel.addView(row)
    }
}

internal fun F1CenterView.addWeekend(panel: LinearLayout, gp: F1GrandPrix, next: F1Session? = null) = with(ui) {
    val display = prefs.time.displayZone(gp)
    panel.addView(text(display.label, 12f, true))
    val date = DateTimeFormatter.ofPattern("MM月dd日")
    val time = DateTimeFormatter.ofPattern("HH:mm")
    gp.orderedSessions(display.zone).groupBy { it.day(display.zone) }.forEach { (day, sessions) ->
        val row = row()
        row.addView(text(day.format(date), 13f, true, 1), LinearLayout.LayoutParams(dp(65), -2))
        val items = column()
        sessions.forEach { session ->
            val local = session.start?.atZone(display.zone)?.format(time) ?: "时间待定"
            items.addView(tableRow(listOf(session.type.shortLabel, local), listOf(.62f, .38f),
                highlighted = session == next || session.type == F1SessionType.RACE).apply { minimumHeight = dp(28) })
        }
        row.addView(items, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(row)
    }
    if (gp.provisional) panel.addView(text("日期暂定", 13f, true))
}

internal fun F1CenterView.schedule(body: LinearLayout) = with(ui) {
    val filterBar = row()
    listOf("全部", "有正赛成绩", "未到计划日期").forEachIndexed { index, label ->
        filterBar.addView(button(label, scheduleFilter == index) { scheduleFilter = index; render() })
    }
    filterBar.addView(button("冲刺周末", scheduleSprintOnly) { scheduleSprintOnly = !scheduleSprintOnly; render() })
    body.addView(filterBar)
    val state = if (scheduleFilter == 1) data(F1Query(F1Kind.RESULTS, year)) else null
    val complete = state?.rows?.mapNotNull { it.round }?.toSet().orEmpty()
    val rounds = roundList.filter {
        (!scheduleSprintOnly || it.hasSprint()) && when (scheduleFilter) {
            1 -> it.round in complete
            2 -> it.race.day(deviceZone) >= today && it.race.start?.isBefore(now) != true
            else -> true
        }
    }
    val picked = preferredRound()?.takeIf { it in rounds } ?: rounds.firstOrNull().takeIf { selection.event == null }
    val frame = row().apply { gravity = Gravity.TOP; setPadding(0, dp(8), 0, 0) }
    val list = panel("$year 分站 · ${rounds.size} 站")
    list.addView(text(state?.let(::status) ?: scheduleState(year), 13f, true))
    rounds.forEach { gp ->
        val round = listOfNotNull(gp.round?.let { "R$it" }, gp.label).joinToString("  ")
        list.addView(button("$round\n${gp.race.date}${if (gp.hasSprint()) " · 冲刺" else ""}", picked == gp) {
            go(F1Destination(F1Section.SCHEDULE, year, gp.id), remember = false)
        }, LinearLayout.LayoutParams(-1, -2))
    }
    if (scheduleFilter == 0) calendar.season(year)?.cancelled.orEmpty().forEach {
        list.addView(text("${it.replace('-', ' ')} · 已取消", 14f, true))
    }
    within(frame, scroll(list), .38f)
    val detail = panel()
    if (picked == null) detail.addView(heading(if (selection.event != null) "分站不可用或已取消" else "无符合条件的分站"))
    else {
        detail.addView(heading(picked.label, 26f))
        detail.addView(text("${picked.circuit} · ${picked.location}", 17f))
        detail.addView(text("$year 赛季 · ${picked.round?.let { "第 $it 站" } ?: "轮次待发布"} · ${picked.race.date}", 14f, true))
        addWeekend(detail, picked)
        val actions = row()
        val favorite = F1EventKey(picked).substringAfter('/') in prefs.grandsPrix
        actions.addView(button(if (favorite) "取消收藏" else "收藏分站", favorite) {
            val ids = prefs.grandsPrix
            val next = if (favorite) ids - picked.id else ids + picked.id
            repository.update(prefs.copy(grandsPrix = next))
            render()
        })
        picked.query(F1Kind.RESULTS)?.let {
            actions.addView(button("查看成绩") { go(F1Destination(F1Section.RESULTS, year, picked.id, it.kind)) })
        }
        actions.addView(button("日历设置") { calendarDialogs.settings(calendar, deviceZone) })
        detail.addView(actions)
        openReminders?.let { detail.addView(button("赛事提醒设置", action = it)) }
    }
    within(frame, scroll(detail), .62f)
    body.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
}
