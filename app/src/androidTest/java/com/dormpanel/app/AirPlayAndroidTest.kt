package com.dormpanel.app

import android.os.SystemClock
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.HandlerThread
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.airplay.AirPlayController
import com.dormpanel.app.airplay.AirPlayCommand
import com.dormpanel.app.airplay.AirPlayFocus
import com.dormpanel.app.airplay.AirPlayFailure
import com.dormpanel.app.airplay.AirPlayReceiver
import com.dormpanel.app.airplay.AirPlayCommandSupport
import com.dormpanel.app.airplay.canSend
import com.dormpanel.app.airplay.AirPlayPhase
import com.dormpanel.app.airplay.AirPlayRemote
import com.dormpanel.app.airplay.AirPlayService
import com.dormpanel.app.airplay.AirPlayState
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.CardSize
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AirPlayAndroidTest {
    @get:Rule val dashboard = IsolatedDashboardRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val controller get() = AirPlayController.get(instrumentation.targetContext)

    @Test fun receiverRunsWithoutActivityAndStopsTwice() {
        val displayName = "DormPanel AirPlay test"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    assertFalse(controller.settings.enabled)
                    assertFalse(controller.settings.autoStart)
                }
                onView(withId(R.id.page_container)).perform(swipeDown())
                onView(withText(R.string.airplay_settings)).perform(scrollTo(), click())
                onView(withText(R.string.airplay_connect_help)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
                onView(withText(R.string.airplay_enable)).perform(scrollTo(), click())
                await(AirPlayPhase.WAITING)
                scenario.onActivity {
                    assertTrue(controller.configure(displayName, true, false))
                    assertTrue(controller.configure(displayName, true, false))
                }
                await(AirPlayPhase.WAITING)
                scenario.recreate()
                await(AirPlayPhase.WAITING)
                scenario.onActivity {
                    assertTrue(controller.configure(displayName, false, false))
                    assertTrue(controller.configure(displayName, true, false))
                }
                await(AirPlayPhase.WAITING)
            }
            await(AirPlayPhase.WAITING)
            instrumentation.runOnMainSync {
                assertTrue(controller.configure(displayName, false, false))
                assertTrue(controller.configure(displayName, false, false))
            }
            await(AirPlayPhase.OFF)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { assertTrue(controller.configure(displayName, true, false)) }
                await(AirPlayPhase.WAITING)
            }
        } finally {
            instrumentation.runOnMainSync {
                assertTrue(controller.configure("DormPanel X08E", false, false))
            }
            await(AirPlayPhase.OFF)
        }
    }

    @Test fun foregroundEntryRetriesARejectedStartAndDisableIgnoresLateState() {
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("airplay_launch_fixture", Context.MODE_PRIVATE)
        }
        val prefs = context.getSharedPreferences("airplay", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val launches = mutableListOf<Intent>()
        val isolated = AirPlayController(context) {
            launches += it
            if (launches.size == 1) throw IllegalStateException("Background start rejected")
        }
        try {
            instrumentation.runOnMainSync {
                assertTrue(isolated.configure("Test", true, true))
                assertTrue(isolated.settings.enabled)
                assertEquals(AirPlayPhase.FAILED, isolated.state.phase)
                isolated.restoreInForeground()
                isolated.restoreInForeground()
                assertEquals(2, launches.size)
                assertEquals(AirPlayPhase.STARTING, isolated.state.phase)
                val owner = Any()
                isolated.onServiceStart(owner)
                isolated.onServiceStop(owner, failed = true)
                assertEquals(AirPlayPhase.FAILED, isolated.state.phase)
                isolated.restoreInForeground()
                assertEquals(3, launches.size)
                assertTrue(isolated.configure("Test", false, true))
                assertEquals(AirPlayService.STOP, launches.last().action)
                val lateOwner = Any()
                isolated.onServiceStart(lateOwner)
                isolated.onServiceState(lateOwner, AirPlayState("Test", AirPlayPhase.PLAYING))
                isolated.onServiceStop(lateOwner)
                isolated.restoreInForeground()
                assertFalse(isolated.settings.enabled)
                assertEquals(AirPlayPhase.OFF, isolated.state.phase)
                assertEquals(4, launches.size)
            }
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun androidFocusReturnsAfterATransientOwnerAndReleasesOnStop() {
        val audio = instrumentation.targetContext.getSystemService(AudioManager::class.java)
        val thread = HandlerThread("AirPlay focus test").apply { start() }
        val worker = Handler(thread.looper)
        val states = LinkedBlockingQueue<AirPlayFocus.State>()
        var playback: AudioFocusRequest? = null
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        val transient = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({}, worker).build()
        val focus = AirPlayFocus({ listener ->
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener({ listener(it) }, worker).build()
            playback = request
            audio.requestAudioFocus(request)
        }, { playback?.let(audio::abandonAudioFocusRequest) }, states::add)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                worker.post { focus.packet(SystemClock.elapsedRealtime()) }
                assertEquals(AirPlayFocus.State.GRANTED, states.poll(4, TimeUnit.SECONDS))
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(transient))
                assertEquals(AirPlayFocus.State.WAITING, states.poll(4, TimeUnit.SECONDS))
                audio.abandonAudioFocusRequest(transient)
                assertEquals(AirPlayFocus.State.GRANTED, states.poll(4, TimeUnit.SECONDS))
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(transient))
                assertEquals(AirPlayFocus.State.WAITING, states.poll(4, TimeUnit.SECONDS))
                val released = CountDownLatch(1)
                worker.post { focus.release(); released.countDown() }
                assertTrue(released.await(4, TimeUnit.SECONDS))
                audio.abandonAudioFocusRequest(transient)
                assertEquals(null, states.poll(500, TimeUnit.MILLISECONDS))
            }
        } finally {
            audio.abandonAudioFocusRequest(transient)
            worker.post { focus.release(); thread.quitSafely() }
        }
    }

    @Test fun externalAlacFixtureResumesAfterFocusAndClosesWhileWaiting() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("airplayFixture") == "true")
        val audio = instrumentation.targetContext.getSystemService(AudioManager::class.java)
        val transient = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setOnAudioFocusChangeListener({})
            .build()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { assertTrue(controller.configure("DormPanel X08E", true, false)) }
                await(AirPlayPhase.WAITING)
                await(AirPlayPhase.PLAYING)
                scenario.onActivity {
                    assertEquals("Review track B", controller.state.track.title)
                    assertEquals(800L, controller.state.progress?.positionMs)
                    val cover = requireNotNull(controller.state.artwork)
                    val pixel = cover.getPixel(cover.width / 2, cover.height / 2)
                    assertTrue(android.graphics.Color.blue(pixel) > android.graphics.Color.red(pixel))
                }
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(transient))
                await(AirPlayPhase.PAUSED)
                audio.abandonAudioFocusRequest(transient)
                await(AirPlayPhase.PLAYING)
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(transient))
                await(AirPlayPhase.PAUSED)
                scenario.onActivity { assertTrue(controller.configure("DormPanel X08E", false, false)) }
                await(AirPlayPhase.OFF)
                audio.abandonAudioFocusRequest(transient)
                Thread.sleep(1_000)
                scenario.onActivity {
                    assertEquals(AirPlayPhase.OFF, controller.state.phase)
                    assertFalse(controller.settings.enabled)
                }
            }
        } finally {
            audio.abandonAudioFocusRequest(transient)
            instrumentation.runOnMainSync { controller.configure("DormPanel X08E", false, false) }
            await(AirPlayPhase.OFF)
        }
    }

    @Test fun externalFixtureOutputFailureSurvivesSavingAndDuplicateStart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("airplayFixture") == "true")
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("airplay_output_failure_fixture", Context.MODE_PRIVATE)
        }
        val prefs = context.getSharedPreferences("airplay", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val main = Handler(android.os.Looper.getMainLooper())
        val thread = HandlerThread("AirPlay output test").apply { start() }
        val worker = Handler(thread.looper)
        val owner = Any()
        var launches = 0
        var outputAttempts = 0
        val isolated = AirPlayController(context) { launches++ }
        val receiver = AirPlayReceiver(context.applicationContext, worker, { isolated.settings.enabled },
            startNativeAudio = { outputAttempts++; false }) { value ->
            main.post { isolated.onServiceState(owner, value) }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    assertTrue(isolated.configure("DormPanel X08E", true, false))
                    isolated.onServiceStart(owner)
                    worker.post { receiver.start("DormPanel X08E") }
                }
                await(AirPlayPhase.WAITING, isolated)
                await(AirPlayPhase.FAILED, isolated)
                scenario.onActivity {
                    assertEquals(AirPlayFailure.AUDIO_OUTPUT, isolated.state.failure)
                    assertTrue(isolated.configure("DormPanel X08E", true, true))
                    assertEquals(1, launches)
                    assertEquals(AirPlayPhase.FAILED, isolated.state.phase)
                    assertTrue(isolated.state.detail.orEmpty().contains("请重新连接"))
                }
                val stillFailed = CountDownLatch(1)
                worker.post { receiver.start("DormPanel X08E"); stillFailed.countDown() }
                assertTrue(stillFailed.await(4, TimeUnit.SECONDS))
                scenario.onActivity { assertEquals(AirPlayFailure.AUDIO_OUTPUT, isolated.state.failure) }
                await(AirPlayPhase.WAITING, isolated)
                assertEquals(1, outputAttempts)
            }
        } finally {
            worker.post { receiver.close(); thread.quitSafely() }
            thread.join(5_000)
            prefs.edit().clear().commit()
        }
    }

    @Test fun cardCanBeAddedResizedAndRemovedWithoutChangingExistingCards() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val deadline = SystemClock.elapsedRealtime() + 8_000
            var loaded = false
            while (!loaded && SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity { loaded = ViewModelProvider(it)[DashboardViewModel::class.java].stateHolder.state.loaded }
                if (!loaded) Thread.sleep(30)
            }
            assertTrue(loaded)
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[DashboardViewModel::class.java]
                val original = vm.stateHolder.state.cards
                val candidate = vm.catalog.candidates.single { it.providerType == "airplay_music" }
                assertFalse(original.any { it.providerType == candidate.providerType })
                assertTrue(vm.stateHolder.add(candidate) is LayoutMutationResult.Success)
                val compact = vm.stateHolder.state.cards.single { it.providerType == candidate.providerType }
                assertTrue(vm.stateHolder.resize(compact.id, CardSize(4, 1)) is LayoutMutationResult.Success)
                assertTrue(vm.stateHolder.delete(compact.id) is LayoutMutationResult.Success)
                assertEquals(original, vm.stateHolder.state.cards)

                // The demo layout fills its upper five rows. Free the bottom three rows in the test store.
                original.filter { it.row >= 3 }.forEach { vm.stateHolder.delete(it.id) }
                val withSpace = vm.stateHolder.state.cards
                assertTrue(vm.stateHolder.add(candidate) is LayoutMutationResult.Success)
                val expanded = vm.stateHolder.state.cards.single { it.providerType == candidate.providerType }
                assertTrue(vm.stateHolder.move(expanded.id, 0, 3) is LayoutMutationResult.Success)
                assertTrue(vm.stateHolder.resize(expanded.id, CardSize(4, 3)) is LayoutMutationResult.Success)
                assertTrue(vm.stateHolder.delete(expanded.id) is LayoutMutationResult.Success)
                assertEquals(withSpace, vm.stateHolder.state.cards)
            }
        }
    }

    @Test fun dacpChecksEachCommandAndReevaluatesAfterReconnect() {
        val context = instrumentation.targetContext
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val peer = requireNotNull(connectivity.getLinkProperties(connectivity.activeNetwork))
            .linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().first()
        val nsd = context.getSystemService(NsdManager::class.java)
        val thread = HandlerThread("DACP test").apply { start() }
        val worker = Handler(thread.looper)
        val registered = CountDownLatch(1)
        val capabilities = LinkedBlockingQueue<Map<AirPlayCommand, AirPlayCommandSupport>>()
        val service = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { registered.countDown() }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        val id = System.nanoTime().toString(16)
        val busy = LinkedBlockingQueue<Unit>()
        fun remote() = AirPlayRemote(nsd, worker, peer, id, "114283",
            onBusy = { busy.add(Unit) }, onCommands = capabilities::add)
        val first = remote()
        val second = remote()
        val third = remote()
        try {
            MockWebServer().use { sender ->
                sender.start(peer, 0)
                fun status() = MockResponse().setBody("cmst\u0000\u0000\u0000\u0000")
                fun allowed() = MockResponse().setResponseCode(204).setHeader("Allow", "GET, OPTIONS")
                fun unavailable() = MockResponse().setResponseCode(405)
                fun readRequests() {
                    assertEquals("/ctrl-int/1/playstatusupdate?revision-number=1",
                        sender.takeRequest(2, TimeUnit.SECONDS)?.path)
                    AirPlayCommand.entries.forEach { command ->
                        val probe = sender.takeRequest(2, TimeUnit.SECONDS)
                        assertEquals("OPTIONS", probe?.method)
                        assertEquals("/ctrl-int/1/${command.path}", probe?.path)
                        assertEquals("114283", probe?.getHeader("Active-Remote"))
                    }
                }
                nsd.registerService(NsdServiceInfo().apply {
                    serviceName = "iTunes_Ctrl_$id"
                    serviceType = "_dacp._tcp."
                    port = sender.port
                }, NsdManager.PROTOCOL_DNS_SD, service)
                assertTrue(registered.await(8, TimeUnit.SECONDS))

                val unconfirmed = AirPlayCommand.entries.associateWith { AirPlayCommandSupport.UNCONFIRMED }
                sender.enqueue(status())
                sender.enqueue(unavailable())
                sender.enqueue(MockResponse().setResponseCode(204))
                sender.enqueue(MockResponse().setResponseCode(501))
                sender.enqueue(unavailable())
                worker.post {
                    first.send(AirPlayCommand.NEXT)
                    first.start()
                }
                assertEquals(unconfirmed, capabilities.poll(10, TimeUnit.SECONDS))
                readRequests()
                assertEquals(null, sender.takeRequest(300, TimeUnit.MILLISECONDS))

                sender.enqueue(MockResponse().setResponseCode(204).setHeadersDelay(900, TimeUnit.MILLISECONDS))
                sender.enqueue(MockResponse().setResponseCode(204))
                sender.enqueue(MockResponse().setResponseCode(503)) // A temporary failure leaves the capability intact.
                sender.enqueue(MockResponse().setResponseCode(204))
                worker.post { first.send(AirPlayCommand.NEXT) }
                val next = sender.takeRequest(4, TimeUnit.SECONDS)
                assertEquals("GET", next?.method)
                assertEquals("/ctrl-int/1/nextitem", next?.path)
                val queued = CountDownLatch(1)
                worker.post {
                    first.send(AirPlayCommand.NEXT)
                    first.send(AirPlayCommand.PREVIOUS)
                    first.send(AirPlayCommand.PLAY)
                    queued.countDown()
                }
                assertTrue(queued.await(2, TimeUnit.SECONDS))
                assertEquals(null, sender.takeRequest(100, TimeUnit.MILLISECONDS))
                for (path in listOf("nextitem", "previtem", "play")) {
                    val request = sender.takeRequest(4, TimeUnit.SECONDS)
                    assertEquals("GET", request?.method)
                    assertEquals("/ctrl-int/1/$path", request?.path)
                    assertEquals("114283", request?.getHeader("Active-Remote"))
                }
                val nextAvailable = unconfirmed + (AirPlayCommand.NEXT to AirPlayCommandSupport.AVAILABLE)
                assertEquals(nextAvailable, capabilities.poll(4, TimeUnit.SECONDS))
                val confirmed = nextAvailable + (AirPlayCommand.PLAY to AirPlayCommandSupport.AVAILABLE)
                assertEquals(confirmed, capabilities.poll(4, TimeUnit.SECONDS))

                sender.enqueue(unavailable().setHeadersDelay(750, TimeUnit.MILLISECONDS))
                sender.enqueue(MockResponse().setResponseCode(204))
                worker.post { first.send(AirPlayCommand.PAUSE) }
                assertEquals("/ctrl-int/1/pause", sender.takeRequest(4, TimeUnit.SECONDS)?.path)
                worker.post {
                    first.send(AirPlayCommand.PAUSE)
                    first.send(AirPlayCommand.NEXT)
                }
                assertEquals(confirmed + (AirPlayCommand.PAUSE to AirPlayCommandSupport.UNAVAILABLE),
                    capabilities.poll(4, TimeUnit.SECONDS))
                assertEquals("/ctrl-int/1/nextitem", sender.takeRequest(4, TimeUnit.SECONDS)?.path)

                sender.enqueue(MockResponse().setResponseCode(403).setHeadersDelay(800, TimeUnit.MILLISECONDS))
                worker.post { first.send(AirPlayCommand.PLAY) }
                assertEquals("/ctrl-int/1/play", sender.takeRequest(4, TimeUnit.SECONDS)?.path)
                sender.enqueue(MockResponse().setResponseCode(404)) // Sender lacks playstatusupdate, too.
                sender.enqueue(unavailable())
                sender.enqueue(allowed())
                sender.enqueue(unavailable())
                sender.enqueue(unavailable())
                worker.post {
                    first.send(AirPlayCommand.NEXT)
                    first.close()
                    second.start()
                }
                assertEquals(unconfirmed + (AirPlayCommand.PAUSE to AirPlayCommandSupport.AVAILABLE),
                    capabilities.poll(10, TimeUnit.SECONDS))
                readRequests()
                assertEquals(null, capabilities.poll(1_000, TimeUnit.MILLISECONDS))

                sender.enqueue(MockResponse().setResponseCode(403).setHeadersDelay(750, TimeUnit.MILLISECONDS))
                worker.post { second.send(AirPlayCommand.PAUSE) }
                assertEquals("/ctrl-int/1/pause", sender.takeRequest(4, TimeUnit.SECONDS)?.path)
                worker.post { second.send(AirPlayCommand.NEXT) }
                val rejected = requireNotNull(capabilities.poll(4, TimeUnit.SECONDS))
                assertEquals(AirPlayCommand.entries.associateWith { AirPlayCommandSupport.UNAVAILABLE }, rejected)
                assertFalse(rejected.canSend(AirPlayCommand.NEXT))

                sender.enqueue(status())
                repeat(4) { sender.enqueue(unavailable()) }
                worker.post { second.close(); third.start() }
                assertEquals(unconfirmed, capabilities.poll(10, TimeUnit.SECONDS))
                readRequests()

                sender.enqueue(MockResponse().setResponseCode(204).setHeadersDelay(900, TimeUnit.MILLISECONDS))
                repeat(AirPlayRemote.MAX_PENDING_COMMANDS) { sender.enqueue(MockResponse().setResponseCode(204)) }
                worker.post {
                    repeat(AirPlayRemote.MAX_PENDING_COMMANDS + 3) { third.send(AirPlayCommand.NEXT) }
                }
                assertEquals(Unit, busy.poll(4, TimeUnit.SECONDS))
                repeat(1 + AirPlayRemote.MAX_PENDING_COMMANDS) {
                    assertEquals("/ctrl-int/1/nextitem", sender.takeRequest(4, TimeUnit.SECONDS)?.path)
                }
                assertEquals(null, sender.takeRequest(350, TimeUnit.MILLISECONDS))
                assertEquals(null, busy.poll())
            }
        } finally {
            runCatching { nsd.unregisterService(service) }
            worker.post { first.close(); second.close(); third.close(); thread.quitSafely() }
        }
    }

    private fun await(expected: AirPlayPhase, source: AirPlayController = controller) {
        val end = SystemClock.elapsedRealtime() + 16_000
        var actual: AirPlayPhase? = null
        var detail: String? = null
        while (SystemClock.elapsedRealtime() < end) {
            instrumentation.runOnMainSync {
                actual = source.state.phase
                detail = source.state.detail
            }
            if (actual == expected) return
            Thread.sleep(100)
        }
        assertEquals(detail, expected, actual)
    }
}
