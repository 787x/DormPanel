package com.dormpanel.app.schedule

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalTime

/**
 * Kotlin ServerSyncClient 直连真实 Node.js sync-server 的跨端契约联调测试。
 * 验证 DPV3/4 JSON 协议、多用户认证、并发字段级自动合并与回读完全一致。
 */
class ServerSyncLiveIntegrationTest {
    private fun findSyncServerDir(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            if (dir != null) {
                val candidate = File(dir, "sync-server")
                if (File(candidate, "src/index.mjs").isFile && File(candidate, "node_modules").isDirectory) {
                    return candidate
                }
                dir = dir!!.parentFile
            }
        }
        return null
    }

    private fun hasNode22(): Boolean = runCatching {
        val proc = ProcessBuilder("node", "-v").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor() == 0 && out.removePrefix("v").substringBefore('.').toInt() >= 22
    }.getOrDefault(false)

    @Test
    fun kotlinClientInteroperatesWithRealNodeSyncServer() {
        val serverDir = findSyncServerDir()
        assumeTrue("sync-server or node_modules not available", serverDir != null)
        assumeTrue("Node.js 22+ not available", hasNode22())

        val port = ServerSocket(0).use { it.localPort }
        val dataDir = Files.createTempDirectory("dp-kotlin-live-sync-").toFile()
        val proc = ProcessBuilder("node", "src/index.mjs")
            .directory(serverDir)
            .apply {
                environment()["HOST"] = "127.0.0.1"
                environment()["PORT"] = port.toString()
                environment()["DATA_DIR"] = dataDir.absolutePath
                environment()["ADMIN_USERNAME"] = "k"
                environment()["ADMIN_PASSWORD"] = "pass1234"
            }
            .redirectErrorStream(true)
            .start()

        val baseUrl = "http://127.0.0.1:$port"
        val http = OkHttpClient()
        try {
            // 等待真实 Node 服务就绪
            var ready = false
            repeat(40) {
                if (!ready) {
                    ready = runCatching {
                        http.newCall(Request.Builder().url("$baseUrl/api/health").get().build()).execute().use { it.isSuccessful }
                    }.getOrDefault(false)
                    if (!ready) Thread.sleep(100)
                }
            }
            assertTrue("Real Node sync-server failed to start", ready)

            val client = ServerSyncClient()
            // 1. 两台 Android 设备用同一单字母账号登录
            val devA = client.loginDevice(baseUrl, "k", "pass1234", "X08E", "x08e")
            val devB = client.loginDevice(baseUrl, "k", "pass1234", "Phone", "phone")
            assertEquals(1, devA.spaces.size)
            val space = devA.spaces.first()

            val bindingA = ServerSyncBinding(baseUrl, space.id, space.name, "k", devA.deviceId, devA.deviceToken, space.currentRevision)
            val bindingB = ServerSyncBinding(baseUrl, space.id, space.name, "k", devB.deviceId, devB.deviceToken, space.currentRevision)

            // 2. 设备 A 上传包含课程、学期和课程颜色的初始状态
            val colorKey = "b".repeat(64)
            val baseState = ScheduleState(
                entries = listOf(TimetableEntry("c1", "高等数学", 1, 480, 570, "教一 101")),
                profiles = mapOf(
                    "2026-2027-1" to TermScheduleProfile(
                        termKey = "2026-2027-1",
                        timezone = "Asia/Shanghai",
                        week1Monday = LocalDate.of(2026, 9, 7),
                        phases = listOf(
                            SchedulePhase(
                                LocalDate.of(2026, 9, 7),
                                listOf(PeriodTime(1, LocalTime.of(8, 0), LocalTime.of(8, 45))),
                            ),
                        ),
                    ),
                ),
                customProfileKeys = setOf("2026-2027-1"),
                sharedRecords = listOf(
                    SharedRecord("course.color", colorKey, 1, false, emptyList(), listOf(1, 0x25, 0x63, 0xeb.toByte())),
                ),
            )
            val resA1 = client.pushSync(bindingA, 1L, "mut-a-1", baseState, "X08E 初始化")
            assertEquals(2L, resA1.revision)

            // 3. 设备 A 改地点，设备 B 基于旧版本 2 并发改标题 -> 服务端字段级无损自动合并
            val stateA2 = baseState.copy(entries = listOf(TimetableEntry("c1", "高等数学", 1, 480, 570, "教二 202")))
            val resA2 = client.pushSync(bindingA, 2L, "mut-a-2", stateA2, "X08E 改教室")
            assertEquals(3L, resA2.revision)

            val stateB2 = baseState.copy(entries = listOf(TimetableEntry("c1", "高等数学（上）", 1, 480, 570, "教一 101")))
            val resB2 = client.pushSync(bindingB, 2L, "mut-b-2", stateB2, "Phone 改名")
            assertEquals(4L, resB2.revision)
            assertTrue(resB2.merged)
            val mergedEntry = resB2.state!!.entries.single()
            assertEquals("高等数学（上）", mergedEntry.title)
            assertEquals("教二 202", mergedEntry.location)
            assertEquals(1, resB2.state!!.sharedRecords!!.size)

            // 4. 设备 A 拉取最新状态验证一致
            val pulled = client.pullState(bindingA, sinceRevision = 3L)
            assertEquals(4L, pulled.revision)
            assertEquals("高等数学（上）", pulled.state!!.entries.single().title)
            assertEquals("教二 202", pulled.state!!.entries.single().location)
        } finally {
            proc.destroyForcibly()
            proc.waitFor()
            dataDir.deleteRecursively()
        }
    }
}
