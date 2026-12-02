package com.dormpanel.app.ha

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.data.*
import com.dormpanel.app.home.*

class MainHaScheduler : HaScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun execute(action: () -> Unit) { handler.post(action) }
    override fun after(delayMillis: Long, action: () -> Unit): () -> Unit {
        val task = Runnable(action); handler.postDelayed(task, delayMillis); return { handler.removeCallbacks(task) }
    }
}
/** Stable providers retain this boundary when settings switch the backend at runtime. */
class DashboardBackend(context: Context, appearance: AppearanceController, labels: CatalogLabels) : DashboardDataSource, HomeControlSource {
    internal val scheduler = MainHaScheduler()
    private val http = haHttpClient()
    val relayHttp: okhttp3.OkHttpClient get() = http
    val rest = HaRestClient(http, scheduler)
    private val preferences = HaSettingsStore(context)
    private val tokens = HaTokenStore(context)
    val relayIdentity = HaRelayIdentityStore(context)
    var relayStatus: String = "Waiting for Home Assistant"
    val ha = HaDashboardDataSource(scheduler, http, appearance, memory = LightControlMemory(PreferencesLightMemoryStore(context)),
        weatherCards = labels.weatherCandidates())
    private val demo = FakeDashboardDataSource(DemoHaCards(scheduler))
    private val demoHome = DemoHomeSource(demo)
    val homeSelection = HomeSelection()
    private val home = DemandHomeSource(demoHome, homeSelection::reconcile)
    override val homeState get() = home.homeState
    override fun addHomeListener(listener: (HomeControlState) -> Unit) = home.addHomeListener(listener)
    override fun removeHomeListener(listener: (HomeControlState) -> Unit) = home.removeHomeListener(listener)
    override fun activateEntity(id: String) = home.activateEntity(id)
    override fun command(target: HomeTarget, command: HomeCommand) = home.command(target, command)
    private val demoCatalog = SourceCardCatalog(demo, labels) { controlCardCandidates(demoHome.homeState.entities) }
    var settings = preferences.read(); private set
    private var weatherHaAccount: String? = null
    internal val weatherServices = com.dormpanel.app.weather.WeatherServices(context, scheduler, ha,
        { settings.baseUrl.takeIf { it.isNotEmpty() }?.let { com.dormpanel.app.weather.weatherDigest(it) }.orEmpty() },
        { weatherHaAccount })
    val weatherRepository get() = weatherServices.repository
    private var active: DashboardDataSource = demo
    private val cardListeners = linkedSetOf<() -> Unit>()
    private var unsubscribeCards: (() -> Unit)? = null
    override val haCards: HaCardData = object : HaCardData {
        private val current get() = checkNotNull(active.haCards)
        override val scope get() = current.scope
        override val connected get() = current.connected
        override fun discover(kind: HaCardKind) = current.discover(kind)
        override fun entity(id: String) = current.entity(id)
        override fun measurements(sensorId: String) = current.measurements(sensorId)
        override fun execute(id: String) = current.execute(id)
        override fun history(id: String, range: HistoryRange, listener: (HistoryResult) -> Unit) =
            current.history(id, range, listener)
        override fun refreshHistory(id: String, range: HistoryRange) = current.refreshHistory(id, range)
        override fun observe(listener: () -> Unit): () -> Unit {
            cardListeners += listener
            listener()
            return { cardListeners -= listener }
        }
    }
    private var activeCatalog: CardCatalog = demoCatalog
    private val listeners = linkedSetOf<(DashboardData) -> Unit>()
    private val catalogListeners = linkedSetOf<(List<CardAddCandidate>) -> Unit>()
    private val relay: (DashboardData) -> Unit = { data -> listeners.toList().forEach { it(data) } }
    private val catalogRelay: (List<CardAddCandidate>) -> Unit = { entries -> catalogListeners.toList().forEach { it(entries) } }
    override val state get() = active.state
    val catalog = object : CardCatalog {
        override val candidates get() = activeCatalog.candidates
        override fun addListener(listener: (List<CardAddCandidate>) -> Unit) { catalogListeners += listener; listener(candidates) }
        override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) { catalogListeners -= listener }
    }
    init {
        appearance.themeCommand = ha::requestTheme; appearance.opacityCommand = ha::requestOpacity
        activate()
    }
    private fun savedEndpoint() = runCatching { HaEndpoint.parse(settings.baseUrl).base }.getOrDefault("")
    private fun savedToken() = tokens.readFor(savedEndpoint())
    fun hasToken() = !savedToken().isNullOrBlank()
    internal fun tokenStamp() = com.dormpanel.app.weather.weatherDigest(savedToken().orEmpty())
    internal fun testToken(endpoint: HaEndpoint, entered: String): String {
        val saved = savedToken()
        requireHaToken(endpoint.base, savedEndpoint(), !saved.isNullOrBlank(), entered, required = true)
        return entered.trim().ifEmpty { checkNotNull(saved) }
    }
    fun save(value: HaConnectionSettings, enteredToken: String) {
        val normalized = value.copy(baseUrl = if (value.baseUrl.isBlank()) "" else HaEndpoint.parse(value.baseUrl).base)
        requireHaToken(normalized.baseUrl, savedEndpoint(), hasToken(), enteredToken,
            required = normalized.mode == BackendMode.HOME_ASSISTANT && normalized.baseUrl.isNotBlank())
        if (enteredToken.isNotBlank()) {
            require(normalized.baseUrl.isNotBlank()) { "请输入 HA 服务地址" }
            tokens.write(enteredToken.trim(), normalized.baseUrl)
        }
        check(preferences.write(normalized)) { "无法保存 HA 连接配置" }
        settings = normalized
        activate()
    }
    internal fun reconnect() = activate()
    fun clearCredentials() { tokens.clear(); activate() }
    private fun activate() {
        unsubscribeCards?.invoke()
        active.removeListener(relay); activeCatalog.removeListener(catalogRelay)
        active = if (settings.mode == BackendMode.DEMO) demo else ha
        activeCatalog = if (settings.mode == BackendMode.DEMO) demoCatalog else ha.catalog
        home.activate(if (settings.mode == BackendMode.DEMO) demoHome else ha) {
            val token = savedToken()
            weatherHaAccount = token?.takeIf { settings.mode == BackendMode.HOME_ASSISTANT && settings.baseUrl.isNotBlank() }
                ?.let { com.dormpanel.app.weather.weatherDigest(settings.baseUrl + Char.MIN_VALUE + it) }
            ha.configure(settings, token)
            weatherRepository.onConfigurationChanged()
        }
        active.addListener(relay); activeCatalog.addListener(catalogRelay)
        unsubscribeCards = active.haCards?.observe { cardListeners.toList().forEach { it() } }
    }
    override fun addListener(listener: (DashboardData) -> Unit) { listeners += listener; listener(state) }
    override fun removeListener(listener: (DashboardData) -> Unit) { listeners -= listener }
    override fun toggleLight(id: String) = active.toggleLight(id)
    override fun toggleSwitch(sourceId: String, identity: SwitchIdentity) = active.toggleSwitch(sourceId, identity)
    override fun setLightPower(id: String, on: Boolean) = active.setLightPower(id, on)
    override fun setBrightness(id: String, percent: Int) = active.setBrightness(id, percent)
    override fun setColorTemperature(id: String, kelvin: Int) = active.setColorTemperature(id, kelvin)
    fun close() { unsubscribeCards?.invoke(); cardListeners.clear(); weatherServices.close(); home.close(); ha.stop(); http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
}
