package com.dormpanel.app.diagnostics

import com.dormpanel.app.ha.HaConnectionState
import com.dormpanel.app.schedule.SharedMode
import com.dormpanel.app.schedule.SharedSchedulePresentation
import com.dormpanel.app.weather.*
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class DeviceDiagnosticsTest {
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
