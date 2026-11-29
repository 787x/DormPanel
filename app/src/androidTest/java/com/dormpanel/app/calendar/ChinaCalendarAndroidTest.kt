package com.dormpanel.app.calendar

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.BuildConfig
import com.dormpanel.app.schedule.CalendarAgendaItem
import com.dormpanel.app.schedule.CalendarPageEntry
import com.dormpanel.app.schedule.ScheduleState
import com.dormpanel.app.schedule.projectCalendarPage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChinaCalendarAndroidTest {
    @Test fun fixedLunarVectorsAndRoundTrip() {
        val vectors = mapOf(
            "2024-02-09" to LunarDate(2023, 12, 30, false),
            "2025-01-28" to LunarDate(2024, 12, 29, false),
            "2025-01-29" to LunarDate(2025, 1, 1, false),
            "2025-06-25" to LunarDate(2025, 6, 1, false),
            "2025-07-25" to LunarDate(2025, 6, 1, true),
            "2026-02-17" to LunarDate(2026, 1, 1, false),
            "2027-02-06" to LunarDate(2027, 1, 1, false),
            "2033-12-22" to LunarDate(2033, 11, 1, true),
        )
        vectors.forEach { (civil, lunar) ->
            val day = LocalDate.parse(civil)
            assertEquals(civil, lunar, ChineseLunarDates.fromGregorian(day))
            assertEquals(civil, day, ChineseLunarDates.toGregorian(lunar))
        }
        for (date in listOf("2024-02-09", "2025-01-28", "2026-02-16", "2027-02-05").map(LocalDate::parse)) {
            assertEquals("除夕", ChineseLunarDates.festival(date, ChineseLunarDates.fromGregorian(date)!!))
        }
        val qingming = LocalDate.parse("2028-04-04")
        assertEquals("清明节", ChineseLunarDates.festival(qingming, ChineseLunarDates.fromGregorian(qingming)!!))
        assertEquals(ChinaDayKind.UNKNOWN, ChinaHolidays.day(qingming).kind)
        assertNull(ChineseLunarDates.fromGregorian(LocalDate.parse("1900-12-31")))
        assertNull(ChineseLunarDates.fromGregorian(LocalDate.parse("2101-01-01")))
        assertNull(ChineseLunarDates.toGregorian(LunarDate(2024, 12, 30, false)))
        assertNull(ChineseLunarDates.toGregorian(LunarDate(2026, 6, 1, true)))
        assertEquals(LocalDate.parse("2025-01-28"), ChineseLunarDates.observedBirthday(LunarDate(2024, 12, 30, false)))
        val leap = Birthday("leap", "闰月", BirthdayCalendar.LUNAR, 6, 1, true, 2025)
        val observed = leap.occurrences(LocalDate.parse("2025-01-01"), LocalDate.parse("2026-12-31")).toList()
        assertEquals(2, observed.size)
        assertEquals(LocalDate.parse("2025-07-25"), observed.first().date)
        val fallback = ChineseLunarDates.fromGregorian(observed.last().date)
        assertEquals(LunarDate(2026, 6, 1, false), fallback)
        val beforeNewYear = Birthday("lunar", "除夕", BirthdayCalendar.LUNAR, 12, 30, birthYear = 2023)
        val jan = beforeNewYear.occurrences(LocalDate.parse("2025-01-01"), LocalDate.parse("2025-01-31")).single()
        assertEquals("lunar-2024", jan.uid)
        assertEquals(1, jan.age)
    }

    @Test fun calendarAndIcsUseCivilDateAndScopedIdentity() {
        val first = LocalDate.parse("2025-01-28")
        val range = listOf(first.minusDays(1), first, first.plusDays(1))
        val records = listOf(
            Birthday("one", "同名", BirthdayCalendar.LUNAR, 12, 30, notes = "原备注"),
            Birthday("two", "同名", BirthdayCalendar.GREGORIAN, 1, 28),
        )
        val instances = birthdayWindow(records, range.first(), range.last()).toList()
        assertEquals(listOf(first, first), instances.map { it.date })
        val wire = CalendarExport.build(instances.map(::birthdayExport), Instant.EPOCH)
        assertEquals(2, wire.count)
        val zones = listOf("Pacific/Kiritimati", "America/Los_Angeles").map(ZoneId::of)
        val file = CalendarFile.read(wire.bytes, zones.first())
        val source = CalendarSourceInfo("ics-test", "副本", 0, true, "副本.ics", file.fingerprint, 0, null)
        for (zone in zones) {
            val imported = file.events(first, first, zone)
            assertEquals(2, imported.map { it.uid }.toSet().size)
            assertEquals(listOf(first, first), imported.map { it.firstDay })
            assertEquals(listOf(first.plusDays(1), first.plusDays(1)), imported.map { it.endDay })
            val exact = imported.single { it.originalIdentity?.uid == instances.first().uid }
            val changed = exact.copy(description = "编辑后的外部备注")
            val unrelated = exact.copy(uid = "independent", originalIdentity = null)
            val items = (imported + changed.copy(uid = "changed") + unrelated).map { CalendarAgendaItem.Imported(source, it, zone) }
            val birthdays = instances.map { CalendarAgendaItem.Birthday(it, zone) }
            val days = projectCalendarPage(range, zone, ScheduleState(), emptyMap(), emptyList(), items, false, birthdays,
                dateInfo = { CalendarDateInfo(ChinaHolidays.day(it), null, null) })
            assertEquals(listOf(0, 4, 0), days.map { it.entries.size })
            assertEquals("休", days[1].info?.mark)
            assertEquals(2, days[1].entries.filterIsInstance<CalendarPageEntry.Event>().count { it.item is CalendarAgendaItem.Birthday })
            assertTrue(CalendarExport.matchesBirthdayCopy(exact, birthdayExport(instances.first())))
            assertFalse(CalendarExport.matchesBirthdayCopy(changed, birthdayExport(instances.first())))
            val again = CalendarExport.build(instances.map(::birthdayExport) + imported.map { ExportEvent.from(source.id, it) }, Instant.EPOCH)
            assertEquals(2, again.count)
            assertArrayEquals(wire.bytes, again.bytes)
        }
    }

    @Test fun invalidBirthdayRecordsStayIntactAcrossWritesAndRestart() {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        check(BuildConfig.BUILD_TYPE == "x08eTest" && context.packageName == BuildConfig.APPLICATION_ID &&
            context.packageName.startsWith("com.dormpanel.app."))
        val prefs = context.getSharedPreferences("x08e_birthdays_v1", android.content.Context.MODE_PRIVATE)
        val store = BirthdayStore(context)
        val record = Birthday("invalid-test-good", "有效记录", BirthdayCalendar.GREGORIAN, 2, 28)
        val valid = """{"name":"样本","calendar":"GREGORIAN","month":2,"day":28,"leapMonth":false,"notes":""}"""
        val broken = mapOf(
            "invalid-test-json" to "{",
            "invalid-test-missing" to valid.replace("\"name\":\"样本\",", ""),
            "invalid-test-enum" to valid.replace("GREGORIAN", "UNKNOWN"),
            "invalid-test-gregorian" to valid.replace("28", "31"),
            "invalid-test-lunar" to valid.replace("GREGORIAN", "LUNAR").replace("28", "31"),
            "invalid-test-type" to valid.replace("\"month\":2", "\"month\":\"2\""),
            "invalid-test-trailing" to "$valid trailing",
        )
        val nonString = "invalid-test-pref-type"
        val phase = InstrumentationRegistry.getArguments().getString("birthdayDamagePhase")
        try {
            if (phase != "verify") {
                assertTrue(prefs.edit().apply {
                    broken.forEach { (id, raw) -> putString(id, raw) }
                    putInt(nonString, 123)
                }.commit())
                assertTrue(store.save(record))
            }
            val loaded = store.load()
            assertEquals(listOf(record), loaded.records)
            assertEquals(broken.size + 1, loaded.invalidCount)
            assertTrue(loaded.warning!!.contains("无法读取"))
            if (phase != "seed") {
                assertTrue(store.save(record.copy(notes = "已编辑")))
                assertEquals(listOf(record.copy(notes = "已编辑")), store.load().records)
                assertTrue(store.delete(record.id))
                assertTrue(store.load().records.isEmpty())
                assertEquals(broken.size + 1, store.load().invalidCount)
            }
            assertEquals(broken, prefs.all.filterKeys { it in broken })
            assertEquals(123, prefs.getInt(nonString, 0))
        } finally {
            if (phase != "seed") {
                store.delete(record.id)
                assertTrue(prefs.edit().apply { (broken.keys + nonString).forEach(::remove) }.commit())
            }
        }
    }

    @Test fun savedRecordsAndDisplayFlagsSurviveForceStop() {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        check(BuildConfig.BUILD_TYPE == "x08eTest" && context.packageName == BuildConfig.APPLICATION_ID && context.packageName.startsWith("com.dormpanel.app."))
        val records = BirthdayStore(context)
        val display = CalendarDisplaySettings(context)
        val birthday = Birthday("restart-fixture", "重启校验", BirthdayCalendar.GREGORIAN, 2, 29)
        val option = CalendarDisplaySettings.Option.HOLIDAYS
        when (InstrumentationRegistry.getArguments().getString("birthdayPhase")) {
            "seed" -> {
                assertTrue(records.save(birthday))
                assertTrue(display.set(option, false))
            }
            "verify" -> {
                assertEquals(birthday, records.load().records.single { it.id == birthday.id })
                assertFalse(display.shows(option))
                assertTrue(display.shows(CalendarDisplaySettings.Option.LUNAR))
                assertTrue(display.shows(CalendarDisplaySettings.Option.BIRTHDAYS))
                assertTrue(records.delete(birthday.id))
                assertTrue(display.set(option, true))
            }
            else -> {
                val other = birthday.copy(id = "restart-other")
                try {
                    assertTrue(records.save(birthday))
                    assertTrue(records.save(other))
                    assertTrue(records.save(birthday.copy(name = "修改")))
                    assertEquals("修改", BirthdayStore(context).load().records.single { it.id == birthday.id }.name)
                    assertTrue(records.delete(birthday.id))
                    assertEquals(other, BirthdayStore(context).load().records.single { it.id == other.id })
                    assertFalse(BirthdayStore(context).load().records.any { it.id == birthday.id })
                } finally {
                    records.delete(other.id)
                    records.delete(birthday.id)
                }
            }
        }
    }
}
