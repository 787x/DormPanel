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

    fun post(item: AgentDelivery): Boolean = runCatching {
        if (!canPost()) return@runCatching false
        manager.createNotificationChannel(NotificationChannel(channel, "AI 智能体任务", NotificationManager.IMPORTANCE_LOW)
            .apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return@runCatching false
        val action = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = AgentNoticeTarget(item.endpoint, item.host, item.task, item.id).uri()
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
        if (!canPost()) return@runCatching false
        manager.notify(item.key, 1, notice)
        canPost()
    }.getOrDefault(false)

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

internal data class AgentNoticeTarget(val endpoint: String, val host: String, val task: AgentTaskRef?, val id: String) {
    fun uri(): android.net.Uri = android.net.Uri.Builder().scheme("dormpanel-agent")
        .authority(if (task == null) "host" else "task")
        .appendPath(endpoint).appendPath(host).apply { task?.let { appendPath(it.task) } }.appendPath(id).build()

    companion object {
        fun parse(uri: android.net.Uri): AgentNoticeTarget? = runCatching {
            if (uri.scheme != "dormpanel-agent") return null
            val parts = uri.pathSegments.map(com.dormpanel.agent.core.AgentHistory::identity)
            when {
                uri.authority == "host" && parts.size == 3 -> AgentNoticeTarget(parts[0], parts[1], null, parts[2])
                uri.authority == "task" && parts.size == 4 ->
                    AgentNoticeTarget(parts[0], parts[1], AgentTaskRef(parts[1], parts[2]), parts[3])
                else -> null
            }
        }.getOrNull()
    }
}

internal fun AgentSnapshot.activeRequest(alertId: String?): Boolean {
    val key = alerts[alertId]?.requestKey ?: return false
    return tasks[key.taskId]?.requests?.any { it.key(key.taskId) == key } == true
}
