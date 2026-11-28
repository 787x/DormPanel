package com.dormpanel.app.airplay

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayRecoveryTest {
    @Test fun failedFocusRetriesOnlyWhenDueAndRecovers() {
        val states = mutableListOf<AirPlayFocus.State>()
        var attempts = 0
        val focus = AirPlayFocus({ if (++attempts == 1) AudioManager.AUDIOFOCUS_REQUEST_FAILED
            else AudioManager.AUDIOFOCUS_REQUEST_GRANTED }, {}, states::add)
        focus.packet(0)
        repeat(10) { focus.packet(100) }
        assertEquals(1, attempts)
        focus.packet(1_000)
        assertEquals(listOf(AirPlayFocus.State.UNAVAILABLE, AirPlayFocus.State.GRANTED), states)
    }

    @Test fun delayedAndTransientFocusWaitForGainAndCannotReviveAfterRelease() {
        val callbacks = mutableListOf<(Int) -> Unit>()
        val states = mutableListOf<AirPlayFocus.State>()
        var abandoned = 0
        val focus = AirPlayFocus({ callbacks += it; AudioManager.AUDIOFOCUS_REQUEST_DELAYED },
            { abandoned++ }, states::add)
        focus.packet(0)
        focus.packet(20_000)
        assertEquals(1, callbacks.size)
        assertEquals(AirPlayFocus.State.WAITING, states.last())
        callbacks[0](AudioManager.AUDIOFOCUS_GAIN)
        callbacks[0](AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(AirPlayFocus.State.WAITING, states.last())
        callbacks[0](AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(AirPlayFocus.State.GRANTED, states.last())
        callbacks[0](AudioManager.AUDIOFOCUS_LOSS)
        focus.packet(30_000)
        callbacks[0](AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(AirPlayFocus.State.LOST, states.last())
        assertEquals(1, callbacks.size)
        focus.release()
        focus.packet(31_000)
        focus.release()
        callbacks[1](AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(2, abandoned)
        assertEquals(AirPlayFocus.State.WAITING, states.last())
    }

    @Test fun mediaBatchKeepsLatestTrackAndClearsPriorArtworkAndProgress() {
        val inbox = AirPlayMediaUpdates()
        val a = AirPlayTrack("A")
        val b = AirPlayTrack("B")
        inbox.track(a)
        inbox.artwork(byteArrayOf(1))
        inbox.progress(AirPlayProgress(1, 10))
        inbox.track(b)
        assertTrue(inbox.take()!!.trackChanged)
        assertNull(inbox.take())
        inbox.track(b)
        inbox.artwork(byteArrayOf(2))
        inbox.artwork(byteArrayOf(3))
        inbox.progress(AirPlayProgress(2, 20))
        inbox.progress(AirPlayProgress(3, 20))
        val result = inbox.take()!!
        assertEquals(b, result.track)
        assertEquals(3, result.artwork!!.single().toInt())
        assertEquals(AirPlayProgress(3, 20), result.progress)
    }
    @Test fun aLateDrainCannotApplyThePreviousSessionToTheNewOne() {
        val a = AirPlayMediaUpdates()
        val b = AirPlayMediaUpdates()
        a.track(AirPlayTrack("Old"))
        a.artwork(byteArrayOf(1))
        b.track(AirPlayTrack("New"))
        b.artwork(byteArrayOf(2))
        assertNull(a.take(b))
        val current = b.take(b)!!
        assertEquals("New", current.track?.title)
        assertEquals(2, current.artwork!!.single().toInt())
    }

    @Test fun hardDenialsAreBoundedEvenWhilePacketsKeepComing() {
        var attempts = 0
        val focus = AirPlayFocus({ attempts++; AudioManager.AUDIOFOCUS_REQUEST_FAILED }, {}, {})
        repeat(250) { focus.packet(it * 1_000L) }
        assertEquals(7, attempts)
        focus.release()
        focus.packet(260_000)
        assertEquals(8, attempts)
    }
}
