package com.dormpanel.app.lan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CourseManagementServerSyncTest {
    @Test
    fun parsesPairingConnectAndRedactsCodeInSummary() {
        val raw = JSONObject()
            .put("serverUrl", "http://100.93.75.119:8780")
            .put("code", "ab34cd")
            .put("uploadLocal", true)
            .toString()
        val parsed = parseServerConnectInput(raw)
        assertEquals("http://100.93.75.119:8780", parsed.serverUrl)
        assertEquals("AB34CD", parsed.code)
        assertTrue(parsed.uploadLocal)

        val summary = serverConnectSummary(parsed, hasWebDav = true)
        assertTrue(summary.contains("100.93.75.119:8780"))
        assertTrue(summary.contains("原 WebDAV 绑定将完整保留"))
        assertFalse("Summary must not leak pairing code", summary.contains("AB34CD"))
    }

    @Test
    fun parsesSingleCharUsernameLoginAndRedactsPassword() {
        val raw = JSONObject()
            .put("serverUrl", "https://sync.example.com")
            .put("username", "w")
            .put("password", "super-secret-999")
            .put("newSpaceName", "2026秋")
            .put("uploadLocal", true)
            .toString()
        val parsed = parseServerConnectInput(raw)
        assertEquals("w", parsed.username)
        assertEquals("2026秋", parsed.newSpaceName)

        val summary = serverConnectSummary(parsed, hasWebDav = false)
        assertTrue(summary.contains("账号 w 登录"))
        assertTrue(summary.contains("2026秋"))
        assertFalse("Summary must not leak password", summary.contains("super-secret-999"))
    }

    @Test
    fun rejectsInvalidUrlPairingCodeAndShortPassword() {
        val invalidPayloads = listOf(
            JSONObject().put("serverUrl", "ftp://100.93.75.119:8780").put("code", "ABC234"),
            JSONObject().put("serverUrl", "http://100.93.75.119:8780").put("code", "123"),
            JSONObject().put("serverUrl", "http://100.93.75.119:8780").put("username", "w").put("password", "123"),
            JSONObject().put("serverUrl", "http://100.93.75.119:8780"),
        )
        for (payload in invalidPayloads) {
            assertTrue(
                "Should reject invalid payload: $payload",
                runCatching { parseServerConnectInput(payload.toString()) }.isFailure,
            )
        }
    }

    @Test
    fun coursesPortalAssetIncludesServerConnectAndDisconnectActions() {
        val asset = listOf(
            File("src/main/assets/settings-courses.js"),
            File("app/src/main/assets/settings-courses.js"),
        ).firstOrNull { it.isFile }
        assertTrue("settings-courses.js should exist", asset != null)
        val text = asset!!.readText()
        assertTrue(text.contains("serverConnect"))
        assertTrue(text.contains("serverDisconnect"))
        assertTrue(text.contains("100.93.75.119:8780"))

        val consoleAsset = listOf(
            File("src/main/assets/settings-console.js"),
            File("app/src/main/assets/settings-console.js"),
        ).firstOrNull { it.isFile }
        assertTrue("settings-console.js should exist", consoleAsset != null)
        assertTrue(
            "openTab must target section#<pane> so duplicate checkbox id='courses' does not hide courses section",
            consoleAsset!!.readText().contains("section#"),
        )
    }
}
