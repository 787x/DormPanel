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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class Health(val title: String) {
    OK("正常"), NOTICE("需注意"), ERROR("故障"), UNCONFIGURED("未配置"), UNKNOWN("未知"),
}

internal data class DiagnosticRow(val title: String, val health: Health, val detail: String, val updated: Long = 0) {
    fun render(): String = "$title · ${health.title}\n$detail" +
        if (updated > 0) "\n最近记录 ${diagnosticTime(updated)}" else ""
}

private fun diagnosticTime(ms: Long) = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss z")
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

/** Reports select typed facts and fixed messages. Raw errors, names, URLs and identifiers never enter the report. */
internal class DeviceDiagnostics(context: Context, private val model: DashboardViewModel) {
    private val context = context.applicationContext
    private var previous: List<DiagnosticRow> = emptyList()
    private var lastRead = -5_000L
    private var lastWallTime = 0L
    private var lastPortal = false

    fun report(portalActive: Boolean): String {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRead >= 5_000L || portalActive != lastPortal) {
            previous = read(portalActive)
            lastWallTime = System.currentTimeMillis()
            lastRead = now
            lastPortal = portalActive
        }
        return "DormPanel 脱敏诊断报告\n采集时间 ${diagnosticTime(lastWallTime)}\n\n" +
            (previous + restoreDiagnostic(model.stateHolder.latestRestore))
                .joinToString("\n\n", transform = DiagnosticRow::render)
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
        }, "DormPanel ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）\n$activity\n" +
            "可用内存 ${memory.availMem / mib} / ${memory.totalMem / mib} MiB · " +
            "可用存储 ${stat?.let { "${it.availableBytes / mib} / ${it.totalBytes / mib} MiB" } ?: "未知"}"))
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val validated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val lan = LanAddress.deviceAddress() != null
        add(DiagnosticRow("网络与扫码配置", if (validated && lan) Health.OK else Health.NOTICE,
            (if (validated) "Android 已验证互联网连接。" else if (capabilities == null) "当前离线。" else "Android 尚未验证互联网连接。") +
                (if (lan) " 已找到局域网地址。" else " 未找到可扫码的局域网地址，请检查网络设置。") +
                if (portalActive) " 扫码会话进行中。" else " 扫码会话未开启。"))
        val backend = model.dataSource
        val ha = backend.ha
        add(haDiagnostic(ha.status.state, backend.settings.mode == BackendMode.HOME_ASSISTANT,
            backend.settings.baseUrl.isNotBlank(), backend.hasToken(), ha.statusChangedAt))
        val weather = backend.weatherServices
        val sources = weather.places.places.filterNot { weather.places.isTemporary(it.id) }
            .flatMap { place -> place.sources.map { place.id to it } }
        if (sources.isEmpty()) add(DiagnosticRow("天气地点", Health.UNCONFIGURED, "请在天气中心添加地点和数据来源。"))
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
            imports.any { it.lastSuccess > 0 } -> Health.OK
            else -> Health.UNKNOWN
        }, "绑定 ${imports.size} 项 · 检查中 ${imports.count { model.webDav.isSyncing(it.sourceId) }} 项 · " +
            "上次检查失败 ${imports.count { it.lastError != null }} 项。请在 WebDAV 设置检查账号与服务器连接。",
            imports.maxOfOrNull { it.lastSuccess } ?: 0))
        add(sharedDiagnostic(model.sharedSchedule.presentation))
        val cloud = model.cloudCalendar
        val cloudIssue = cloud.diagnosticIssue
        add(DiagnosticRow("iCloud 日历", when {
            cloudIssue != null && !cloud.isOffline -> Health.ERROR
            cloud.isBusy -> Health.UNKNOWN
            !cloud.connected -> Health.UNCONFIGURED
            cloud.isOffline || cloud.hasPendingWrites -> Health.NOTICE
            cloud.lastCacheCheck == 0L -> Health.UNKNOWN
            else -> Health.OK
        }, when {
            cloud.isOffline && cloud.connected -> "当前离线，已缓存日历仍可浏览。"
            cloudIssue != null -> "${cloudIssue.label}。请在日历来源检查账号与连接。"
            cloud.isBusy -> "正在读取配置。"
            !cloud.connected -> "未启用，请在日历来源设置。"
            cloud.hasPendingWrites -> "已启用，有本机日历修改等待处理。"
            else -> "已启用，选中 ${cloud.selected.size} 个日历，已检查 ${cloud.cachedWindows} 个缓存分区。"
        }, cloud.lastCacheCheck))
        val subscriptions = model.importedCalendars.sources.mapNotNull { it.webcal }
        val failed = subscriptions.count { it.error != null }
        val checked = subscriptions.maxOfOrNull { it.successAt } ?: 0
        add(DiagnosticRow("Webcal 日历订阅", when {
            model.importedCalendars.loadError != null -> Health.ERROR
            model.importedCalendars.loading -> Health.UNKNOWN
            subscriptions.isEmpty() -> Health.UNCONFIGURED
            failed > 0 -> Health.ERROR
            checked == 0L -> Health.UNKNOWN
            else -> Health.OK
        }, "${subscriptions.size} 个来源，${subscriptions.count { it.automatic }} 个启用自动刷新，$failed 个最近检查失败。请在日历来源检查订阅。",
            checked))
        val air = model.airPlay.state
        add(DiagnosticRow("AirPlay", when (air.phase) {
            AirPlayPhase.OFF -> if (model.airPlay.settings.enabled) Health.NOTICE else Health.UNCONFIGURED
            AirPlayPhase.OFFLINE, AirPlayPhase.STARTING -> Health.NOTICE
            AirPlayPhase.FAILED -> Health.ERROR
            else -> Health.OK
        }, air.phase.label(context) + if (air.phase in setOf(AirPlayPhase.OFFLINE, AirPlayPhase.FAILED))
            "。请检查局域网与 AirPlay 设置。" else "。"))
        add(DiagnosticRow("小爱同学与 Bluetooth Mesh 网关", Health.UNKNOWN, "无法通过 DormPanel 检测。"))
    }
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
    return DiagnosticRow("Home Assistant", health, detail, updated.takeIf { enabled && endpoint && token } ?: 0)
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
    return DiagnosticRow(title, availability, detail, snapshot?.fetchedAt?.toEpochMilli() ?: 0)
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
    return DiagnosticRow("共享课表同步", health, facts.summary() + evidence, facts.lastSuccess)
}

internal fun qWeatherDiagnostic(stats: QWeatherStatistics, configured: Boolean, hasPayload: Boolean): DiagnosticRow {
    val title = "和风请求额度"
    if (!configured) return DiagnosticRow(title, if (hasPayload) Health.ERROR else Health.UNCONFIGURED,
        "请在天气设置检查凭据。")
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
    return DiagnosticRow(title, health, detail)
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
    return DiagnosticRow("桌面布局恢复", health, detail, status?.time ?: 0)
}
