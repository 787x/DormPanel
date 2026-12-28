package com.dormpanel.app.ha

import com.dormpanel.app.data.*
import com.dormpanel.app.home.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.appearance.*
import okhttp3.OkHttpClient
import org.json.JSONObject

class HaDashboardDataSource(private val scheduler: HaScheduler, http: OkHttpClient, private val appearance: AppearanceController,
    private val projector: HaProjector = DefaultHaProjector,
    private val memory: LightControlMemory = LightControlMemory(),
    private val weatherCards: List<CardAddCandidate> =
        weatherCandidates("Weather", "Preferred HA weather", "Classic weather", "Temperature and text forecast",
            "2×3 Compact weather", "Current weather and up to three forecasts"),
) : DashboardDataSource, HomeControlSource {
    val store = HaEntityStore()
    private val deviceRequests = mutableMapOf<HomeTarget, DeviceRequest>()
    var settings = HaConnectionSettings(); private set
    var status = HaStatus(HaConnectionState.NOT_CONFIGURED); private set
    internal var statusChangedAt = 0L; private set
    override var state = projector.dashboard(store, false, ""); private set
    // Fresh access is independent of notification deduplication; never cache unused Home projections.
    override val homeState get() = projectHome(store.lightStates(connected).mapValues { memory.project(it.value) })
    private var lastEmittedHomeState: HomeControlState? = null
    private val homeListeners = linkedSetOf<(HomeControlState) -> Unit>()
    override fun addHomeListener(listener: (HomeControlState) -> Unit) {
        if (!homeListeners.add(listener)) return
        val fresh = homeState
        lastEmittedHomeState = fresh
        listener(fresh)
    }
    override fun removeHomeListener(listener: (HomeControlState) -> Unit) {
        homeListeners -= listener
        if (homeListeners.isEmpty()) lastEmittedHomeState = null
    }
    override fun activateEntity(id: String): Boolean {
        val entity = homeState.entities.find { it.id == id } ?: return false
        if (!connected || entity.availability != Availability.AVAILABLE || !entity.actionable) return false
        entity.controls?.let { controls ->
            val target = entity.target ?: return false
            return controls.primaryCommand()?.let { command(target, it) } == true
        }
        if (entity.kind == HomeKind.LIGHT) return powerLight(id, !entity.isOn)
        if (entity.kind == HomeKind.SWITCH) return sendSwitch(id.removePrefix("ha:"))
        if (entity.kind !in setOf(HomeKind.SCENE, HomeKind.SCRIPT)) return false
        return cardControls.execute(id.removePrefix("ha:"))
    }
    private class DeviceRequest(val stopping: Boolean) {
        var state = DeviceRequestState.SENDING
        var expiry: (() -> Unit)? = null
    }

    private fun clearDeviceRequests() {
        deviceRequests.values.forEach { it.expiry?.invoke() }
        deviceRequests.clear()
    }

    override fun command(target: HomeTarget, command: HomeCommand): Boolean {
        if (!connected || target.sourceId != switchSourceId || "entity" in registryPending ||
            "entity" in registryDirty || "device" in registryPending || "device" in registryDirty) return false
        val raw = store.entities[target.identity.entityId.removePrefix("ha:")] ?: return false
        val entity = store.homeDevice(raw, connected)?.takeIf { it.target == target } ?: return false
        if (target.identity.isPersistent && !switchRegistryReady) return false
        val call = entity.deviceService(command) ?: return false
        val previous = deviceRequests[target]
        val stopping = command == HomeCommand.MoveCover(CoverOperation.STOP)
        if (previous?.state?.busy == true &&
            (!stopping || previous.stopping)) return false

        val request = DeviceRequest(stopping)
        val sent = socket.service(call.domain, call.service, call.entityId, JSONObject(call.data)) { result ->
            if (deviceRequests[target] !== request) return@service
            val error = result.optJSONObject("error")?.text("code")
            request.state = when {
                result.optBoolean("success") -> DeviceRequestState.ACCEPTED
                error in setOf("unauthorized", "forbidden", "not_allowed") -> DeviceRequestState.DENIED
                else -> DeviceRequestState.FAILED
            }
            request.expiry = scheduler.after(if (request.state == DeviceRequestState.ACCEPTED) 2500 else 5000) {
                deviceRequests.remove(target)
                publish(switchChanged = target.identity.isVirtual)
            }
            publish(switchChanged = target.identity.isVirtual)
        }
        if (!sent) return false
        previous?.expiry?.invoke()
        deviceRequests[target] = request
        publish(switchChanged = target.identity.isVirtual)
        return true
    }

    private fun projectHome(lights: Map<String, LightState>): HomeControlState {
        val home = projector.home(store, connected, lights)
        return home.copy(entities = home.entities.map { entity ->
            when (entity.kind) {
                HomeKind.SCENE, HomeKind.SCRIPT -> entity.copy(actionState = cardControls.entity(entity.id.removePrefix("ha:"))?.action)
                else -> deviceRequests[entity.target]?.let { entity.copy(request = it.state) } ?: entity
            }
        })
    }

    private val pendingSwitches = mutableMapOf<String, () -> Unit>()
    private fun clearPendingSwitches() {
        pendingSwitches.values.forEach { it() }
        pendingSwitches.clear()
    }

    private fun sendSwitch(id: String): Boolean {
        if (!connected || !id.startsWith("switch.") || id in pendingSwitches) return false
        val entity = store.entities[id] ?: return false
        val service = when (entity.value) { "on" -> "turn_off"; "off" -> "turn_on"; else -> return false }
        if (!socket.service("switch", service, id)) return false
        pendingSwitches[id] = scheduler.after(2500) { pendingSwitches.remove(id) }
        return true
    }

    override fun toggleSwitch(sourceId: String, identity: SwitchIdentity): Boolean {
        if (!connected || !switchRegistryReady || registryPending.any { it == "entity" || it == "device" }) return false
        val channel = state.switches.resolve(sourceId, identity) ?: return false
        if (channel.availability != Availability.AVAILABLE) return false
        if (identity.isVirtual) {
            val on = channel.isOn ?: return false
            return command(HomeTarget(sourceId, identity), HomeCommand.Power(!on))
        }
        return sendSwitch(identity.entityId.removePrefix("ha:"))
    }
    var candidates = emptyList<CardAddCandidate>(); private set
    private val listeners = linkedSetOf<(DashboardData) -> Unit>()
    private val catalogListeners = linkedSetOf<(List<CardAddCandidate>) -> Unit>()
    private val observedSwitchValues = linkedSetOf<(String) -> Unit>()
    internal fun observeSwitchValues(listener: (String) -> Unit): AutoCloseable {
        observedSwitchValues += listener
        return AutoCloseable { observedSwitchValues -= listener }
    }
    private val statusListeners = linkedSetOf<(HaStatus) -> Unit>()
    private val relayReadyListeners = linkedSetOf<() -> Unit>()
    private val relayDisconnectListeners = linkedSetOf<() -> Unit>()
    private val relayEventListeners = linkedSetOf<(JSONObject) -> Unit>()
    private var legacyHelpers = false
    internal var nativeControlSupported: Boolean? = null
        private set
    internal var onNativeProtocolSupported: (() -> Unit)? = null

    internal fun enableLegacyControls(enabled: Boolean) {
        legacyHelpers = connected && enabled
        if (!legacyHelpers) deviceCommands.clear()
    }
    private var initialized = false
    private val registryPending = mutableSetOf<String>()
    private val registryDirty = mutableSetOf<String>()
    private var switchRegistryReady = false
    private var registryRetry: (() -> Unit)? = null
    private var registryRetryStep = 0
    private var registryRetryAllowed = false
    private var switchSourceId = ""
    private var legacyForecast: (() -> Unit)? = null
    private val weatherListeners = linkedSetOf<(String) -> Unit>()
    internal fun observeWeather(listener: (String) -> Unit): () -> Unit {
        weatherListeners += listener
        return { weatherListeners -= listener }
    }
    private var weatherId = ""
    private val bufferedEvents = mutableListOf<JSONObject>()
    // One timer per light: brightness and Kelvin are sent in one coherent payload.
    // Keep the unsent command separate from observations: an earlier service's event
    // may update memory during this 180ms window, but must not rewrite the queued input.
    private val pendingLights = mutableMapOf<String, LightControlValues>()
    private val commands = LatestCommands(scheduler) { entity, _, _ ->
        val intent = pendingLights.remove("ha:$entity")
        val light = state.lights["ha:$entity"]
        if (connected && light?.availability == Availability.AVAILABLE) sendOn(light, intent)
    }
    var remoteBrightness: ((Int) -> Unit)? = null
    var acceptBrightnessSnapshot: () -> Boolean = { true }
    var remoteVolume: ((Int) -> Unit)? = null
    var remoteSystemBrightness: ((Int) -> Unit)? = null
    var remoteBlackout: ((Boolean) -> Unit)? = null
    var remoteSystemAutomatic: ((Boolean) -> Unit)? = null
    var remoteFollowSystem: ((Boolean) -> Unit)? = null
    var remoteKeepAwake: ((Boolean) -> Unit)? = null
    var remoteStartAfterBoot: ((Boolean) -> Unit)? = null
    private val deviceCommands = LatestCommands(scheduler) { entity, property, value ->
        if (numberHelper(entity, if (property == "brightness") 1 else 0) != null) socket.service("input_number", "set_value", entity,
            JSONObject().put("value", value))
    }
    private var socket = HaWebSocketClient(http, scheduler, ::statusChanged, ::initialize, ::event)
    private val sensorHistory = HaSensorHistory(http, scheduler)
    private val cardControls = HaCardControls(store, scheduler, sensorHistory,
        { id, callback -> socket.service(id.substringBefore('.'), "turn_on", id, callback = callback) },
        { publish(cardChanged = true) })
    override val haCards: HaCardData get() = cardControls
    internal val forecasts = HaForecastSubscriptions(socket, scheduler)
    val connected get() = status.state == HaConnectionState.CONNECTED
    val relayChannel: HaRelayChannel = object : HaRelayChannel {
        override val origin get() = settings.baseUrl
        override val ready get() = connected
        override fun request(message: JSONObject, callback: (JSONObject) -> Unit) = socket.request(message, callback)
        override fun subscribe(message: JSONObject, onResult: (JSONObject) -> Unit, onEvent: (JSONObject) -> Unit) =
            socket.subscribe(message, onResult, onEvent)
        override fun addReadyListener(listener: () -> Unit) { relayReadyListeners += listener; if (connected) listener() }
        override fun removeReadyListener(listener: () -> Unit) { relayReadyListeners -= listener }
        override fun addDisconnectListener(listener: () -> Unit) { relayDisconnectListeners += listener }
        override fun removeDisconnectListener(listener: () -> Unit) { relayDisconnectListeners -= listener }
        override fun addEventListener(listener: (JSONObject) -> Unit) { relayEventListeners += listener }
        override fun removeEventListener(listener: (JSONObject) -> Unit) { relayEventListeners -= listener }
    }
    private val protocolProbe = HaRetryRequest(relayChannel, scheduler)

    private fun resetControlConnection() {
        protocolProbe.cancel()
        legacyHelpers = false
        nativeControlSupported = null
        relayDisconnectListeners.toList().forEach { it() }
    }
    fun addStatusListener(listener: (HaStatus) -> Unit) { statusListeners += listener; listener(status) }
    fun removeStatusListener(listener: (HaStatus) -> Unit) { statusListeners -= listener }
    private fun statusChanged(value: HaStatus) {
        if (status.state != value.state) statusChangedAt = System.currentTimeMillis()
        status = value
        if (!connected) {
            resetRegistryRetry()
            switchRegistryReady = false
            store.deviceRegistryKnown = false
            clearPendingSwitches()
            clearDeviceRequests()
            resetControlConnection()
            initialized = false; registryPending.clear(); registryDirty.clear(); commands.clear(); deviceCommands.clear(); pendingLights.clear(); legacyForecast?.invoke(); legacyForecast = null
        } else scheduleRegistryRetry()
        forecasts.connection(connected)
        cardControls.connection(connected, value.state == HaConnectionState.AUTH_ERROR)
        publish(rebuild = true); statusListeners.toList().forEach { it(value) }
    }
    fun configure(value: HaConnectionSettings, token: String?) = configureRoute(value, token, value.baseUrl, null, false)

    internal fun configureRoute(value: HaConnectionSettings, token: String?, scope: String,
                                candidate: HaStandby?, managed: Boolean = true, coolingDown: Boolean = false) {
        val identity = com.dormpanel.app.weather.weatherDigest(scope)
        val changedServer = switchSourceId != identity
        stopConnection()
        if (candidate != null) {
            socket = candidate.socket
            forecasts.socket = socket
        }
        socket.externallyManaged = managed
        settings = value
        memory.scope(scope)
        switchSourceId = identity
        store.homeSourceId = switchSourceId
        if (changedServer) {
            store.temperatureUnit = ""
            store.snapshot(org.json.JSONArray())
            store.resetRegistries()
            store.forecast = emptyList()
            weatherId = ""
        }
        val credential = token?.takeIf { value.mode == BackendMode.HOME_ASSISTANT && value.baseUrl.isNotBlank() && it.isNotBlank() }
        val endpoint = credential?.let { runCatching { HaEndpoint.parse(value.baseUrl) }.getOrNull() }
        // Apply the replacement configuration directly so a reconnect can retain the
        // deadline for the same endpoint and token. An absent configuration clears it.
        sensorHistory.configure(endpoint, credential.takeIf { endpoint != null })
        when {
            candidate != null -> {
                socket.adopt(::statusChanged, ::initialize, ::event)
                initializeSession(candidate.snapshot)
            }
            endpoint != null -> socket.start(endpoint, credential)
            coolingDown -> statusChanged(HaStatus(HaConnectionState.AUTH_ERROR, "Authentication rejected; retry pending."))
            credential == null -> statusChanged(HaStatus(HaConnectionState.NOT_CONFIGURED,
                if (value.mode == BackendMode.HOME_ASSISTANT) "Enter HA URL and access token." else "Demo backend"))
            else -> statusChanged(HaStatus(HaConnectionState.ERROR, "Invalid HA base URL."))
        }
    }

    fun stop() {
        stopConnection()
        sensorHistory.configure(null, null)
    }

    private fun stopConnection() {
        socket.stop()
        cardControls.connection(false)
        resetRegistryRetry()
        switchRegistryReady = false
        resetControlConnection()
        forecasts.connection(false)
        commands.clear()
        deviceCommands.clear()
        pendingLights.clear()
        clearPendingSwitches()
        clearDeviceRequests()
        legacyForecast?.invoke()
        legacyForecast = null
        initialized = false
        bufferedEvents.clear()
        registryPending.clear()
        registryDirty.clear()
    }
    private fun initialize() = initializeSession(null)
    private fun initializeSession(verified: JSONObject?) {
        bufferedEvents.clear()
        socket.request(JSONObject().put("type", "get_config")) { result ->
            val unit = result.optJSONObject("result")?.optJSONObject("unit_system")?.text("temperature").orEmpty()
            if (result.optBoolean("success") && unit in setOf("°C", "°F", "K")) {
                store.temperatureUnit = unit
                if (connected) publish()
            }
        }
        fun applySnapshot(snapshot: JSONObject) {
            val states = snapshot.optJSONArray("result")
            if (!snapshot.optBoolean("success") || states == null) { socket.resyncFailed(); return }
            store.resetRegistries()
            store.snapshot(states)
            // Events preceding the get_states result are already represented by its newer snapshot.
            bufferedEvents.clear()
            refreshRegistry("entity") {
                refreshRegistry("device") {
                    refreshRegistry("area") {
                        refreshRegistry("service") {
                            initialized = true
                            bufferedEvents.forEach(store::event); bufferedEvents.clear()
                            store.lightStates(true).values.forEach(memory::observe)
                            selectWeather(); socket.synchronized()
                            negotiateControls()
                            fetchForecast()
                            relayReadyListeners.toList().forEach { it() }
                            registryDirty.toList().forEach { kind -> registryDirty -= kind; refreshRegistry(kind) }
                        }
                    }
                }
            }
        }
        if (verified != null) applySnapshot(verified) else {
            socket.request(JSONObject().put("type", "subscribe_events").put("event_type", "state_changed")) { subscription ->
                if (subscription.optBoolean("success")) {
                    socket.request(JSONObject().put("type", "get_states"), ::applySnapshot)
                } else socket.resyncFailed()
            }
        }
        (listOf("entity", "device", "area").map { "${it}_registry_updated" } + listOf("service_registered", "service_removed")).forEach { event ->
            socket.request(JSONObject().put("type", "subscribe_events").put("event_type", event))
        }
        socket.request(JSONObject().put("type", "subscribe_events").put("event_type", "dormpanel_transfer_available"))
    }
    private fun negotiateControls() {
        protocolProbe.start({ JSONObject().put("type", "dormpanel/control_protocol") }) { result ->
            val version = result.optJSONObject("result")?.opt("version")
            when {
                result.optBoolean("success") && version == NativeDeviceControls.VERSION -> {
                    nativeControlSupported = true
                    onNativeProtocolSupported?.invoke()
                    true
                }
                result.optJSONObject("error")?.optString("code") == "unknown_command" -> {
                    nativeControlSupported = false
                    enableLegacyControls(true)
                    applyAppearance()
                    applyDeviceHelpers()
                    true
                }
                else -> {
                    // Keep live Helper events available during recovery without applying cached settings.
                    enableLegacyControls(true)
                    false
                }
            }
        }
    }
    private fun resetRegistryRetry() {
        registryRetry?.invoke()
        registryRetry = null
        registryRetryStep = 0
        registryRetryAllowed = false
    }

    private fun scheduleRegistryRetry() {
        if (!connected || !registryRetryAllowed || registryRetry != null || "entity" in registryPending) return
        val delay = REGISTRY_RETRY_DELAYS[registryRetryStep]
        registryRetryStep = (registryRetryStep + 1).coerceAtMost(REGISTRY_RETRY_DELAYS.lastIndex)
        registryRetry = scheduler.after(delay) {
            registryRetry = null
            if (connected && registryRetryAllowed) refreshRegistry("entity", retryFullOnly = true)
        }
    }

    private fun refreshRegistry(kind: String, retryFullOnly: Boolean = false, done: () -> Unit = {}) {
        if (kind == "entity" && !retryFullOnly) resetRegistryRetry()
        if (!registryPending.add(kind)) { registryDirty += kind; return }
        var displayRegistry: Any? = null
        fun complete() {
            registryPending -= kind
            if (registryDirty.remove(kind)) { refreshRegistry(kind, done = done); return }
            // Initialization's nested completions publish once at synchronized(), not once per unwind.
            val wasInitialized = initialized
            if (wasInitialized) {
                val previous = weatherId
                selectWeather()
                publish(rebuild = true)
                if (weatherId != previous) fetchForecast()
            }
            if (kind == "entity") scheduleRegistryRetry()
            done()
        }
        fun full() {
            val accept: (JSONObject) -> Unit = accept@{ result ->
                if (kind == "entity" && kind in registryDirty) {
                    complete()
                    return@accept
                }
                val array = result.optJSONArray("result")
                if (result.optBoolean("success")) {
                    when (kind) {
                        "entity" -> array?.let(store::registry)
                        "device" -> array?.let(store::deviceRegistry)
                        "area" -> array?.let(store::areaRegistry)
                    }
                }
                if (kind == "entity") {
                    switchRegistryReady = result.optBoolean("success") && array != null
                    if (switchRegistryReady) resetRegistryRetry() else {
                        if (!retryFullOnly) store.registry(displayRegistry)
                        registryRetryAllowed = result.optJSONObject("error")?.optString("code") !in
                            setOf("unauthorized", "forbidden", "not_allowed", "unknown_command")
                    }
                }
                complete()
            }
            if (!socket.request(JSONObject().put("type", "config/${kind}_registry/list"), accept)) accept(JSONObject())
        }
        if (kind == "service") {
            store.scriptServices(null)
            if (initialized) cardControls.notifyChanged()
            if (!socket.request(JSONObject().put("type", "get_services")) { result ->
                if (result.optBoolean("success")) store.scriptServices(result.optJSONObject("result"))
                complete()
            }) complete()
        } else if (kind == "entity" && !retryFullOnly) {
            if (!socket.request(JSONObject().put("type", "config/entity_registry/list_for_display")) { result ->
                if (result.optBoolean("success")) {
                    val entries = result.opt("result")
                    if (entries is org.json.JSONArray || (entries as? JSONObject)?.optJSONArray("entities") != null) {
                        displayRegistry = entries
                    }
                }
                full()
            }) full()
        } else full()
    }
    private fun event(event: JSONObject) {
        when (event.optString("event_type")) {
            "dormpanel_transfer_available" -> relayEventListeners.toList().forEach { it(event.optJSONObject("data") ?: JSONObject()) }
            "service_registered", "service_removed" -> if (event.optJSONObject("data")?.text("domain") == "script") {
                if (initialized) refreshRegistry("service") else registryDirty += "service"
            }
            "entity_registry_updated", "device_registry_updated", "area_registry_updated" -> {
                val kind = event.optString("event_type").substringBefore('_')
                if (initialized) refreshRegistry(kind) else registryDirty += kind
            }
            "state_changed" -> {
                val data = event.optJSONObject("data") ?: return
                if (!initialized) {
                    if (bufferedEvents.size < 10000) bufferedEvents += data else socket.resyncFailed()
                    return
                }
                val id = data.optString("entity_id")
                val old = store.entities[id]
                store.event(data)
                val next = store.entities[id]
                if (old?.value != next?.value) {
                    pendingSwitches.remove(id)?.invoke()
                    observedSwitchValues.toList().forEach { it(id) }
                }
                if (id.startsWith("weather.")) weatherListeners.toList().forEach { it(id) }
                if (id.startsWith("light.")) store.lightStates(true)["ha:$id"]?.let(memory::observe)
                fun topology(entity: HaEntity?) = entity?.let { listOf(it.attributes.text("friendly_name"), it.attributes.text("device_class"), it.attributes.optJSONArray("supported_color_modes")?.toString(), it.attributes.text("min_color_temp_kelvin"), it.attributes.text("max_color_temp_kelvin")) }
                val numericClassChanged = id.startsWith("sensor.") &&
                    ((old?.value?.toDoubleOrNull()?.isFinite() == true) != (next?.value?.toDoubleOrNull()?.isFinite() == true) ||
                        old?.attributes?.text("state_class") != next?.attributes?.text("state_class"))
                val topologyChanged = topology(old) != topology(next) || numericClassChanged
                val previous = weatherId
                if (topologyChanged) selectWeather()
                val domain = id.substringBefore('.')
                publish(rebuild = topologyChanged, homeRelevant = domain in HOME_DOMAINS,
                    cardChanged = domain in CARD_DOMAINS,
                    switchChanged = (id.startsWith("switch.") || id.startsWith("input_boolean.")) && old?.value != next?.value)
                if (weatherId != previous) fetchForecast()
                applyAppearance(id)
                applyDeviceHelpers(id)
            }
        }
    }
    private fun selectWeather() {
        val next = settings.weatherEntity.ifEmpty { store.discovered("weather").firstOrNull()?.id.orEmpty() }
        if (next != weatherId) { weatherId = next; store.forecast = emptyList() }
    }
    private fun fetchForecast() {
        legacyForecast?.invoke()
        legacyForecast = null
        if (!connected || weatherId.isEmpty()) return
        val entity = weatherId
        val features = store.entities[entity]?.attributes?.optInt("supported_features") ?: 0
        val type = when { features and 1 != 0 -> "daily"; features and 2 != 0 -> "hourly"; features and 4 != 0 -> "twice_daily"; else -> null }
        if (type != null) legacyForecast = forecasts.observe(entity, type) { result ->
            if (connected && entity == weatherId && result.forecast != null) {
                val payload = JSONObject().put(entity, JSONObject().put("forecast", result.forecast))
                store.forecastType = type
                store.forecast = HaEntityStore.forecast(JSONObject().put("response", payload), entity, type)
                publish(homeRelevant = false)
            }
        }
    }
    private fun publish(rebuild: Boolean = false, homeRelevant: Boolean = true, switchChanged: Boolean = false,
        cardChanged: Boolean = false,
    ) {
        val raw = projector.dashboard(store, connected, weatherId)
        val switches = when {
            connected && switchRegistryReady -> if (rebuild || switchChanged) store.switches(switchSourceId).let { switches ->
                switches.copy(channels = switches.channels.mapValues { (_, channel) ->
                    deviceRequests[HomeTarget(switchSourceId, channel.identity)]?.let { channel.copy(request = it.state) } ?: channel
                })
            }
                else state.switches
            !connected && state.switches.sourceId == switchSourceId -> if (!state.switches.connected) state.switches
                else state.switches.copy(connected = false, channels = state.switches.channels.mapValues {
                    it.value.copy(availability = Availability.STALE, request = null)
                })
            else -> DashboardSwitches(switchSourceId, connected)
        }
        val next = raw.copy(lights = raw.lights.mapValues { memory.project(it.value) }, switches = switches)
        val dashboardChanged = next != state
        state = next // Synchronous catalog listeners must also see fresh light projections.
        if (rebuild) rebuildCatalog(next)
        if (cardChanged || rebuild) cardControls.notifyChanged()
        if (dashboardChanged) listeners.toList().forEach { it(next) }
        if (homeRelevant && homeListeners.isNotEmpty()) {
            val home = projectHome(next.lights)
            if (home != lastEmittedHomeState) {
                lastEmittedHomeState = home
                homeListeners.toList().forEach { it(home) }
            }
        }
    }
    private fun rebuildCatalog(data: DashboardData) {
        val next = buildList {
            add(CardAddCandidate("clock", CardCategory.INFORMATION, "clock", "Clock", "Local time", "{}"))
            addAll(weatherCards)
            data.lights.values.forEach { add(CardAddCandidate(it.id, CardCategory.HOME, "light", it.name, "Home Assistant light", entityConfiguration("lightId", it.id),
                entityIds = listOf(it.id.removePrefix("ha:")))) }
            val groups = store.sensorGroups().associateBy { it.id }
            data.sensors.values.forEach { add(CardAddCandidate(it.id, CardCategory.HOME, "sensor", it.name, "Home Assistant climate", entityConfiguration("sensorId", it.id),
                entityIds = groups[it.id]?.let { group -> listOfNotNull(group.temperature, group.humidity) }.orEmpty())) }
            addAll(data.switches.cardCandidates())
            addAll(haCardCandidates(cardControls))
            if (connected && switchRegistryReady) {
                addAll(controlCardCandidates(CONTROL_CARD_KINDS.flatMap { kind ->
                    store.discovered(kind.name.lowercase()).mapNotNull { store.homeDevice(it, connected) }
                }))
            }
        }.map(store::withPickerMetadata)
        if (next != candidates) { candidates = next; catalogListeners.toList().forEach { it(next) } }
    }
    override fun addListener(listener: (DashboardData) -> Unit) { listeners += listener; listener(state) }
    override fun removeListener(listener: (DashboardData) -> Unit) { listeners -= listener }
    // JVM erasure requires distinct catalog method implementation through a dedicated facade.
    val catalog: CardCatalog = object : CardCatalog {
        override val candidates get() = this@HaDashboardDataSource.candidates
        override fun addListener(listener: (List<CardAddCandidate>) -> Unit) { catalogListeners += listener; listener(candidates) }
        override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) { catalogListeners -= listener }
    }
    override fun toggleLight(id: String) { state.lights[id]?.let { setLightPower(id, !it.isOn) } }
    override fun setLightPower(id: String, on: Boolean) { powerLight(id, on) }
    private fun powerLight(id: String, on: Boolean): Boolean {
        val light = state.lights[id] ?: return false
        if (!connected || light.availability != Availability.AVAILABLE) return false
        commands.cancel(id.removePrefix("ha:"))
        pendingLights.remove(id)
        return if (on) sendOn(light) else socket.service("light", "turn_off", id.removePrefix("ha:"))
    }
    private fun sendOn(light: LightState, intent: LightControlValues? = null): Boolean {
        val values = memory.project(light)
        val data = JSONObject()
        if (light.capabilities.brightness) (intent?.brightness ?: values.controlBrightness)?.let { data.put("brightness_pct", it) }
        light.capabilities.colorTemperature?.let { range ->
            (intent?.kelvin ?: values.controlTemperature)?.takeIf { it in range }?.let { data.put("color_temp_kelvin", it) }
        }
        return socket.service("light", "turn_on", light.id.removePrefix("ha:"), data)
    }
    override fun setBrightness(id: String, percent: Int) {
        val light = state.lights[id] ?: return
        if (!connected || light.availability != Availability.AVAILABLE || !light.capabilities.brightness) return
        memory.remember(id, brightness = percent.coerceIn(1, 100))
        pendingLights[id] = (pendingLights[id] ?: LightControlValues()).copy(brightness = percent.coerceIn(1, 100))
        publish()
        commands.put(id.removePrefix("ha:"), "turn_on", 1)
    }
    override fun setColorTemperature(id: String, kelvin: Int) {
        val light = state.lights[id] ?: return
        val range = light.capabilities.colorTemperature ?: return
        if (!connected || light.availability != Availability.AVAILABLE) return
        memory.remember(id, kelvin = kelvin.coerceIn(range))
        if (light.isOn || id in pendingLights) {
            pendingLights[id] = (pendingLights[id] ?: LightControlValues()).copy(kelvin = kelvin.coerceIn(range))
        }
        publish()
        // OFF Kelvin is pending intent only; a later brightness/ON request applies it.
        if (light.isOn) commands.put(id.removePrefix("ha:"), "turn_on", 1)
    }
    private companion object {
        val REGISTRY_RETRY_DELAYS = longArrayOf(5_000, 30_000, 120_000, 600_000)
        val HOME_DOMAINS = HomeKind.entries.map { it.name.lowercase() }.toSet()
        val CARD_DOMAINS = HaCardKind.entries.map { it.domain }.toSet()
    }
    private fun appearanceHelper(id: String, domain: String): HaEntity? {
        if (!connected || !legacyHelpers || !id.startsWith("$domain.")) return null
        return store.entities[id]?.takeIf { it.usable && store.enabled(it) }
    }
    private fun numberHelper(id: String, minimum: Int = 0): HaEntity? = appearanceHelper(id, "input_number")?.takeIf { helper ->
        val configuredMin = helper.attributes.number("min")
        val configuredMax = helper.attributes.number("max")
        (configuredMin == null || configuredMin <= minimum) && (configuredMax == null || configuredMax >= 100)
    }
    private fun booleanHelper(id: String): HaEntity? = appearanceHelper(id, "input_boolean")

    private fun requestDeviceNumber(id: String, percent: Int, minimum: Int) {
        if (percent !in minimum..100 || numberHelper(id, minimum) == null) return
        deviceCommands.put(id, if (minimum == 1) "brightness" else "volume", percent)
    }
    fun requestDisplayBrightness(percent: Int) {
        if (percent in 1..100) requestDeviceNumber(settings.displayBrightnessEntity, percent, 1)
    }
    fun requestSystemBrightness(percent: Int) {
        if (percent in 1..100) requestDeviceNumber(settings.systemBrightnessEntity, percent, 1)
    }
    fun requestBlackout(enabled: Boolean) = requestBooleanHelper(settings.blackoutEntity, enabled)
    fun requestSystemAutomatic(enabled: Boolean) = requestBooleanHelper(settings.systemAutomaticEntity, enabled)
    fun requestFollowSystem(enabled: Boolean) = requestBooleanHelper(settings.followSystemEntity, enabled)
    fun requestKeepAwake(enabled: Boolean) = requestBooleanHelper(settings.keepAwakeEntity, enabled)
    fun requestStartAfterBoot(enabled: Boolean) = requestBooleanHelper(settings.startAfterBootEntity, enabled)
    fun requestMediaVolume(percent: Int) = requestDeviceNumber(settings.mediaVolumeEntity, percent, 0)

    private fun requestBooleanHelper(id: String, enabled: Boolean) {
        val helper = booleanHelper(id) ?: return
        socket.service("input_boolean", if (enabled) "turn_on" else "turn_off", helper.id)
    }

    private fun applyDeviceHelpers(changedEntity: String? = null) {
        if (!connected) return
        fun value(id: String, minimum: Int): Int? {
            val helper = numberHelper(id, minimum) ?: return null
            val numeric = helper.value.toDoubleOrNull()?.takeIf { it.isFinite() && it in minimum.toDouble()..100.0 } ?: return null
            return kotlin.math.round(numeric).toInt()
        }
        fun applyBoolean(id: String, callback: ((Boolean) -> Unit)?) {
            if (callback == null || (changedEntity != null && changedEntity != id)) return
            when (booleanHelper(id)?.value?.lowercase()) {
                "on" -> callback(true)
                "off" -> callback(false)
            }
        }
        // Snapshot dependency order: Follow System before DormPanel brightness, and
        // Automatic mode before System brightness, so a manual brightness value can apply.
        applyBoolean(settings.followSystemEntity, remoteFollowSystem)
        // A reconnect snapshot must not turn Follow System into Override.
        if ((changedEntity != null || acceptBrightnessSnapshot()) &&
            (changedEntity == null || changedEntity == settings.displayBrightnessEntity))
            value(settings.displayBrightnessEntity, 1)?.let { remoteBrightness?.invoke(it) }
        applyBoolean(settings.systemAutomaticEntity, remoteSystemAutomatic)
        if (changedEntity == null || changedEntity == settings.systemBrightnessEntity)
            value(settings.systemBrightnessEntity, 1)?.let { remoteSystemBrightness?.invoke(it) }
        if (changedEntity == null || changedEntity == settings.mediaVolumeEntity)
            value(settings.mediaVolumeEntity, 0)?.let { remoteVolume?.invoke(it) }
        applyBoolean(settings.blackoutEntity, remoteBlackout)
        applyBoolean(settings.keepAwakeEntity, remoteKeepAwake)
        applyBoolean(settings.startAfterBootEntity, remoteStartAfterBoot)
    }
    private fun themeOption(helper: HaEntity, mode: ThemeMode): String? {
        val options = helper.attributes.optJSONArray("options") ?: return null
        return (0 until options.length()).map { options.optString(it) }.firstOrNull { it.equals(mode.name, true) }
    }
    fun requestTheme(mode: ThemeMode): Boolean {
        val helper = appearanceHelper(settings.themeEntity, "input_select") ?: return false
        val option = themeOption(helper, mode) ?: return false
        return socket.service("input_select", "select_option", helper.id, JSONObject().put("option", option))
    }
    fun requestOpacity(opacity: Float): Boolean {
        if (!opacity.isFinite()) return false
        val helper = appearanceHelper(settings.opacityEntity, "input_number") ?: return false
        // Return actual socket admission, not acceptance by a timer that may later fail to send.
        return socket.service("input_number", "set_value", helper.id,
            JSONObject().put("value", (opacity.coerceIn(0f, 1f) * 100).toInt()))
    }
    private fun applyAppearance(changedEntity: String? = null) {
        if (!connected) return
        var next = appearance.state
        if (changedEntity == null || changedEntity == settings.themeEntity) {
            val helper = appearanceHelper(settings.themeEntity, "input_select")
            val mode = when (helper?.value?.lowercase()) { "light" -> ThemeMode.LIGHT; "dark" -> ThemeMode.DARK; else -> null }
            if (helper != null && mode != null && themeOption(helper, mode) != null) next = next.copy(themeMode = mode)
        }
        if (changedEntity == null || changedEntity == settings.opacityEntity) {
            val helper = appearanceHelper(settings.opacityEntity, "input_number")
            val opacity = helper?.value?.toFloatOrNull()?.takeIf { it.isFinite() && it in 0f..100f }
            if (opacity != null) next = next.copy(cardSurfaceOpacity = opacity / 100f)
        }
        // Unrelated light/weather events must not undo a local fallback using an old helper value.
        appearance.update(next)
    }
}
