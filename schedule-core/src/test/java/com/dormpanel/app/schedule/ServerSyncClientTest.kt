package com.dormpanel.app.schedule

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ServerSyncClientTest {
    @Test
    fun stateJsonRoundTripPreservesScheduleAndSharedRecords() {
        val state = ScheduleState(
            entries = listOf(TimetableEntry("e1", "高等数学", 1, 480, 570, "教一 101")),
            events = listOf(CalendarEvent("ev1", "班会", 1700000000000L, 1700003600000L, "准时参加")),
            dayAdjustments = listOf(DayAdjustment("2026-10-01", "none", null, "国庆")),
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
                SharedRecord(
                    typeId = "course.color",
                    recordId = "a".repeat(64),
                    schemaVersion = 1,
                    required = false,
                    dependencies = emptyList(),
                    payload = listOf(1.toByte(), 0x25.toByte(), 0x63.toByte(), 0xeb.toByte()),
                ),
            ),
        )
        val encoded = ServerStateJson.encode(state)
        val decoded = ServerStateJson.decode(encoded)
        assertEquals(state.entries, decoded.entries)
        assertEquals(state.events, decoded.events)
        assertEquals(state.dayAdjustments, decoded.dayAdjustments)
        assertEquals(state.profiles, decoded.profiles)
        assertEquals(state.customProfileKeys, decoded.customProfileKeys)
        assertEquals(state.sharedRecords, decoded.sharedRecords)
    }

    @Test
    fun fieldMergeReplaysConcurrentLocalEditsDuringUpload() {
        val captured = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高等数学", 1, 480, 570, "教一 101")),
        )
        // 上传期间本地改了教室
        val current = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高等数学", 1, 480, 570, "教三 305")),
        )
        // 服务端同时合并了另一台设备对标题的修改
        val serverMerged = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高等数学（上）", 1, 480, 570, "教一 101")),
        )
        val replayed = ServerFieldMerge.replay(captured, current, serverMerged)
        assertEquals(1, replayed.entries.size)
        assertEquals("高等数学（上）", replayed.entries[0].title)
        assertEquals("教三 305", replayed.entries[0].location)
    }

    @Test
    fun clientPairingAndPushSyncRoundTripWithMockServer() {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject()
                        .put("deviceToken", "dpd_test_token")
                        .put("device", JSONObject().put("id", "dev-1"))
                        .put("user", JSONObject().put("username", "alice"))
                        .put(
                            "space",
                            JSONObject()
                                .put("id", "sp-1")
                                .put("name", "我的课表")
                                .put("currentRevision", 1)
                                .put("businessHash", "0".repeat(64)),
                        )
                        .toString(),
                ),
            )
            val client = ServerSyncClient()
            val pair = client.exchangePairing(baseUrl, "ABC234", "Phone", "phone")
            assertEquals("dpd_test_token", pair.deviceToken)
            assertEquals("sp-1", pair.space.id)

            val state = ScheduleState(entries = listOf(TimetableEntry("c1", "操作系统", 2, 600, 690, "主楼 102")))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject()
                        .put("revision", 2)
                        .put("businessHash", "f".repeat(64))
                        .put("merged", true)
                        .put("mergeNote", "已自动合并")
                        .put("state", ServerStateJson.encode(state))
                        .toString(),
                ),
            )
            val binding = ServerSyncBinding(baseUrl, "sp-1", "我的课表", "alice", "dev-1", "dpd_test_token", 1L)
            val synced = client.pushSync(binding, 1L, "mut-1", state)
            assertEquals(2L, synced.revision)
            assertTrue(synced.merged)
            assertEquals("操作系统", synced.state?.entries?.first()?.title)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bidirectionalSwitchActionsAvailableAcrossWebDavAndServerModes() {
        val v3 = SharedSchedulePresentation(mode = SharedMode.V3, ready = true)
        assertTrue(SharedAction.SERVER_CONNECT in v3.actions)
        assertTrue(SharedAction.SERVER_CONNECT in v3.primary)

        val v2 = SharedSchedulePresentation(mode = SharedMode.V2, ready = true)
        assertTrue(SharedAction.SERVER_CONNECT in v2.actions)

        val server = SharedSchedulePresentation(mode = SharedMode.SERVER, ready = true)
        assertTrue(SharedAction.SYNC in server.primary)
        assertTrue(SharedAction.SERVER_DISCONNECT in server.primary)
    }

    @Test
    fun fieldMergeReplayPreservesSourcesProfilesAndTimeInvariants() {
        val profile = TermScheduleProfile(
            termKey = "2026-2027-1",
            timezone = "Asia/Shanghai",
            week1Monday = LocalDate.of(2026, 9, 7),
            phases = listOf(SchedulePhase(LocalDate.of(2026, 9, 7), listOf(PeriodTime(1, LocalTime.of(8, 0), LocalTime.of(8, 45))))),
        )
        val captured = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高数", 1, 480, 570, "教一")),
        )
        // 上传期间本地新增了学期配置，并把课程时间改到了 600..660
        val current = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高数", 1, 600, 660, "教一")),
            profiles = mapOf("2026-2027-1" to profile),
            customProfileKeys = setOf("2026-2027-1"),
        )
        // 服务端同时把结束时间改到了 590（与本地 600 交叉），并改了标题
        val serverMerged = ScheduleState(
            entries = listOf(TimetableEntry("c1", "高等数学", 1, 480, 590, "教一")),
        )
        val replayed = ServerFieldMerge.replay(captured, current, serverMerged)
        assertTrue(replayed.entries[0].endMinute > replayed.entries[0].startMinute)
        assertTrue("2026-2027-1" in replayed.profiles)
        assertTrue("2026-2027-1" in replayed.customProfileKeys)
    }

    @Test
    fun sharedRecordsJsonRoundTripPreservesAllBytes() {
        val records = listOf(
            SharedRecord("todo.list", "11111111-1111-4111-8111-111111111111", 1, true, emptyList(), listOf(0, 0, 0, 3, 65, 66, 67)),
        )
        val raw = ServerStateJson.encodeSharedRecords(records)
        val decoded = ServerStateJson.decodeSharedRecords(raw)
        assertEquals(records, decoded)
    }
}
