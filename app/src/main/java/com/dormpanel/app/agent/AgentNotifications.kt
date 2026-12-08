package com.dormpanel.app.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.dormpanel.app.MainActivity

internal class AgentNotifications(private val context: Context) {
    fun post(item: AgentDelivery) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "agent_monitor"
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(channel, "AI 智能体任务", NotificationManager.IMPORTANCE_LOW)
            .apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        val key = "${item.host}|${item.id}"
        val action = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = android.net.Uri.Builder().scheme("dormpanel-agent").authority("task")
                .appendPath(item.host).appendPath(item.task?.task.orEmpty()).appendPath(item.id).build()
        }
        val target = PendingIntent.getActivity(context, 0, action, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(context, channel).setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(alertTitle(item.kind)).setContentText("DormPanel AI 智能体中心")
            .setContentIntent(target).setAutoCancel(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).build()
        manager.notify(key, 1, notice)
    }
}
