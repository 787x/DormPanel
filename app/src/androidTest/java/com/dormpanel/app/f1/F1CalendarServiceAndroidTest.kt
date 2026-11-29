package com.dormpanel.app.f1

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class F1CalendarServiceAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun enableFetchFailureDisableAndNewServiceKeepUserStateAndCache() {
        val parent = instrumentation.targetContext
        val namespace = "f1-test-${UUID.randomUUID()}"
        val directory = File(parent.cacheDir, namespace)
        val context = object : ContextWrapper(parent) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = parent.getSharedPreferences(namespace, mode)
        }
        val failed = AtomicBoolean(false)
        val count = AtomicInteger(0)
        val api = F1Api { year, _ ->
            count.incrementAndGet()
            if (failed.get()) throw IOException("Simulated network unavailable")
            F1Payload(F1Feed.JOLPICA, fixture(year))
        }
        lateinit var service: F1CalendarService
        val year = LocalDate.now().year
        val selection = mapOf(year to setOf("chinese"), year + 1 to emptySet())
        try {
            onMain {
                service = F1CalendarService(context, api)
                assertFalse(service.settings.enabled)
                service.start()
                assertEquals(0, count.get())
                assertTrue(service.events.isEmpty())
                service.update(F1Settings(true, setOf(F1SessionType.RACE), selection))
            }
            await { service.season(year) != null && service.season(year + 1) != null }
            val expected = listOf("$year/chinese/RACE")
            onMain {
                assertEquals(expected, service.events.map { it.id })
                failed.set(true)
                service.refresh(year)
            }
            await { service.stale(year) }
            onMain {
                assertEquals(expected, service.events.map { it.id })
                service.update(service.settings.copy(enabled = false))
                assertTrue(service.events.isEmpty())
                service.close()
                service = F1CalendarService(context, api)
                assertFalse(service.settings.enabled)
                assertEquals(selection, service.settings.selections)
                assertEquals(setOf(F1SessionType.RACE), service.settings.types)
                service.start()
                service.update(service.settings.copy(enabled = true))
            }
            await { service.events.map { it.id } == expected }
            onMain {
                assertNotNull(service.season(year))
                assertTrue(service.settings.enabled)
            }
        } finally {
            onMain { service.close() }
            parent.deleteSharedPreferences(namespace)
            directory.deleteRecursively()
        }
    }

    private fun onMain(action: () -> Unit) {
        val task = FutureTask<Unit> { action() }
        instrumentation.runOnMainSync(task)
        task.get()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            onMain { ready = condition() }
            if (ready) return
            Thread.sleep(20)
        }
        throw AssertionError("F1 service state did not arrive")
    }

    private fun fixture(year: Int): String {
        val circuit = JSONObject().put("circuitId", "shanghai")
            .put("circuitName", "Shanghai International Circuit")
            .put("Location", JSONObject().put("locality", "Shanghai").put("country", "China"))
        val round = JSONObject().put("season", year).put("round", 1).put("raceName", "Chinese Grand Prix")
            .put("Circuit", circuit).put("date", "$year-04-05").put("time", "07:00:00Z")
        val table = JSONObject().put("season", year).put("Races", JSONArray().put(round))
        return JSONObject().put("MRData", JSONObject().put("limit", 100).put("offset", 0).put("total", 1)
            .put("RaceTable", table)).toString()
    }
}
