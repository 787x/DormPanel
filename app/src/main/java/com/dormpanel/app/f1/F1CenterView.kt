package com.dormpanel.app.f1

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.AppearanceAware
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.navigation.SwipeDirection
import com.dormpanel.app.schedule.F1CalendarDialogs
import com.dormpanel.app.ui.PageInteraction
import com.dormpanel.app.ui.PageReturnHeader
import java.time.LocalDate
import java.time.ZoneId

@SuppressLint("ViewConstructor")
internal class F1CenterView(
    context: Context, private val appearance: AppearanceController, internal val repository: F1Repository,
    initial: F1Destination, private val back: () -> Unit, internal val openReminders: (() -> Unit)?,
) : LinearLayout(context), PageInteraction, AppearanceAware {
    internal val ui = F1Ui(context, PanelPalette.forMode(appearance.state.themeMode))
    internal val calendar get() = repository.calendar
    internal val prefs get() = repository.preferences
    internal val year get() = selection.year ?: calendar.currentYear
    internal val roundList get() = calendar.season(year)?.rounds.orEmpty()
    internal val now get() = repository.now()
    internal val deviceZone get() = ZoneId.systemDefault()
    internal val today: LocalDate get() = now.atZone(deviceZone).toLocalDate()
    internal var selection = initial
        private set
    private val stack = ArrayDeque<F1Destination>()
    private val sidebar = ui.column()
    private val content = ui.column()
    private val body = ui.column()
    private val title = ui.row()
    private val subscriptions = F1Subscriptions(repository, ::render)
    private val returnButton = ui.button("‹  返回") { handleBack() }
    private val returnHeader = PageReturnHeader(context, returnButton)
    private var returnDirection: SwipeDirection? = null
    private var active = false
    private var popups = mutableListOf<AlertDialog>()
    internal val calendarDialogs = F1CalendarDialogs(context, appearance)
    internal var scheduleFilter = 0
    internal var scheduleSprintOnly = false
    internal var lapsMode = false
    internal var chartDrivers: Set<String>? = null
    internal var chartRange: IntRange? = null
    internal var removePitLaps = false
    internal var boardRound: Int? = null
    internal var trend: Set<String>? = null
    internal var directorySearch = ""
    internal var favoritesOnly = false
    internal var historyCircuit: String? = null
    internal var historyMode = 0
    internal var historyComparison: List<String> = emptyList()
    internal var resultOrder = 0
    internal var showRefreshStatus = false
    internal var spoilerReviewYear: Int? = null
    internal var refreshFeedback = ""
    private val queries = linkedSetOf<F1Query>()
    private val years = linkedSetOf<Int>()
    private val timeTick = Runnable { render() }

    init {
        orientation = HORIZONTAL
        setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(10))
        addView(sidebar, LayoutParams(0, -1, .18f))
        addView(content, LayoutParams(0, -1, .82f).apply { marginStart = ui.dp(12) })
        content.addView(title, LayoutParams(-1, -2))
        content.addView(body, LayoutParams(-1, 0, 1f))
        setBackgroundColor(ui.palette.background)
    }

    override fun setHorizontalReturn(direction: SwipeDirection?) {
        returnDirection = direction
        returnHeader.setDirection(direction)
    }

    override fun shouldObservePageSwipe(event: MotionEvent) = returnHeader.accepts(event)
    override fun handleBack(): Boolean {
        val previous = stack.removeLastOrNull()
        if (previous == null) back() else go(previous, remember = false)
        return true
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value && isAttachedToWindow) {
            subscriptions.activate()
            render()
        } else {
            subscriptions.release()
            removeCallbacks(timeTick)
            calendarDialogs.close()
            popups.toList().forEach(AlertDialog::dismiss)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) subscriptions.activate()
        render()
    }

    override fun onDetachedFromWindow() {
        subscriptions.release()
        removeCallbacks(timeTick)
        calendarDialogs.close()
        popups.toList().forEach(AlertDialog::dismiss)
        super.onDetachedFromWindow()
    }

    override fun applyAppearance(state: AppearanceState) {
        ui.palette = PanelPalette.forMode(state.themeMode)
        setBackgroundColor(ui.palette.background)
        if (isAttachedToWindow) render()
    }

    private fun navigation() = with(ui) {
        sidebar.removeAllViews()
        sidebar.setPadding(dp(10), dp(8), dp(10), dp(8))
        sidebar.background = shape(palette.surface)
        returnButton.setTextColor(palette.text)
        returnButton.background = shape(palette.surface, 9)
        returnHeader.style(palette)
        returnHeader.setDirection(returnDirection)
        sidebar.addView(returnHeader, LayoutParams(-1, -2))
        sidebar.addView(heading("F1 中心", 25f).apply {
            setTextColor(red)
            setPadding(dp(10), dp(14), 0, dp(12))
        })
        F1Section.entries.forEach { section ->
            sidebar.addView(button(section.label, section == selection.section) {
                go(F1Destination(section, year), remember = false)
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        sidebar.addView(View(context), LayoutParams(1, 0, 1f))
        sidebar.addView(text("Jolpica F1\nCC BY-NC-SA 4.0", 12f, true).apply {
            setPadding(dp(10), 0, dp(4), dp(7))
        })
        title.removeAllViews()
        title.setPadding(0, 0, 0, dp(8))
        title.addView(heading(selection.section.label, 24f), LayoutParams(0, -2, 1f))
        title.addView(text(if (repository.online) "" else "离线 · 使用可用缓存", 13f, true))
        title.addView(button("$year 赛季 ▾") { selectSeason() })
        val feedback = subscriptions.refreshSummary() ?: refreshFeedback.takeIf(String::isNotEmpty)
        feedback?.let { title.addView(text(it, 13f, true, 2), LayoutParams(0, -2, 1f)) }
        title.addView(button("刷新") { requestRefresh(); render() }, LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }

    internal fun render() {
        removeCallbacks(timeTick)
        val scrolling = findScrolls(body)
        body.removeAllViews()
        queries.clear()
        years.clear()
        if (selection.section != F1Section.SETTINGS) years += year
        when (selection.section) {
            F1Section.OVERVIEW -> overview(body)
            F1Section.SCHEDULE -> schedule(body)
            F1Section.RESULTS -> results(body)
            F1Section.STANDINGS -> standings(body)
            F1Section.PEOPLE -> people(body)
            F1Section.HISTORY -> history(body)
            F1Section.SETTINGS -> {
                if (active) repository.inspectCache { if (active && selection.section == F1Section.SETTINGS) render() }
                settings(body)
            }
        }
        subscriptions.bind(years, queries, listOf(selection, year, boardRound, trend,
            scheduleFilter, scheduleSprintOnly, spoilerReviewYear, showRefreshStatus,
            historyMode, historyCircuit, historyComparison, chartDrivers, removePitLaps, directorySearch, favoritesOnly, prefs.spoilers))
        navigation()
        if (scrolling.any { it > 0 }) findScrollViews(body).zip(scrolling).forEach { (scroll, position) ->
            scroll.post { scroll.scrollTo(0, position) }
        }
        if (active && selection.section == F1Section.OVERVIEW) {
            postDelayed(timeTick, 60_000 - (now.toEpochMilli() % 60_000))
        }
    }

    private fun findScrollViews(view: View): List<ScrollView> = when (view) {
        is ScrollView -> listOf(view)
        is LinearLayout -> (0 until view.childCount).flatMap { findScrollViews(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun findScrolls(view: View) = findScrollViews(view).map(View::getScrollY)

    internal fun go(next: F1Destination, remember: Boolean = true) {
        if (remember && next != selection) {
            if (stack.size >= 12) stack.removeFirst()
            stack.addLast(selection)
        }
        if (next.event != selection.event || next.year != selection.year) {
            chartDrivers = null
            chartRange = null
        }
        if (next.year != selection.year) boardRound = null
        if (next.kind != selection.kind || next.year != selection.year) trend = null
        if (next.section != selection.section) {
            lapsMode = false
            directorySearch = ""
            resultOrder = 0
            showRefreshStatus = false
            spoilerReviewYear = null
        }
        if (next != selection) {
            subscriptions.endRefresh()
            refreshFeedback = ""
        }
        selection = next
        body.removeAllViews()
        render()
    }

    internal fun data(query: F1Query, waiting: Boolean = false, allowBoardFallback: Boolean = true): F1DataState {
        queries += query
        queries += repository.boardEvidence(query)
        val current = repository.state(query, waiting)
        if (!allowBoardFallback || current.availability != F1Availability.HIDDEN) return current
        val fallback = repository.fallbackBoard(query) ?: return current
        queries += fallback
        val safe = repository.state(fallback)
        return if (safe.rows.isEmpty()) current else safe.copy(safeHistory = true)
    }

    internal fun careerData(query: F1Query): F1DataState {
        queries += query
        return repository.careerState(query)
    }

    internal fun leaseYear(year: Int) { years += year }

    internal fun refreshSettingsData() {
        showRefreshStatus = true
        render()
        requestRefresh()
        render()
    }

    internal fun requestRefresh() {
        refreshFeedback = if (subscriptions.refresh()) "" else "没有可刷新的数据"
    }

    internal fun choose(title: String, options: List<String>, action: (Int) -> Unit) {
        if (options.isEmpty()) return
        track(ui.choose(title, options, action))
    }
    internal fun track(dialog: AlertDialog) {
        popups += dialog
        dialog.setOnDismissListener { popups -= dialog }
    }

    private fun selectSeason() {
        val published = repository.state(F1Query(F1Kind.SEASONS)).rows.mapNotNull { it.data.f1Int("season") }
        val all = (published + (1950..calendar.currentYear + 1)).distinct().sortedDescending()
        choose("选择赛季", all.map { "$it 赛季" }) {
            go(selection.copy(year = all[it], event = null, objectId = null))
        }
    }

    internal fun preferredRound(): F1GrandPrix? {
        selection.event?.let { id -> return roundList.firstOrNull { it.id == id } }
        return roundList.firstOrNull { it.race.day(deviceZone) >= today } ?: roundList.lastOrNull()
    }

    internal fun racePicker(title: String, options: List<F1GrandPrix> = roundList, onPick: (F1GrandPrix) -> Unit) =
        choose(title, options.map { listOfNotNull(it.round?.let { n -> "R$n" }, it.label, it.race.date.toString()).joinToString(" · ") }) {
            onPick(options[it])
        }

    internal fun scheduleState(season: Int) = when {
        calendar.loading(season) -> "正在加载赛程"
        calendar.unavailable(season) -> "赛程待公布"
        calendar.stale(season) -> "赛程缓存已过期"
        calendar.failed(season) -> "无法读取赛程"
        calendar.season(season) == null -> if (repository.online) "赛程待公布或尚未加载" else "离线 · 无赛程缓存"
        else -> calendar.season(season)?.feed?.label.orEmpty()
    }

    internal fun revealButton(gp: F1GrandPrix, kind: F1Kind): View = ui.button("成绩已发布 · 揭晓${kind.resultLabel}") {
        track(AlertDialog.Builder(context).setTitle("揭晓 ${gp.label} · ${kind.resultLabel}？")
            .setMessage("本次确认仅授权所选场次。正赛授权也适用于这一场的逐圈和进站分析。")
            .setPositiveButton("揭晓") { _, _ ->
                if (!repository.reveal(gp, kind)) refreshFeedback = "成绩暂不可确认，请重试"
                render()
            }
            .setNegativeButton("取消", null).show())
    }
}
