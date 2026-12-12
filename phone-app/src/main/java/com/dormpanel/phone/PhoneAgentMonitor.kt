package com.dormpanel.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/** A time-bounded, user-started data synchronization service. */
class PhoneAgentMonitor : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val agents get() = (application as PhoneApplication).agents

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || !agents.monitoring || !agents.canUseLan) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (agents.backgroundActive) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("agent_monitor", "AI 后台同步", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, PhoneAgentActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, PhoneAgentMonitor::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "agent_monitor")
            .setSmallIcon(R.drawable.ic_timetable).setContentTitle("AI 后台同步已开启")
            .setContentText("保持 Bridge 状态同步，最多 2 小时").setOngoing(true)
            .setContentIntent(open).addAction(0, "停止", stop).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(930, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(930, notification)
        } catch (_: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        agents.backgroundActive = true
        agents.acquire()
        handler.postDelayed({ stopSelf() }, 2 * 60 * 60_000L)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (agents.backgroundActive) {
            agents.backgroundActive = false
            agents.release()
        }
        super.onDestroy()
    }
}
