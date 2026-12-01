package com.dormpanel.app.today

import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.data.Availability
import com.dormpanel.app.data.DashboardDataSource
import com.dormpanel.app.data.WeatherState as LegacyWeather
import com.dormpanel.app.weather.*
import java.time.Instant
import java.time.ZoneId

internal data class TodayWeather(val place: String?, val temperature: String?, val condition: String?,
    val range: String?, val status: String?, val rangeStatus: String?, val zone: ZoneId) {
    fun label(compact: Boolean) = if (compact) {
        listOfNotNull(status, temperature, condition).joinToString(" ")
    } else listOfNotNull(status, temperature, condition, rangeStatus, range, place).joinToString(" · ")
}

internal fun todayWeather(now: Instant, zone: ZoneId, place: WeatherPlace?, current: WeatherSnapshot?,
    forecast: WeatherSnapshot?, legacy: LegacyWeather?, bound: Boolean): TodayWeather {
    val localZone = forecast?.zone ?: current?.zone ?: place?.zone ?: zone
    val usable = legacy?.takeUnless { it.availability == Availability.UNAVAILABLE }
    val conditions = current.conditions() ?: usable?.conditions
    val code = conditions?.code ?: usable?.condition
    val description = conditions?.description ?: legacyConditionText(usable?.condition)
    val unit = usable?.temperatureUnit.orEmpty().ifBlank { "°C" }
    val temperature = conditions?.cardTemperature() ?: usable?.temperature.value(unit)
    val condition = if (code.isNullOrBlank() && description.isNullOrBlank()) null else sky(code, description).description
    val status = when {
        bound -> briefWeatherStatus(current)
        legacy == null -> "正在加载"
        legacy.availability == Availability.UNAVAILABLE && legacy.entityId == null -> "未配置天气地点"
        legacy.availability != Availability.AVAILABLE -> legacy.status()
        temperature == null && condition == null -> "无数据"
        else -> null
    }
    val legacyDay = usable?.takeIf { it.forecastType == "daily" }?.forecast?.firstOrNull {
        Instant.ofEpochMilli(it.timeEpochMillis).atZone(localZone).toLocalDate() == now.atZone(localZone).toLocalDate()
    }
    val legacyRange = legacyDay?.let { cardRange(it.low, it.high, unit) }
        ?: usable?.takeIf { it.entityId == null }?.let { cardRange(it.low, it.high, unit) }
    val forecastRange = forecast.today(now)?.conditions?.cardRange()
    val range = forecastRange ?: legacyRange ?: conditions?.cardRange()
    val rangeStatus = if (forecastRange == null) null else briefWeatherStatus(forecast)?.takeUnless { it == status }
        ?.let { "预报$it" }
    return TodayWeather(place?.name ?: legacy?.name, temperature, condition, range, status, rangeStatus, localZone)
}

private fun briefWeatherStatus(snapshot: WeatherSnapshot?): String? {
    if (snapshot?.state == WeatherState.FRESH && !snapshot.stale &&
        snapshot.network != WeatherNetworkStatus.OFFLINE && snapshot.failureCode != 429) return null
    val statusSnapshot = snapshot?.let { if (it.stale && it.state == WeatherState.FRESH) it.copy(state = WeatherState.STALE) else it }
    return weatherStatus(statusSnapshot).replace("离线 · 最新", "离线缓存")
}

/** Uses the weather center's saved-place order and the default dashboard source as fallback. */
internal class TodayWeatherFeed(source: DashboardDataSource, private val repository: WeatherRepository,
    private val changed: () -> Unit) : AutoCloseable {
    private val feed = WeatherCardFeed(source, repository, changed)
    private var stopPlaces: (() -> Unit)? = null
    private var demand: Pair<WeatherCardConfiguration, Boolean>? = null

    fun read(now: Instant, zone: ZoneId, forecast: Boolean): TodayWeather {
        if (stopPlaces == null) stopPlaces = repository.places.observe(changed)
        val place = repository.places.orderedPlaces.firstOrNull { !repository.places.isTemporary(it.id) }
        val binding = if (place == null) WeatherCardConfiguration.Default else
            WeatherCardConfiguration.Bound(place.id, place.sources.first())
        val requested = binding to forecast
        if (demand != requested) {
            demand = requested
            feed.bind(binding, setOf(WeatherBlock.CURRENT), compactForecast = forecast)
        }
        return todayWeather(now, zone, place, feed[WeatherBlock.CURRENT], feed.forecast, feed.legacy,
            bound = binding is WeatherCardConfiguration.Bound)
    }

    override fun close() {
        val unsubscribe = stopPlaces ?: return
        unsubscribe()
        stopPlaces = null
        demand = null
        feed.close()
    }
}
