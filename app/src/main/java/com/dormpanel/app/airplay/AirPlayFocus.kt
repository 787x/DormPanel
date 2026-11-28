package com.dormpanel.app.airplay

import android.media.AudioManager

/** Worker-thread policy for one playback run. Only incoming packets can drive a denied-request retry. */
internal class AirPlayFocus(
    private val request: ((Int) -> Unit) -> Int,
    private val abandon: () -> Unit,
    private val onState: (State) -> Unit,
) {
    enum class State { WAITING, UNAVAILABLE, GRANTED, DUCKED, LOST }

    private var generation = 0L
    private var held = false
    private var attempts = 0
    private var retryAt = 0L
    private var state: State? = null

    fun packet(now: Long) {
        if (held || state == State.LOST || attempts >= MAX_ATTEMPTS || now < retryAt) return
        val attempt = ++generation
        when (request { change -> if (generation == attempt && held) focusChanged(change) }) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                held = true
                attempts = 0
                setState(State.GRANTED)
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                held = true
                attempts = 0
                setState(State.WAITING)
            }
            else -> {
                retryAt = now + (1_000L shl attempts++)
                setState(State.UNAVAILABLE)
            }
        }
    }

    private fun focusChanged(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> setState(State.GRANTED)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> setState(State.WAITING)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                if (state == State.GRANTED) setState(State.DUCKED)
            AudioManager.AUDIOFOCUS_LOSS -> {
                cancelRequest()
                setState(State.LOST)
            }
        }
    }

    fun release() {
        cancelRequest()
        attempts = 0
        retryAt = 0
        state = null
    }

    private fun cancelRequest() {
        ++generation
        if (held) {
            held = false
            abandon()
        }
    }

    private fun setState(value: State) {
        if (state != value) {
            state = value
            onState(value)
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 7
    }
}
