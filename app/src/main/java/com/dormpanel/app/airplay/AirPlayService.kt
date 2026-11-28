package com.dormpanel.app.airplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R

internal class AirPlayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val controller by lazy { AirPlayController.get(this) }
    private lateinit var thread: HandlerThread
    private lateinit var worker: Handler
    private lateinit var receiver: AirPlayReceiver
    private var notificationPhase: Pair<String, AirPlayPhase>? = null
    private var started = false
    private var destroyed = false
    private var foregroundFailed = false
    private var activation = 0
    private var receiverActivation = 0 // worker only
    private var activeName: String? = null
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "AirPlay 音频接收",
            NotificationManager.IMPORTANCE_LOW))
        thread = HandlerThread("AirPlay receiver").apply { start() }
        worker = Handler(thread.looper)
        receiver = AirPlayReceiver(applicationContext, worker, { controller.settings.enabled },
            onCommandBusy = { session ->
                main.post {
                    if (!destroyed && controller.settings.enabled && controller.state.commandSession == session) {
                        Toast.makeText(applicationContext, R.string.airplay_command_busy, Toast.LENGTH_SHORT).show()
                    }
                }
            }) { value ->
            val source = receiverActivation
            main.post {
                if (!destroyed && source == activation) {
                    controller.onServiceState(this, value)
                    val key = value.name to value.phase
                    if (controller.settings.enabled && key != notificationPhase) {
                        notificationPhase = key
                        notifications.notify(NOTIFICATION, notification(value.name, value.phase))
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val settings = controller.settings
        if (!started) {
            controller.onServiceStart(this)
            try {
                startForeground(NOTIFICATION, notification(settings.name, AirPlayPhase.STARTING))
                started = true
            } catch (_: RuntimeException) {
                foregroundFailed = true
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (intent?.action == DISABLE) {
            controller.disableFromNotification()
            return START_NOT_STICKY
        }
        if (!settings.enabled || intent?.action == STOP) {
            ++activation
            activeName = null
            worker.post {
                receiver.close()
                main.post {
                    if (stopSelfResult(startId)) {
                        controller.onServiceStop(this, failed = controller.state.failure == AirPlayFailure.SERVICE_START)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
            }
            return START_NOT_STICKY
        }
        controller.onServiceStart(this)
        val newActivation = activeName != settings.name
        if (newActivation) {
            ++activation
            activeName = settings.name
        }
        val source = activation
        val command = AirPlayCommand.entries.firstOrNull { it.name == intent?.getStringExtra("command") }
        val commandSession = intent?.getStringExtra("commandSession")
        worker.post {
            val current = controller.settings
            if (current.enabled && current.name == settings.name) {
                receiverActivation = source
                if (newActivation || command == null) receiver.start(settings.name)
                if (command != null) receiver.command(command, commandSession)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        worker.post {
            receiver.close()
            main.post { controller.onServiceStop(this, failed = foregroundFailed) }
            thread.quitSafely()
        }
        super.onDestroy()
    }

    private fun notification(name: String, phase: AirPlayPhase): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 0, Intent(this, AirPlayService::class.java).setAction(DISABLE),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(name).setContentText(phase.label(this))
            .setSmallIcon(R.drawable.ic_airplay_audio)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "关闭 AirPlay", stop).build())
            .build()
    }

    companion object {
        const val STOP = "com.dormpanel.app.airplay.STOP"
        private const val DISABLE = "com.dormpanel.app.airplay.DISABLE"
        private const val CHANNEL = "airplay_receiver"
        private const val NOTIFICATION = 8401
    }
}
