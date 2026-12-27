package com.dormpanel.app.ha

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class HaFleetTest {
    private val settings = HaConnectionSettings(BackendMode.HOME_ASSISTANT, "http://local", "weather.home", "input_select.theme")
    private val legacy = HaFleet.migrate(settings, "secret_fixture")
    @Test fun onlyLegacyMigrationUsesUrlAsCardScope() {
        val first = HaFleet.create(settings, "fixture")
        val second = HaFleet.create(settings, "fixture")
        assertNotEquals(legacy.current!!.scope, first.current!!.scope)
        assertNotEquals(first.current!!.scope, second.current!!.scope)
        assertEquals(first, HaFleet.restore(first.json(true)))
        assertEquals(first, first.review(first.json()))
    }

    @Test fun migrationAndPublicRoundTrip() {
        assertEquals(settings, legacy.settings)
        assertEquals("http://local", legacy.current!!.scope)
        assertTrue(HaFleet.migrate(HaConnectionSettings(), null).servers.isEmpty())
        val public = legacy.json()
        assertFalse(public.toString().contains("secret_fixture"))
        assertEquals(legacy, legacy.review(public))
        assertEquals(legacy, HaFleet.restore(legacy.json(true)))
        assertTrue(HaFleet.migrate(settings, null).routes.isEmpty())
    }
    @Test fun staleAndCrossServerDraftsFail() {
        val draft = legacy.json()
        assertThrows(IllegalArgumentException::class.java) { legacy.review(draft.put("revision", "old")) }
        val bad = legacy.json()
        val server = bad.getJSONArray("servers").getJSONObject(0)
        server.getJSONArray("addresses").getJSONObject(0).put("key", "foreign")
        assertThrows(IllegalArgumentException::class.java) { legacy.review(bad) }
    }
    @Test fun rotationAndBulkDisablePreserveAddressIdentity() {
        val draft = legacy.json()
        val server = draft.getJSONArray("servers").getJSONObject(0)
        val keys = server.getJSONArray("keys")
        val addresses = server.getJSONArray("addresses")
        val first = addresses.getJSONObject(0)
        addresses.put(JSONObject(first.toString()).put("id", "vpn").put("url", "https://vpn"))
        keys.getJSONObject(0).put("name","更新").put("token","replacement")
        val rotated = legacy.review(draft)
        assertTrue(rotated.routes.all { rotated.current!!.token(it) == "replacement" })
        keys.remove(0)
        assertThrows(IllegalArgumentException::class.java) { legacy.review(draft) }
        repeat(2) { addresses.getJSONObject(it).put("enabled",false).put("key","") }
        val disabled = legacy.review(draft)
        assertTrue(disabled.routes.isEmpty())
        assertEquals(rotated.current!!.addresses.map { it.id }, disabled.current!!.addresses.map { it.id })
    }
    @Test fun onlyExplicitRejectionSkipsSharedKey() {
        val routes = listOf(HaAddress("http://a","one"), HaAddress("http://b","one"), HaAddress("http://c","two"))
        val round = HaRound(routes)
        assertEquals(routes[0], round.next())
        assertEquals(routes[1], round.next())
        assertEquals(routes[2], round.next("one"))
        assertNull(round.next())
        assertEquals(routes[2], HaRound(routes).next("one"))
    }
}
