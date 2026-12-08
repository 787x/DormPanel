package com.dormpanel.app.today

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import com.dormpanel.app.R

internal enum class ReminderTone(val label: String, val resource: Int) {
    SOFT("轻柔", R.raw.reminder_soft), STANDARD("标准", R.raw.reminder_standard)
}

internal enum class ReminderVolume(val label: String, val gain: Float) {
    LOW("低", 0.23f), MEDIUM("中", 0.45f), HIGH("高", 0.75f)
}

internal data class ReminderPresentation(
    val visual: Boolean = true,
    val sound: Boolean = true,
    val tone: ReminderTone = ReminderTone.SOFT,
    val volume: ReminderVolume = ReminderVolume.LOW,
    val blackoutSound: Boolean = false,
    val mixMedia: Boolean = false,
)

internal enum class ReminderAudioResult(val label: String) {
    PREPARING("正在准备提示音。"),
    PLAYING("正在播放提示音。"),
    COMPLETED("播放器已完成，请以实际听到的声音为准。"),
    OCCUPIED("媒体或语音正在播放，提示音已跳过。"),
    NO_FOCUS("未取得音频焦点，提示音已跳过。"),
    FAILED("提示音播放失败。"),
    TIMED_OUT("提示音播放超时。"),
    BLACKOUT("黑屏模式已静音。"),
    STOPPED("提示音已停止。"),
    MUTED("当前提醒设置为静音。"),
    GROUPED("已归入同一批提示音。"),
}

internal class ReminderAudio(private val context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private var active: Playback? = null

    private inner class Playback(
        val done: (ReminderAudioResult) -> Unit,
    ) {
        var focus: AudioFocusRequest? = null
        var player: MediaPlayer? = null
        val timeout = Runnable { close(ReminderAudioResult.TIMED_OUT) }

        fun close(result: ReminderAudioResult) {
            if (active !== this) return
            active = null
            handler.removeCallbacks(timeout)
            runCatching { player?.release() }
            focus?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
            done(result)
        }
    }

    fun stop() { active?.close(ReminderAudioResult.STOPPED) }

    fun canAlertSafely() = runCatching {
        active == null && manager.mode == AudioManager.MODE_NORMAL && !manager.isMusicActive &&
            manager.activePlaybackConfigurations.isEmpty()
    }.getOrDefault(false)

    fun play(options: ReminderPresentation, done: (ReminderAudioResult) -> Unit) = play(options, {}, done)

    fun play(
        options: ReminderPresentation, started: () -> Unit, done: (ReminderAudioResult) -> Unit,
        allowStart: () -> Boolean = { true },
    ) {
        if (active != null) {
            done(ReminderAudioResult.OCCUPIED)
            return
        }
        val playback = Playback(done)
        active = playback
        runCatching {
            val occupied = manager.isMusicActive
            if (manager.mode != AudioManager.MODE_NORMAL || occupied && !options.mixMedia) {
                playback.close(ReminderAudioResult.OCCUPIED)
                return
            }
            // Opt-in mixing leaves an active media owner's focus in place.
            if (!options.mixMedia) {
                val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                        if (change < 0) playback.close(ReminderAudioResult.STOPPED)
                    }, handler).build()
                val granted = runCatching { manager.requestAudioFocus(focus) }
                    .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                if (!granted) {
                    playback.close(ReminderAudioResult.NO_FOCUS)
                    return
                }
                playback.focus = focus
            }
            val player = MediaPlayer()
            playback.player = player
            player.setAudioAttributes(attributes)
            context.resources.openRawResourceFd(options.tone.resource).use { fd ->
                player.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
            }
            player.setVolume(options.volume.gain, options.volume.gain)
            player.setOnPreparedListener { if (active === playback) {
                runCatching {
                    if (!allowStart()) playback.close(ReminderAudioResult.STOPPED)
                    else if (manager.mode != AudioManager.MODE_NORMAL || manager.isMusicActive && !options.mixMedia)
                        playback.close(ReminderAudioResult.OCCUPIED)
                    else {
                        it.start()
                        started()
                    }
                }.onFailure { playback.close(ReminderAudioResult.FAILED) }
            } }
            player.setOnCompletionListener { playback.close(ReminderAudioResult.COMPLETED) }
            player.setOnErrorListener { _, _, _ -> playback.close(ReminderAudioResult.FAILED); true }
            handler.postDelayed(playback.timeout, 2200)
            player.prepareAsync()
        }.onFailure { playback.close(ReminderAudioResult.FAILED) }
    }
}
