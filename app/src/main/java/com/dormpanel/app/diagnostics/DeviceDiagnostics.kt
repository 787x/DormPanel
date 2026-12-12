package com.dormpanel.app.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.dormpanel.app.BuildConfig
import com.dormpanel.app.airplay.AirPlayPhase
import com.dormpanel.app.airplay.label
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.DashboardRestoreOutcome
import com.dormpanel.app.dashboard.DashboardRestoreStatus
import com.dormpanel.app.weather.QWeatherStatistics
import com.dormpanel.app.ha.BackendMode
import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.lan.LanAddress
import com.dormpanel.app.schedule.SharedLocalRead
import com.dormpanel.app.schedule.SharedMode
import com.dormpanel.app.schedule.SharedSchedulePresentation
import com.dormpanel.app.weather.WeatherNetworkStatus
import com.dormpanel.app.weather.WeatherSnapshot
import com.dormpanel.app.weather.WeatherSourceRef
import com.dormpanel.app.weather.WeatherState
import com.dormpanel.app.today.ReminderDiagnostics
import com.dormpanel.app.today.ReminderRecordState
import com.dormpanel.app.agent.diagnostics
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class Health(val title: String) {
    ERROR("故障"), NOTICE("需注意"), UNKNOWN("无法判断"), OK("正常"), UNCONFIGURED("未配置"),
}

internal enum class DiagnosticModule(val title: String) {
    DEVICE("应用与本机"), NETWORK("网络与扫码配置"), HA("Home Assistant"), WEATHER("天气"),
    SYNC("WebDAV 与共享课表"), CALENDAR("日历与课程"), AIRPLAY("AirPlay"), LAYOUT("桌面布局备份与恢复"),
    AGENT("AI 智能体"), REMINDERS("X08E 提醒"), FACTORY("小米原厂能力"),
}

internal data class DiagnosticRow(val title: String, val health: Health, val detail: String, val updated: Long = 0,
    val module: DiagnosticModule = DiagnosticModule.DEVICE) {
    fun render(): String = "$title · ${health.title}\n$detail" +
        if (updated > 0) "\n最近记录 ${diagnosticTime(updated)}" else ""
}

internal data class DiagnosticSnapshot(val capturedAt: Long, val rows: List<DiagnosticRow>) {
    val modules = rows.groupBy { it.module }.map { (module, rows) -> DiagnosticSection(module, rows) }
        .sortedBy { it.health }

    fun report() = "DormPanel 脱敏诊断报告\n采集时间 ${diagnosticTime(capturedAt)}\n\n" +
        rows.joinToString("\n\n", transform = DiagnosticRow::render)
}

internal data class DiagnosticSection(val module: DiagnosticModule, val rows: List<DiagnosticRow>) {
    val highlight = if (module == DiagnosticModule.REMINDERS && rows.first().health == Health.UNCONFIGURED &&
        rows.none { it.health == Health.ERROR || it.health == Health.NOTICE }) rows.first()
        else rows.minBy { it.health }
    val health = highlight.health
}

internal fun diagnosticTime(ms: Long) = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss z")
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

/** Reports select typed facts and fixed messages. Raw errors, names, URLs and identifiers never enter the report. */
internal class DeviceDiagnostics(context: Context, private val model: DashboardViewModel) {
    private val context = context.applicationContext
    private var previous: DiagnosticSnapshot? = null
    private var lastRead = -5_000L
    private var lastPortal = false
    private var lastRestore: DashboardRestoreStatus? = null

    fun report(portalActive: Boolean) = snapshot(portalActive).report()

    fun snapshot(portalActive: Boolean, refresh: Boolean = false): DiagnosticSnapshot {
        val now = SystemClock.elapsedRealtime()
        val restore = model.stateHolder.latestRestore
        if (refresh || now - lastRead >= 5_000L || portalActive != lastPortal || restore != lastRestore) {
            previous = DiagnosticSnapshot(System.currentTimeMillis(), read(portalActive) + restoreDiagnostic(restore) + model.agent.diagnostics())
            lastRead = now
            lastPortal = portalActive
            lastRestore = restore
        }
        return checkNotNull(previous)
    }

    private fun read(portalActive: Boolean) = buildList {
        val dashboard = model.stateHolder.state
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val stat = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
        val mib = 1024 * 1024
        val activity = when {
            dashboard.storageError -> "桌面存储读写失败，请检查剩余存储后重新打开应用。"
            dashboard.loaded -> "进程运行中，桌面已加载。"
            else -> "进程运行中，桌面正在读取。"
        }
        add(DiagnosticRow("应用与本机", when {
            dashboard.storageError -> Health.ERROR
            memory.lowMemory -> Health.NOTICE
            dashboard.loaded -> Health.OK
            else -> Health.UNKNOWN
        }, "$activity\nDormPanel ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）\n" +
            "可用内存 ${memory.availMem / mib} / ${memory.totalMem / mib} MiB · " +
            "可用存储 ${stat?.let { "${it.availableBytes / mib} / ${it.totalBytes / mib} MiB" } ?: "未知"}"))
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val validated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val lan = LanAddress.deviceAddress() != null
        add(networkDiagnostic(validated, lan, portalActive))
        val backend = model.dataSource
        val ha = backend.ha
        add(haDiagnostic(ha.status.state, backend.settings.mode == BackendMode.HOME_ASSISTANT,
            backend.settings.baseUrl.isNotBlank(), backend.hasToken(), ha.statusChangedAt))
        val weather = backend.weatherServices
        val sources = weather.places.places.filterNot { weather.places.isTemporary(it.id) }
            .flatMap { place -> place.sources.map { place.id to it } }
        if (sources.isEmpty()) add(DiagnosticRow("天气地点", Health.UNCONFIGURED, "请在天气中心添加地点和数据来源。",
            module = DiagnosticModule.WEATHER))
        sources.forEachIndexed { index, (id, source) ->
            val label = if (source is WeatherSourceRef.HomeAssistant) "Home Assistant" else "和风天气"
            add(weatherDiagnostic("天气来源 ${index + 1} · $label", backend.weatherRepository.cachedCurrent(id, source)))
        }
        add(qWeatherDiagnostic(weather.budget.stats(), weather.settings.config != null, weather.settings.hasPayload))
        val dav = model.webDav.settings
        val davConfigured = dav.publicAccount().first.isNotBlank()
        val davUsable = davConfigured && dav.account() != null
        val imports = dav.bindings()
        add(DiagnosticRow("WebDAV 课表来源", when {
            !davConfigured && imports.isEmpty() -> Health.UNCONFIGURED
            !davUsable || imports.any { it.lastError != null } -> Health.ERROR
            imports.any { model.webDav.isSyncing(it.sourceId) } -> Health.NOTICE
            else -> Health.UNKNOWN
        }, "绑定 ${imports.size} 项 · 检查中 ${imports.count { model.webDav.isSyncing(it.sourceId) }} 项 · " +
            "上次检查失败 ${imports.count { it.lastError != null }} 项。\n" +
            "此处显示最近导入记录，当前服务器可用性需要在 WebDAV 设置检查。",
            imports.maxOfOrNull { it.lastSuccess } ?: 0, DiagnosticModule.SYNC))
        add(sharedDiagnostic(model.sharedSchedule.presentation))
        val cloud = model.cloudCalendar
        val cloudIssue = cloud.diagnosticIssue
        add(DiagnosticRow("iCloud 日历", when {
            cloudIssue != null && !cloud.isOffline -> Health.ERROR
            cloud.isBusy -> Health.UNKNOWN
            !cloud.connected -> Health.UNCONFIGURED
            cloud.isOffline || cloud.hasPendingWrites -> Health.NOTICE
            else -> Health.UNKNOWN
        }, when {
            cloud.isOffline && cloud.connected -> "当前离线，已缓存日历仍可浏览。"
            cloudIssue != null -> "${cloudIssue.label}。请在日历来源检查账号与连接。"
            cloud.isBusy -> "正在读取配置。"
            !cloud.connected -> "未启用，请在日历来源设置。"
            cloud.hasPendingWrites -> "已启用，有本机日历修改等待处理。"
            else -> "已启用，选中 ${cloud.selected.size} 个日历，已检查 ${cloud.cachedWindows} 个缓存分区。当前服务状态未探测。"
        }, cloud.lastCacheCheck, DiagnosticModule.CALENDAR))
        val imported = model.importedCalendars
        val subscriptions = imported.sources.mapNotNull { it.webcal }
        val failed = subscriptions.count { it.error != null }
        val checked = subscriptions.maxOfOrNull { it.successAt } ?: 0
        add(DiagnosticRow("Webcal 日历订阅", when {
            imported.loadError != null || imported.webcalLoadError -> Health.ERROR
            imported.loading -> Health.UNKNOWN
            subscriptions.isEmpty() -> Health.UNCONFIGURED
            failed > 0 -> Health.ERROR
            else -> Health.UNKNOWN
        }, when {
            imported.loadError != null || imported.webcalLoadError -> "无法读取订阅记录。请在日历来源检查。"
            imported.loading -> "正在读取订阅记录。"
            failed > 0 -> "$failed 个订阅最近检查失败。请在日历来源检查。"
            subscriptions.isEmpty() -> "尚无订阅，可在日历来源添加。"
            else -> "${subscriptions.size} 个来源，${subscriptions.count { it.automatic }} 个启用自动刷新。当前服务状态未探测。"
        },
            checked, DiagnosticModule.CALENDAR))
        val files = imported.sources.filter { it.webcal == null }
        val (fileHealth, fileDetail) = when {
            imported.loadError != null -> Health.ERROR to "本机日历文件来源读取失败。请在日历来源检查。"
            imported.loading -> Health.UNKNOWN to "正在读取本机日历文件。"
            files.isEmpty() -> Health.UNCONFIGURED to "尚无本机导入文件。"
            files.any { it.summary == null } -> Health.ERROR to "部分导入的日历文件不可读取。请在日历来源检查。"
            else -> Health.OK to "${files.size} 个已导入日历文件可读取。"
        }
        add(DiagnosticRow("本机日历文件", fileHealth, fileDetail, module = DiagnosticModule.CALENDAR))
        val f1 = model.f1Calendar
        val year = f1.currentYear
        val season = f1.season(year)
        val (f1Health, f1Detail) = when {
            !f1.settings.enabled -> Health.UNCONFIGURED to "F1 赛历已关闭。"
            f1.failed(year) -> Health.NOTICE to "最近一次 F1 赛历检查未成功，请在日历来源查看。"
            f1.loading(year) -> Health.UNKNOWN to "正在读取 F1 赛历。"
            season == null -> Health.UNKNOWN to "尚无本赛季缓存，请在日历来源查看。"
            f1.stale(year) -> Health.NOTICE to "F1 赛历缓存已过期。"
            else -> Health.OK to "当前赛季有有效缓存。"
        }
        add(DiagnosticRow("F1 赛历", f1Health, f1Detail, season?.updatedAt?.toEpochMilli() ?: 0, DiagnosticModule.CALENDAR))
        val f1Repository = f1.repository
        val api = f1Repository.diagnostics
        val retry = com.dormpanel.app.f1.f1JolpicaBudget.retryAt.takeIf { it > java.time.Instant.now() }
            ?: api.retryAt?.takeIf { it > java.time.Instant.now() }
        val apiHealth = when {
            !f1Repository.online || retry != null || api.lastError != null -> Health.NOTICE
            api.lastSuccess == null -> Health.UNKNOWN
            else -> Health.OK
        }
        val apiDetail = buildList {
            add(season?.feed?.label?.let { "赛程 $it · 查询 Jolpica F1" } ?: "Jolpica F1")
            if (!f1Repository.online) add("离线")
            if (f1.stale(year)) add("赛程缓存已过期")
            api.cacheBytes?.let { add("赛事缓存 ${it / 1024} KiB") }
            api.lastError?.let { add("最近错误 $it") }
            retry?.let { add("退避至 $it") }
        }.joinToString(" · ")
        add(DiagnosticRow("F1 API", apiHealth, apiDetail, api.lastSuccess?.toEpochMilli() ?: 0, DiagnosticModule.CALENDAR))
        val schedule = model.schedule
        add(DiagnosticRow("本机课表", when {
            schedule.error -> Health.ERROR
            !schedule.ready || schedule.applyingSnapshot -> Health.UNKNOWN
            else -> Health.OK
        }, when {
            schedule.error -> "本机课表读取失败，请在日历与课表查看。"
            !schedule.ready || schedule.applyingSnapshot -> "本机课表正在读取或更新。"
            else -> "本机课表已加载，可离线查看。"
        }, module = DiagnosticModule.CALENDAR))
        val air = model.airPlay.state
        add(DiagnosticRow("AirPlay", when (air.phase) {
            AirPlayPhase.OFF -> if (model.airPlay.settings.enabled) Health.NOTICE else Health.UNCONFIGURED
            AirPlayPhase.OFFLINE, AirPlayPhase.STARTING -> Health.NOTICE
            AirPlayPhase.FAILED -> Health.ERROR
            else -> Health.OK
        }, air.phase.label(context) + if (air.phase in setOf(AirPlayPhase.OFFLINE, AirPlayPhase.FAILED))
            "。请检查局域网与 AirPlay 设置。" else "。", module = DiagnosticModule.AIRPLAY))
        addAll(reminderDiagnostics(model.reminders.diagnosticStatus()))
        add(DiagnosticRow("小爱同学与 Bluetooth Mesh 网关", Health.UNKNOWN, "请在小米原厂界面检查，DormPanel 无法读取运行状态。",
            module = DiagnosticModule.FACTORY))
    }
}

internal fun networkDiagnostic(internetValidated: Boolean, lanAddress: Boolean, portalActive: Boolean): DiagnosticRow {
    val internet = if (internetValidated) "Android 已验证互联网连接。"
        else "Android 尚未验证互联网连接，HA 或局域网 WebDAV 仍可能可用。"
    val lan = if (lanAddress) "已找到局域网地址，各服务连接状态请查看相应模块。"
        else "未找到可用于扫码配置的局域网地址，请检查系统网络设置。"
    val portal = if (portalActive) "扫码会话进行中。" else "扫码会话未开启。"
    val detail = if (lanAddress) "$internet\n$lan\n$portal" else "$lan\n$internet\n$portal"
    return DiagnosticRow("网络与扫码配置", if (internetValidated && lanAddress) Health.OK else Health.NOTICE,
        detail, module = DiagnosticModule.NETWORK)
}

internal fun haDiagnostic(state: HaConnectionState, enabled: Boolean, endpoint: Boolean, token: Boolean, updated: Long): DiagnosticRow {
    val (health, detail) = when {
        !enabled -> (if (endpoint && token) Health.NOTICE else Health.UNCONFIGURED) to "当前使用演示模式。可在 Home Assistant 设置切换。"
        !endpoint || !token -> Health.UNCONFIGURED to "缺少服务器地址或访问令牌，请检查 Home Assistant 设置。"
        else -> when (state) {
            HaConnectionState.CONNECTED -> Health.OK to "连接已建立，初始状态已同步。"
            HaConnectionState.AUTH_ERROR -> Health.ERROR to "认证失败，请检查访问令牌及服务器地址。"
            HaConnectionState.ERROR -> Health.ERROR to "连接失败，请检查网络和服务器。"
            HaConnectionState.RECONNECTING -> Health.NOTICE to "连接中断，后台正在按计划重连；可检查网络和服务器。"
            HaConnectionState.CONNECTING, HaConnectionState.SYNCING -> Health.NOTICE to "正在连接或读取初始状态。"
            HaConnectionState.NOT_CONFIGURED -> Health.UNKNOWN to "当前连接状态无法确认，请查看设置。"
        }
    }
    return DiagnosticRow("Home Assistant", health, detail, updated.takeIf { enabled && endpoint && token } ?: 0, DiagnosticModule.HA)
}

internal fun weatherDiagnostic(title: String, snapshot: WeatherSnapshot?): DiagnosticRow {
    val (health, reason) = when (snapshot?.state) {
        WeatherState.FRESH -> Health.OK to "已有有效缓存。"
        WeatherState.STALE -> Health.NOTICE to "数据已过期。"
        WeatherState.UNCONFIGURED -> Health.UNCONFIGURED to "请配置天气来源。"
        WeatherState.UNAUTHORIZED -> Health.ERROR to "认证失败，请检查天气凭据。"
        WeatherState.BUDGET -> Health.NOTICE to "请求受限，请检查额度。"
        WeatherState.ERROR, WeatherState.INVALID_REQUEST -> Health.ERROR to "请求失败，请检查网络和天气设置。"
        WeatherState.EMPTY, WeatherState.UNSUPPORTED -> Health.NOTICE to "该来源暂无可用数据，请检查地点和服务。"
        else -> Health.UNKNOWN to "尚未观察到有效缓存，请在天气中心查看。"
    }
    val offline = snapshot?.network == WeatherNetworkStatus.OFFLINE
    val detail = buildString {
        append(reason)
        if (snapshot?.stale == true && snapshot.state != WeatherState.STALE) append(" 数据已过期。")
        if (offline) append(" 当前离线。")
        snapshot?.failureCode?.takeIf { it in 100..599 }?.let { append(" HTTP 状态码 $it。") }
    }
    val availability = if (health == Health.OK && (snapshot?.stale == true || offline)) Health.NOTICE else health
    return DiagnosticRow(title, availability, detail, snapshot?.fetchedAt?.toEpochMilli() ?: 0, DiagnosticModule.WEATHER)
}

internal fun sharedDiagnostic(facts: SharedSchedulePresentation): DiagnosticRow {
    val health = when {
        facts.localRead == SharedLocalRead.FAILED || facts.recovery -> Health.ERROR
        !facts.ready || facts.mode == SharedMode.UNKNOWN -> Health.UNKNOWN
        facts.conflict -> Health.NOTICE
        facts.result in setOf("ERROR", "NETWORK", "VALIDATION_FAILED") -> Health.ERROR
        facts.pending || facts.confirming || facts.receipting || facts.busy ||
            facts.transition || facts.writeBlocked || facts.mode == SharedMode.V1 -> Health.NOTICE
        facts.mode == SharedMode.UNCONFIGURED -> Health.UNCONFIGURED
        facts.lastSuccess > 0 && System.currentTimeMillis() - facts.lastSuccess > 86_400_000L -> Health.NOTICE
        facts.bound && facts.result in setOf("OBSERVED", "PUBLISHED", "VERIFIED") -> Health.OK
        else -> Health.UNKNOWN
    }
    val evidence = if (facts.result in setOf("PUBLISHED", "VERIFIED") && facts.bound && !facts.busy)
        "\n最近检查有远端确认记录。其他设备的接收状态未知。" else ""
    val issue = when {
        facts.localRead == SharedLocalRead.FAILED || facts.recovery -> ""
        facts.result in setOf("ERROR", "NETWORK", "VALIDATION_FAILED") -> "最近一次服务器检查失败。\n"
        facts.pending -> "本机有修改待发布。\n"
        else -> ""
    }
    return DiagnosticRow("共享课表同步", health, issue + facts.summary() + evidence, facts.lastSuccess, DiagnosticModule.SYNC)
}

internal fun qWeatherDiagnostic(stats: QWeatherStatistics, configured: Boolean, hasPayload: Boolean): DiagnosticRow {
    val title = "和风请求额度"
    if (!configured) return DiagnosticRow(title, if (hasPayload) Health.ERROR else Health.UNCONFIGURED,
        "请在天气设置检查凭据。", module = DiagnosticModule.WEATHER)
    val request = when (stats.lastRequestState) {
        WeatherState.FRESH.name -> Health.OK to "最近请求成功。"
        WeatherState.EMPTY.name -> Health.NOTICE to "最近请求未取得可用数据。"
        WeatherState.UNSUPPORTED.name -> Health.NOTICE to "最近请求的接口或地点不可用，请检查天气来源。"
        WeatherState.UNCONFIGURED.name -> Health.NOTICE to "最近请求缺少有效配置，请检查凭据。"
        WeatherState.UNAUTHORIZED.name -> Health.ERROR to "最近请求认证失败，请检查凭据。"
        WeatherState.ERROR.name, WeatherState.INVALID_REQUEST.name ->
            Health.ERROR to "最近请求失败，请检查天气设置与网络。"
        WeatherState.BUDGET.name -> Health.NOTICE to "最近请求受到额度限制。"
        else -> Health.UNKNOWN to "最近请求状态未知。"
    }
    val exhausted = stats.remaining == 0
    val health = if (exhausted && request.first != Health.ERROR) Health.NOTICE else request.first
    val detail = buildString {
        append("本月已请求 " + stats.requests + " / " + stats.limit + " 次。" + request.second)
        if (exhausted) append(" 已达到本机请求上限，请检查刷新频率与配额。")
        stats.lastSuccess?.let { append("\n最近成功 " + diagnosticTime(it.toEpochMilli())) }
    }
    return DiagnosticRow(title, health, detail, module = DiagnosticModule.WEATHER)
}

internal fun restoreDiagnostic(status: DashboardRestoreStatus?): DiagnosticRow {
    val (health, detail) = when (status?.outcome) {
        DashboardRestoreOutcome.SUCCESS -> Health.OK to "最近一次桌面布局恢复成功。"
        DashboardRestoreOutcome.CANCELLED -> Health.NOTICE to "最近一次桌面布局恢复已取消。"
        DashboardRestoreOutcome.NOT_STARTED -> Health.NOTICE to "最近一次请求未进入桌面写入阶段。"
        DashboardRestoreOutcome.CONFLICT -> Health.NOTICE to "恢复遇到布局版本冲突，请重新预览。"
        DashboardRestoreOutcome.STORAGE_FAILED -> Health.ERROR to "恢复事务写入失败，原布局已保留。请检查可用存储并重试。"
        null -> Health.UNKNOWN to "暂无桌面布局恢复记录。"
    }
    return DiagnosticRow("桌面布局恢复", health, detail, status?.time ?: 0, DiagnosticModule.LAYOUT)
}

internal fun reminderDiagnostics(facts: ReminderDiagnostics): List<DiagnosticRow> {
    fun row(title: String, health: Health, detail: String, updated: Long = 0) =
        DiagnosticRow(title, health, detail, updated, DiagnosticModule.REMINDERS)
    val settings = facts.settings
    val presentation = facts.presentation
    fun enabled(value: Boolean) = if (value) "开启" else "关闭"
    val kinds = listOf("课程" to (settings.courseLead != null), "日程" to settings.calendarEnabled,
        "待办" to settings.todo.enabled, "作业" to settings.homework.enabled, "考试" to settings.exam.enabled)
        .joinToString(" · ") { (kind, value) -> "$kind${enabled(value)}" }
    val quiet = settings.quiet?.let { "${it.start}–${it.end}" } ?: "未设置"
    val (alarmHealth, alarmDetail) = when {
        !settings.enabled -> Health.UNCONFIGURED to "全局提醒已主动关闭。"
        facts.alarmFailure -> Health.ERROR to "系统闹钟最近一次调度失败。请打开提醒设置检查，重新打开应用后可刷新核对。"
        facts.nextAlarm != null -> Health.OK to
            "应用已登记下一次检查时间 ${diagnosticTime(facts.nextAlarm.toEpochMilli())}。"
        else -> Health.UNKNOWN to "当前没有已登记的调度。若提醒记录异常，请先检查提醒记录。"
    }
    val (recordHealth, recordDetail) = when (facts.records) {
        ReminderRecordState.READ_FAILED -> Health.ERROR to "提醒记录读取失败，调度可能暂停。请在提醒记录尝试重新检查。"
        ReminderRecordState.WRITE_FAILED -> Health.ERROR to "提醒记录保存失败，调度可能暂停。请检查可用存储后在提醒记录重试。"
        ReminderRecordState.READABLE -> Health.OK to "最近检查可读取提醒记录。"
        ReminderRecordState.UNOBSERVED -> Health.UNKNOWN to "尚无读取结果，可打开提醒记录检查。"
    }
    val channels = when {
        !facts.notificationsEnabled -> "辅助系统通知已关闭，可在系统通知设置开启。"
        facts.disabledChannels.isNotEmpty() -> "已关闭的辅助通知渠道 · ${facts.disabledChannels.joinToString("、")}。"
        else -> "辅助系统通知已启用。"
    }
    val noPresentation = settings.enabled && !presentation.visual && !presentation.sound
    val noKinds = settings.enabled && settings.courseLead == null && !settings.calendarEnabled && !settings.productivityEnabled
    val configHealth = when {
        !settings.enabled -> Health.UNCONFIGURED
        noPresentation || noKinds || settings.todo.enabled && settings.todoSources.isEmpty() -> Health.NOTICE
        else -> Health.OK
    }
    val configIssue = when {
        noKinds -> "全部提醒类型已关闭。请在提醒设置选择类型。\n"
        noPresentation -> "应用内视觉和声音均已关闭。可在提醒设置调整。\n"
        settings.enabled && settings.todo.enabled && settings.todoSources.isEmpty() -> "待办提醒未选择清单。请在提醒设置选择。\n"
        else -> ""
    }
    return listOf(
        row("提醒设置与应用内提示", configHealth,
            configIssue + "全局提醒${enabled(settings.enabled)} · $kinds\n" +
                "应用内视觉${enabled(presentation.visual)} · 提示音${enabled(presentation.sound)} · 黑屏提示音${enabled(presentation.blackoutSound)}\n" +
                "静默时段 $quiet · 当前${if (facts.blackout) "黑屏" else "未黑屏"}"),
        row("系统闹钟调度", alarmHealth, alarmDetail, facts.alarmAttemptAt),
        row("提醒记录", recordHealth, recordDetail +
            if (facts.records == ReminderRecordState.WRITE_FAILED)
                (if (facts.recordsReadable) " 当前仍有可读取的记录缓存。" else " 当前可读性待确认。")
            else "", facts.recordsCheckedAt),
        row("辅助系统通知",
            if (!settings.enabled) Health.UNCONFIGURED
            else if (!facts.notificationsEnabled || facts.disabledChannels.isNotEmpty()) Health.NOTICE else Health.OK,
            "$channels X08E 的系统通知可能不显示。实际是否看到或听到提醒需在设备上确认。"),
    )
}
