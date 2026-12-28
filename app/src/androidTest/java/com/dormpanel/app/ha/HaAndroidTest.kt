package com.dormpanel.app.ha

import android.content.Context
import android.provider.Settings
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R
import com.dormpanel.app.appearance.PreferencesAppearanceStore
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.dashboard.DashboardViewModel
import okhttp3.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

class HaAndroidTest {
    @get:org.junit.Rule val dashboardPersistence = com.dormpanel.app.IsolatedDashboardRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun nativeControlRoundtripUsesActivityControllersOnDevice() {
        val appearance = PreferencesAppearanceStore(context)
        val originalAppearance = appearance.read()
        val reports = LinkedBlockingQueue<JSONObject>()
        val registered = AtomicReference<JSONObject>()
        val peer = AtomicReference<WebSocket>()
        val subscription = AtomicReference<Int>()
        val token = "a".repeat(32)
        val probeAttempts = AtomicInteger()
        val registrationAttempts = AtomicInteger()
        val subscriptionAttempts = AtomicInteger()
        fun report(): JSONObject = checkNotNull(reports.poll(8, TimeUnit.SECONDS)) { "Missing native state report" }
        fun command(id: String, field: String, value: Any): JSONObject {
            val event = JSONObject().put("version", 1).put("session", token).put("command_id", id)
                .put("installation_id", registered.get().getString("installation_id"))
                .put("field", field).put("value", value)
            assertTrue(peer.get().send(JSONObject().put("id", subscription.get()).put("type", "event")
                .put("event", event).toString()))
            return report().also { assertEquals(id, it.getString("command_id")) }
        }

        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        peer.set(webSocket)
                        webSocket.send("""{"type":"auth_required"}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val message = JSONObject(text)
                        val id = message.optInt("id")
                        val type = message.getString("type")
                        val firstFailure = when (type) {
                            "dormpanel/control_protocol" -> probeAttempts.incrementAndGet() == 1
                            "dormpanel/register" -> registrationAttempts.incrementAndGet() == 1
                            "dormpanel/control_subscribe" -> subscriptionAttempts.incrementAndGet() == 1
                            else -> false
                        }
                        if (firstFailure) {
                            webSocket.send(JSONObject().put("id", id).put("type", "result").put("success", false)
                                .put("error", JSONObject().put("code", if (type == "dormpanel/register") "unknown_command" else "not_loaded")).toString())
                            return
                        }
                        val result: Any = when (type) {
                            "auth" -> { webSocket.send("""{"type":"auth_ok"}"""); return }
                            "get_states" -> org.json.JSONArray()
                            "dormpanel/control_protocol" -> JSONObject().put("version", 1)
                            "dormpanel/register" -> { registered.set(message); JSONObject() }
                            "dormpanel/control_subscribe" -> {
                                subscription.set(id)
                                JSONObject().put("version", 1).put("session", token)
                            }
                            "dormpanel/control_admit" -> JSONObject().put("remaining_ms", 5000)
                            "dormpanel/control_report" -> { reports.add(message); JSONObject.NULL }
                            "dormpanel/list_pending" -> org.json.JSONArray()
                            else -> JSONObject.NULL
                        }
                        webSocket.send(JSONObject().put("id", id).put("type", "result")
                            .put("success", true).put("result", result).toString())
                    }
                }))
                server.start()
                val endpoint = server.url("/").toString()
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity {
                        ViewModelProvider(it)[DashboardViewModel::class.java].dataSource.ha.configure(
                            HaConnectionSettings(BackendMode.HOME_ASSISTANT, endpoint), "test")
                    }
                    val first = report()
                    assertEquals(2, probeAttempts.get())
                    assertEquals(2, registrationAttempts.get())
                    assertEquals(2, subscriptionAttempts.get())
                    assertEquals(10, first.getJSONObject("values").length())
                    assertFalse(first.getBoolean("mute_available"))
                    assertFalse(Settings.System.canWrite(context))
                    assertFalse(first.getBoolean("system_write"))
                    assertTrue(registered.get().getJSONArray("capabilities").toString().contains("device_control_v1"))
                    assertEquals("permission", command("1".repeat(32), "system_automatic", false).getString("error"))
                    assertEquals("unsupported", command("2".repeat(32), "media_volume", 0).getString("error"))
                    val mode = if (originalAppearance.themeMode == ThemeMode.DARK) ThemeMode.LIGHT else ThemeMode.DARK
                    assertEquals(mode.name.lowercase(), command("3".repeat(32), "theme", mode.name.lowercase())
                        .getJSONObject("values").getString("theme"))
                    assertTrue(command("4".repeat(32), "blackout", true).getJSONObject("values").getBoolean("blackout"))
                    scenario.onActivity {
                        val model = ViewModelProvider(it)[DashboardViewModel::class.java]
                        assertEquals(mode, model.appearance.state.themeMode)
                        val overlay = it.findViewById<View>(R.id.blackout_surface)
                        assertEquals(View.VISIBLE, overlay.visibility)
                        assertTrue(overlay.performClick())
                    }
                    assertFalse(report().getJSONObject("values").getBoolean("blackout"))
                }
            }
        } finally {
            appearance.write(originalAppearance)
        }
    }
    @Test fun addingDeviceHelpersPreservesExistingSettings() {
        val store = HaSettingsStore(context)
        val saved = store.read()
        try {
            val old = HaConnectionSettings(BackendMode.HOME_ASSISTANT, "https://example.invalid", "weather.old",
                "input_select.theme", "input_number.opacity")
            store.write(old)
            assertEquals(old, store.read())
            val withHelpers = old.copy(displayBrightnessEntity = "input_number.display", mediaVolumeEntity = "input_number.volume")
            store.write(withHelpers)
            assertEquals(withHelpers, store.read())
            val dual = withHelpers.copy(systemBrightnessEntity = "input_number.system", blackoutEntity = "input_boolean.blackout")
            store.write(dual)
            assertEquals(dual, store.read())
            val toggles = dual.copy(systemAutomaticEntity = "input_boolean.automatic", followSystemEntity = "input_boolean.follow",
                keepAwakeEntity = "input_boolean.awake", startAfterBootEntity = "input_boolean.boot")
            store.write(toggles)
            assertEquals(toggles, store.read())
        } finally { store.write(saved) }
    }
    @Test fun androidKeystoreRoundtripAndTamper() {
        val isolated = context.createDeviceProtectedStorageContext()
        val store = HaTokenStore(isolated)
        // This fixture uses separate preferences; restore them afterward.
        val prefs = isolated.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val saved = prefs.getString("payload", null)
        try {
            store.write("instrumentation-only-token")
            assertEquals("instrumentation-only-token", HaTokenStore(isolated).read())
            assertFalse(prefs.getString("payload", "")!!.contains("instrumentation-only-token"))
            prefs.edit().putString("payload", "corrupt").commit()
            assertNull(store.read())
        } finally { prefs.edit().putString("payload", saved).commit() }
    }
    @Test fun serverPickerSwitchesWithoutRebindingCards() {
        val prefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val saved = prefs.getString("fleet", null)
        val servers = listOf("宿舍","家里").map { name ->
            HaServer(haId(),name,haId(),emptyList(),emptyList(),HaConnectionSettings())
        }
        val fleet = HaFleet(servers,servers.first().id,BackendMode.HOME_ASSISTANT)
        try {
            HaTokenStore(context).saveFleet(fleet)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    HaSettingsDialog(it,vm.dataSource).show()
                }
                onView(withText("管理服务器、地址优先级与凭据")).perform(click())
                onView(withText("切换到此服务器")).perform(click())
                onView(withText("保存并应用")).perform(click())
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    assertEquals(servers.last(),vm.dataSource.fleet.current)
                    assertTrue(vm.stateHolder.state.cards.any { card -> card.providerType == "clock" })
                    assertFalse(vm.stateHolder.state.cards.any { card -> card.providerType == "light" })
                }
            }
            assertEquals(servers.last(),HaTokenStore(context).loadFleet(HaConnectionSettings()).current)
        } finally { prefs.edit().putString("fleet", saved).commit() }
    }

    private fun withInitialFleet(initial: HaFleet, test: (ActivityScenario<MainActivity>) -> Unit) {
        val prefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val before = prefs.all
        try {
            HaTokenStore(context).saveFleet(initial)
            ActivityScenario.launch(MainActivity::class.java).use(test)
        } finally {
            val editor = prefs.edit().clear()
            before.forEach { (name, value) -> editor.putString(name, value as String) }
            editor.commit()
        }
    }

    private fun ActivityScenario<MainActivity>.awaitModel(ready: (DashboardViewModel) -> Boolean) {
        repeat(150) {
            var matched = false
            onActivity { matched = ready(ViewModelProvider(it)[DashboardViewModel::class.java]) }
            if (matched) return
            Thread.sleep(50)
        }
        fail("Dashboard did not reach the expected state")
    }

    @Test fun switchingServerClosesOldLightControls() {
        val server = HaServer(haId(), "Other", haId(), emptyList(), emptyList(), HaConnectionSettings())
        val initial = HaFleet(listOf(server), server.id, BackendMode.DEMO)
        withInitialFleet(initial) { scenario ->
            scenario.awaitModel { it.stateHolder.readyForSwitch() }
            onView(withId(R.id.page_container)).perform(swipeRight())
            onView(withText("Study")).perform(click())
            onView(org.hamcrest.Matchers.allOf(withText(R.string.home_details),
                withParent(hasDescendant(withText("Desk light"))))).perform(click())
            onView(withContentDescription(R.string.light_brightness)).check(matches(isDisplayed()))
            scenario.onActivity {
                val backend = ViewModelProvider(it)[DashboardViewModel::class.java].dataSource
                backend.saveFleet(initial.copy(mode = BackendMode.HOME_ASSISTANT))
            }
            onView(withText(R.string.home_configure)).check(matches(isDisplayed()))
        }
    }

    @Test fun newServerAtDeletedUrlDoesNotInheritItsCards() {
        MockWebServer().use { peer ->
            peer.enqueue(MockResponse().setResponseCode(503))
            val initial = HaFleet.migrate(HaConnectionSettings(BackendMode.HOME_ASSISTANT,
                peer.url("/").toString()), null)
            withInitialFleet(initial) { scenario ->
                scenario.awaitModel { it.stateHolder.readyForSwitch() }
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    assertTrue(vm.stateHolder.state.cards.any { it.id == "seed-light" })
                    vm.dataSource.saveFleet(initial.copy(servers = emptyList(), selected = ""))
                    assertFalse(vm.stateHolder.state.cards.any { it.id == "seed-light" })
                }
                scenario.awaitModel { it.stateHolder.readyForSwitch() }
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[DashboardViewModel::class.java]
                    vm.dataSource.save(initial.settings, "new-fixture")
                    assertNotEquals(initial.selected, vm.dataSource.fleet.selected)
                    assertFalse(vm.stateHolder.state.cards.any { it.id == "seed-light" })
                    assertNotEquals(initial.current!!.scope, vm.dataSource.scope)
                    assertEquals(vm.dataSource.scope, HaTokenStore(context).loadFleet(initial.settings).current!!.scope)
                }
            }
        }
    }

    @Test fun renameDuringCooldownKeepsAuthenticationError() {
        MockWebServer().use { peer ->
            peer.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"auth_required"}""")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"type":"auth_invalid"}""")
                }
            }))
            val initial = HaFleet.migrate(HaConnectionSettings(BackendMode.HOME_ASSISTANT,
                peer.url("/").toString()), "bad-fixture")
            withInitialFleet(initial) { scenario ->
                scenario.awaitModel { it.dataSource.ha.status.state == HaConnectionState.AUTH_ERROR }
                scenario.onActivity {
                    val backend = ViewModelProvider(it)[DashboardViewModel::class.java].dataSource
                    backend.saveFleet(initial.copy(servers = listOf(initial.current!!.copy(name = "renamed"))))
                    assertTrue(backend.hasToken())
                    assertEquals(HaConnectionState.AUTH_ERROR, backend.ha.status.state)
                    assertTrue(backend.routeProblem.contains("秒"))
                    assertEquals(1, peer.requestCount)
                    backend.saveFleet(backend.fleet.copy(servers = emptyList(), selected = ""))
                    assertEquals(HaConnectionState.NOT_CONFIGURED, backend.ha.status.state)
                }
            }
        }
    }

    @Test fun malformedLegacyTokenIsIsolatedAndCanBeReplaced() {
        val isolated = context.createDeviceProtectedStorageContext()
        val prefs = isolated.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val before = prefs.all
        try {
            val old = HaConnectionSettings(BackendMode.HOME_ASSISTANT, "https://old.invalid", "weather.home")
            for (invalid in listOf("Bearer fake-fixture", "中", "x".repeat(8193), " ")) {
                prefs.edit().clear().commit()
                val store = HaTokenStore(isolated)
                store.write(invalid, old.baseUrl)
                val encrypted = prefs.getString("payload", null)
                val migrated = store.loadFleet(old)
                assertEquals(old, migrated.settings)
                assertTrue(migrated.routes.isEmpty())
                assertTrue(migrated.current!!.keys.isEmpty())
                assertNull(store.readFor(old.baseUrl))
                assertEquals(encrypted, prefs.getString("isolatedPayload", null))
                assertFalse(prefs.contains("payload"))
                val server = migrated.current!!
                val replacement = server.copy(keys = listOf(HaKey("fresh", "新凭据", "new-fixture")),
                    addresses = listOf(HaAddress(old.baseUrl, "fresh")))
                store.saveFleet(migrated.copy(servers = listOf(replacement)))
                assertEquals("new-fixture", HaTokenStore(isolated).readFor(old.baseUrl))
                assertEquals(encrypted, prefs.getString("isolatedPayload", null))
            }
        } finally {
            val editor = prefs.edit().clear()
            before.forEach { (name, value) -> editor.putString(name, value as String) }
            editor.commit()
        }
    }

    @Test fun unmatchedLegacyTokenStaysUnboundAndSettingsRemainEditable() {
        val isolated = context.createDeviceProtectedStorageContext()
        val prefs = isolated.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val before = prefs.all
        try {
            val store = HaTokenStore(isolated)
            for (url in listOf("", "https://new.invalid", "http://[")) {
                prefs.edit().clear().commit()
                store.write("old-fixture", "https://old.invalid")
                val old = HaConnectionSettings(BackendMode.HOME_ASSISTANT, url, "weather.home")
                val migrated = store.loadFleet(old)
                assertTrue(migrated.servers.all { it.routes.isEmpty() })
                assertNull(store.read())
                assertFalse(migrated.json().toString().contains("old-fixture"))
                assertEquals("weather.home", migrated.settings.weatherEntity)
                val draft = migrated.json()
                val server = draft.getJSONArray("servers").getJSONObject(0)
                server.getJSONArray("keys").put(JSONObject().put("id", "fresh")
                    .put("name", "新凭据").put("token", "new-fixture"))
                server.put("addresses", org.json.JSONArray().put(JSONObject().put("id", "new")
                    .put("url", "https://new.invalid").put("key", "fresh").put("enabled", true)))
                store.saveFleet(migrated.review(draft))
                val reopened = HaTokenStore(isolated).loadFleet(old)
                assertEquals("new-fixture", reopened.current!!.token(reopened.routes.single()))
                assertTrue(reopened.servers.flatMap { it.keys }.any { it.token == "old-fixture" })
            }
            prefs.edit().clear().putString("payload", "damaged").commit()
            assertTrue(runCatching { store.loadFleet(HaConnectionSettings()) }.isFailure)
            assertEquals("damaged", prefs.getString("payload", null))
            assertFalse(store.hasFleet())
        } finally {
            val editor = prefs.edit().clear()
            before.forEach { (name, value) -> editor.putString(name, value as String) }
            editor.commit()
        }
    }

    @Test fun encryptedFleetMigrationIsIdempotentAndFailsClosed() {
        val isolated = context.createDeviceProtectedStorageContext()
        val prefs = isolated.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val before = prefs.all
        try {
            val store = HaTokenStore(isolated)
            val old = HaConnectionSettings(BackendMode.HOME_ASSISTANT,"https://example.invalid","weather.home")
            store.write("migration-fixture",old.baseUrl)
            val migrated = store.loadFleet(old)
            assertEquals(old,migrated.settings)
            assertFalse(prefs.contains("payload"))
            assertFalse(prefs.getString("fleet","")!!.contains("migration-fixture"))
            assertEquals(migrated,HaTokenStore(isolated).loadFleet(HaConnectionSettings()))
            prefs.edit().putString("fleet","damaged").commit()
            assertTrue(runCatching { store.loadFleet(old) }.isFailure)
            assertEquals("damaged",prefs.getString("fleet",null))
        } finally {
            val editor = prefs.edit().clear()
            before.forEach { (name, value) -> editor.putString(name,value as String) }
            editor.commit()
        }
    }

    @Test fun fallbackRejectsSharedKeyAndOnlyPromotesStableSocket() {
        val credentials = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val previous = credentials.getString("fleet", null)
        val preferred = MockWebServer()
        val unused = MockWebServer()
        val backup = MockWebServer()
        val ready = LinkedBlockingQueue<WebSocket>()
        fun peer(reject: Boolean = false) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "auth_required").toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = JSONObject(text)
                if (msg.getString("type") == "auth") {
                    webSocket.send(JSONObject().put("type", if (reject) "auth_invalid" else "auth_ok").toString())
                    return
                }
                webSocket.send(JSONObject().put("type", "result").put("success", true).put("id", msg.getInt("id"))
                    .put("result", org.json.JSONArray()).toString())
                if (msg.getString("type") == "get_states") ready.offer(webSocket)
            }
        })
        preferred.enqueue(MockResponse().setResponseCode(503))
        preferred.enqueue(peer(true))
        preferred.enqueue(peer())
        preferred.enqueue(peer())
        unused.enqueue(MockResponse().setResponseCode(503))
        backup.enqueue(peer())
        val urls = listOf(preferred, unused, backup).map { HaEndpoint.parse(it.url("/").toString()).base }
        val first = HaFleet.migrate(HaConnectionSettings(BackendMode.HOME_ASSISTANT, urls[0]), "fixture-a")
        val server = first.current!!
        // The network-failed primary can recover while the rejected credential stays blocked.
        val modified = server.copy(keys = server.keys + HaKey("b","备用","fixture-b") + HaKey("bad","失效","fixture-bad"),
            addresses = server.addresses + HaAddress(urls[0] + "/alternate", "bad") +
                HaAddress(urls[1], "bad") + HaAddress(urls[2],"b"))
        try {
            HaTokenStore(context).saveFleet(first.copy(servers = listOf(modified)))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun onBackend(block: (DashboardBackend) -> Unit) {
                    scenario.onActivity { block(ViewModelProvider(it)[DashboardViewModel::class.java].dataSource) }
                }
                fun awaitAddress(url: String) {
                    repeat(100) {
                        var connected = false
                        onBackend { connected = it.ha.connected && it.liveAddress?.url == url }
                        if (connected) return
                        Thread.sleep(100)
                    }
                    fail("HA connection did not reach expected address")
                }
                awaitAddress(urls[2])
                assertEquals(0, unused.requestCount)
                ready.clear()
                onBackend { it.routes.checkPreferred() }
                val failed = checkNotNull(ready.poll(5,TimeUnit.SECONDS))
                Thread.sleep(9000)
                assertTrue(failed.close(1001, "fixture disconnect"))
                Thread.sleep(1500)
                awaitAddress(urls[2])
                onBackend { it.routes.checkPreferred() }
                assertNotNull(ready.poll(5,TimeUnit.SECONDS))
                Thread.sleep(10500)
                awaitAddress(urls[0])
                assertEquals(4, preferred.requestCount)
                assertEquals(0, unused.requestCount)
                onBackend {
                    assertEquals(it.ha.haCards.scope, com.dormpanel.app.weather.weatherDigest(server.scope))
                    assertEquals("认证失败：失效", it.routeProblem)
                }
            }
        } finally {
            credentials.edit().putString("fleet", previous).commit()
            listOf(preferred,unused,backup).forEach { it.close() }
        }
    }

    @Test fun settingsSurfaceAndRealWebSocketOnApi28() {
        val preferences = HaSettingsStore(context)
        val saved = preferences.read()
        val tokenPrefs = context.getSharedPreferences("ha_credentials", Context.MODE_PRIVATE)
        val savedFleet = tokenPrefs.getString("fleet", null)
        tokenPrefs.edit().remove("fleet").commit()
        val savedPayload = tokenPrefs.getString("payload", null)
        val savedBinding = tokenPrefs.getString("endpoint", null)
        val appearancePrefs = com.dormpanel.app.appearance.PreferencesAppearanceStore(context)
        val savedAppearance = appearancePrefs.read()
        val server = MockWebServer()
        val other = MockWebServer()
        other.start()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("""{"type":"auth_required"}""") }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = JSONObject(text)
                if (message.optString("type") == "auth") { webSocket.send("""{"type":"auth_ok"}"""); return }
                val result: Any = when (message.optString("type")) {
                    "get_states" -> org.json.JSONArray("""[{"entity_id":"light.api28","state":"on","attributes":{"friendly_name":"API 28 test light","brightness":200,"supported_color_modes":["brightness"]}}]""")
                    "config/entity_registry/list_for_display" -> JSONObject("""{"entities":[]}""")
                    "config/entity_registry/list" -> org.json.JSONArray()
                    else -> JSONObject.NULL
                }
                webSocket.send(JSONObject().put("id", message.getInt("id")).put("type", "result").put("success", true).put("result", result).toString())
            }
        }))
        server.start()
        preferences.write(HaConnectionSettings())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val backend = AtomicReference<DashboardBackend>()
                scenario.onActivity { activity ->
                    val value = ViewModelProvider(activity)[DashboardViewModel::class.java].dataSource
                    backend.set(value)
                    val before = value.fleet
                    assertTrue(runCatching { value.save(value.settings, "missing-address") }.isFailure)
                    assertEquals(before, value.fleet)
                    HaSettingsDialog(activity, value).show()
                }
                onView(withText("Home Assistant")).check(matches(isDisplayed()))
                onView(withText("Home Assistant base URL")).check(matches(isDisplayed()))
                onView(withText("Access token (blank keeps saved token)")).check(matches(isDisplayed()))
                onView(withText("Save / Reconnect")).check(matches(isDisplayed()))
                onView(withContentDescription("Advanced settings")).perform(click())
                onView(withContentDescription("Backend")).perform(click())
                onView(withText("HOME_ASSISTANT")).inRoot(isPlatformPopup()).perform(click())
                onView(withContentDescription("Home Assistant base URL")).perform(replaceText(server.url("/").toString()), closeSoftKeyboard())
                onView(withContentDescription("Access token (blank keeps saved token)")).perform(replaceText("instrumentation-token"), closeSoftKeyboard())
                onView(withText("Save / Reconnect")).perform(click())
                onView(withText("Close")).perform(click())
                var connected = false
                val deadline = System.currentTimeMillis() + 10000
                while (!connected && System.currentTimeMillis() < deadline) {
                    scenario.onActivity { connected = backend.get().ha.connected }
                    Thread.sleep(25)
                }
                assertTrue("Mock HA did not connect", connected)
                scenario.onActivity {
                    assertEquals("API 28 test light", backend.get().state.lights.getValue("ha:light.api28").name)
                    assertFalse(backend.get().state.lights.containsKey("desk"))
                    HaSettingsDialog(it, backend.get()).show()
                }
                onView(withText("Home Assistant")).check(matches(isDisplayed()))
                val urlField = onView(withContentDescription("Home Assistant base URL"))
                urlField.perform(replaceText(other.url("/proxy").toString()), closeSoftKeyboard())
                onView(withText(com.dormpanel.app.R.string.ha_test)).perform(scrollTo(), click())
                onView(withText("服务器地址已改变，请重新输入该服务器的访问令牌")).check(matches(isDisplayed()))
                onView(withText("Save / Reconnect")).perform(click())
                assertEquals(0, other.requestCount)
                scenario.onActivity {
                    val value = backend.get()
                    assertTrue(value.ha.connected)
                    assertEquals(HaEndpoint.parse(server.url("/").toString()).base, value.settings.baseUrl)
                    assertEquals("instrumentation-token", HaTokenStore(context).read())
                    val before = value.fleet
                    assertTrue(runCatching { value.save(value.settings.copy(baseUrl = ""), "replacement") }.isFailure)
                    assertEquals(before, HaTokenStore(context).loadFleet(HaConnectionSettings()))
                    try {
                        value.save(value.settings.copy(mode = BackendMode.DEMO, baseUrl = other.url("/proxy").toString()), "")
                        fail("DEMO accepted reuse at another endpoint")
                    } catch (_: HaTokenRequired) {}
                    assertEquals(BackendMode.HOME_ASSISTANT, value.settings.mode)
                }

                other.enqueue(MockResponse().setBody("{}"))
                onView(withContentDescription("Access token (blank keeps saved token)"))
                    .perform(scrollTo(), replaceText("replacement-token"), closeSoftKeyboard())
                onView(withText(com.dormpanel.app.R.string.ha_test)).perform(scrollTo(), click())
                val diagnostic = other.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
                assertNotNull(diagnostic)
                assertEquals("/proxy/api/config", diagnostic!!.path)
                assertEquals("Bearer replacement-token", diagnostic.getHeader("Authorization"))
                onView(withText("Close")).perform(click())
                scenario.onActivity {
                    val value = backend.get()
                    value.save(value.settings.copy(mode = BackendMode.DEMO, baseUrl = other.url("/proxy").toString()), "replacement-token")
                    assertEquals("replacement-token", HaTokenStore(context).read())
                    assertNull(HaTokenStore(context).readFor(HaEndpoint.parse(server.url("/").toString()).base))
                    assertEquals("replacement-token", value.testToken(HaEndpoint.parse(other.url("/proxy/api/config").toString()), ""))
                }

            }
        } finally {
            other.close(); server.close(); preferences.write(saved); tokenPrefs.edit().putString("fleet", savedFleet).putString("payload", savedPayload).putString("endpoint", savedBinding).commit(); appearancePrefs.write(savedAppearance)
        }
    }
}
