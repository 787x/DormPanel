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
    private val demoCatalog = SourceCardCatalog(demo, labels, { demoHome.homeState }) {
        controlCardCandidates(demoHome.homeState.entities)
    }
    internal var storageUnavailable = false
        private set
    internal val hasIsolatedToken get() = tokens.hasIsolatedToken()
    internal var fleet = runCatching { tokens.loadFleet(preferences.readLegacy()) }.getOrElse {
        storageUnavailable = true
        HaFleet(emptyList(), "", BackendMode.DEMO)
    }
        private set
    val settings get() = fleet.settings
    internal var canChangeScope = { true }
    internal var hiddenCards = { 0 }
    internal var onScopeChanged: (String) -> Unit = {}
    internal val scope get() = if (settings.mode == BackendMode.DEMO) "demo" else fleet.current?.scope.orEmpty()
    internal var liveAddress: HaAddress? = null
        private set
    private var weatherHaAccount: String? = null
    internal val weatherServices = com.dormpanel.app.weather.WeatherServices(context, scheduler, ha,
        { scope.takeIf { it.isNotEmpty() }?.let { com.dormpanel.app.weather.weatherDigest(it) }.orEmpty() },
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
    internal val routeProblem: String get() {
        val refused = fleet.current?.keys.orEmpty().filter { it.id in routes.rejectedKeys }
        if (refused.isEmpty()) return ha.status.detail
        val seconds = (routes.cooldownMillis + 999) / 1000
        return "认证失败：" + refused.joinToString { it.name } +
            if (seconds > 0) "，约 ${seconds} 秒后重试" else ""
    }
    internal val routes = HaRouting(http, scheduler, ha, { fleet.current?.token(it) }) { address, candidate ->
        liveAddress = address
        val token = fleet.current?.token(address)
        weatherHaAccount = token?.let { com.dormpanel.app.weather.weatherDigest(scope + Char.MIN_VALUE + it) }
        val coolingDown = address == null && settings.mode == BackendMode.HOME_ASSISTANT && fleet.routes.isNotEmpty()
        ha.configureRoute(settings.copy(baseUrl = address?.url.orEmpty()), token, scope, candidate,
            coolingDown = coolingDown)
        weatherRepository.onConfigurationChanged()
    }
    init {
        routes.watchNetwork(context)
        appearance.themeCommand = ha::requestTheme; appearance.opacityCommand = ha::requestOpacity
        activate()
    }
    private fun savedEndpoint() = runCatching { HaEndpoint.parse(settings.baseUrl).base }.getOrDefault("")
    private fun savedToken() = fleet.current?.token(fleet.primary)
    fun hasToken() = !savedToken().isNullOrBlank()
    internal fun tokenStamp() = fleet.revision
    internal fun testToken(endpoint: HaEndpoint, entered: String): String {
        val saved = savedToken()
        requireHaToken(endpoint.base, savedEndpoint(), !saved.isNullOrBlank(), entered, required = true)
        return entered.trim().ifEmpty { checkNotNull(saved) }
    }
    fun save(value: HaConnectionSettings, enteredToken: String) {
        val normalized = value.copy(baseUrl = if (value.baseUrl.isBlank()) "" else HaEndpoint.parse(value.baseUrl).base)
        if (normalized.baseUrl.isEmpty() && (enteredToken.isNotBlank() || fleet.primary != null)) {
            throw HaTokenRequired("请输入 HA 服务地址，移除地址请使用服务器管理")
        }
        requireHaToken(normalized.baseUrl, savedEndpoint(), hasToken(), enteredToken,
            required = normalized.mode == BackendMode.HOME_ASSISTANT && normalized.baseUrl.isNotBlank())
        val server = fleet.current
        if (server == null) {
            saveFleet(HaFleet.create(normalized, enteredToken.trim()).copy(revision = fleet.revision))
            return
        }
        val primary = fleet.primary
        val oldKey = server.keys.find { it.id == primary?.key }
        val key = if (enteredToken.isBlank()) oldKey else HaKey(oldKey?.id ?: haId(),
            oldKey?.name ?: "新凭据-" + haId().take(5), enteredToken.trim())
        val addresses = server.addresses.toMutableList()
        require(addresses.size <= 1 || normalized.baseUrl == primary?.url) { "请在服务器管理中修改地址" }
        if (normalized.baseUrl.isNotEmpty()) {
            val replacement = HaAddress(normalized.baseUrl, key?.id.orEmpty(),
                key != null && (primary?.enabled != false || enteredToken.isNotBlank()), primary?.id ?: haId())
            if (primary == null) addresses.add(replacement) else addresses[addresses.indexOf(primary)] = replacement
        }
        val changed = server.copy(mapping = normalized.copy(mode = BackendMode.DEMO, baseUrl = ""),
            keys = server.keys.filterNot { it.id == key?.id } + listOfNotNull(key), addresses = addresses)
        saveFleet(fleet.copy(mode = normalized.mode, servers = fleet.servers.map { if (it == server) changed else it }))
    }
    internal fun saveFleet(value: HaFleet) {
        check(!storageUnavailable && value.revision == fleet.revision) { "配置已变化或无法解密" }
        val updated = value.copy(revision = haId())
        check((if (updated.mode == BackendMode.DEMO) "demo" else updated.current?.scope.orEmpty()) == scope || canChangeScope()) { "桌面正在保存，请稍后重试" }
        tokens.saveFleet(updated)
        routes.credentialsChanged(fleet, updated)
        val previous = scope
        fleet = updated
        activate()
        if (previous != scope || hiddenCards() > 0 && canChangeScope()) onScopeChanged(scope)
    }
    internal fun reconnect() = activate()
    fun clearCredentials() {
        val id = fleet.primary?.key ?: return
        saveFleet(fleet.copy(servers = fleet.servers.map { server ->
            if (server != fleet.current) server else server.copy(keys = server.keys.filterNot { it.id == id },
                addresses = server.addresses.map { if (it.key == id) it.copy(key = "", enabled = false) else it })
        }))
    }
    private fun activate() {
        unsubscribeCards?.invoke()
        active.removeListener(relay); activeCatalog.removeListener(catalogRelay)
        active = if (settings.mode == BackendMode.DEMO) demo else ha
        activeCatalog = if (settings.mode == BackendMode.DEMO) demoCatalog else ha.catalog
        home.activate(if (settings.mode == BackendMode.DEMO) demoHome else ha) {
            routes.start(if (settings.mode == BackendMode.DEMO) emptyList() else fleet.routes, scope)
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
    fun close() { routes.close(); unsubscribeCards?.invoke(); cardListeners.clear(); weatherServices.close(); home.close(); ha.stop(); http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
}
