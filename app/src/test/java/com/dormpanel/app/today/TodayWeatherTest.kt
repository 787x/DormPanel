package com.dormpanel.app.today

import com.dormpanel.app.data.Availability
import com.dormpanel.app.data.FakeDashboardDataSource
import com.dormpanel.app.weather.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class TodayWeatherTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.of(2026, 12, 1)
    private val now = day.atTime(12, 0).atZone(zone).toInstant()
    private val source = WeatherSourceRef.QWeatherCity("101010100")
    private val place = WeatherPlace("test", "教学区", zone, listOf(source))
    private val current = WeatherSnapshot(source, zone, WeatherQuery(WeatherBlock.CURRENT), WeatherState.FRESH,
        WeatherData.Current(WeatherConditions(description = "多云", temperature = 21.0)))
    private val daily = WeatherSnapshot(source, zone, WeatherQuery(WeatherBlock.DAILY), WeatherState.FRESH,
        WeatherData.Forecast(listOf(WeatherForecast(WeatherPeriod(date = day),
            WeatherConditions(minTemperature = 15.0, maxTemperature = 23.0)))))

    @Test fun currentAndOnlyTheSelectedWeatherDayProduceRange() {
        val summary = todayWeather(now, zone, place, current, daily, null, bound = true)
        assertEquals("21°C 多云", summary.label(compact = true))
        assertEquals("21°C · 多云 · 15–23°C · 教学区", summary.label(compact = false))
        assertNull(todayWeather(now.plus(Duration.ofDays(1)), zone, place, current, daily, null, true).range)
        val cachedForecast = todayWeather(now, zone, place, current,
            daily.copy(state = WeatherState.STALE, stale = true), null, true)
        assertTrue(cachedForecast.label(false).contains("预报已过期"))
    }

    @Test fun cachedOfflineAndUnavailableReadingsKeepTheirStatus() {
        fun summary(reading: WeatherSnapshot?) = todayWeather(now, zone, place, reading, null, null, true)
        assertEquals("正在加载", summary(null).status)
        assertEquals("未配置", summary(current.copy(state = WeatherState.UNCONFIGURED, data = null)).status)
        val offline = summary(current.copy(network = WeatherNetworkStatus.OFFLINE))
        assertEquals("21°C", offline.temperature)
        assertEquals("离线缓存", offline.status)
        val stale = summary(current.copy(state = WeatherState.STALE, stale = true, network = WeatherNetworkStatus.OFFLINE))
        assertEquals("21°C", stale.temperature)
        assertEquals("离线 · 已过期", stale.status)

        val demo = FakeDashboardDataSource().state.weather
        assertEquals("24°C", todayWeather(now, zone, null, null, null, demo, false).temperature)
        assertEquals("未配置天气地点", todayWeather(now, zone, null, null, null,
            demo.copy(availability = Availability.UNAVAILABLE), false).status)
    }

    @Test fun weatherOnlyAppearsInNewDefaultsOrExplicitSavedSections() {
        assertTrue(TodaySection.WEATHER in TodayConfig().sections)
        assertFalse(TodaySection.WEATHER in TodayConfig.decode(JSONObject()).sections)
        val older = TodayConfig.decode(JSONObject("""{"sections":["CALENDAR","HOME"]}"""))
        assertEquals(setOf(TodaySection.CALENDAR, TodaySection.HOME), older.sections)
        assertEquals(older, TodayConfig.decode(older.encode()))
        val enabled = older.copy(sections = older.sections + TodaySection.WEATHER)
        assertEquals(enabled, TodayConfig.decode(enabled.encode()))
    }
}
