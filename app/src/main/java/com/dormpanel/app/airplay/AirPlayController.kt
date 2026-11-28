package com.dormpanel.app.airplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.ContextCompat

internal const val DEFAULT_RECEIVER_NAME = "DormPanel X08E"

internal enum class AirPlayPhase {
    OFF, STARTING, WAITING, CONNECTED, PLAYING, PAUSED, OFFLINE, FAILED
}

internal enum class AirPlayFailure { SERVICE_START, DISCOVERY, AUDIO_OUTPUT }

internal enum class AirPlayCommandSupport { UNCONFIRMED, AVAILABLE, UNAVAILABLE }

internal data class AirPlaySettings(val name: String, val enabled: Boolean, val autoStart: Boolean)
internal data class AirPlayTrack(val title: String = "", val artist: String = "", val album: String = "")
internal data class AirPlayProgress(val positionMs: Long, val durationMs: Long)
internal enum class AirPlayCommand(val path: String) {
    PLAY("play"), PAUSE("pause"), PREVIOUS("previtem"), NEXT("nextitem")
}

internal data class AirPlayState(
    val name: String,
    val phase: AirPlayPhase = AirPlayPhase.OFF,
    val detail: String? = null,
    val track: AirPlayTrack = AirPlayTrack(),
    val artwork: Bitmap? = null,
    val progress: AirPlayProgress? = null,
    val failure: AirPlayFailure? = null,
    val commands: Map<AirPlayCommand, AirPlayCommandSupport> = emptyMap(),
    val commandSession: String? = null,
)

internal fun Map<AirPlayCommand, AirPlayCommandSupport>.canSend(command: AirPlayCommand): Boolean =
    this[command] == AirPlayCommandSupport.AVAILABLE || this[command] == AirPlayCommandSupport.UNCONFIRMED

/** Main-thread state for the Activity and the foreground service in the same process. */
internal class AirPlayController(
    private val context: Context,
    private val launchService: (Intent) -> Unit = { ContextCompat.startForegroundService(context, it) },
) {
    private val prefs = context.getSharedPreferences("airplay", Context.MODE_PRIVATE)
    private val listeners = linkedSetOf<(AirPlayState) -> Unit>()
    private var serviceOwner: Any? = null
    private var startPending = false
    private var stopping = false

    val settings: AirPlaySettings
        get() = AirPlaySettings(prefs.getString("name", DEFAULT_RECEIVER_NAME) ?: DEFAULT_RECEIVER_NAME,
            prefs.getBoolean("enabled", false), prefs.getBoolean("boot", false))
    var state = AirPlayState(settings.name)
        private set

    fun addListener(listener: (AirPlayState) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (AirPlayState) -> Unit) {
        listeners -= listener
    }

    fun configure(name: String, enabled: Boolean, autoStart: Boolean): Boolean {
        val normalized = validName(name) ?: return false
        val previous = settings
        if (!prefs.edit().putString("name", normalized).putBoolean("boot", autoStart)
                .putBoolean("enabled", enabled).commit()) return false
        if (enabled) {
            val retryableFailure = state.failure == AirPlayFailure.SERVICE_START ||
                state.failure == AirPlayFailure.DISCOVERY
            if (!previous.enabled || previous.name != normalized || retryableFailure ||
                (serviceOwner == null && !startPending)) requestStart(normalized)
        } else if ((serviceOwner != null || startPending) && !stopping) {
            stopping = true
            val stop = Intent(context, AirPlayService::class.java).setAction(AirPlayService.STOP)
            try {
                launchService(stop)
            } catch (_: RuntimeException) {
                startPending = false
                context.stopService(stop)
                if (serviceOwner == null) {
                    stopping = false
                    update(AirPlayState(normalized))
                }
            }
        } else if (serviceOwner == null && !startPending) {
            update(AirPlayState(normalized))
        }
        return true
    }

    private fun requestStart(name: String) {
        // An initial launch already in the OS queue reads the latest settings on delivery.
        if (startPending && serviceOwner == null && !stopping) return
        stopping = false
        startPending = true
        update(AirPlayState(name, AirPlayPhase.STARTING))
        try {
            launchService(Intent(context, AirPlayService::class.java))
        } catch (_: RuntimeException) {
            startPending = false
            update(AirPlayState(name, AirPlayPhase.FAILED, START_FAILED, failure = AirPlayFailure.SERVICE_START))
        }
    }

    fun restoreInForeground() {
        val saved = settings
        // MainActivity calls this once per foreground entry. A rejected request is retried
        // on the next entry. The service handles its own bounded receiver/network retries.
        if (saved.enabled && serviceOwner == null && !startPending && !stopping) {
            requestStart(saved.name)
        }
    }

    fun boot() {
        val saved = settings
        if (saved.autoStart) configure(saved.name, true, true)
    }

    fun disableFromNotification() {
        val saved = settings
        configure(saved.name, false, saved.autoStart)
    }

    fun command(command: AirPlayCommand) {
        val session = state.commandSession ?: return
        if (!settings.enabled || stopping || serviceOwner == null || !state.commands.canSend(command)) return
        runCatching {
            context.startService(Intent(context, AirPlayService::class.java)
                .putExtra("command", command.name).putExtra("commandSession", session))
        }
    }

    fun onServiceStart(owner: Any) {
        serviceOwner = owner
        startPending = false
    }

    fun onServiceState(owner: Any, value: AirPlayState) {
        if (serviceOwner === owner && !stopping && settings.enabled && value.name == settings.name) update(value)
    }

    fun onServiceStop(owner: Any, failed: Boolean = false) {
        if (serviceOwner !== owner) return
        serviceOwner = null
        startPending = false
        stopping = false
        val saved = settings
        update(if (failed && saved.enabled) AirPlayState(saved.name, AirPlayPhase.FAILED, START_FAILED, failure = AirPlayFailure.SERVICE_START)
            else AirPlayState(saved.name))
    }

    private fun update(value: AirPlayState) {
        if (state == value) return
        state = value
        listeners.toList().forEach { it(value) }
    }

    companion object {
        private const val START_FAILED = "系统未允许启动后台接收服务"
        private var instance: AirPlayController? = null
        fun get(context: Context): AirPlayController =
            instance ?: AirPlayController(context.applicationContext).also { instance = it }

        fun validName(name: String): String? = name.trim().takeIf {
            it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 48 &&
                it.none { char -> char.isISOControl() } &&
                // JNI's Modified UTF-8 encodes supplementary characters as surrogate pairs.
                it.none(Char::isSurrogate)
        }
    }
}
