package com.dormpanel.app.schedule

import com.dormpanel.app.productivity.PanelDateEditor
import com.dormpanel.app.productivity.panelDeadlineLabel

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
import com.dormpanel.app.calendar.BirthdayDialogs
import com.dormpanel.app.calendar.BirthdayStore
import com.dormpanel.app.calendar.CalendarDisplaySettings
import com.dormpanel.app.calendar.birthdayWindow
import com.dormpanel.app.calendar.CalendarFileUi
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.calendar.importedDetails
import com.dormpanel.app.icloud.CloudCalendarDialogs
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudRange
import com.dormpanel.app.ui.PageInteraction
import com.dormpanel.app.ui.PageReturnHeader
import com.dormpanel.app.navigation.SwipeDirection
import com.dormpanel.app.R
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
    private val calendarFiles: CalendarFileUi? = null,
    private val openCalendarPortal: ((LocalDate) -> Unit)? = null,
    private val backToControlCenter: Boolean = false) : LinearLayout(context), PageInteraction, AppearanceAware {
    private val editors = ScheduleEditors(context, source, appearance)
    private val academicsData by lazy { AndroidProductivity(context, source.syncStore) }
    private var academicsDialog: android.app.AlertDialog? = null
    private val cloudDialogs = CloudCalendarDialogs(context, appearance)
    private val f1Dialogs = F1CalendarDialogs(context, appearance)
    internal var openF1Race: ((com.dormpanel.app.f1.F1GrandPrix) -> Unit)? = null
    private val birthdays = BirthdayStore(context)
    private val dateSettings = CalendarDisplaySettings(context)
    private val birthdayDialogs = BirthdayDialogs(context, appearance, birthdays)
    private val dateListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "courses") {
            agendaPage = 0
            agendaScroll = null
        }
        cloudListener()
    }
    private val calendarMode get() = if (dateSettings.week) CalendarViewMode.WEEK else CalendarViewMode.MONTH
    private val overlayCourses get() = dateSettings.courses
    private var weekView: CalendarWeekView? = null
    private var calendarOffset: Int? = null
    private var overlapDialog: androidx.appcompat.app.AlertDialog? = null
    private var calendarObserving = false
    private var agendaScroll: ScrollView? = null
    private var agendaDate: LocalDate? = null
    private var agendaPage = 0
    private val display = ScheduleDisplay(this, source, ::render) {
        if (session.mode == ScheduleMode.CALENDAR) {
            val midnight = source.clock.today().plusDays(1).atStartOfDay(source.clock.zone()).toInstant()
            importedCalendars?.subscriptionExpiry()?.let { minOf(it, midnight) } ?: midnight
        } else ScheduleProjection.nextBoundary(source.state, source.clock)
    }
    private val renderCloud = Runnable { if (calendarObserving) display.refresh() }
    private val cloudListener: () -> Unit = { removeCallbacks(renderCloud); postOnAnimation(renderCloud) }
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
    private lateinit var returnHeader: PageReturnHeader
    private var returnDirection: SwipeDirection? = null
    init { orientation = VERTICAL; setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(10)); render() }
    override fun shouldObservePageSwipe(event: MotionEvent) = returnHeader.accepts(event)
    override fun setHorizontalReturn(direction: SwipeDirection?) {
        returnDirection = direction
        returnHeader.setDirection(direction)
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        latestSync = sharedSchedule?.latestSyncId ?: 0L
        sharedSchedule?.addSyncListener(syncListener)
        sharedSchedule?.refreshPresentation()
        display.visibility(isShown)
    }
    override fun onDetachedFromWindow() {
        sharedSchedule?.removeSyncListener(syncListener)
        observeCalendar(false)
        f1Dialogs.close()
        birthdayDialogs.close()
        cloudDialogs.close()
        resetSyncFeedback()
        displayCache.clear(); swipeContent?.cancelMotion(); display.visibility(false); settingsDialog?.dismiss(); academicsDialog?.dismiss(); editors.close()
        super.onDetachedFromWindow()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (!isVisible) {
            displayCache.clear()
            observeCalendar(false)
        }
        display.visibility(isVisible)
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            displayCache.clear()
            observeCalendar(false)
        }
        display.visibility(visible && visibility == VISIBLE)
    }
    private fun observeCalendar(active: Boolean) {
        if (!active) dismissCalendarChooser()
        if (active == calendarObserving) return
        calendarObserving = active
        if (active) {
            cloudCalendar?.addListener(cloudListener)
            f1Calendar?.addListener(cloudListener)
            importedCalendars?.addListener(cloudListener)
            birthdays.listen(dateListener)
            dateSettings.listen(dateListener)
        } else {
            cloudCalendar?.removeListener(cloudListener)
            f1Calendar?.removeListener(cloudListener)
            importedCalendars?.removeListener(cloudListener)
            birthdays.unlisten(dateListener)
            dateSettings.unlisten(dateListener)
            cloudCalendar?.watch(this, null)
            removeCallbacks(renderCloud)
        }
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
        weekView?.takeIf { it.isLaidOut }?.let { calendarOffset = it.scrollOffset }
        weekView = null
        removeAllViews(); accents.clear()
        val header = LinearLayout(context)
        returnHeader = PageReturnHeader(context, context.scheduleLabel(tr("日历与课表", "Schedule"), 26f)).apply {
            setDirection(returnDirection)
        }
        header.addView(returnHeader, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        ScheduleMode.entries.forEach { mode ->
            val button = button(if (mode == ScheduleMode.CALENDAR) tr("日历", "Calendar") else tr("课表", "Timetable")) {
                if (mode == ScheduleMode.CALENDAR) resetSyncFeedback()
                session.mode = mode
                display.refresh()
            }
            header.addView(button)
            accents += { if (session.mode == mode) button.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent) }
        }
        if (session.mode == ScheduleMode.TIMETABLE) header.addView(button(tr("显示设置", "Display")) {
            settingsDialog = context.scheduleStyleDialog(style, appearance) { next ->
                if (preferences.write(next)) { style = next; render(); true } else false
            }
        })
        header.addView(button(tr("今天", "Today")) {
            session.today(source.clock)
            weekView = null
            calendarOffset = null
            render()
        })
        header.addView(button(if (backToControlCenter) context.getString(R.string.page_back_to_controls) else tr("返回首页", "Home"), returnHome).apply {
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
            observeCalendar(false)
            agendaScroll = null
            timetable(promoted)
        }
        paintAppearance(appearance.state, includeContent = false)
    }
    private fun calendar() {
        val zone = source.clock.zone()
        val locale = source.clock.locale()
        val date = session.selectedDate
        val days = calendarDays(calendarMode, date, locale)
        // Keep the same iCloud demand when toggling views around the same date.
        val monthDays = if (calendarMode == CalendarViewMode.MONTH) days else calendarDays(CalendarViewMode.MONTH, date, locale)
        val cloudRange = CloudRange.between(monthDays.first(), monthDays.last(), zone)
        val observing = visible && windowVisibility == VISIBLE && isAttachedToWindow
        observeCalendar(observing)
        if (observing) cloudCalendar?.watch(this, cloudRange)
        val imported = if (observing) importedCalendars?.window(days.first(), days.last(), zone, reuseCovering = true) else null
        val cloudByMonth = CloudRange.between(days.first(), days.last(), zone).months.associate { month ->
            month.month to cloudCalendar?.events(CloudRange(setOf(month))).orEmpty().map { CalendarAgendaItem.Cloud(it, zone) }
        }
        val birthdayLoad = birthdays.load()
        val projection = projectCalendarPage(days, zone, source.state, cloudByMonth,
            f1Calendar?.events.orEmpty().map { CalendarAgendaItem.Formula1(it, zone) }, imported?.events.orEmpty(), overlayCourses,
            birthdayWindow(birthdayLoad.records, days.first(), days.last()).map { CalendarAgendaItem.Birthday(it, zone) }.toList(),
            dateSettings.shows(CalendarDisplaySettings.Option.BIRTHDAYS), dateSettings::dateInfo)
        val resetAgenda = agendaDate != date
        val offset = if (resetAgenda) 0 else agendaScroll?.scrollY ?: 0
        if (resetAgenda) agendaPage = 0
        agendaDate = date
        val body = LinearLayout(context)
        val calendar = context.scheduleColumn()
        val navigation = LinearLayout(context)
        val weekly = calendarMode == CalendarViewMode.WEEK
        navigation.addView(button("‹") { moveCalendar(-1) }.apply {
            contentDescription = if (weekly) tr("上一周", "Previous week") else tr("上个月", "Previous month")
        })
        val rangeLabel = if (weekly) "${scheduleDate(days.first())} – ${scheduleDate(days.last())}"
            else YearMonth.from(date).format(DateTimeFormatter.ofPattern("LLLL yyyy", locale))
        navigation.addView(context.scheduleLabel(rangeLabel, if (weekly) 18f else 22f),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        navigation.addView(button("›") { moveCalendar(1) }.apply {
            contentDescription = if (weekly) tr("下一周", "Next week") else tr("下个月", "Next month")
        })
        calendar.addView(navigation)
        val controls = LinearLayout(context)
        CalendarViewMode.entries.forEach { mode ->
            val label = if (mode == CalendarViewMode.MONTH) tr("月视图", "Month view") else tr("周视图", "Week view")
            val toggle = button(label) {
                if (calendarMode != mode) {
                    dateSettings.setWeek(mode == CalendarViewMode.WEEK)
                }
            }.apply { isSelected = mode == calendarMode }
            controls.addView(toggle)
            accents += {
                if (toggle.isSelected) toggle.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent)
            }
        }
        controls.addView(CheckBox(context).apply {
            text = tr("叠加课表", "Show classes")
            textSize = 16f
            minHeight = context.dp(48)
            isChecked = overlayCourses
            setOnCheckedChangeListener { _, checked ->
                dateSettings.setCourses(checked)
            }
        })
        controls.addView(calendarAction("日历显示") { birthdayDialogs.display(dateSettings, date) },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(8) })
        calendar.addView(controls)
        if (weekly) {
            val week = CalendarWeekView(context, projection, date, source.clock.today(), locale, zone, calendarOffset,
                { session.select(it); render() },
                { day, entry -> openCalendarEntry(day, entry, selectDate = true) }, ::chooseCalendarEntry)
            calendar.addView(week, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            weekView = week
        } else calendar.addView(calendarMonth(projection, locale), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(calendar, LayoutParams(0, LayoutParams.MATCH_PARENT, if (weekly) 2.2f else 1.05f))
        val agenda = context.scheduleColumn().apply { setPadding(context.dp(20), 0, 0, 0) }
        agenda.addView(LinearLayout(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(context.scheduleLabel(scheduleDate(session.selectedDate), 24f), LayoutParams(0, -2, 1f))
            openCalendarPortal?.let { open ->
                addView(calendarAction("扫码管理日历") { open(session.selectedDate) })
            }
        })
        val actions = LinearLayout(context)
        actions.addView(calendarAction(tr("+ 添加日程", "+ Add event")) {
            if (cloudCalendar == null) editors.event(session.selectedDate)
            else cloudDialogs.create(cloudCalendar, session.selectedDate, source.clock.zone(), source.editable) {
                editors.event(session.selectedDate)
            }
        }.apply { isEnabled = source.editable || cloudCalendar?.createCalendars?.isNotEmpty() == true }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        if (cloudCalendar != null) actions.addView(calendarAction("iCloud 日历") { cloudDialogs.settings(cloudCalendar, cloudRange) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        if (f1Calendar != null) actions.addView(calendarAction("F1 赛程") { f1Dialogs.settings(f1Calendar, zone) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        agenda.addView(actions)
        calendarFiles?.let { files ->
            val fileActions = LinearLayout(context)
            fileActions.addView(calendarAction("导入 ICS") { files.choose() }, LayoutParams(0, context.dp(48), 1f))
            fileActions.addView(calendarAction("导出 ICS") { files.export(session.selectedDate) }, LayoutParams(0, context.dp(48), 1f))
            fileActions.addView(calendarAction("ICS 来源") { files.sources(session.selectedDate) }, LayoutParams(0, context.dp(48), 1f))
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
        val selectedDay = projection.first { it.date == date }
        val selected = selectedDay.entries
        selectedDay.info?.details?.takeIf { it.isNotEmpty() }?.let {
            events.addView(context.scheduleLabel(it, 16f))
        }
        birthdayLoad.warning?.let { events.addView(context.scheduleLabel(it, 16f)) }
        val unavailable = imported?.unavailable.orEmpty()
        val importStatus = importedCalendars?.loadError ?: when {
            unavailable.isNotEmpty() -> "部分 ICS 无法显示：${unavailable.joinToString()}"
            importedCalendars?.loading == true ||
                imported == null && importedCalendars?.sources?.any { it.visible } == true -> "正在读取 ICS 日程…"
            else -> null
        }
        if (importStatus != null) events.addView(context.scheduleLabel(importStatus, 16f))
        importedCalendars?.subscriptionNotice()?.let { events.addView(context.scheduleLabel(it.label, 16f)) }
        val pageSize = 40
        agendaPage = agendaPage.coerceAtMost((selected.size - 1).coerceAtLeast(0) / pageSize)
        val firstItem = agendaPage * pageSize
        if (selected.isEmpty()) events.addView(context.scheduleLabel(tr("当天没有日程", "No events on this day"), 18f))
        if (agendaPage > 0) events.addView(button(tr("上一页日程", "Previous events")) { agendaPage--; agendaScroll = null; render() })
        selected.drop(firstItem).take(pageSize).forEach { entry ->
            val note = (entry as? CalendarPageEntry.Event)?.item?.note.orEmpty()
            val label = "${entry.timeLabel(context, date, zone)} · ${entry.sourceLabel(context)}\n${entry.title}" +
                if (note.isBlank()) "" else "\n$note"
            events.addView(CalendarEntryButton(context, entry, label, false) { openCalendarEntry(date, entry) },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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
    private fun moveCalendar(amount: Long) {
        session.select(moveCalendarDate(session.selectedDate, calendarMode, amount))
        render()
    }

    private fun calendarAction(label: String, click: () -> Unit) = button(label, click).apply {
        minWidth = 0
        minimumWidth = 0
        setPadding(context.dp(3), paddingTop, context.dp(3), paddingBottom)
    }

    private fun calendarMonth(days: List<CalendarPageDay>, locale: java.util.Locale) = context.scheduleColumn().apply {
        val weekdays = LinearLayout(context)
        ScheduleProjection.weekDays(locale).forEach {
            weekdays.addView(context.scheduleLabel(it.getDisplayName(TextStyle.SHORT, locale), 16f),
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(weekdays)
        days.chunked(7).forEach { week ->
            val row = LinearLayout(context)
            week.forEach { (date, entries, info) ->
                val events = entries.filterIsInstance<CalendarPageEntry.Event>().map { it.item }
                val courses = entries.filterIsInstance<CalendarPageEntry.Course>()
                val day = button(date.dayOfMonth.toString()) { session.select(date); render() }.apply {
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    includeFontPadding = false
                    contentDescription = "Select $date"
                    val hasBirthday = events.any { it is CalendarAgendaItem.Birthday }
                    val status = listOfNotNull(
                        info?.details?.takeIf { it.isNotEmpty() },
                        if (hasBirthday) "有生日" else null,
                        if (events.isNotEmpty()) tr("${events.size} 项日程", "${events.size} events") else null,
                        if (courses.isNotEmpty()) tr("${courses.size} 门课程", "${courses.size} classes") else null,
                    )
                    androidx.core.view.ViewCompat.setStateDescription(this, status.joinToString(" · "))
                }
                row.addView(day, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                val colors = events.filterIsInstance<CalendarAgendaItem.Imported>()
                    .distinctBy { it.identity.sourceId }.take(3).map { it.color }
                    .ifEmpty { listOfNotNull(events.firstOrNull()?.color) }
                accents += {
                    val palette = PanelPalette.forMode(appearance.state.themeMode)
                    val number = date.dayOfMonth.toString() + info?.mark.orEmpty().let { if (it.isEmpty()) "" else " $it" }
                    val birthdayMark = if (events.any { it is CalendarAgendaItem.Birthday }) " 生" else ""
                    val caption = info?.compact.orEmpty()
                    val dots = colors.take(if (birthdayMark.isEmpty() && courses.isEmpty() && info?.mark.isNullOrEmpty()) 3 else 1)
                        .ifEmpty { if (events.none { it !is CalendarAgendaItem.Birthday }) emptyList() else listOf(palette.accent) }
                    val courseMark = if (courses.isEmpty()) "" else tr(" 课", " C")
                    val secondary = if (caption.isEmpty()) "" else "\n$caption"
                    day.text = SpannableString(number + (if (dots.isEmpty()) "" else " " + "•".repeat(dots.size)) + birthdayMark + courseMark + secondary).apply {
                        if (secondary.isNotEmpty()) setSpan(android.text.style.RelativeSizeSpan(.78f),
                            length - caption.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        dots.forEachIndexed { index, color ->
                            val start = number.length + 1 + index
                            setSpan(ForegroundColorSpan(color), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        if (courseMark.isNotEmpty()) setSpan(ForegroundColorSpan(palette.accent), length - secondary.length - 1, length - secondary.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    day.isSelected = date == session.selectedDate
                    day.alpha = if (YearMonth.from(date) == YearMonth.from(session.selectedDate)) 1f else .5f
                    day.backgroundTintList = null
                    day.background = GradientDrawable().apply {
                        cornerRadius = context.dp(8).toFloat()
                        setColor(if (day.isSelected) (palette.accent and 0xffffff) or 0x33000000 else android.graphics.Color.TRANSPARENT)
                        if (date == source.clock.today()) setStroke(context.dp(1), palette.accent)
                    }
                }
            }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun openCalendarEntry(date: LocalDate, entry: CalendarPageEntry, selectDate: Boolean = false) {
        if (selectDate && session.selectedDate != date) {
            session.select(date)
            render()
        }
        val zone = source.clock.zone()
        when (entry) {
            is CalendarPageEntry.Course -> editors.classDetail(entry.item)
            is CalendarPageEntry.Event -> when (val event = entry.item) {
                is CalendarAgendaItem.Imported -> importedDetails(context, appearance, event, date, zone)
                is CalendarAgendaItem.Birthday -> birthdayDialogs.details(event.occurrence.birthday.id, date, event.occurrence)
                is CalendarAgendaItem.Local -> editors.event(date, event.event)
                is CalendarAgendaItem.Cloud -> cloudCalendar?.let { cloudDialogs.details(it, event.event, event.label(context, date, zone), zone) }
                is CalendarAgendaItem.Formula1 -> f1Calendar?.let { service ->
                    service.events.firstOrNull { it.id == event.event.id }?.let {
                        f1Dialogs.details(it, zone, service.stale(it.gp.season), openF1Race?.let { open -> { open(it.gp) } })
                    }
                }
            }
        }
    }

    private fun chooseCalendarEntry(date: LocalDate, entries: List<CalendarPageEntry>) {
        if (date != session.selectedDate) {
            session.select(date)
            render()
        }
        val zone = source.clock.zone()
        val labels = entries.map { "${it.timeLabel(context, date, zone)} · ${it.sourceLabel(context)}\n${it.title}" }
        val adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, labels) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    minHeight = context.dp(56)
                    setTextColor(PanelPalette.forMode(appearance.state.themeMode).text)
                }
        }
        dismissCalendarChooser()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(context)
            .setTitle(scheduleDate(date))
            .setAdapter(adapter) { _, i -> openCalendarEntry(date, entries[i], selectDate = true) }
            .setNegativeButton(tr("关闭", "Close"), null)
            .create()
        overlapDialog = dialog
        dialog.setOnDismissListener { if (overlapDialog === dialog) overlapDialog = null }
        dialog.show()
        dialog.matchActivityBrightness()
        paintCalendarChooser(appearance.state)
    }

    private fun dismissCalendarChooser() {
        val dialog = overlapDialog
        overlapDialog = null
        dialog?.dismiss()
    }

    private fun paintCalendarChooser(state: AppearanceState) {
        overlapDialog?.window?.decorView?.let {
            it.setBackgroundColor(PanelPalette.forMode(state.themeMode).surface)
            applyAppearanceTree(it, state)
        }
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
        actions.addView(actionButton("作业／考试", ::openAcademics).apply { minimumHeight = context.dp(48) })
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

    internal fun openAcademics(dataset: String? = null) {
        fun decorate(dialog: android.app.AlertDialog) {
            dialog.matchActivityBrightness()
            dialog.window?.decorView?.let {
                it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
                applyAppearanceTree(it, appearance.state)
            }
        }
        val panel = ProductivityPanel(context, academicsData, ProductivityKind.TODO, dataset, null,
            academicsOnly = true, dateEditor = ::PanelDateEditor, dateLabel = { it.panelDeadlineLabel() }, decorate = ::decorate, decorateContent = { applyAppearanceTree(it, appearance.state) })
        val dialog = android.app.AlertDialog.Builder(context).setTitle("作业／考试").setView(panel.view)
            .setNegativeButton("关闭", null).show()
        academicsDialog = dialog
        decorate(dialog)
        dialog.setOnDismissListener { panel.close(); academicsDialog = null }
        panel.start()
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
        returnHeader.style(PanelPalette.forMode(state.themeMode))
        accents.forEach { it() }
        updateSyncButton(state)
        paintCalendarChooser(state)
        settingsDialog?.window?.decorView?.let { applyAppearanceTree(it, state) }
    }
}
