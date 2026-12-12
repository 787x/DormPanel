package com.dormpanel.app.ui

import android.view.LayoutInflater
import com.dormpanel.app.f1.F1CenterView
import com.dormpanel.app.f1.F1Destination
import com.dormpanel.app.f1.F1Section
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.dormpanel.app.R
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.card.DashboardCardRegistry
import com.dormpanel.app.dashboard.ui.DashboardPageView
import com.dormpanel.app.navigation.PanelPage
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.dashboard.catalog.CardCatalog
import com.dormpanel.app.diagnostics.DeviceDiagnostics

internal class PanelPageViewFactory(
    private val inflater: LayoutInflater,
    private val dashboardStateHolder: DashboardStateHolder,
    private val cardRegistry: DashboardCardRegistry,
    private val onPageGestureClaimed: () -> Unit,
    private val onReturnHome: () -> Unit,
    private val appearance: AppearanceController,
    private val deviceControls: com.dormpanel.app.device.DeviceControlController,
    private val startupPolicy: com.dormpanel.app.startup.StartupPolicy,
    private val catalog: CardCatalog,
    private val backend: com.dormpanel.app.ha.DashboardBackend,
    private val apps: com.dormpanel.app.apps.AndroidInstalledApps,
    private val schedule: com.dormpanel.app.schedule.ScheduleSource,
    private val scheduleSession: com.dormpanel.app.schedule.ScheduleSession,
    private val importTimetable: () -> Unit,
    private val receiveTimetable: () -> Unit,
    private val manageTimetables: () -> Unit,
    private val installApk: () -> Unit = {},
    private val webDavSettings: com.dormpanel.app.schedule.WebDavSettings? = null,
    private val webDavSync: com.dormpanel.app.schedule.WebDavSyncController? = null,
    private val scheduleViewport: com.dormpanel.app.schedule.ScheduleViewport = com.dormpanel.app.schedule.ScheduleViewport(),
    private val sharedSchedule: com.dormpanel.app.schedule.SharedScheduleController,
    private val cloudCalendar: com.dormpanel.app.icloud.CloudCalendarService? = null,
    private val importedCalendars: com.dormpanel.app.calendar.ImportedCalendars? = null,
    private val calendarFiles: com.dormpanel.app.calendar.CalendarFileUi? = null,
    private val layoutBackup: com.dormpanel.app.dashboard.DashboardBackupService? = null,
    private val openLayoutBackup: (() -> Unit)? = null,
    private val diagnostics: DeviceDiagnostics? = null,
    private val openCalendarSettings: (() -> Unit)? = null,
    private val today: com.dormpanel.app.today.TodayController? = null,
    private val openToday: (com.dormpanel.app.today.TodayLink) -> Unit = {},
    private val openReminders: (() -> Unit)? = null,
    private val openReminderRecords: (() -> Unit)? = null,
    private val reminderUnread: () -> Int? = { 0 },
    private val observeReminderRecords: ((() -> Unit) -> AutoCloseable)? = null,
    private val f1Calendar: com.dormpanel.app.f1.F1CalendarService? = null,
    private val management: com.dormpanel.app.lan.ManagementPortal? = null,
    private val createAgentCenter: () -> View,
    private val openAgentCenter: () -> Unit,
    private val openHomeControl: () -> Unit,
    private val openPageLayout: () -> Unit,
    private val configureAgentCard: (String, (String) -> Boolean) -> Unit,
    private val agentDashboardEditing: (Boolean) -> Unit,
    private val incomingFiles: (() -> com.dormpanel.app.lan.IncomingManagementFiles)? = null,
) {
    private val portal = if (webDavSettings != null && webDavSync != null)
        com.dormpanel.app.lan.SettingsPortal(inflater.context, backend, webDavSettings, webDavSync,
            cloudCalendar = cloudCalendar, importedCalendars = importedCalendars, f1Calendar = f1Calendar,
            localCalendar = schedule, backup = layoutBackup,
            diagnosticSnapshot = diagnostics?.let { source -> { source.snapshot(true, refresh = true) } },
            management = management, incomingFiles = incomingFiles) else null
    private val openPortal: (() -> Unit)? = portal?.let { shared -> { shared.show() } }
    private val closePortal: () -> Unit = { portal?.close() }

    internal var openWeather: (com.dormpanel.app.weather.WeatherCenterSelection) -> Unit = {}
    internal var weatherSelection = com.dormpanel.app.weather.WeatherCenterSelection(legacy = true)
    internal var backFromWeather: () -> Unit = {}
    internal var openF1: (F1Destination) -> Unit = {}
    internal var f1Selection = F1Destination()

    fun create(page: PanelPage, parent: ViewGroup, backToControlCenter: Boolean): View {
        if (page == PanelPage.AI_CENTER) return createAgentCenter()
        if (page == PanelPage.F1_CENTER) return F1CenterView(inflater.context, appearance,
            checkNotNull(f1Calendar).repository, f1Selection, onReturnHome, openReminders)
        if (page == PanelPage.WEATHER) return com.dormpanel.app.weather.WeatherCenterView(inflater.context, backend, appearance,
            weatherSelection, backFromWeather, openPortal = openPortal, closePortal = closePortal)
        if (page == PanelPage.CALENDAR) return com.dormpanel.app.schedule.SchedulePageView(inflater.context, schedule, scheduleSession, appearance, onReturnHome, importTimetable, receiveTimetable, manageTimetables, scheduleViewport, sharedSchedule, cloudCalendar, f1Calendar, importedCalendars, calendarFiles,
            portal?.let { it::showCalendar }, backToControlCenter).apply {
                openF1Race = { gp -> openF1(F1Destination(F1Section.SCHEDULE, gp.season, gp.id)) }
            }
        if (page == PanelPage.APPS) return com.dormpanel.app.apps.AppsPageView(inflater.context, apps, apps.icons, appearance, onReturnHome, installApk)
        if (page == PanelPage.HOME_CONTROL) return com.dormpanel.app.home.HomeControlView(inflater.context, backend, appearance, onPageGestureClaimed, openPortal, closePortal, onReturnHome, backToControlCenter)
        if (page == PanelPage.CONTROL_CENTER) return ControlCenterView(
            context = inflater.context,
            appearance = appearance,
            device = deviceControls,
            onGestureClaimed = onPageGestureClaimed,
            backend = backend,
            startupPolicy = startupPolicy,
            webDavSettings = webDavSettings,
            webDavSync = webDavSync,
            showPortal = portal?.let { it::show },
            openLayoutBackup = openLayoutBackup,
            openReminders = openReminders,
            openReminderRecords = openReminderRecords,
            reminderUnread = reminderUnread,
            observeReminderRecords = observeReminderRecords,
            openCalendarSettings = openCalendarSettings,
            diagnosticSnapshot = diagnostics?.let { source -> { source.snapshot(portal?.isActive() == true, refresh = true) } },
            closePortal = closePortal,
            onReturnHome = onReturnHome,
            openHomeControl = openHomeControl,
            openPageLayout = openPageLayout,
            openAgentCenter = openAgentCenter,
            openWeatherCenter = { openWeather(com.dormpanel.app.weather.WeatherCenterSelection()) },
            openF1Center = f1Calendar?.let { { openF1(F1Destination()) } },
        )
        if (page == PanelPage.HOME) {
            return (inflater.inflate(R.layout.view_home_page, parent, false) as DashboardPageView).apply {
                agentSettings = configureAgentCard
                onDashboardEditing = agentDashboardEditing
                setWeatherNavigation { openWeather(com.dormpanel.app.weather.WeatherCenterSelection.fromCard(it)) }
                f1Calendar?.repository?.let { bindF1(it, openF1) }
                bind(dashboardStateHolder, cardRegistry, onPageGestureClaimed, catalog, appearance, backend, cloudCalendar)
                today?.let { bindToday(it, openToday) }
            }
        }

        val view = inflater.inflate(R.layout.view_placeholder_page, parent, false)
        val content = contentFor(page)
        view.findViewById<TextView>(R.id.page_eyebrow).setText(content.eyebrow)
        view.findViewById<TextView>(R.id.page_title).setText(content.title)
        view.findViewById<TextView>(R.id.page_description).setText(content.description)
        view.findViewById<TextView>(R.id.return_hint).setText(content.returnHint)
        return view
    }

    private fun contentFor(page: PanelPage): PageContent = when (page) {
        PanelPage.APPS -> PageContent(
            R.string.apps_eyebrow,
            R.string.apps_title,
            R.string.apps_description,
            R.string.apps_return_hint,
        )
        PanelPage.CONTROL_CENTER -> PageContent(
            R.string.control_center_eyebrow,
            R.string.control_center_title,
            R.string.control_center_description,
            R.string.control_center_return_hint,
        )
        PanelPage.CALENDAR -> PageContent(
            R.string.calendar_eyebrow,
            R.string.calendar_title,
            R.string.calendar_description,
            R.string.calendar_return_hint,
        )
        PanelPage.HOME_CONTROL -> PageContent(
            R.string.home_control_eyebrow,
            R.string.home_control_title,
            R.string.home_control_description,
            R.string.home_control_return_hint,
        )
        PanelPage.HOME, PanelPage.WEATHER, PanelPage.AI_CENTER, PanelPage.F1_CENTER -> error("Page uses its dedicated layout")
    }

    private data class PageContent(
        val eyebrow: Int,
        val title: Int,
        val description: Int,
        val returnHint: Int,
    )
}
