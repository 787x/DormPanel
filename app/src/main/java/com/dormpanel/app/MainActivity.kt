package com.dormpanel.app

import android.os.Bundle
import com.dormpanel.app.productivity.PanelDateEditor
import com.dormpanel.app.productivity.panelDeadlineLabel
import com.dormpanel.app.productivity.styledTodo
import com.dormpanel.app.productivity.showSavedLocalTodo
import android.content.Intent
import android.Manifest
import java.time.LocalDate
import com.dormpanel.app.today.*
import com.dormpanel.app.dashboard.ui.DashboardPageView
import com.dormpanel.app.schedule.ScheduleMode
import com.dormpanel.app.schedule.SchedulePageView
import com.dormpanel.app.schedule.ProductivityPanel
import com.dormpanel.app.schedule.ProductivityKind
import com.dormpanel.app.weather.WeatherCenterSelection
import com.dormpanel.app.weather.WeatherCenterView
import com.dormpanel.app.f1.F1CenterView
import com.dormpanel.app.f1.F1Destination
import android.os.Handler
import android.os.Looper
import android.database.ContentObserver
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.agent.*
import com.dormpanel.app.navigation.HorizontalPageLayout
import com.dormpanel.app.navigation.HorizontalPagePosition
import com.dormpanel.app.navigation.NavigationRouter
import com.dormpanel.app.navigation.PageLayoutStore
import com.dormpanel.app.navigation.PageVisit
import com.dormpanel.app.ui.PageLayoutDialog
import com.dormpanel.app.navigation.PanelPage
import com.dormpanel.app.navigation.SwipeDirection
import com.dormpanel.app.navigation.SwipeGestureDetector
import com.dormpanel.app.navigation.TopEdgeSwipeGate
import com.dormpanel.app.ui.PanelPageViewFactory
import com.dormpanel.app.ui.PageInteraction
import com.dormpanel.app.ui.hidePanelSystemBars
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree

class MainActivity : AppCompatActivity(), com.dormpanel.app.agent.AgentNavigation {
    private var resumed = false
    private val reminderPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        dashboardViewModel.reminders.changed()
    }
    private val pageLayoutStore by lazy { PageLayoutStore(this) }
    private var pageLayout = HorizontalPageLayout()
    private var router = NavigationRouter.default()
    private var pageLayoutDialog: androidx.appcompat.app.AlertDialog? = null
    private val dashboardViewModel: DashboardViewModel by viewModels()
    private val backupUi: com.dormpanel.app.dashboard.DashboardBackupUi by lazy {
        com.dormpanel.app.dashboard.DashboardBackupUi(this, dashboardViewModel.layoutBackup,
            { layoutImport.launch(arrayOf("application/json", "text/plain", "*/*")) }, layoutExport::launch)
    }
    private val layoutImport = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        backupUi.selected(uri)
    }
    private val layoutExport = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        backupUi.save(uri)
    }
    private lateinit var calendarFiles: com.dormpanel.app.calendar.CalendarFileUi
    private val calendarImportPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val replace = calendarReplacing
        calendarReplacing = false
        if (uri != null) calendarFiles.selected(uri, replace)
        else dashboardViewModel.importedCalendars.pendingImportTarget = null
    }
    private val calendarExportPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/calendar")) {
        calendarFiles.saveExport(it)
    }
    private var calendarReplacing = false
    private lateinit var scheduleImports: com.dormpanel.app.schedule.ScheduleImportUi
    private lateinit var apkImports: com.dormpanel.app.apps.ApkImportUi
    private val haLanPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) dashboardViewModel.dataSource.reconnect()
    }
    private var pendingAirPlayEnable: (() -> Unit)? = null
    private val airPlayLanPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        val enable = pendingAirPlayEnable
        pendingAirPlayEnable = null
        if (granted) enable?.invoke()
        else android.widget.Toast.makeText(this, R.string.airplay_lan_permission, android.widget.Toast.LENGTH_LONG).show()
    }

    internal fun withAirPlayNetworkPermission(enable: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingAirPlayEnable = enable
            airPlayLanPermission.launch("android.permission.ACCESS_LOCAL_NETWORK")
        } else enable()
    }
    internal fun needsHaLanPermission() = android.os.Build.VERSION.SDK_INT >= 37 &&
        checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != android.content.pm.PackageManager.PERMISSION_GRANTED

    internal fun requestHaLanPermission() {
        if (needsHaLanPermission()) haLanPermission.launch("android.permission.ACCESS_LOCAL_NETWORK")
    }

    private val apkPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) apkImports.selected(uri)
    }
    private val timetablePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scheduleImports.selected(uri)
    }
    private lateinit var pageContainer: FrameLayout
    private lateinit var pageViewFactory: PanelPageViewFactory
    private lateinit var swipeGestureDetector: SwipeGestureDetector
    private val topEdgeSwipeGate by lazy {
        TopEdgeSwipeGate(resources.getDimension(R.dimen.system_top_edge_gesture_zone))
    }
    private var reminderNavigation: AutoCloseable? = null
    private var reminderDialog: androidx.appcompat.app.AlertDialog? = null
    private lateinit var reminderCard: ReminderCard
    private var currentVisit = PageVisit(PanelPage.HOME)
    private val currentPage get() = currentVisit.page
    private var observingPageSwipe = false
    private var swallowingTouch = false
    private var detectedSwipe: SwipeDirection? = null
    private var editingDashboard = false
    private var todoAgentDialog: android.app.AlertDialog? = null
    private lateinit var agentIsland: AgentIsland

    private fun updateAgentVisibility() {
        if (!::agentIsland.isInitialized || !::blackoutView.isInitialized) return
        val dark = blackoutView.visibility == View.VISIBLE
        val visible = resumed && hasWindowFocus()
        val canDraw = visible && !dark && !editingDashboard && !transitionInProgress && !reminderCard.showing
        dashboardViewModel.agent.visibility(visible, dark, canDraw)
        agentIsland.active(canDraw, currentPage in setOf(PanelPage.HOME, PanelPage.CONTROL_CENTER))
        val center = pageContainer.getChildAt(pageContainer.childCount - 1) as? AgentCenterView
        center?.active(visible && !dark)
        if (dark || !resumed) {
            center?.closeManaged()
            todoAgentDialog?.dismiss()
            todoAgentDialog = null
        }
    }

    override fun openAgent(ref: AgentTaskRef?) = openAgent(ref, null)

    private fun openAgent(ref: AgentTaskRef?, position: HorizontalPagePosition?) {
        if (transitionInProgress) return
        if (currentPage != PanelPage.AI_CENTER) {
            dashboardViewModel.agentCenter.selected = ref
            if (ref != null) dashboardViewModel.agentCenter.tab = 0
            showPage(PageVisit(PanelPage.AI_CENTER, position, currentVisit), position?.enterGesture, animate = position != null)
        } else (pageContainer.getChildAt(pageContainer.childCount - 1) as? AgentCenterView)?.open(ref)
    }

    override fun openTodoAgent(link: AgentTodoLink, text: String) {
        val agent = dashboardViewModel.agent
        val ui = agent.currentUi()
        val palette = com.dormpanel.app.appearance.PanelPalette.forMode(dashboardViewModel.appearance.state.themeMode)
        val rows = agent.todoActions?.tasks(link).orEmpty()
        val items = listOf("从 Todo 新建托管任务") + rows.map { (host, task) -> "关联任务 · ${host.take(8)} / ${task.take(8)}" }
        android.app.AlertDialog.Builder(this).setTitle("Todo 与 AI").setItems(items.toTypedArray()) { _, index ->
            val target = rows.getOrNull(index - 1)?.let { (host, task) ->
                val endpoint = ui.hosts.values.firstOrNull { it.hostId == host }?.endpointId
                if (endpoint == null) {
                    android.widget.Toast.makeText(this, "关联任务主机当前不可用", android.widget.Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                ManagedTarget(endpoint, task)
            }
            todoAgentDialog?.dismiss()
            todoAgentDialog = openManagedAgent(lifecycleScope, agent, palette, ManagedDraft(text.lineSequence().first().take(96), text),
                target, link)
        }.setNegativeButton("关闭", null).show()
    }

    private fun returnFromAgent() {
        if (currentPage == PanelPage.AI_CENTER) returnToSource()
    }

    private fun openAgentIntent(intent: Intent) {
        val target = intent.data?.let(AgentNoticeTarget::parse) ?: return
        dashboardViewModel.agentCenter.notificationTarget = target
        resumeAgentNotification()
    }

    private fun resumeAgentNotification() {
        val state = dashboardViewModel.agentCenter
        val target = state.notificationTarget ?: return
        lifecycleScope.launch {
            val valid = dashboardViewModel.agent.notificationBinding(target.endpoint, target.host)
            while (transitionInProgress) kotlinx.coroutines.delay(32)
            if (state.notificationTarget != target) return@launch
            state.notificationTarget = null
            if (!valid || !dashboardViewModel.agent.notificationBinding(target.endpoint, target.host)) {
                android.widget.Toast.makeText(this@MainActivity, "此提醒对应的主机绑定已不可用", android.widget.Toast.LENGTH_LONG).show()
            } else if (target.task != null) {
                val snapshot = dashboardViewModel.agent.currentUi().hosts[target.endpoint]?.snapshot
                val request = snapshot?.alerts?.get(target.id)?.requestId
                if (request != null) openAgentRequest(target.task, request) else openAgent(target.task)
            } else {
                if (currentPage != PanelPage.AI_CENTER) {
                    state.selected = null
                    state.tab = 4
                    state.notificationHost = target.endpoint to target.host
                    showPage(PageVisit(PanelPage.AI_CENTER, returnTo = currentVisit), direction = null, animate = false)
                } else {
                    (pageContainer.getChildAt(pageContainer.childCount - 1) as? AgentCenterView)?.openHost(target.endpoint, target.host)
                }
            }
        }
    }

    private fun openAgentRequest(ref: AgentTaskRef, request: String) {
        openAgent(ref)
        val host = dashboardViewModel.agent.currentUi().hosts.values.firstOrNull { it.hostId == ref.host && it.current }
        val task = host?.snapshot?.tasks?.get(ref.task)
        if (host != null && task?.managed == true && task.requests.any { it.id == request }) {
            (pageContainer.getChildAt(pageContainer.childCount - 1) as? AgentCenterView)
                ?.managed(ManagedTarget(host.endpointId, ref.task, observation = true, request = request))
        }
    }

    private var weatherReturnView: View? = null
    private var f1ReturnView: View? = null
    private var transitionInProgress = false
    private var activePageInteraction: PageInteraction? = null
    private lateinit var blackoutView: View
    private val volumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { dashboardViewModel.deviceControls.refreshAudio() }
    }
    private val brightnessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { dashboardViewModel.deviceControls.refreshSystemBrightness() }
    }
    private val deviceListener: (com.dormpanel.app.device.DeviceControlState) -> Unit = { state ->
        val attributes = window.attributes
        val effective = if (state.blackout) 1 else state.brightness
        val brightness = if (state.useSystemBrightness && !state.blackout) -1f else effective / 100f
        if (attributes.screenBrightness != brightness) {
            attributes.screenBrightness = brightness
            window.attributes = attributes
        }
        if (state.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dashboardViewModel.dataSource.weatherRepository.setForeground(!state.blackout && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        blackoutView.visibility = if (state.blackout) View.VISIBLE else View.GONE
        dashboardViewModel.reminders.setBlackout(state.blackout)
        updateAgentVisibility()
        if (state.blackout) {
            cancelPageSwipe()
            reminderCard.hide()
            closeReminderDialog()
        }
        (activePageInteraction as? DashboardPageView)?.setTodayActive(resumed && !state.blackout)
        (activePageInteraction as? WeatherCenterView)?.setActive(!state.blackout &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        (activePageInteraction as? F1CenterView)?.setActive(!state.blackout &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
    }
    private val appearanceListener: (AppearanceState) -> Unit = { state ->
        pageContainer.setBackgroundColor(PanelPalette.forMode(state.themeMode).background)
        if (::agentIsland.isInitialized) agentIsland.appearance(state)
        for (index in 0 until pageContainer.childCount) applyPageAppearance(pageContainer.getChildAt(index), state)
    }

    override fun onStart() {
        super.onStart()
        dashboardViewModel.airPlay.restoreInForeground()
        dashboardViewModel.cloudCalendar.start()
        dashboardViewModel.f1Calendar.start()
        val visible = blackoutView.visibility != View.VISIBLE
        dashboardViewModel.dataSource.weatherRepository.setForeground(visible)
        (activePageInteraction as? WeatherCenterView)?.setActive(visible)
        (activePageInteraction as? F1CenterView)?.setActive(visible)
    }

    override fun onStop() {
        dashboardViewModel.cloudCalendar.stop()
        dashboardViewModel.f1Calendar.stop()
        dashboardViewModel.dataSource.weatherRepository.setForeground(false)
        (activePageInteraction as? WeatherCenterView)?.setActive(false)
        (activePageInteraction as? F1CenterView)?.setActive(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pageContainer = findViewById(R.id.page_container)
        pageLayout = pageLayoutStore.read()
        router = NavigationRouter.default(pageLayout)
        reminderCard = ReminderCard(findViewById(R.id.reminder_layer), dashboardViewModel.appearance,
            viewEvents = { events ->
                if (events.size == 1) {
                    if (!dashboardViewModel.reminders.acknowledge(setOf(events.single().id))) return@ReminderCard false
                    openReminderEvent(events.single())
                } else openReminderRecords(events.mapTo(hashSetOf()) { it.id })
                true
            }, dismissEvents = { events -> dashboardViewModel.reminders.acknowledge(events.mapTo(hashSetOf()) { it.id }) },
            onVisibilityChanged = ::updateAgentVisibility)
        agentIsland = AgentIsland(findViewById(R.id.agent_layer), dashboardViewModel.agent, ::openAgent,
            { editingDashboard }, reminderCard::contains, ::openAgentRequest)
        agentIsland.wasExpanded = savedInstanceState?.getBoolean("agent_expanded") == true
        agentIsland.appearance(dashboardViewModel.appearance.state)
        blackoutView = findViewById<View>(R.id.blackout_surface).apply {
            setOnClickListener { dashboardViewModel.deviceControls.exitBlackout() }
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) view.performClick()
                true
            }
        }
        calendarReplacing = savedInstanceState?.getBoolean("calendar_replacing") == true
        calendarFiles = com.dormpanel.app.calendar.CalendarFileUi(
            this, dashboardViewModel.schedule, dashboardViewModel.importedCalendars, dashboardViewModel.appearance,
            pick = {
                calendarReplacing = dashboardViewModel.importedCalendars.pendingImportTarget != null
                calendarImportPicker.launch(arrayOf("*/*"))
            },
            create = calendarExportPicker::launch,
        )
        scheduleImports = com.dormpanel.app.schedule.ScheduleImportUi(this, dashboardViewModel.schedule, dashboardViewModel.appearance,
            dashboardViewModel.webDav, dashboardViewModel.termProfiles, dashboardViewModel.sharedSchedule) {
            // Generic MIME allows .ics/.csv documents from providers that do not report text/calendar or text/csv.
            timetablePicker.launch(arrayOf("text/calendar", "text/csv", "text/comma-separated-values", "*/*"))
        }
        apkImports = com.dormpanel.app.apps.ApkImportUi(this, dashboardViewModel.apkInstall,
            dashboardViewModel.appearance, dashboardViewModel.webDav.settings) {
            apkPicker.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
        }
        dashboardViewModel.haRelay.attach { delivery ->
            scheduleImports.relayPreview(delivery) { outcome ->
                dashboardViewModel.haRelay.resolve(delivery.transferId, outcome)
            }
        }
        pageViewFactory = PanelPageViewFactory(
            inflater = layoutInflater,
            createAgentCenter = { AgentCenterView(this, dashboardViewModel.agent,
                dashboardViewModel.agentCenter, ::returnFromAgent, dashboardViewModel.appearance.state) },
            openAgentCenter = { openAgent() },
            configureAgentCard = { json, save -> configureAgentCard(dashboardViewModel.agent, json, save) },
            agentDashboardEditing = { editingDashboard = it; updateAgentVisibility() },
            dashboardStateHolder = dashboardViewModel.stateHolder,
            cardRegistry = dashboardViewModel.registry,
            appearance = dashboardViewModel.appearance,
            deviceControls = dashboardViewModel.deviceControls,
            startupPolicy = dashboardViewModel.startupPolicy,
            catalog = dashboardViewModel.catalog,
            backend = dashboardViewModel.dataSource,
            apps = dashboardViewModel.apps,
            schedule = dashboardViewModel.schedule,
            scheduleSession = dashboardViewModel.scheduleSession,
            importTimetable = scheduleImports::choose,
            receiveTimetable = scheduleImports::receive,
            manageTimetables = scheduleImports::sources,
            installApk = apkImports::open,
            webDavSettings = dashboardViewModel.webDav.settings,
            webDavSync = dashboardViewModel.webDav,
            scheduleViewport = dashboardViewModel.scheduleViewport,
            cloudCalendar = dashboardViewModel.cloudCalendar,
            f1Calendar = dashboardViewModel.f1Calendar,
            importedCalendars = dashboardViewModel.importedCalendars,
            calendarFiles = calendarFiles,
            sharedSchedule = dashboardViewModel.sharedSchedule,
            layoutBackup = dashboardViewModel.layoutBackup,
            openLayoutBackup = { backupUi.show() },
            diagnostics = dashboardViewModel.diagnostics,
            incomingFiles = { com.dormpanel.app.lan.IncomingManagementFiles(dashboardViewModel.schedule,
                dashboardViewModel.termProfiles, dashboardViewModel.apkInstall) },
            management = com.dormpanel.app.lan.ManagementPortal(mapOf(
                "agent" to com.dormpanel.app.lan.AgentManagement(dashboardViewModel.agent),
                "device" to com.dormpanel.app.lan.DeviceManagement(this, dashboardViewModel.deviceControls,
                    dashboardViewModel.appearance, dashboardViewModel.startupPolicy, dashboardViewModel.airPlay),
                "reminders" to com.dormpanel.app.lan.ReminderManagement(dashboardViewModel.reminders, ::previewPortalReminder),
                "dashboard" to com.dormpanel.app.lan.DashboardManagement(this, dashboardViewModel.stateHolder,
                    dashboardViewModel.registry, dashboardViewModel.catalog, dashboardViewModel.today,
                    dashboardViewModel.dataSource, dashboardViewModel.productivityData, dashboardViewModel.productivityBindings, dashboardViewModel.agent),
                "courses" to com.dormpanel.app.lan.CourseManagement(dashboardViewModel.schedule,
                    dashboardViewModel.termProfiles, dashboardViewModel.webDav, dashboardViewModel.sharedSchedule),
            ) + listOf("todo", "memo", "academic").associateWith {
                com.dormpanel.app.lan.ProductivityManagement(it, dashboardViewModel.stateHolder,
                    dashboardViewModel.productivity, dashboardViewModel.productivityData, dashboardViewModel.productivityBindings)
            }),
            today = dashboardViewModel.today,
            openToday = ::openTodayLink,
            openReminders = ::openReminderSettings,
            openReminderRecords = { openReminderRecords() },
            reminderUnread = {
                val reminders = dashboardViewModel.reminders
                val count = reminders.records()?.count { !it.read }
                count.takeIf { reminders.journalWarning() == null }
            },
            observeReminderRecords = dashboardViewModel.reminders::observeRecords,
            openCalendarSettings = { openFromControlCenter(PanelPage.CALENDAR) },
            openHomeControl = { openFromControlCenter(PanelPage.HOME_CONTROL) },
            openPageLayout = ::openPageLayout,
            onReturnHome = ::returnToSource,
            onPageGestureClaimed = ::cancelPageSwipe,
        )
        pageViewFactory.openWeather = { openWeatherCenter(it) }
        pageViewFactory.backFromWeather = ::returnFromWeather
        pageViewFactory.openF1 = { openF1Center(it) }
        swipeGestureDetector = SwipeGestureDetector(this) { detectedSwipe = it }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (transitionInProgress) return
                if (activePageInteraction?.handleBack() == true) return
                if (currentPage == PanelPage.AI_CENTER) { returnFromAgent(); return }
                if (currentPage == router.initialPage) {
                    finish()
                    return
                }

                returnToSource()
            }
        })
        val restoredVisit = PageVisit.restore(savedInstanceState?.getBundle(STATE_PAGE_VISIT)) ?: PageVisit(router.initialPage)
        pageViewFactory.weatherSelection = WeatherCenterSelection.restore(savedInstanceState?.getBundle("weather_selection"),
            dashboardViewModel.dataSource.weatherRepository.places)
        pageViewFactory.f1Selection = F1Destination.restore(savedInstanceState?.getBundle("f1_selection"))
        showPage(restoredVisit, direction = null, animate = false)
        if (savedInstanceState == null) {
            openReminderIntent(intent)
            openAgentIntent(intent)
        } else {
            savedInstanceState.getString("pending_agent_notification")?.let(android.net.Uri::parse)?.let(AgentNoticeTarget::parse)?.let {
                if (dashboardViewModel.agentCenter.notificationTarget == null) dashboardViewModel.agentCenter.notificationTarget = it
            }
            resumeAgentNotification()
        }
        dashboardViewModel.appearance.addListener(appearanceListener)
        dashboardViewModel.deviceControls.addListener(deviceListener)
        enterImmersiveMode()
    }

    private fun cancelPageSwipe() {
        if (observingPageSwipe) swipeGestureDetector.cancel()
        observingPageSwipe = false
        detectedSwipe = null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val down = action == MotionEvent.ACTION_DOWN
        if (down) {
            cancelPageSwipe()
            swallowingTouch = transitionInProgress || dashboardViewModel.deviceControls.state.blackout
            if (swallowingTouch) {
                if (dashboardViewModel.deviceControls.state.blackout) super.dispatchTouchEvent(event)
                return true
            }
        }
        if (swallowingTouch) return true
        if (dashboardViewModel.deviceControls.state.blackout) {
            cancelPageSwipe()
            return super.dispatchTouchEvent(event)
        }
        val belowSystemEdge = topEdgeSwipeGate.shouldObserve(action, event.rawY)
        if (down) {
            observingPageSwipe = belowSystemEdge &&
                !reminderCard.contains(event.rawX, event.rawY) && !agentIsland.contains(event.rawX, event.rawY) &&
                activePageInteraction?.shouldObservePageSwipe(event) != false
        } else if (observingPageSwipe && (event.pointerCount > 1 || !belowSystemEdge ||
                activePageInteraction?.shouldObservePageSwipe(event) == false)) {
            cancelPageSwipe()
        }
        if (observingPageSwipe) swipeGestureDetector.onTouchEvent(event)
        val swipe = detectedSwipe
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) cancelPageSwipe()
        if (swipe != null && swipeDestination(swipe) != null) {
            // A navigation fling owns this UP. Cancel the child stream before swapping views.
            val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            navigate(swipe)
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateAgentVisibility()
        dashboardViewModel.reminders.setPopup { reminderCard.show(it) }
        dashboardViewModel.reminders.retryJournal()
        (activePageInteraction as? DashboardPageView)?.setTodayActive(blackoutView.visibility != View.VISIBLE)
        dashboardViewModel.reminders.changed()
        dashboardViewModel.importedCalendars.subscriptions?.schedule()
        dashboardViewModel.f1Calendar.refreshOnResume()
        dashboardViewModel.apps.refresh()
        if (::apkImports.isInitialized) apkImports.refreshPermission()
        dashboardViewModel.schedule.refresh()
        dashboardViewModel.sharedSchedule.sync()
        dashboardViewModel.deviceControls.refreshAudio()
        dashboardViewModel.deviceControls.refreshSystemBrightness()
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
        contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, brightnessObserver)
        contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, brightnessObserver)
    }

    override fun onPause() {
        resumed = false
        updateAgentVisibility()
        dashboardViewModel.reminders.setPopup(null)
        reminderCard.hide()
        (activePageInteraction as? DashboardPageView)?.setTodayActive(false)
        contentResolver.unregisterContentObserver(volumeObserver)
        contentResolver.unregisterContentObserver(brightnessObserver)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
        updateAgentVisibility()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("agent_expanded", agentIsland.wasExpanded)
        outState.putString("pending_agent_notification", dashboardViewModel.agentCenter.notificationTarget?.uri()?.toString())
        outState.putBoolean("calendar_replacing", calendarReplacing)
        outState.putBundle(STATE_PAGE_VISIT, currentVisit.save())
        if (currentVisit.includes(PanelPage.WEATHER)) {
            val selection = (activePageInteraction as? WeatherCenterView)?.selection ?: pageViewFactory.weatherSelection
            outState.putBundle("weather_selection", selection.save(dashboardViewModel.dataSource.weatherRepository.places))
        }
        if (currentVisit.includes(PanelPage.F1_CENTER)) {
            val selection = (activePageInteraction as? F1CenterView)?.selection ?: pageViewFactory.f1Selection
            outState.putBundle("f1_selection", selection.save())
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        pageLayoutDialog?.dismiss()
        closeReminderDialog()
        reminderNavigation?.close()
        if (::calendarFiles.isInitialized) calendarFiles.close()
        dashboardViewModel.haRelay.detach()
        scheduleImports.close()
        apkImports.close()
        dashboardViewModel.appearance.removeListener(appearanceListener)
        dashboardViewModel.deviceControls.removeListener(deviceListener)
        for (index in 0 until pageContainer.childCount) {
            pageContainer.getChildAt(index).animate().cancel()
        }
        super.onDestroy()
    }

    private fun openPageLayout() {
        if (currentPage != PanelPage.CONTROL_CENTER || transitionInProgress || pageLayoutDialog?.isShowing == true) return
        pageLayoutDialog = PageLayoutDialog(this, PanelPalette.forMode(dashboardViewModel.appearance.state.themeMode), pageLayout) { draft ->
            if (!pageLayoutStore.save(draft)) return@PageLayoutDialog false
            pageLayout = draft
            router = NavigationRouter.default(pageLayout)
            true
        }.show().also { dialog -> dialog.setOnDismissListener { pageLayoutDialog = null } }
    }

    private fun openFromControlCenter(page: PanelPage) {
        if (currentPage != PanelPage.CONTROL_CENTER || transitionInProgress) return
        showPage(PageVisit(page, returnTo = currentVisit), direction = null, animate = false)
    }

    private fun openWeatherCenter(selection: WeatherCenterSelection, position: HorizontalPagePosition? = null) {
        if (transitionInProgress || currentVisit.includes(PanelPage.WEATHER)) return
        weatherReturnView = pageContainer.getChildAt(0)
        pageViewFactory.weatherSelection = selection
        showPage(PageVisit(PanelPage.WEATHER, position, currentVisit), position?.enterGesture, animate = position != null)
    }

    private fun openF1Center(selection: F1Destination, position: HorizontalPagePosition? = null) {
        if (transitionInProgress || currentVisit.includes(PanelPage.F1_CENTER)) return
        f1ReturnView = pageContainer.getChildAt(0)
        pageViewFactory.f1Selection = selection
        showPage(PageVisit(PanelPage.F1_CENTER, position, currentVisit), position?.enterGesture, animate = position != null)
    }

    private fun returnFromWeather() {
        if (currentPage == PanelPage.WEATHER) returnToSource()
    }

    private fun swipeDestination(direction: SwipeDirection): PanelPage? {
        if (transitionInProgress) return null
        if (currentPage in HorizontalPageLayout.choices) {
            return PanelPage.HOME.takeIf { currentVisit.horizontalReturn == direction }
        }
        return router.destination(currentPage, direction)
    }

    private fun navigate(direction: SwipeDirection) {
        val destination = swipeDestination(direction) ?: return
        if (destination == PanelPage.HOME) {
            returnToSource()
            return
        }
        val position = HorizontalPagePosition.entries.find { it.enterGesture == direction }
        when (destination) {
            PanelPage.WEATHER -> openWeatherCenter(WeatherCenterSelection(), position)
            PanelPage.F1_CENTER -> openF1Center(F1Destination(), position)
            PanelPage.AI_CENTER -> openAgent(null, position)
            else -> showPage(PageVisit(destination, position), direction, animate = true)
        }
    }

    private fun returnToSource() {
        if (transitionInProgress || currentPage == router.initialPage) return
        val source = currentVisit.returnTo ?: PageVisit(router.initialPage)
        val direction = currentVisit.horizontalReturn ?: when (currentPage) {
            PanelPage.CONTROL_CENTER, PanelPage.APPS -> router.direction(currentPage, source.page)
            else -> null
        }
        val restored = when (currentPage) {
            PanelPage.WEATHER -> weatherReturnView
            PanelPage.F1_CENTER -> f1ReturnView
            else -> null
        }
        showPage(source, direction, animate = direction != null, restored = restored)
    }

    fun openScheduleDate(date: java.time.LocalDate) {
        dashboardViewModel.scheduleSession.openTimetableDate(date)
        showPage(PanelPage.CALENDAR, null, false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openReminderIntent(intent)
        openAgentIntent(intent)
    }

    private fun openReminderIntent(intent: Intent) {
        if (intent.action != ReminderRuntime.OPEN) return
        val day = runCatching { LocalDate.parse(intent.getStringExtra("day")) }.getOrNull() ?: return
        val kind = ReminderKind.entries.firstOrNull { it.name == intent.getStringExtra("kind") } ?: return
        if (intent.data?.scheme == "dormpanel-reminder") intent.data?.lastPathSegment?.let {
            if (!dashboardViewModel.reminders.acknowledge(setOf(it))) {
                openReminderRecords(setOf(it))
                return
            }
        }
        openReminderTarget(kind, day, intent.getStringExtra("target"), intent.getStringExtra("item"), intent.getStringExtra("dataset"))
    }

    private fun openReminderEvent(event: ReminderEvent) =
        openReminderTarget(event.kind, event.day, event.target, event.itemId, event.dataset)

    private fun openReminderRecords(ids: Set<String>? = null) {
        closeReminderDialog()
        reminderDialog = showReminderRecords(this, dashboardViewModel.appearance, dashboardViewModel.reminders, ids, ::openReminderEvent)
    }

    private fun closeReminderDialog() {
        reminderDialog?.dismiss()
        reminderDialog = null
    }

    private fun openReminderTarget(kind: ReminderKind, day: LocalDate, target: String?, item: String?, dataset: String?) {
        val section = when (kind) {
            ReminderKind.COURSE -> TodaySection.COURSES
            ReminderKind.CALENDAR -> TodaySection.CALENDAR
            ReminderKind.TODO -> TodaySection.TODO
            ReminderKind.HOMEWORK, ReminderKind.EXAM -> TodaySection.ACADEMICS
        }
        reminderNavigation?.close()
        if (section == TodaySection.TODO && target?.startsWith("local:") == true) {
            openLocalReminder(target.removePrefix("local:"), item)
        } else if (item != null && section in setOf(TodaySection.TODO, TodaySection.ACADEMICS)) {
            val list = com.dormpanel.app.schedule.ProductivityTarget.decode(target)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean()
            reminderNavigation = AutoCloseable { cancelled.set(true) }
            dashboardViewModel.productivityData.load(list?.datasetId ?: dataset) { result ->
                if (cancelled.get() || isFinishing || isDestroyed) return@load
                val content = result.getOrNull()?.content
                val readable = if (section == TodaySection.TODO)
                    content?.tasks?.any { it.id == item && it.listId == list?.recordId } == true
                else content?.academics?.any { it.id == item } == true
                if (!readable) reminderUnavailable()
                else if (section == TodaySection.ACADEMICS) openAcademicPage(day, dataset)
                else openTodayLink(TodayLink(section, day, target))
            }
        } else {
            openTodayLink(TodayLink(section, day, target))
            if (item != null) checkScheduleReminder(section, day, item, dataset)
        }
    }

    private fun reminderUnavailable() {
        android.widget.Toast.makeText(this, "原事项已删除、已改期或暂不可读取", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun checkScheduleReminder(section: TodaySection, day: LocalDate, item: String, dataset: String?) {
        val source = dashboardViewModel.schedule
        val zone = java.time.ZoneId.systemDefault()
        val state = source.state
        if (source.error) {
            reminderUnavailable()
            return
        }
        if (!source.ready || source.applyingSnapshot) return
        val exists = if (section == TodaySection.COURSES) {
            state.sync?.datasetId == dataset &&
                com.dormpanel.app.schedule.ScheduleProjection.week(state, day.minusDays(day.dayOfWeek.value - 1L), zone)
                    .any { it.entry.id == item && it.start.atZone(zone).toLocalDate() == day }
        } else {
            val window = dashboardViewModel.todayAgenda.read(day, day, zone, java.time.Instant.now())
            if (window.loading) return
            window.items.any { reminderCalendarTarget(it.identity) == item }
        }
        if (!exists) reminderUnavailable()
    }

    private fun previewPortalReminder(done: (Boolean, String) -> Unit): () -> Unit {
        val layer = FrameLayout(this).apply { minimumHeight = 245 * resources.displayMetrics.density.toInt().coerceAtLeast(1) }
        val preview = ReminderCard(layer, dashboardViewModel.appearance, { true }, { true })
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("应用内提醒预览").setView(layer)
            .setPositiveButton("关闭", null).create()
        var shown = false
        dialog.setOnDismissListener {
            preview.hide()
            done(shown, if (shown) "示例提醒卡片已显示" else "示例提醒卡片未显示")
        }
        dialog.show()
        layer.post {
            if (dialog.isShowing) {
                val now = java.time.Instant.now()
                shown = preview.show(listOf(ReminderEvent("portal-preview", ReminderKind.COURSE, "高等数学",
                    "教学楼 203", LocalDate.now(), now.plusSeconds(900), now, now, false, null, null, null)), preview = true)
                if (!shown) dialog.dismiss()
            }
        }
        return { dialog.dismiss() }
    }

    private fun openReminderSettings() {
        closeReminderDialog()
        reminderDialog = showReminderSettings(this, dashboardViewModel.appearance, dashboardViewModel.reminders) {
            reminderPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openLocalReminder(owner: String, item: String?) {
        val dashboard = dashboardViewModel.stateHolder
        val todos = dashboardViewModel.productivity
        val run = Runnable {
            if (!dashboard.state.loaded || !todos.ready && !todos.error) return@Runnable
            reminderNavigation?.close()
            reminderNavigation = null
            if (item != null && (todos.error || todos.state(owner).todos.none { it.id == item })) {
                reminderUnavailable()
                return@Runnable
            }
            if (currentPage != PanelPage.HOME) showPage(PanelPage.HOME, null, false)
            if ((activePageInteraction as? DashboardPageView)?.openLocalTodo(owner) != true) {
                val dialog = showSavedLocalTodo(this, owner, dashboardViewModel.appearance, ::openReminderSettings)
                reminderNavigation = AutoCloseable { dialog.dismiss() }
            }
        }
        val refresh = { pageContainer.removeCallbacks(run); pageContainer.post(run); Unit }
        val layoutChanged: (com.dormpanel.app.dashboard.DashboardUiState) -> Unit = { refresh() }
        reminderNavigation = AutoCloseable {
            dashboard.removeListener(layoutChanged)
            todos.unsubscribe(owner, refresh)
            pageContainer.removeCallbacks(run)
        }
        todos.subscribe(owner, refresh)
        dashboard.addListener(layoutChanged)
    }

    private fun openTodayLink(link: TodayLink) {
        val session = dashboardViewModel.scheduleSession
        when (link.section) {
            TodaySection.COURSES -> {
                session.openTimetableDate(link.date)
                showPage(PanelPage.CALENDAR, null, false)
            }
            TodaySection.CALENDAR -> {
                session.select(link.date)
                session.mode = ScheduleMode.CALENDAR
                showPage(PanelPage.CALENDAR, null, false)
            }
            TodaySection.ACADEMICS -> openAcademicPage(link.date)
            TodaySection.WEATHER -> Unit
            TodaySection.HOME -> showPage(PanelPage.HOME_CONTROL, null, false)
            TodaySection.TODO -> {
                val source = link.todo ?: return
                if (source.startsWith("local:")) {
                    if (currentPage != PanelPage.HOME) showPage(PanelPage.HOME, null, false)
                    (activePageInteraction as? DashboardPageView)?.openLocalTodo(source.removePrefix("local:"))
                } else {
                    val target = com.dormpanel.app.schedule.ProductivityTarget.decode(source) ?: return
                    val panel = ProductivityPanel(this, dashboardViewModel.productivityData, ProductivityKind.TODO,
                        target.datasetId, target.recordId, fixed = true,
                        dateEditor = ::PanelDateEditor,
                        dateLabel = { it.panelDeadlineLabel() },
                        todoText = { title, plan, completed ->
                            styledTodo(title, plan, completed, dashboardViewModel.appearance.state.themeMode,
                                java.time.Instant.now(), java.time.ZoneId.systemDefault(), stacked = true)
                        },
                        decorateContent = { applyAppearanceTree(it, dashboardViewModel.appearance.state) })
                    val dialog = android.app.AlertDialog.Builder(this).setTitle("共享待办").setView(panel.view)
                        .setNegativeButton("关闭", null).show()
                    dialog.setOnDismissListener { panel.close() }
                    panel.start()
                }
            }
        }
    }

    private fun openAcademicPage(day: LocalDate, dataset: String? = null) {
        dashboardViewModel.scheduleSession.openTimetableDate(day)
        showPage(PanelPage.CALENDAR, null, false)
        (activePageInteraction as? SchedulePageView)?.openAcademics(dataset)
    }

    private fun showPage(page: PanelPage, direction: SwipeDirection?, animate: Boolean) =
        showPage(PageVisit(page), direction, animate)

    private fun showPage(visit: PageVisit, direction: SwipeDirection?, animate: Boolean, restored: View? = null) {
        cancelPageSwipe()
        if (transitionInProgress) {
            // An external deep link can supersede an animation. Keep only its current destination.
            while (pageContainer.childCount > 1) {
                val outgoing = pageContainer.getChildAt(0)
                outgoing.animate().cancel()
                pageContainer.removeView(outgoing)
            }
            pageContainer.getChildAt(0).apply { animate().cancel(); alpha = 1f; translationX = 0f; translationY = 0f }
            transitionInProgress = false
        }
        val page = visit.page
        if (!visit.includes(PanelPage.WEATHER)) weatherReturnView = null
        if (!visit.includes(PanelPage.F1_CENTER)) f1ReturnView = null
        val previousView = pageContainer.getChildAt(pageContainer.childCount - 1)
        (previousView as? DashboardPageView)?.setTodayActive(false)
        (previousView as? AgentCenterView)?.active(false)
        (previousView as? F1CenterView)?.setActive(false)
        (previousView as? WeatherCenterView)?.let {
            pageViewFactory.weatherSelection = it.selection
            it.setActive(false)
        }
        if (page != PanelPage.HOME) editingDashboard = false
        val nextView = restored ?: pageViewFactory.create(page, pageContainer, visit.returnTo?.page == PanelPage.CONTROL_CENTER)
        nextView.alpha = 1f
        nextView.translationX = 0f
        nextView.translationY = 0f
        activePageInteraction = nextView as? PageInteraction
        activePageInteraction?.setHorizontalReturn(visit.horizontalReturn)
        (nextView as? DashboardPageView)?.setPageLayout(pageLayout)
        applyPageAppearance(nextView, dashboardViewModel.appearance.state)
        (nextView as? WeatherCenterView)?.setActive(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
            blackoutView.visibility != View.VISIBLE)
        (nextView as? F1CenterView)?.setActive(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
            blackoutView.visibility != View.VISIBLE)
        (nextView as? DashboardPageView)?.setTodayActive(resumed && blackoutView.visibility != View.VISIBLE)
        currentVisit = visit

        if (!animate || previousView == null || direction == null) {
            pageContainer.removeAllViews()
            pageContainer.addView(nextView)
            transitionInProgress = false
            updateAgentVisibility()
            return
        }

        transitionInProgress = true
        val travel = resources.getDimension(R.dimen.page_transition_distance)
        val (startX, startY) = direction.offset(travel)
        nextView.alpha = 0f
        nextView.translationX = startX
        nextView.translationY = startY
        pageContainer.addView(nextView)
        updateAgentVisibility()

        previousView.animate()
            .alpha(0f)
            .translationX(-startX)
            .translationY(-startY)
            .setDuration(TRANSITION_DURATION_MS)
            .start()
        nextView.animate()
            .alpha(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(TRANSITION_DURATION_MS)
            .withEndAction {
                if (previousView.parent === pageContainer) pageContainer.removeView(previousView)
                transitionInProgress = false
                updateAgentVisibility()
            }
            .start()
    }

    private fun applyPageAppearance(view: View, state: AppearanceState) {
        view.setBackgroundColor(PanelPalette.forMode(state.themeMode).background)
        applyAppearanceTree(view, state)
    }

    private fun enterImmersiveMode() = window.hidePanelSystemBars()

    private fun SwipeDirection.offset(distance: Float): Pair<Float, Float> = when (this) {
        SwipeDirection.LEFT -> distance to 0f
        SwipeDirection.RIGHT -> -distance to 0f
        SwipeDirection.UP -> 0f to distance
        SwipeDirection.DOWN -> 0f to -distance
    }

    private companion object {
        const val STATE_PAGE_VISIT = "page_visit"
        const val TRANSITION_DURATION_MS = 160L
    }
}
