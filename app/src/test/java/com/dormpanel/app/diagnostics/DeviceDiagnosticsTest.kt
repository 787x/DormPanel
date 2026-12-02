package com.dormpanel.app.diagnostics

import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.dashboard.DashboardRestoreOutcome
import com.dormpanel.app.dashboard.DashboardRestoreStatus
import java.time.YearMonth
import com.dormpanel.app.schedule.SharedMode
import com.dormpanel.app.schedule.SharedSchedulePresentation
import com.dormpanel.app.weather.*
import com.dormpanel.app.today.*
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class DeviceDiagnosticsTest {
    @Test fun networkSeparatesLanAddressFromAndroidInternetValidation() {
        val lanOnly = networkDiagnostic(false, true, true)
        assertEquals(Health.NOTICE, lanOnly.health)
        assertTrue(lanOnly.detail.contains("HA 或局域网 WebDAV 仍可能可用"))
        assertTrue(lanOnly.detail.contains("扫码会话进行中"))
        val noAddress = networkDiagnostic(true, false, false)
        assertEquals(Health.NOTICE, noAddress.health)
        assertTrue(noAddress.detail.contains("未找到可用于扫码配置的局域网地址"))
        assertEquals(Health.OK, networkDiagnostic(true, true, false).health)
    }
    @Test fun reminderFaultsAreIndependentFromAuxiliaryNotificationDelivery() {
        val facts = ReminderDiagnostics(ReminderSettings(enabled = true, todoSources = setOf("private-list")),
            ReminderPresentation(), false, false, Instant.ofEpochMilli(2000), 1000,
            ReminderRecordState.READABLE, true, 1500, false, listOf("考试"))
        fun snapshot(state: ReminderDiagnostics) = DiagnosticSnapshot(3000, reminderDiagnostics(state))
        val normal = snapshot(facts.copy(notificationsEnabled = true, disabledChannels = emptyList()))
        assertEquals(Health.OK, normal.modules.single().health)
        val blocked = snapshot(facts)
        assertEquals(Health.NOTICE, blocked.modules.single().health)
        assertEquals("辅助系统通知", blocked.modules.single().highlight.title)
        assertTrue(blocked.report().contains("系统通知可能不显示"))
        assertFalse(blocked.report().contains("private-list"))
        val disabled = snapshot(facts.copy(settings = ReminderSettings(), alarmFailure = true))
        assertEquals(Health.UNCONFIGURED, disabled.modules.single().health)
        assertTrue(disabled.report().contains("主动关闭"))
        val scheduling = snapshot(facts.copy(alarmFailure = true))
        assertEquals("系统闹钟调度", scheduling.modules.single().highlight.title)
        assertEquals(Health.ERROR, scheduling.modules.single().health)
        for ((state, message) in listOf(ReminderRecordState.READ_FAILED to "读取失败", ReminderRecordState.WRITE_FAILED to "保存失败")) {
            val journal = snapshot(facts.copy(records = state, recordsReadable = false, nextAlarm = null))
            assertEquals(Health.ERROR, journal.modules.single().health)
            assertTrue(journal.modules.single().highlight.detail.contains(message))
            assertTrue(journal.report().contains("最近记录"))
        }
    }
    @Test fun haSeparatesDisconnectedAuthenticationAndUnconfigured() {
        assertEquals(Health.NOTICE, haDiagnostic(HaConnectionState.RECONNECTING, true, true, true, 1).health)
        assertEquals(Health.ERROR, haDiagnostic(HaConnectionState.AUTH_ERROR, true, true, true, 1).health)
        assertEquals(Health.UNCONFIGURED, haDiagnostic(HaConnectionState.NOT_CONFIGURED, true, true, false, 1).health)
    }

    @Test fun expiredWeatherShowsCacheTimeWithoutRawFailure() {
        val weather = WeatherSnapshot(WeatherSourceRef.QWeatherCity("101010100"), ZoneOffset.UTC,
            WeatherQuery(WeatherBlock.CURRENT), WeatherState.STALE, stale = true, fetchedAt = Instant.ofEpochMilli(2000),
            error = "https://account:password@test.invalid/weather?key=fixture-secret", network = WeatherNetworkStatus.OFFLINE)
        val row = weatherDiagnostic("天气", weather)
        assertEquals(Health.NOTICE, row.health)
        assertEquals(2000L, row.updated)
        assertTrue(row.detail.contains("数据已过期"))
        assertTrue(row.detail.contains("离线"))
        assertFalse(row.render().contains("fixture-secret"))
        assertFalse(row.render().contains("password"))
    }

    @Test fun qWeatherFollowsLatestRequestWithIndependentQuotaAndNoErrorLeak() {
        val failed = QWeatherStatistics(YearMonth.of(2026, 11), 1, 3, null,
            "https://user:password@weather.invalid/?key=fixture-secret", WeatherState.ERROR.name)
        fun diagnostic(stats: QWeatherStatistics) = qWeatherDiagnostic(stats, configured = true, hasPayload = true)
        val success = failed.copy(requests = 2, lastSuccess = Instant.ofEpochMilli(2000), lastRequestState = WeatherState.FRESH.name)
        val exhausted = success.copy(requests = 3)
        val failedAgain = success.copy(lastRequestState = WeatherState.UNAUTHORIZED.name)
        assertEquals(Health.ERROR, diagnostic(failed).health)
        assertEquals(Health.OK, diagnostic(success).health)
        assertFalse(diagnostic(success).detail.contains("请求失败"))
        assertEquals(Health.NOTICE, diagnostic(exhausted).health)
        assertTrue(diagnostic(exhausted).detail.contains("达到本机请求上限"))
        assertTrue(diagnostic(exhausted).detail.contains("最近请求成功"))
        assertEquals(Health.ERROR, diagnostic(failedAgain).health)
        assertTrue(diagnostic(failedAgain).detail.contains("认证失败"))
        for (stats in listOf(failed, success, exhausted, failedAgain)) {
            assertFalse(diagnostic(stats).render().contains("fixture-secret"))
            assertFalse(diagnostic(stats).render().contains("weather.invalid"))
        }
    }

    @Test fun restoreHealthOnlyFlagsStorageFailure() {
        val expected = mapOf(DashboardRestoreOutcome.SUCCESS to Health.OK,
            DashboardRestoreOutcome.CANCELLED to Health.NOTICE, DashboardRestoreOutcome.NOT_STARTED to Health.NOTICE,
            DashboardRestoreOutcome.CONFLICT to Health.NOTICE, DashboardRestoreOutcome.STORAGE_FAILED to Health.ERROR)
        for ((outcome, health) in expected) {
            val row = restoreDiagnostic(DashboardRestoreStatus(outcome, 1234))
            assertEquals(health, row.health)
            assertEquals(1234L, row.updated)
        }
        assertEquals(Health.UNKNOWN, restoreDiagnostic(null).health)
    }

    @Test fun sharedSyncPreservesDifferentEvidenceLevels() {
        val baseline = SharedSchedulePresentation(mode = SharedMode.V3, ready = true)
        val pending = sharedDiagnostic(baseline.copy(pending = true))
        assertEquals(Health.NOTICE, pending.health)
        assertTrue(pending.detail.contains("本机课表已保存"))
        assertTrue(pending.detail.contains("待发布"))
        val conflict = sharedDiagnostic(baseline.copy(conflict = true, result = "CONFLICT"))
        assertEquals(Health.NOTICE, conflict.health)
        assertTrue(conflict.detail.contains("冲突"))
        assertEquals(Health.ERROR, sharedDiagnostic(baseline.copy(result = "NETWORK")).health)
        assertEquals(Health.UNKNOWN, sharedDiagnostic(baseline).health)
        val verified = sharedDiagnostic(baseline.copy(result = "VERIFIED", lastSuccess = System.currentTimeMillis()))
        assertEquals(Health.OK, verified.health)
        assertTrue(verified.detail.contains("远端确认"))
        assertTrue(verified.detail.contains("设备的接收状态未知"))
    }
}
