package com.dormpanel.app.schedule

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import com.dormpanel.app.calendar.Birthday
import com.dormpanel.app.calendar.BirthdayDialogs
import com.dormpanel.app.calendar.BirthdayStore
import com.dormpanel.app.calendar.CalendarDisplaySettings
import com.dormpanel.app.calendar.birthdayWindow
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.calendar.importedDetails
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.f1.F1CalendarService
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.icloud.CardCalendars
import com.dormpanel.app.icloud.CloudCalendarDialogs
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.stripe
import java.time.Instant

class ScheduleCatalog(private val context: Context) : CardCatalog {
    override val candidates = listOf("calendar" to "Calendar", "timetable" to "Timetable", "schedule_today" to context.getString(R.string.schedule_today), "schedule_recent" to context.getString(R.string.schedule_recent)).map { (key, label) ->
        CardAddCandidate(key, CardCategory.PRODUCTIVITY, key, label, "Local offline schedule", "{}")
    }
    override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
    override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
}
class ScheduleCardProvider(override val typeKey: String, private val source: ScheduleSource,
    private val appearance: AppearanceController, private val cloudCalendar: CloudCalendarService? = null,
    private val f1Calendar: F1CalendarService? = null,
    private val importedCalendars: ImportedCalendars? = null) : DashboardCardProvider {
    init { require(typeKey == "calendar" || typeKey == "timetable") }
    override val displayMetadata = CardDisplayMetadata(typeKey, "", if (typeKey == "calendar") R.string.schedule_calendar else R.string.schedule_timetable, R.string.productivity_local)
    override val sizePolicy = ExplicitCardSizePolicy(listOf(CardSize(2, 1), CardSize(2, 2), CardSize(3, 2)))
    override val defaultSize = CardSize(2, 2)
    override fun createView(context: Context): View = ScheduleCardView(context, appearance, source, typeKey, cloudCalendar, f1Calendar, importedCalendars)
    override fun bind(view: View, card: PlacedCard, interactions: CardInteractionScope) = (view as ScheduleCardView).bind(card, interactions)
}
@SuppressLint("ViewConstructor")
class ScheduleCardView(context: Context, appearance: AppearanceController, private val source: ScheduleSource,
    private val kind: String, private val cloudCalendar: CloudCalendarService? = null,
    private val f1Calendar: F1CalendarService? = null,
    private val importedCalendars: ImportedCalendars? = null) : DashboardCardView(context, appearance) {
    private val heading = label(18f, true)
    private val status = label(18f, true)
    private val content = column()
    private val editors = ScheduleEditors(context, source, appearance) { interactions.enabled }
    private val cloudDialogs = CloudCalendarDialogs(context, appearance)
    private val f1Dialogs = F1CalendarDialogs(context, appearance)
    private val birthdays by lazy { BirthdayStore(context) }
    private val dateSettings by lazy { CalendarDisplaySettings(context) }
    private val birthdayDialogs by lazy { BirthdayDialogs(context, appearance, birthdays) }
    private val dateListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != "week" && key != "courses") cloudListener()
    }
    private var settings = CardCalendars()
    private var cloudBoundary: Instant? = null
    private val display = ScheduleDisplay(this, source, ::refresh) {
        val local = ScheduleProjection.nextBoundary(source.state, source.clock)
        val expiry = if (kind == "calendar") importedCalendars?.subscriptionExpiry() else null
        listOfNotNull(local, cloudBoundary, expiry).minOrNull() ?: local
    }
    private val renderCloud = Runnable { if (visible && windowVisibility == VISIBLE) display.refresh() }
    private val cloudListener: () -> Unit = { removeCallbacks(renderCloud); postOnAnimation(renderCloud) }
    private var visible = false
    init { heading.maxLines = 1; status.maxLines = 1; addView(heading); addView(status); addView(content) }
    override fun onBound(previous: PlacedCard?) {
        if (kind == "calendar" && previous?.configurationJson != card.configurationJson) settings = CardCalendars.decode(card.configurationJson)
        if (!interactions.enabled) { cloudDialogs.close(); f1Dialogs.close(); if (kind == "calendar") birthdayDialogs.close() }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cloudCalendar?.addListener(cloudListener)
        f1Calendar?.addListener(cloudListener)
        importedCalendars?.addListener(cloudListener)
        if (kind == "calendar") { birthdays.listen(dateListener); dateSettings.listen(dateListener) }
        display.visibility(isShown)
    }
    override fun onDetachedFromWindow() {
        cloudCalendar?.removeListener(cloudListener)
        f1Calendar?.removeListener(cloudListener)
        importedCalendars?.removeListener(cloudListener)
        if (kind == "calendar") { birthdays.unlisten(dateListener); dateSettings.unlisten(dateListener); birthdayDialogs.close() }
        f1Dialogs.close()
        cloudCalendar?.watch(this, null)
        removeCallbacks(renderCloud)
        display.visibility(false)
        editors.close()
        cloudDialogs.close()
        super.onDetachedFromWindow()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (!isVisible) cloudCalendar?.watch(this, null)
        display.visibility(isVisible)
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) cloudCalendar?.watch(this, null)
        display.visibility(visible && visibility == VISIBLE)
    }
    override fun render() {
        val clock = source.clock
        val cloudConnected = cloudCalendar?.connected == true
        val calendarTitle = if (cloudConnected) context.scheduleText("日历", "Calendar") else "Calendar"
        heading.text = "${if (kind == "calendar") calendarTitle else "Timetable"} · ${scheduleDate(clock.today())}"
        content.removeAllViews()
        val limit = ScheduleProjection.cardLimit(card.size.columnSpan, card.size.rowSpan)
        val large = card.size.rowSpan > 1
        fun line(text: String, color: Int? = null, open: (() -> Unit)? = null) {
            content.addView(context.scheduleLabel(text, if (large) 19f else 18f).apply {
                maxLines = if (large && card.size.columnSpan == 2) 2 else 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(if (color == null) 0 else context.dp(7), context.dp(3), 0, 0)
                color?.let { foreground = stripe(it, context.dp(3)) }
                if (open != null && interactions.enabled) setOnClickListener {
                    interactions.claimGesture()
                    open()
                }
            })
        }
        if (kind == "calendar") {
            val info = dateSettings.dateInfo(clock.today())
            val decoration = listOf(info.mark, info.compact).filter { it.isNotEmpty() }.joinToString(" ")
            val dateHeading = "$calendarTitle · ${scheduleDate(clock.today())}"
            heading.text = if (decoration.isEmpty()) dateHeading else "$dateHeading · $decoration"
            heading.contentDescription = listOf(dateHeading, info.details).filter { it.isNotEmpty() }.joinToString(" · ")
            val range = recentCloudRange(clock, settings.selected)
            if (visible && windowVisibility == VISIBLE && isAttachedToWindow && !interactions.isResizePreview) cloudCalendar?.watch(this, range)
            val imported = if (visible && !interactions.isResizePreview) importedCalendars?.window(
                clock.today(), clock.today().plusDays(13), clock.zone()
            ) else null
            val birthdayLoad = birthdays.load()
            val events = agenda(limit, imported?.events.orEmpty(), birthdayLoad.records)
            cloudBoundary = events.mapNotNull { if (it is CalendarAgendaItem.Formula1) it.start.plusMillis(1) else it.end }.filter { it > clock.instant() }.minOrNull()
            val stale = cloudCalendar?.hasStaleData(range) == true
            status.text = if (cloudConnected) {
                if (events.isEmpty()) context.scheduleText("近期没有日程", "No upcoming events") else context.scheduleText("近期日程", "Upcoming events")
            } else if (events.isEmpty()) "No upcoming events" else "Upcoming events"
            val staleLabel = "iCloud 缓存可能过期"
            val notice = if (cloudCalendar?.selectionNeedsReview(settings.selected) == true) "iCloud 请重新选择日历"
                else if (stale) staleLabel
                else if (!imported?.unavailable.isNullOrEmpty() || importedCalendars?.loadError != null) "部分 ICS 暂不可用"
                else importedCalendars?.subscriptionNotice()?.let { if (large) it.label else it.compact }
            if (notice != null) {
                if (large) status.append(" · $notice")
                else heading.text = "$calendarTitle · $notice"
            }
            events.forEach { event ->
                val time = event.label(context, clock.today(), clock.zone(), compact = true)
                val title = when (event) {
                    is CalendarAgendaItem.Formula1 -> "F1 · ${event.title}"
                    is CalendarAgendaItem.Imported -> "${event.title} · ${event.source}"
                    is CalendarAgendaItem.Cloud -> "${event.title} · ${event.source}"
                    is CalendarAgendaItem.Local -> event.title
                    is CalendarAgendaItem.Birthday -> event.title + event.occurrence.age?.let { " · ${it}岁" }.orEmpty()
                }
                val open: (() -> Unit)? = when (event) {
                    is CalendarAgendaItem.Formula1 -> { { openF1(event.event) } }
                    is CalendarAgendaItem.Birthday -> { { openBirthday(event) } }
                    else -> null
                }
                val color = event.color ?: PanelPalette.forMode(appearance.state.themeMode).accent
                if (large) line("$time  $title", color, open) else {
                    status.text = time
                    line(title, color, open)
                }
            }
            if (birthdayLoad.invalidCount > 0) {
                status.text = "有生日无法读取 · ${status.text}"
                status.contentDescription = birthdayLoad.warning
            } else status.contentDescription = null
        } else {
            val projection = ScheduleProjection.timetableCard(source.state, clock, card.size.columnSpan, card.size.rowSpan)
            status.text = when (projection.status) { ClassStatus.CURRENT -> "Current class"; ClassStatus.NEXT_TODAY -> "Next class today"; ClassStatus.NO_MORE_TODAY -> "No more classes today" }
            projection.occurrences.forEach { occurrence ->
                val entry = occurrence.entry
                if (!large) { status.text = "${status.text} · ${context.scheduleTime(entry.startMinute)}"; line(entry.title) }
                else line("${if (occurrence.date != clock.today()) "${occurrence.date.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, clock.locale())} · " else ""}${context.scheduleTime(entry.startMinute)}–${context.scheduleTime(entry.endMinute)}  ${entry.title}${if (entry.location.isNotBlank()) " · ${entry.location}" else ""}")
            }
        }
        if (!source.ready || source.error || source.state.invalidRecords > 0) status.text = if (source.error) "Storage error · changes may be unsaved" else if (!source.ready) "Loading…" else "Invalid stored records hidden"
        if (!interactions.enabled) editors.close()
        applyAppearance(appearance.state)
    }
    override fun applyAppearance(state: AppearanceState) { super.applyAppearance(state); applyAppearanceTree(content, state) }
    private fun openF1(event: F1Event) {
        val service = f1Calendar ?: return
        val current = service.events.firstOrNull { it.id == event.id } ?: return
        f1Dialogs.details(current, source.clock.zone(), service.stale(current.gp.season))
    }

    private fun agenda(
        limit: Int, imported: List<CalendarAgendaItem.Imported>, records: List<Birthday>,
    ): List<CalendarAgendaItem> {
        val day = source.clock.today()
        val zone = source.clock.zone()
        val instances = birthdayWindow(records, day, day.plusDays(13))
            .map { CalendarAgendaItem.Birthday(it, zone) }.toList()
        return recentAgenda(source, cloudCalendar, settings.selected, limit, f1Calendar?.events.orEmpty(), imported,
            instances, dateSettings.shows(CalendarDisplaySettings.Option.BIRTHDAYS))
    }

    private fun openBirthday(event: CalendarAgendaItem.Birthday) =
        birthdayDialogs.details(event.occurrence.birthday.id, event.occurrence.date, event.occurrence)

    override fun primaryAction() {
        if (!interactions.enabled) return
        interactions.claimGesture()
        if (kind == "calendar") {
            val day = source.clock.today()
            val zone = source.clock.zone()
            val imported = importedCalendars?.window(day, day.plusDays(13), zone)
            when (val event = agenda(1, imported?.events.orEmpty(), birthdays.load().records).firstOrNull()) {
                is CalendarAgendaItem.Imported -> importedDetails(context, appearance, event, day, zone)
                is CalendarAgendaItem.Birthday -> openBirthday(event)
                is CalendarAgendaItem.Formula1 -> openF1(event.event)
                is CalendarAgendaItem.Cloud -> cloudCalendar?.let {
                    cloudDialogs.details(it, event.event, event.label(context, day, source.clock.zone()), source.clock.zone())
                }
                is CalendarAgendaItem.Local -> if (source.ready) editors.event(day, event.event)
                null -> if (source.ready) editors.event(day)
            }
        } else if (source.ready) {
            val occurrence = ScheduleProjection.occurrences(source.state, source.clock).firstOrNull()
            if (occurrence != null) editors.classDetail(occurrence) else editors.entry(null)
        }
    }
}
