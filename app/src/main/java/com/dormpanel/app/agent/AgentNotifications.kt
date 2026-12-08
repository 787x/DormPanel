package com.dormpanel.app.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.dormpanel.agent.core.AgentConnection
import com.dormpanel.agent.core.AgentHostState
import com.dormpanel.agent.core.AgentSnapshot
import com.dormpanel.app.MainActivity

internal class AgentNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val channel = "agent_monitor"

    fun canPost() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE

    fun post(item: AgentDelivery) {
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(channel, "AI 智能体任务", NotificationManager.IMPORTANCE_LOW)
            .apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val action = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = android.net.Uri.Builder().scheme("dormpanel-agent").authority("task")
                .appendPath(item.endpoint).appendPath(item.host).appendPath(item.task?.task.orEmpty()).appendPath(item.id).build()
        }
        val target = PendingIntent.getActivity(context, 0, action, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(context, channel).setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(alertTitle(item.kind)).setContentText("DormPanel AI 智能体中心")
            .setContentIntent(target).setAutoCancel(true).setOnlyAlertOnce(true)
            .setTimeoutAfter(if (item.kind in setOf("PERMISSION", "INPUT")) 30 * 60_000L else 5 * 60_000L)
            .setExtras(Bundle().apply {
                putString("agentEndpoint", item.endpoint)
                putString("agentHost", item.host)
                putString("agentAlert", item.id)
                putString("agentKind", item.kind)
            }).setVisibility(Notification.VISIBILITY_PRIVATE).build()
        manager.notify(item.key, 1, notice)
    }

    fun reconcile(bindings: Map<String, String>, hosts: Map<String, AgentHostState>, allowed: Boolean) {
        runCatching {
            for (active in manager.activeNotifications) {
                if (active.notification.channelId != channel) continue
                val extras = active.notification.extras
                val endpoint = extras.getString("agentEndpoint")
                val host = endpoint?.let(hosts::get)
                val kind = extras.getString("agentKind")
                val valid = allowed && endpoint != null && bindings[endpoint] == extras.getString("agentHost") &&
                    host?.connection != AgentConnection.AUTH_FAILED && when (kind) {
                        "OFFLINE" -> host != null && !host.current
                        "PERMISSION", "INPUT" ->
                            host?.current != true || host.snapshot?.activeRequest(extras.getString("agentAlert")) == true
                        else -> true
                    }
                if (!valid) manager.cancel(active.tag, active.id)
            }
        }
    }
}

internal fun AgentSnapshot.activeRequest(alertId: String?): Boolean {
    val key = alerts[alertId]?.requestKey ?: return false
    return tasks[key.taskId]?.requests?.any { it.key(key.taskId) == key } == true
}
