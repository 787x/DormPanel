package com.dormpanel.app.weather

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.dormpanel.app.ha.HaDashboardDataSource
import com.dormpanel.app.ha.HaScheduler
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

internal sealed class WeatherConnectionTest(val message: String) {
    data object Verified : WeatherConnectionTest("认证成功，实时天气已返回")
    data object NoWeather : WeatherConnectionTest("服务已响应，测试地点无实时天气")
    class Failed(val failure: WeatherFailure) : WeatherConnectionTest(failure.message)
    class NotRun(message: String) : WeatherConnectionTest(message)
    data object Cancelled : WeatherConnectionTest("连接测试已取消")
}

internal class WeatherServices(
    context: Context,
    private val scheduler: HaScheduler,
    private val ha: HaDashboardDataSource,
    private val serverId: () -> String,
    accountId: () -> String?,
    private val now: () -> Instant = Instant::now,
    val settings: QWeatherSettings = QWeatherSettings(context),
    apiFactory: ((OkHttpClient, () -> Instant) -> QWeatherApi)? = null,
    publicLocationUrl: okhttp3.HttpUrl = PublicWeatherLocations.LIST_URL,
) : AutoCloseable {
    companion object {
        /** Isolated repository for Activity instrumentation, before any weather consumers attach. */
        internal var repositoryOverride: ((HaScheduler) -> WeatherRepository)? = null
    }

    val places get() = repository.places
    val budget = QWeatherBudget(context.getSharedPreferences("weather_budget", Context.MODE_PRIVATE), now)
    val credentialStatus: String get() {
        if (settings.config == null) return settings.problem
        val stats = budget.stats()
        return when {
            stats.lastRequestState == WeatherState.FRESH.name -> "已可用，最近成功请求 ${stats.lastSuccess}"
            stats.lastRequestState == WeatherState.EMPTY.name -> WeatherConnectionTest.NoWeather.message
            stats.lastRequestState == WeatherState.UNAUTHORIZED.name -> "认证失败或权限不足 · ${stats.lastError}"
            stats.lastError != null -> "最近请求失败 · ${stats.lastError}"
            stats.lastSuccess != null -> "已可用，最近成功请求 ${stats.lastSuccess}"
            else -> "凭据已保存，尚未测试"
        }
    }
    private val refreshSettings = WeatherRefreshSettings(context.getSharedPreferences("weather_refresh", Context.MODE_PRIVATE))
    var refreshPolicy = refreshSettings.read()
        private set
    private val worker = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder().dispatcher(Dispatcher().apply {
        maxRequests = 2
        maxRequestsPerHost = 2
    }).build()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val qw = QWeatherProvider(apiFactory?.invoke(http, now) ?: QWeatherApi(http, now, offline = {
        defaultNetworkStatus() == WeatherNetworkStatus.OFFLINE
    }), { settings.config }, { settings.problem }, budget, scheduler::execute)
    private val publicLocations = PublicWeatherLocations(http, publicLocationUrl)
    private val home = HaWeatherProvider(ha, serverId, accountId)
    val repository = repositoryOverride?.invoke(scheduler) ?: WeatherRepository(WeatherPlaceStore(context), { if (it is WeatherSourceRef.HomeAssistant) home else qw },
        DiskWeatherCache(File(context.noBackupFilesDir, "weather-v1"), worker, scheduler::execute), scheduler, now)
    private val diagnostics = linkedSetOf<() -> Unit>()

    // Sample the current default network, so delayed events from the previous one cannot overwrite it.
    private fun defaultNetworkStatus(): WeatherNetworkStatus = runCatching {
        val active = connectivity.activeNetwork ?: return@runCatching WeatherNetworkStatus.OFFLINE
        val validated = connectivity.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        when {
            connectivity.activeNetwork != active -> WeatherNetworkStatus.UNKNOWN
            validated == true -> WeatherNetworkStatus.ONLINE
            else -> WeatherNetworkStatus.UNKNOWN
        }
    }.getOrDefault(WeatherNetworkStatus.UNKNOWN)

    private fun publishNetworkStatus() {
        when (defaultNetworkStatus()) {
            WeatherNetworkStatus.ONLINE -> repository.onNetworkAvailable()
            WeatherNetworkStatus.OFFLINE -> repository.onNetworkLost()
            else -> repository.onNetworkUnconfirmed()
        }
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduler.execute(::publishNetworkStatus)
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            scheduler.execute(::publishNetworkStatus)
        override fun onLost(network: Network) = scheduler.execute(::publishNetworkStatus)
    }
    private val networkRegistered = runCatching { connectivity.registerDefaultNetworkCallback(network) }.isSuccess

    init {
        budget.initialize(settings.config?.id)
        repository.usePolicy(refreshPolicy)
        if (networkRegistered) publishNetworkStatus()
    }

    fun setRefreshPolicy(policy: WeatherRefreshPolicy) {
        refreshSettings.save(policy)
        refreshPolicy = policy
        repository.usePolicy(policy)
    }

    fun setBudgetLimit(limit: Int) {
        budget.setLimit(limit)
        repository.onConfigurationChanged(resetBudget = true)
    }

    fun configure(host: String, auth: QWeatherAuth): Boolean {
        if (!settings.save(host, auth)) return false
        changed()
        return true
    }

    fun clearCredentials() {
        settings.clear()
        changed()
    }

    private fun changed() {
        diagnostics.toList().forEach { it() }
        budget.accountChanged(settings.config?.id)
        qw.configurationChanged()
        repository.onConfigurationChanged()
    }

    fun haSources(): List<Pair<WeatherSourceRef.HomeAssistant, String>> = if (serverId().isEmpty()) emptyList()
    else ha.store.discovered("weather").map { WeatherSourceRef.HomeAssistant(it.id, serverId()) to ha.store.name(it) }

    fun test(done: (WeatherConnectionTest) -> Unit): () -> Unit {
        val source = places.places.asSequence().flatMap { it.sources.asSequence() }
            .filterIsInstance<WeatherSourceRef.QWeather>().firstOrNull()
            ?: WeatherSourceRef.QWeather(WeatherCoordinates("39.92".toBigDecimal(), "116.41".toBigDecimal()))
        val query = WeatherQuery(WeatherBlock.CURRENT)
        return try {
            request(checkNotNull(QWeatherProvider.endpoint(source, query)), true,
                { QWeatherParser.parse(it, ZoneId.of("UTC"), query) }, explicitTest = true,
                onCancelled = { done(WeatherConnectionTest.Cancelled) }) { result ->
                if (result is WeatherResult.Data) repository.onConfigurationChanged(resetAuthorization = true)
                done(when (result) {
                    is WeatherResult.Data -> if (result.parsed.data is WeatherData.Current) WeatherConnectionTest.Verified
                        else WeatherConnectionTest.NoWeather
                    is WeatherResult.Failed -> if (result.failure.attempted) WeatherConnectionTest.Failed(result.failure)
                        else WeatherConnectionTest.NotRun(result.failure.message)
                })
            }
        } catch (_: Exception) {
            done(WeatherConnectionTest.NotRun("无法启动连接测试，请重试"))
            return {}
        }
    }

    data class City(val name: String, val area: String, val coordinates: WeatherCoordinates,
                    val locationId: String?, val zone: ZoneId?, val attribution: WeatherAttribution)

    fun search(query: String, done: (List<City>, String?) -> Unit): () -> Unit {
        require(query.isNotBlank() && query.length <= 100) { "请输入城市或区县名称" }
        val geo = QWeatherProvider.cityLookup(query)
        return request(geo, false, { ParsedWeather(null) }) { result ->
            when (result) {
                is WeatherResult.Failed -> done(emptyList(), result.failure.message)
                is WeatherResult.Data -> {
                    val attribution = QWeatherParser.parse(result.wire, ZoneId.of("UTC"), WeatherQuery(WeatherBlock.CURRENT)).attribution
                    val cities = result.wire.objects("location").mapNotNull { item ->
                        runCatching {
                            City(item.getString("name"), listOfNotNull(item.text("adm2"), item.text("adm1"),
                                item.text("country")).distinct().joinToString(" / "),
                                WeatherCoordinates(item.getString("lat").toBigDecimal(), item.getString("lon").toBigDecimal()),
                                item.text("id")?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,40}")) },
                                item.text("tz")?.let { runCatching { ZoneId.of(it) }.getOrNull() }, attribution)
                        }.getOrNull()
                    }
                    done(cities, null)
                }
            }
        }
    }

    fun select(city: City, zone: ZoneId): WeatherPlace = WeatherPlace(UUID.randomUUID().toString(), city.name, zone,
        listOf(WeatherSourceRef.QWeather(city.coordinates, city.locationId))).also(places::addLookup)

    fun favorite(previewId: String?, publicCandidate: String?, name: String, zone: ZoneId,
                 done: (WeatherPlace?, String?) -> Unit): () -> Unit {
        val city = publicCandidate?.let { runCatching { WeatherSourceRef.QWeatherCity(it) }.getOrNull() }
        if (city == null) {
            done(null, "此地点没有可验证的公开编号，请用自己的名称、坐标和时区保存")
            return {}
        }
        require(name.isNotBlank()) { "请输入收藏名称" }
        var cancelled = false
        val cancel = publicLocations.verify(city) { found ->
            scheduler.execute {
                if (cancelled) return@execute
                if (found != true) {
                    done(null, if (found == null) "公开地点目录暂时无法访问，请稍后重试"
                    else "公开目录未收录该地点。可以用自己提供的坐标和时区保存")
                } else if (previewId != null && !places.isTemporary(previewId)) {
                    done(null, "预览地点已移除，请重新搜索")
                } else {
                    val place = WeatherPlace(previewId ?: UUID.randomUUID().toString(), name, zone, listOf(city), favorite = true)
                    if (runCatching { places.saveFavorite(place) }.isSuccess) done(place, null)
                    else done(null, "无法保存收藏，请检查存储空间或地点数量")
                }
            }
        }
        return { cancelled = true; cancel() }
    }

    private fun request(endpoint: QWeatherEndpoint, core: Boolean, parse: (JSONObject) -> ParsedWeather,
                        explicitTest: Boolean = false, onCancelled: () -> Unit = {},
                        done: (WeatherResult) -> Unit): () -> Unit {
        val config = settings.config
        if (config == null) {
            done(WeatherResult.Failed(WeatherFailure(WeatherState.UNCONFIGURED, settings.problem, attempted = false)))
            return {}
        }
        var finished = false
        var stopNetwork: (() -> Unit)? = null
        lateinit var cancel: () -> Unit
        cancel = {
            if (!finished) {
                finished = true
                stopNetwork?.invoke()
                diagnostics -= cancel
                onCancelled()
            }
        }
        diagnostics += cancel
        try {
            stopNetwork = qw.request(config, endpoint, core, parse, explicitTest) { result ->
                scheduler.execute {
                    if (!finished && settings.config?.id == config.id) {
                        finished = true
                        diagnostics -= cancel
                        done(result)
                    }
                }
            }
        } catch (failure: Exception) {
            finished = true
            diagnostics -= cancel
            throw failure
        }
        return cancel
    }

    override fun close() {
        if (networkRegistered) connectivity.unregisterNetworkCallback(network)
        diagnostics.toList().forEach { it() }
        repository.close()
        worker.shutdown()
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}
