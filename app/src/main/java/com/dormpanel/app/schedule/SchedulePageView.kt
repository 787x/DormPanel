package com.dormpanel.app.schedule

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.doOnPreDraw
import com.dormpanel.app.appearance.*
import com.dormpanel.app.calendar.CalendarFileUi
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.calendar.importedDetails
import com.dormpanel.app.icloud.CloudCalendarDialogs
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudRange
import com.dormpanel.app.icloud.stripe
import com.dormpanel.app.ui.PageInteraction
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

@SuppressLint("ViewConstructor")
class SchedulePageView(context: Context, private val source: ScheduleSource, private val session: ScheduleSession,
    private val appearance: AppearanceController, private val returnHome: () -> Unit,
    private val importTimetable: () -> Unit = {}, private val receiveTimetable: () -> Unit = {},
    private val manageTimetables: () -> Unit = {}, private val viewport: ScheduleViewport = ScheduleViewport(),
    private val sharedSchedule: SharedScheduleController? = null,
    private val cloudCalendar: CloudCalendarService? = null,
    private val f1Calendar: com.dormpanel.app.f1.F1CalendarService? = null,
    private val importedCalendars: ImportedCalendars? = null,
    private val calendarFiles: CalendarFileUi? = null) : LinearLayout(context), PageInteraction, AppearanceAware {
    private val editors = ScheduleEditors(context, source, appearance)
    private val cloudDialogs = CloudCalendarDialogs(context, appearance)
    private val f1Dialogs = F1CalendarDialogs(context, appearance)
    private var agendaScroll: ScrollView? = null
    private var agendaDate: LocalDate? = null
    private var agendaPage = 0
    private val renderCloud = Runnable { if (visible && windowVisibility == VISIBLE && session.mode == ScheduleMode.CALENDAR) render() }
    private val cloudListener: () -> Unit = { removeCallbacks(renderCloud); postOnAnimation(renderCloud) }
    private val display = ScheduleDisplay(this, source, ::render) {
        val local = ScheduleProjection.nextBoundary(source.state, source.clock)
        val expiry = if (session.mode == ScheduleMode.CALENDAR) importedCalendars?.subscriptionExpiry() else null
        expiry?.let { minOf(it, local) } ?: local
    }
    private var visible = false
    private val accents = mutableListOf<() -> Unit>()
    private val preferences = X08eSchedulePreferences(context)
    private var style = preferences.read()
    private val scrollOffsets get() = viewport.offsets
    private var grid: X08eWeekGrid? = null
    private var swipeContent: TimetableSwipeLayout? = null
    private var currentBody: TimetableBody? = null
    private var weekRange: TextView? = null
    private val displayCache=X08eDisplayCache()
    private var paintedTheme=appearance.state.themeMode
    private var settingsDialog: androidx.appcompat.app.AlertDialog? = null
    private var syncButton: Button? = null
    private var latestSync = 0L
    private var syncFeedback: SharedSyncResult? = null
    private var clearSyncSuccess: Runnable? = null
    private val syncListener: (SharedSyncUpdate) -> Unit = { update ->
        when (update) {
            is SharedSyncUpdate.Started -> {
                if (update.id > latestSync) {
                    latestSync = update.id
                    resetSyncFeedback()
                }
            }
            is SharedSyncUpdate.Finished -> {
                if (update.id == latestSync && session.mode == ScheduleMode.TIMETABLE) {
                    syncFeedback = update.result
                }
            }
            SharedSyncUpdate.State -> Unit
        }
        updateSyncButton(appearance.state)
    }
    private fun tr(zh: String, en: String) = context.scheduleText(zh, en)
    private fun scroll(key: String, content: View, body: TimetableBody, initial: Int = 0, minuteAt: ((Int) -> Float)? = null) = ScrollView(context).apply {
        isFillViewport = false; addView(content)
        val saved = if (minuteAt != null) initial else scrollOffsets[key] ?: initial
        setOnScrollChangeListener { _: View, _: Int, y: Int, _: Int, _: Int ->
            if (body.active) { if (minuteAt != null) viewport.gridMinute = minuteAt(y) else scrollOffsets[key] = y }
        }
        body.captureViewport += {
            if (minuteAt != null) viewport.gridMinute = minuteAt(scrollY) else scrollOffsets[key] = scrollY
        }
        doOnLayout { scrollTo(0, saved.coerceAtMost((content.height - height).coerceAtLeast(0))) }
    }
    init { orientation = VERTICAL; setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(10)); render() }
    override fun shouldObservePageSwipe(event: MotionEvent) = false
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        latestSync = sharedSchedule?.latestSyncId ?: 0L
        sharedSchedule?.addSyncListener(syncListener)
        cloudCalendar?.addListener(cloudListener)
        f1Calendar?.addListener(cloudListener)
        importedCalendars?.addListener(cloudListener)
        sharedSchedule?.refreshPresentation()
        display.visibility(isShown)
    }
    override fun onDetachedFromWindow() {
        sharedSchedule?.removeSyncListener(syncListener)
        cloudCalendar?.removeListener(cloudListener)
        f1Calendar?.removeListener(cloudListener)
        importedCalendars?.removeListener(cloudListener)
        f1Dialogs.close()
        cloudCalendar?.watch(this, null)
        removeCallbacks(renderCloud)
        cloudDialogs.close()
        resetSyncFeedback()
        displayCache.clear(); swipeContent?.cancelMotion(); display.visibility(false); settingsDialog?.dismiss(); editors.close()
        super.onDetachedFromWindow()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (!isVisible) { displayCache.clear(); cloudCalendar?.watch(this, null) }
        display.visibility(isVisible)
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) { displayCache.clear(); cloudCalendar?.watch(this, null) }
        display.visibility(visible && visibility == VISIBLE)
    }
    private fun button(text: String, action: () -> Unit) = context.scheduleButton(text, action)
    private fun resetSyncFeedback() {
        clearSyncSuccess?.let(::removeCallbacks)
        clearSyncSuccess = null
        syncFeedback = null
    }
    private fun updateSyncButton(state: AppearanceState) {
        val button = syncButton ?: return
        val syncing = sharedSchedule?.syncing == true
        val feedback = syncFeedback.takeUnless { syncing }
        if (feedback == SharedSyncResult.SUCCEEDED && clearSyncSuccess == null) {
            val id = latestSync
            val reset = Runnable {
                if (latestSync == id) {
                    resetSyncFeedback()
                    updateSyncButton(appearance.state)
                }
            }
            clearSyncSuccess = reset
            postDelayed(reset, 3_000)
        }
        button.isEnabled = sharedSchedule?.canSync == true
        val label = if (syncing) tr("同步中", "Syncing") else when (feedback) {
            SharedSyncResult.SUCCEEDED -> tr("成功", "Success")
            SharedSyncResult.FAILED -> tr("失败", "Failed")
            SharedSyncResult.CONTINUE -> tr("待继续", "Pending")
            SharedSyncResult.NEEDS_ACTION -> tr("需处理", "Review")
            null -> tr("同步", "Sync")
        }
        if (button.text != label) button.text = label
        val palette = PanelPalette.forMode(state.themeMode)
        val dark = state.themeMode == ThemeMode.DARK
        button.setTextColor(when (feedback) {
            SharedSyncResult.SUCCEEDED -> if (dark) 0xFF81E8A0.toInt() else 0xFF146C35.toInt()
            SharedSyncResult.FAILED -> if (dark) 0xFFFFA6A0.toInt() else 0xFFAE2222.toInt()
            SharedSyncResult.CONTINUE, SharedSyncResult.NEEDS_ACTION -> palette.secondary
            else -> if (button.isEnabled) palette.text else palette.secondary
        })
    }
    private fun render() = renderPage(null)
    private fun renderPage(promoted: TimetableBody?) {
        weekRange=null; syncButton=null
        if(promoted==null) displayCache.invalidate()
        currentBody?.active = false; currentBody = null
        swipeContent?.cancelMotion(); swipeContent = null
        grid?.setClockActive(false); grid = null
        removeAllViews(); accents.clear()
        val header = LinearLayout(context)
        header.addView(context.scheduleLabel(tr("日历与课表", "Schedule"), 26f), LayoutParams(0, context.dp(56), 1f))
        ScheduleMode.entries.forEach { mode ->
            val button = button(if (mode == ScheduleMode.CALENDAR) tr("日历", "Calendar") else tr("课表", "Timetable")) {
                if (mode == ScheduleMode.CALENDAR) resetSyncFeedback()
                session.mode = mode; render()
            }
            header.addView(button)
            accents += { if (session.mode == mode) button.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent) }
        }
        if (session.mode == ScheduleMode.TIMETABLE) header.addView(button(tr("显示设置", "Display")) {
            settingsDialog = context.scheduleStyleDialog(style, appearance) { next ->
                if (preferences.write(next)) { style = next; render(); true } else false
            }
        })
        header.addView(button(tr("今天", "Today")) { session.today(source.clock); render() })
        header.addView(button(tr("返回首页", "Home"), returnHome).apply {
            minWidth = context.dp(112); minimumWidth = context.dp(112)
            minHeight = context.dp(56); minimumHeight = context.dp(56)
            setPadding(context.dp(16),paddingTop,context.dp(16),paddingBottom)
        }, LayoutParams(LayoutParams.WRAP_CONTENT,context.dp(56)))
        addView(header)
        if (!source.ready || source.error || source.state.invalidRecords > 0) addView(context.scheduleLabel(
            if (source.error && source.retryingLocalRead && source.applyingSnapshot) "正在重新读取…已有数据保留。"
            else if (source.error) source.editBlockReason.orEmpty()
            else if (!source.ready) tr("正在读取本机课表…", "Loading local schedule…") else tr("部分无效记录已隐藏，原始记录保留。", "Some invalid stored records are hidden and preserved."), 16f))
        if (source.error) addView(button("重新读取本机课表") { source.retryLocalRead() }.apply {
            isEnabled = !source.applyingSnapshot
        })
        if (session.mode == ScheduleMode.CALENDAR) calendar() else {
            cloudCalendar?.watch(this, null)
            agendaScroll = null
            timetable(promoted)
        }
        paintAppearance(appearance.state, includeContent = false)
    }
    private fun calendar() {
        val days = ScheduleProjection.monthCells(session.month, source.clock.locale())
        val cloudRange = CloudRange.between(days.first(), days.last(), source.clock.zone()).let {
            it.copy(months = it.months + CloudRange.between(session.selectedDate, session.selectedDate, source.clock.zone()).months)
        }
        if (visible && windowVisibility == VISIBLE && isAttachedToWindow) cloudCalendar?.watch(this, cloudRange)
        val queryFiles = visible && windowVisibility == VISIBLE && isAttachedToWindow
        val imported = if (queryFiles) importedCalendars?.window(days.first(), days.last(), source.clock.zone()) else null
        val selectedImported = if (session.selectedDate in days || !queryFiles) imported
            else importedCalendars?.window(session.selectedDate, session.selectedDate, source.clock.zone())
        val monthImports = withoutLocalExportCopies(source.state.events, imported?.events.orEmpty())
        val marked = markedCalendarDays(source, cloudCalendar, days, f1Calendar?.events.orEmpty(), monthImports)
        val resetAgenda = agendaDate != session.selectedDate
        val offset = if (resetAgenda) 0 else agendaScroll?.scrollY ?: 0
        if (resetAgenda) agendaPage = 0
        agendaDate = session.selectedDate
        val body = LinearLayout(context)
        val month = context.scheduleColumn()
        val navigation = LinearLayout(context)
        navigation.addView(button("‹") { session.moveMonth(-1); render() }.apply { contentDescription = tr("上个月", "Previous month") })
        navigation.addView(context.scheduleLabel(session.month.format(DateTimeFormatter.ofPattern("LLLL yyyy", source.clock.locale())), 24f), LayoutParams(0, context.dp(56), 1f))
        navigation.addView(button("›") { session.moveMonth(1); render() }.apply { contentDescription = tr("下个月", "Next month") })
        month.addView(navigation)
        val weekdays = LinearLayout(context)
        ScheduleProjection.weekDays(source.clock.locale()).forEach { weekdays.addView(context.scheduleLabel(it.getDisplayName(TextStyle.SHORT, source.clock.locale()), 16f), LayoutParams(0, context.dp(40), 1f)) }
        month.addView(weekdays)
        val zone = source.clock.zone()
        days.chunked(7).forEach { week ->
            val row = LinearLayout(context)
            week.forEach { date ->
                val day = button(date.dayOfMonth.toString() + if (date in marked) " •" else "") { session.select(date); render() }.apply {
                    minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                    contentDescription = "Select $date"
                    if (date in marked) {
                        val from = date.atStartOfDay(zone).toInstant()
                        val until = date.plusDays(1).atStartOfDay(zone).toInstant()
                        val imports = monthImports.asSequence().filter { it.overlaps(from, until) }
                            .distinctBy { it.calendar.id }.take(3).toList()
                        if (imports.isNotEmpty()) {
                            val number = date.dayOfMonth.toString()
                            text = SpannableString(number + " " + "•".repeat(imports.size)).apply {
                                imports.forEachIndexed { index, item ->
                                    val start = number.length + 1 + index
                                    setSpan(ForegroundColorSpan(item.color), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                            }
                        }
                        val names = imports.joinToString { it.source }
                        val state = tr("有日程", "Has events") + if (names.isBlank()) "" else " · $names"
                        androidx.core.view.ViewCompat.setStateDescription(this, state)
                    }
                }
                row.addView(day, LayoutParams(0, 0, 1f).apply { height = context.dp(48) })
                accents += {
                    val palette = PanelPalette.forMode(appearance.state.themeMode)
                    day.alpha = if (YearMonth.from(date) == session.month) 1f else .5f
                    day.backgroundTintList = null
                    day.background = GradientDrawable().apply {
                        cornerRadius = context.dp(8).toFloat()
                        setColor(if (date == session.selectedDate) android.graphics.Color.argb(45, android.graphics.Color.red(palette.accent), android.graphics.Color.green(palette.accent), android.graphics.Color.blue(palette.accent)) else android.graphics.Color.TRANSPARENT)
                        if (date == source.clock.today()) setStroke(context.dp(1), palette.accent)
                    }
                }
            }
            month.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
        body.addView(month, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.05f))
        val agenda = context.scheduleColumn().apply { setPadding(context.dp(20), 0, 0, 0) }
        agenda.addView(context.scheduleLabel(scheduleDate(session.selectedDate), 24f))
        val actions = LinearLayout(context)
        actions.addView(button(tr("+ 添加日程", "+ Add event")) {
            if (cloudCalendar == null) editors.event(session.selectedDate)
            else cloudDialogs.create(cloudCalendar, session.selectedDate, source.clock.zone(), source.editable) {
                editors.event(session.selectedDate)
            }
        }.apply { isEnabled = source.editable || cloudCalendar?.createCalendars?.isNotEmpty() == true })
        if (cloudCalendar != null) actions.addView(button("iCloud 日历") { cloudDialogs.settings(cloudCalendar, cloudRange) })
        if (f1Calendar != null) actions.addView(button("F1 赛程") { f1Dialogs.settings(f1Calendar, source.clock.zone()) })
        agenda.addView(actions)
        calendarFiles?.let { files ->
            val fileActions = LinearLayout(context)
            fileActions.addView(button("导入 ICS") { files.choose() }, LayoutParams(0, context.dp(48), 1f))
            fileActions.addView(button("导出 ICS") { files.export(session.selectedDate) }, LayoutParams(0, context.dp(48), 1f))
            fileActions.addView(button("ICS 来源") { files.sources(session.selectedDate) }, LayoutParams(0, context.dp(48), 1f))
            agenda.addView(fileActions)
        }
        if (cloudCalendar != null) agenda.addView(context.scheduleLabel(cloudCalendar.connectionLabel(cloudRange), 15f).apply {
            maxLines = 2
        })
        cloudCalendar?.writes?.firstOrNull()?.let { latest ->
            agenda.addView(button("iCloud 写入记录 · ${latest.label(cloudCalendar.isOffline)}") { cloudDialogs.writes(cloudCalendar) }
                .apply { maxLines = 2 })
        }
        val events = context.scheduleColumn()
        val selected = calendarAgenda(source, cloudCalendar, session.selectedDate, f1Calendar?.events.orEmpty(), selectedImported?.events.orEmpty())
        val unavailable = (imported?.unavailable.orEmpty() + selectedImported?.unavailable.orEmpty()).distinct()
        val importStatus = importedCalendars?.loadError ?: when {
            unavailable.isNotEmpty() -> "部分 ICS 无法显示：${unavailable.joinToString()}"
            importedCalendars?.loading == true ||
                (imported == null || selectedImported == null) && importedCalendars?.sources?.any { it.visible } == true -> "正在读取 ICS 日程…"
            else -> null
        }
        if (importStatus != null) events.addView(context.scheduleLabel(importStatus, 16f))
        importedCalendars?.subscriptionNotice()?.let { events.addView(context.scheduleLabel(it.label, 16f)) }
        val pageSize = 40
        agendaPage = agendaPage.coerceAtMost((selected.size - 1).coerceAtLeast(0) / pageSize)
        val firstItem = agendaPage * pageSize
        if (selected.isEmpty()) events.addView(context.scheduleLabel(tr("当天没有日程", "No events on this day"), 18f))
        if (agendaPage > 0) events.addView(button(tr("上一页日程", "Previous events")) { agendaPage--; agendaScroll = null; render() })
        selected.drop(firstItem).take(pageSize).forEach { event ->
            val range = event.label(context, session.selectedDate, source.clock.zone())
            val note = event.note.takeUnless(String::isBlank)?.let { "\n$it" }.orEmpty()
            events.addView(button("$range · ${event.source}\n${event.title}$note") {
                when (event) {
                    is CalendarAgendaItem.Imported -> importedDetails(context, appearance, event, session.selectedDate, source.clock.zone())
                    is CalendarAgendaItem.Local -> editors.event(session.selectedDate, event.event)
                    is CalendarAgendaItem.Cloud -> cloudCalendar?.let { cloudDialogs.details(it, event.event, range, source.clock.zone()) }
                    is CalendarAgendaItem.Formula1 -> f1Calendar?.let { service ->
                        service.events.firstOrNull { it.id == event.event.id }?.let {
                            f1Dialogs.details(it, source.clock.zone(), service.stale(it.gp.season))
                        }
                    }
                }
            }.apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL; maxLines = 4; textSize = 18f
                ellipsize = android.text.TextUtils.TruncateAt.END
                val color = event.color ?: PanelPalette.forMode(appearance.state.themeMode).accent
                foreground = stripe(color, context.dp(3))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        if (selected.size > firstItem + pageSize) events.addView(button(tr("下一页日程", "More events")) {
            agendaPage++; agendaScroll = null; render()
        })
        val scroll = ScrollView(context).apply { addView(events); doOnLayout { scrollTo(0, offset) } }
        agendaScroll = scroll
        agenda.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(agenda, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }
    private fun timetable(promoted: TimetableBody?) {
        warmDisplayData()
        val actions = LinearLayout(context)
        fun actionButton(text: String, action: () -> Unit) = button(text, action).apply {
            minWidth = context.dp(48)
            minimumWidth = context.dp(48)
            setPadding(context.dp(10), paddingTop, context.dp(10), paddingBottom)
        }
        if (style.layout == X08eScheduleLayout.CLASSIC) {
            actions.addView(actionButton(tr("+ 添加课程", "+ Add class")) { editors.entry() }.apply { isEnabled = source.editable })
            actions.addView(actionButton(tr("导入课表", "Import timetable"), importTimetable).apply { isEnabled = source.editable })
            actions.addView(actionButton(tr("接收课表", "Receive timetable"), receiveTimetable).apply { isEnabled = source.editable })
            actions.addView(actionButton(tr("课表管理", "Sources"), manageTimetables).apply { isEnabled = source.ready })
        } else actions.addView(actionButton(tr("课表管理", "Manage")) {
            val options = arrayOf(tr("添加课程", "Add class"), tr("导入课表", "Import timetable"), tr("接收课表", "Receive timetable"), tr("来源与同步", "Sources and sync"))
            settingsDialog = androidx.appcompat.app.AlertDialog.Builder(context).setTitle(tr("课表管理", "Manage timetable"))
                .setItems(options) { _, i -> when(i) { 0 -> if (source.editable) editors.entry(); 1 -> if (source.editable) importTimetable(); 2 -> if (source.editable) receiveTimetable(); else -> manageTimetables() } }
                .setNegativeButton(tr("关闭", "Close"), null).show().also { it.matchActivityBrightness(); applyAppearanceTree(it.window!!.decorView, appearance.state) }
        })
        syncButton = actionButton(tr("同步", "Sync")) {
            val controller = sharedSchedule ?: return@actionButton
            if (isAttachedToWindow && controller.canSync) controller.sync()
        }.apply {
            tag = "timetable-sync"
            // Keep the week range stable as the status label changes.
            val longest = listOf(tr("同步中", "Syncing"), tr("成功", "Success"), tr("失败", "Failed")).maxOf(paint::measureText)
            minimumWidth = maxOf(minimumWidth, kotlin.math.ceil(longest).toInt() + paddingLeft + paddingRight)
            minimumHeight = context.dp(48)
        }
        actions.addView(syncButton)
        actions.addView(actionButton("‹") { session.weekStart = session.weekStart.minusWeeks(1); render() }.apply { contentDescription = tr("上一周", "Previous week") })
        val range = context.scheduleLabel("${session.weekStart} – ${session.weekStart.plusDays(6)}", 18f).apply {
            tag = "timetable-week-range"
            minimumHeight = context.dp(52)
        }
        weekRange = range
        actions.addView(range, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(actionButton("›") { session.weekStart = session.weekStart.plusWeeks(1); render() }.apply { contentDescription = tr("下一周", "Next week") })
        actions.addView(actionButton(tr("本周", "This week")) { session.today(source.clock); render() })
        addView(actions)
        val body = promoted ?: buildTimetable(session.weekStart)
        val swipe = TimetableSwipeLayout(context) { direction ->
            currentBody?.active=false
            // Keep the old detach/rebuild path solely for instrumentation A/B controls.
            val legacyControl=X08ePreviewTrace.cardOverride!=null
            val preview = (if(legacyControl) swipeContent?.takePreview() else swipeContent?.promotePreviewInPlace()) as? TimetableBody
            session.weekStart = session.weekStart.plusWeeks(direction.toLong())
            if(legacyControl || preview==null) renderPage(preview) else {
                currentBody=preview; preview.active=true; grid=preview.grid
                preview.captureViewport.forEach { it() }
                preview.grid?.clockAllowed=true
                weekRange?.text="${session.weekStart} – ${session.weekStart.plusDays(6)}"
                warmDisplayData()
            }
        }.apply {
            tag = "timetable-swipe"; swipeEnabled = style.swipeWeeks
            preparePreview = { direction -> warmDisplayData(); buildTimetable(session.weekStart.plusWeeks(direction.toLong()), deferred=true) }
        }
        swipeContent = swipe
        currentBody = body
        body.active = true; grid = body.grid
        if (promoted != null) body.captureViewport.forEach { it() }
        swipe.addView(body, FrameLayout.LayoutParams(-1,-1))
        addView(swipe, LayoutParams(-1,0,1f))
        body.grid?.clockAllowed = true
    }
    private inner class TimetableBody(val weekStart: LocalDate, val deferred: Boolean) : LinearLayout(context), AppearanceAware, TimetablePreviewContent {
        var active = false
        var grid: X08eWeekGrid? = null
        val accents = mutableListOf<() -> Unit>()
        val captureViewport = mutableListOf<() -> Unit>()
        private val pending=mutableListOf<Pair<View,()->Unit>>()
        private var preparing=false
        private var visibleLeft=0
        private var visibleRight=0
        fun prepareColumn(view: View, build: () -> Unit) { pending += view to build }
        override fun reveal(left: Int, right: Int): Boolean {
            visibleLeft=left; visibleRight=right
            val needed=pending.filter { (v,_) -> v.right>left && v.left<right }
            needed.forEach { entry -> pending.remove(entry); X08ePreviewTrace.section("visible-views") { entry.second() } }
            return needed.isNotEmpty()
        }
        private val fill=object : Runnable {
            override fun run() {
                if(!preparing || !isAttachedToWindow || pending.isEmpty()) return
                val next=pending.minBy { (v,_) -> when { v.right<=visibleLeft -> visibleLeft-v.right; v.left>=visibleRight -> v.left-visibleRight; else -> 0 } }
                pending.remove(next)
                X08ePreviewTrace.section("staged-views") { next.second() }
                if(pending.isNotEmpty()) postOnAnimationDelayed(this,16)
            }
        }
        override fun startPreparation() {
            if(deferred && pending.isNotEmpty()) {
                preparing=true
                // Never let a hidden-column batch run ahead of the first visible response.
                doOnPreDraw { post { if(preparing && isAttachedToWindow) postOnAnimationDelayed(fill,16) } }
            }
        }
        override fun cancelPreparation() { preparing=false; removeCallbacks(fill) }
        override fun onDetachedFromWindow() { cancelPreparation(); super.onDetachedFromWindow() }
        init { orientation = VERTICAL; tag = "x08e-page-$weekStart" }
        override fun applyAppearance(state: AppearanceState) = styleViews(state, includeGrid = true)
        fun styleViews(state: AppearanceState, includeGrid: Boolean) = X08ePreviewTrace.section("theme") {
            for (i in 0 until childCount) {
                val child=getChildAt(i)
                // A new grid has already styled its cards and clock in its constructor.
                if (!includeGrid && child is ScrollView && child.getChildAt(0) === grid) continue
                applyAppearanceTree(child,state)
            }
            accents.forEach { it() }
        }
    }
    private fun warmDisplayData() {
        if(!style.swipeWeeks || session.mode!=ScheduleMode.TIMETABLE || !source.ready || !isAttachedToWindow || !isShown) { displayCache.clear(); return }
        val config=resources.configuration
        displayCache.configure(source.state,source.clock.zone(),style,config.locales[0],
            "${resources.displayMetrics.widthPixels}:${resources.displayMetrics.heightPixels}:${config.densityDpi}:${config.fontScale}:$paintedTheme")
        displayCache.warm(session.weekStart)
    }
    private fun buildTimetable(weekStart: LocalDate, deferred: Boolean = false): TimetableBody {
        val body = TimetableBody(weekStart,deferred)
        val prepared=displayCache.get(weekStart) ?: X08ePreviewTrace.section("cache-miss") {
            X08eWeekDisplay.prepare(source.state,weekStart,source.clock.zone(),style,resources.configuration.locales[0]).also(displayCache::put)
        }
        val occurrences = prepared.items
        if (style.layout != X08eScheduleLayout.CLASSIC) {
            timeGrid(occurrences,body,prepared)
            body.styleViews(appearance.state, includeGrid = false)
            return body
        }
        val week = LinearLayout(context)
        (0L..6L).forEach { offset ->
            val date = weekStart.plusDays(offset)
            val day = date.dayOfWeek
            val column = context.scheduleColumn().apply { setPadding(context.dp(3), 0, context.dp(3), 0) }
            val adjustment = source.state.daysByDate[date.toString()]
            val suffix = when (adjustment?.mode) {
                "none" -> tr(" · 停课", " · No classes")
                "weekday" -> " →${DayOfWeek.of(adjustment.weekday!!).getDisplayName(TextStyle.SHORT, source.clock.locale())}"
                else -> ""
            }
            val headingText = "${day.getDisplayName(TextStyle.SHORT, source.clock.locale())} ${date.monthValue}/${date.dayOfMonth}$suffix"
            fun heading() = button(headingText) { if (body.active) editors.dayAdjustment(date) }.apply {
                textSize = 16f; minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                contentDescription = tr("日期调整 $date", "Day adjustment $date${if (adjustment?.mode == "weekday") " uses ${DayOfWeek.of(adjustment.weekday!!)}" else ""}")
            }
            val headingSlot=FrameLayout(context).apply { minimumHeight=context.dp(48) }
            column.addView(headingSlot,LayoutParams(-1,LayoutParams.WRAP_CONTENT))
            val classes = context.scheduleColumn()
            val entries = prepared.days[offset.toInt()]
            val scroller=scroll("classic-$offset", classes, body)
            val saved=scrollOffsets["classic-$offset"] ?: 0
            val fill={
                val heading=heading()
                headingSlot.addView(heading,FrameLayout.LayoutParams(-1,LayoutParams.WRAP_CONTENT))
                val accent={ if(date==source.clock.today()) { heading.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent); heading.text="• $headingText" } }
                body.accents+=accent
                if(deferred) { applyAppearanceTree(heading,appearance.state); accent() }
                if(entries.isEmpty()) classes.addView(context.scheduleLabel("—",18f))
                entries.forEach { occurrence ->
                    val card=context.courseView(listOf(occurrence),source.state,style,source.clock.zone(),prepared.texts[occurrence]) { if(body.active) editors.classDetail(occurrence) }
                    if(deferred) applyAppearanceTree(card,appearance.state)
                    classes.addView(card,LayoutParams(-1,-2).apply { bottomMargin=context.dp(4) })
                }
                if(deferred) scroller.doOnNextLayout { scroller.scrollTo(0,saved.coerceAtMost((classes.height-scroller.height).coerceAtLeast(0))) }
            }
            if(deferred) body.prepareColumn(column,fill) else fill()
            column.addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            week.addView(column, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        body.addView(week, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        body.applyAppearance(appearance.state)
        return body
    }
    private fun timeGrid(items: List<ClassOccurrence>, body: TimetableBody, prepared: X08eWeekDisplay) {
        val content = X08eWeekGrid(context, items, body.weekStart, source, style, appearance, { if (body.active) editors.classDetail(it) }, { body.active },prepared,body.deferred)
        if(body.deferred) {
            content.preparations.forEach { (view,fill) -> body.prepareColumn(view,fill) }
            content.preparations.clear()
        }
        body.grid = content
        content.clockAllowed = false
        if (style.layout == X08eScheduleLayout.PERIODS && !content.usesPeriods) body.addView(context.scheduleLabel(
            tr("本周作息缺失或不一致，暂按实际时间显示。", "Period schedules are missing or differ this week. Showing actual time."), 16f))
        val headings = LinearLayout(context)
        headings.addView(context.scheduleLabel(if (content.usesPeriods) tr("节次", "Period") else tr("时间", "Time"), 16f), LayoutParams(context.dp(76), context.dp(56)))
        repeat(7) { day ->
            val date = body.weekStart.plusDays(day.toLong())
            val adjustment = source.state.daysByDate[date.toString()]
            val suffix = when (adjustment?.mode) {
                "none" -> tr(" · 停课", " · Off")
                "weekday" -> " →${DayOfWeek.of(adjustment.weekday!!).getDisplayName(TextStyle.SHORT, source.clock.locale())}"
                else -> ""
            }
            fun heading() = button("${date.dayOfWeek.getDisplayName(TextStyle.SHORT, source.clock.locale())} ${date.monthValue}/${date.dayOfMonth}$suffix") { if (body.active) editors.dayAdjustment(date) }.apply {
                minWidth = 0; minimumWidth = 0; textSize = 16f; setPadding(0, 0, 0, 0)
                contentDescription = tr("日期调整 $date", "Day adjustment $date")
            }
            val slot=FrameLayout(context)
            headings.addView(slot,LayoutParams(0,context.dp(56),1f))
            val fill={
                val heading=heading(); slot.addView(heading,FrameLayout.LayoutParams(-1,-1))
                val accent={ if(date==source.clock.today()) heading.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent) }
                body.accents+=accent
                if(body.deferred) { applyAppearanceTree(heading,appearance.state); accent() }
            }
            if(body.deferred) body.prepareColumn(slot,fill) else fill()
        }
        body.addView(headings)
        body.addView(scroll("grid", content, body, content.offset(viewport.gridMinute ?: 480f).coerceAtLeast(0), content::minuteAt), LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(context)
        footer.addView(Space(context), LayoutParams(context.dp(76), context.dp(48)))
        repeat(7) { day ->
            val slot=FrameLayout(context)
            footer.addView(slot,LayoutParams(0,context.dp(48),1f))
            val fill={
                val button=button(tr("查看 ${content.dayCount(day)} 门", "View ${content.dayCount(day)}")) { if(body.active) content.openDay(day) }.apply {
                    minWidth=0; minimumWidth=0; textSize=14f; setPadding(0,0,0,0); isEnabled=content.dayCount(day)>0
                }
                slot.addView(button,FrameLayout.LayoutParams(-1,-1))
                if(body.deferred) applyAppearanceTree(button,appearance.state)
            }
            if(body.deferred) body.prepareColumn(slot,fill) else fill()
        }
        body.addView(footer)
    }
    override fun applyAppearance(state: AppearanceState) = paintAppearance(state, includeContent = true)
    private fun paintAppearance(state: AppearanceState, includeContent: Boolean) {
        if(paintedTheme!=state.themeMode) {
            paintedTheme=state.themeMode; displayCache.invalidate(); swipeContent?.cancelMotion(); warmDisplayData()
        }
        setBackgroundColor(PanelPalette.forMode(state.themeMode).background)
        for (index in 0 until childCount) {
            val child=getChildAt(index)
            if (includeContent || child !== swipeContent) applyAppearanceTree(child, state)
        }
        accents.forEach { it() }
        updateSyncButton(state)
        settingsDialog?.window?.decorView?.let { applyAppearanceTree(it, state) }
    }
}
