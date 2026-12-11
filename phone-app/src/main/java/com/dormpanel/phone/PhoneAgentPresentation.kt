package com.dormpanel.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RemoteViews
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import com.dormpanel.agent.core.AgentHostState
import com.dormpanel.agent.core.AgentObservation
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal class PhoneAgentPresentation(private val context: Context, private val agents: PhoneAgents) {
    private val prefs = context.getSharedPreferences("phone_agent_presentation", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collect: Job? = null
    private var widgets = emptyMap<String, AgentHostState>()
    private var cached = true
    var enabled: Boolean
        get() = prefs.getBoolean("notifications", false)
        set(value) { prefs.edit().putBoolean("notifications", value).apply() }
    var quiet: Boolean
        get() = prefs.getBoolean("quiet", false)
        set(value) { prefs.edit().putBoolean("quiet", value).apply() }
    var cancelled: Boolean
        get() = prefs.getBoolean("cancelled", false)
        set(value) { prefs.edit().putBoolean("cancelled", value).apply() }

    fun mutedHost(id: String) = prefs.getBoolean("mute_host:$id", false)
    fun mutedProvider(id: String) = prefs.getBoolean("mute_provider:$id", false)
    fun muteHost(id: String, muted: Boolean) { prefs.edit().putBoolean("mute_host:$id", muted).apply() }
    fun muteProvider(id: String, muted: Boolean) { prefs.edit().putBoolean("mute_provider:$id", muted).apply() }

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class Decision(val key: String, val submitted: Boolean, val time: Long)
    private var decisions = runCatching {
        val rows = JSONArray(prefs.getString("dispatch_v2", "[]"))
        List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            Decision(row.getString("key"), row.getBoolean("submitted"), row.optLong("time"))
        }
    }.getOrDefault(emptyList())

    fun start() {
        if (collect?.isActive == true) return
        val previous = collect
        collect = scope.launch {
            previous?.join()
            launch {
                agents.repository.hosts.collect { hosts ->
                    widgets.values.forEach { old ->
                        val current = hosts[old.endpointId]
                        if (current == null || old.notificationPrincipal != null &&
                            current.notificationPrincipal != old.notificationPrincipal ||
                            current.connection == com.dormpanel.agent.core.AgentConnection.AUTH_FAILED) {
                            cancelNotifications(old.endpointId)
                        }
                    }
                    hosts.values.filter { it.connection == com.dormpanel.agent.core.AgentConnection.AUTH_FAILED }
                        .forEach { cancelNotifications(it.endpointId) }
                    removeInvalidRequests(hosts)
                    updateWidgets(hosts, false)
                    wake.trySend(Unit)
                }
            }
            launch { agents.repository.updates.collect { wake.trySend(Unit) } }
            do {
                var retry = false
                val candidates = agents.repository.hosts.value.values.flatMap { host ->
                    host.notificationCandidates().map { host to it }
                }
                val liveKeys = candidates.mapTo(hashSetOf()) { (host, alert) -> key(host, alert.id) }
                for ((host, alert) in candidates) {
                    try {
                        val current = agents.repository.hosts.value[host.endpointId] ?: continue
                        if (current.hostId != host.hostId || current.notificationPrincipal == null ||
                            current.notificationPrincipal != host.notificationPrincipal ||
                            alert !in current.notificationCandidates()) continue
                        val key = key(current, alert.id)
                        if (decisions.none { it.key == key }) {
                            val submitted = submit(current, alert)
                            val now = System.currentTimeMillis()
                            val inactive = decisions.filter { it.key !in liveKeys && now - it.time <= 32 * 60_000 }
                            decisions = (inactive.takeLast(2048) + decisions.filter { it.key in liveKeys } +
                                Decision(key, submitted, now))
                        }
                        saveDecisions()
                        agents.repository.consumeNotification(current.endpointId, alert.id, current.notificationPrincipal)
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        android.util.Log.w("PhoneAgent", "AI notification disposition failed", error)
                        retry = true
                    }
                }
                withTimeoutOrNull(if (retry) 2_000 else 30_000) { wake.receive() }
            } while (isActive)
        }
    }

    private fun key(state: AgentHostState, id: String): String =
        "${state.hostId}|${state.notificationPrincipal}|$id"

    private fun submit(state: AgentHostState, alert: com.dormpanel.agent.core.AgentAlert): Boolean {
        val title = when (alert.kind) {
            "PERMISSION" -> "AI 等待权限确认"
            "INPUT" -> "AI 等待用户输入"
            "COMPLETED" -> "AI 执行已结束"
            "FAILED" -> "AI 执行异常"
            "CANCELLED" -> "AI 任务已取消".takeIf { cancelled }
            else -> null
        } ?: return false
        if (!enabled || quiet || !manager.areNotificationsEnabled() || mutedHost(state.hostId) ||
            alert.provider?.let(::mutedProvider) == true || manager.currentInterruptionFilter !in
            setOf(NotificationManager.INTERRUPTION_FILTER_ALL, NotificationManager.INTERRUPTION_FILTER_UNKNOWN)) return false
        val channel = if (alert.requestId == null) "agent_results" else "agent_requests"
        manager.createNotificationChannel(NotificationChannel(channel,
            if (alert.requestId == null) "AI 执行结果" else "AI 待处理请求", NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        manager.notify(state.endpointId + "|" + alert.id, 0,
            NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_timetable)
                .setContentTitle(title)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open(context, state.endpointId, alert.taskId))
                .setOnlyAlertOnce(true).setAutoCancel(true).build())
        return true
    }

    private suspend fun saveDecisions() {
        val rows = JSONArray(decisions.map { JSONObject().put("key", it.key).put("submitted", it.submitted).put("time", it.time) })
        withContext(Dispatchers.IO) {
            check(prefs.edit().putString("dispatch_v2", rows.toString()).commit()) {
                "AI notification decision was not persisted"
            }
        }
    }

    fun stop() {
        collect?.cancel()
    }

    private fun removeInvalidRequests(hosts: Map<String, AgentHostState>) {
        manager.activeNotifications.forEach { posted ->
            val tag = posted.tag ?: return@forEach
            val endpoint = tag.substringBefore('|')
            val id = tag.substringAfter('|', "")
            val snapshot = hosts[endpoint]?.takeIf { it.current }?.snapshot ?: return@forEach
            val alert = snapshot.alerts[id]
            val request = alert?.requestKey
            if (posted.notification.channelId == "agent_requests" && (request == null ||
                id in snapshot.sharedHandled ||
                snapshot.tasks[request.taskId]?.requests?.none { it.id == request.requestId && it.kind == request.kind } != false)) {
                manager.cancel(tag, posted.id)
            }
        }
    }

    private fun cancelNotifications(endpoint: String) {
        manager.activeNotifications.filter { it.tag == endpoint || it.tag?.startsWith("$endpoint|") == true }.forEach { manager.cancel(it.tag, it.id) }
    }

    fun remove(endpoint: String) {
        cancelNotifications(endpoint)
        updateWidgets(widgets - endpoint, cached)
    }

    fun updateWidgets(hosts: Map<String, AgentHostState>, cached: Boolean) {
        widgets = hosts
        this.cached = cached
        val widgets = AppWidgetManager.getInstance(context)
        widgets.getAppWidgetIds(ComponentName(context, AgentStatusWidget::class.java)).forEach { renderWidget(it, false) }
        widgets.getAppWidgetIds(ComponentName(context, AgentTasksWidget::class.java)).forEach { renderWidget(it, true) }
    }

    fun renderWidget(id: Int, detailed: Boolean) {
        val filter = context.getSharedPreferences("agent_widget_filters", Context.MODE_PRIVATE)
        val endpoint = filter.getString("$id.host", "").orEmpty()
        val provider = filter.getString("$id.provider", "").orEmpty()
        val project = filter.getString("$id.project", "").orEmpty()
        val matching = widgets.values.filter { endpoint.isEmpty() || it.endpointId == endpoint }
        val connected = matching.filter { it.current && !cached }
        val tasks = connected.flatMap { host -> host.snapshot?.tasks?.values.orEmpty().map { host.endpointId to it } }
            .filter { (_, task) -> task.observation == AgentObservation.ACTIVE &&
                (provider.isEmpty() || task.provider == provider) && (project.isEmpty() || task.projectId == project) }
        val waiting = tasks.count { (_, task) -> task.requests.isNotEmpty() || task.wait != null }
        val freshness = matching.mapNotNull { it.lastSynchronizedAt }.maxOrNull()
        val status = when {
            connected.isEmpty() && freshness != null -> "已缓存 · " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(freshness))
            connected.isEmpty() -> "等待连接"
            connected.size < matching.size -> "${connected.size}/${matching.size} 台在线 · 部分覆盖"
            else -> freshness?.let {
                "更新于 " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))
            } ?: "${connected.size} 台主机在线"
        }
        val summary = if (connected.isEmpty()) status else "活动 ${tasks.size} · 待处理 $waiting\n$status"
        val manager = AppWidgetManager.getInstance(context)
        val availableHeight = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
        manager.updateAppWidget(id,
            RemoteViews(context.packageName, R.layout.widget_agent).apply {
                setTextViewText(R.id.agent_widget_title, if (detailed) "AI 近期任务" else "AI 状态")
                setTextViewText(R.id.agent_widget_body, summary)
                removeAllViews(R.id.agent_widget_tasks)
                if (detailed) tasks.sortedByDescending { it.second.updatedAt }
                    .take(((availableHeight - 62) / 24).coerceIn(1, 5)).forEach { (address, task) ->
                        addView(R.id.agent_widget_tasks, RemoteViews(context.packageName, R.layout.widget_agent_item).apply {
                            setTextViewText(R.id.agent_widget_item, "${task.provider} · ${task.hostId.take(12)} · " +
                                if (task.wait != null || task.requests.isNotEmpty()) "待处理" else "活动")
                            setOnClickPendingIntent(R.id.agent_widget_item, open(context, address, task.id))
                        })
                    }
                setOnClickPendingIntent(R.id.agent_widget, open(context, endpoint.ifBlank { null }))
            })
    }

    private companion object {
        fun open(context: Context, endpoint: String? = null, task: String? = null): PendingIntent {
            val intent = Intent(context, PhoneAgentActivity::class.java)
                .putExtra("endpoint", endpoint).putExtra("observation", task)
                .setData(Uri.Builder().scheme("dormpanel-agent").authority("phone")
                    .appendPath(endpoint.orEmpty()).appendPath(task.orEmpty()).build())
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}

open class AgentStatusWidget : AppWidgetProvider() {
    protected open val detailed = false

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val presentation = (context.applicationContext as PhoneApplication).agents.presentation
        ids.forEach { presentation.renderWidget(it, detailed) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        val prefs = context.getSharedPreferences("agent_widget_filters", Context.MODE_PRIVATE).edit()
        for (id in ids) for (field in listOf("host", "provider", "project")) prefs.remove("$id.$field")
        prefs.apply()
    }
}

class AgentTasksWidget : AgentStatusWidget() {
    override val detailed = true
}

class AgentWidgetConfiguration : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val key = AppWidgetManager.EXTRA_APPWIDGET_ID
        val id = intent.getIntExtra(key, AppWidgetManager.INVALID_APPWIDGET_ID)
        val manager = AppWidgetManager.getInstance(this)
        val provider = manager.getAppWidgetInfo(id)?.provider
        val detailed = provider == ComponentName(this, AgentTasksWidget::class.java)
        if (!detailed && provider != ComponentName(this, AgentStatusWidget::class.java)) {
            finish()
            return
        }
        val agents = (application as PhoneApplication).agents
        val endpoints = agents.endpoints.read()
        val prefs = getSharedPreferences("agent_widget_filters", Context.MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20)) }
        box.addView(scheduleLabel("AI 小组件筛选", 24f))
        var endpoint = prefs.getString("$id.host", "").orEmpty()
        val choose = scheduleButton(endpoint.ifBlank { "全部主机" }) { }
        choose.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle("选择主机")
                .setItems((listOf("全部主机") + endpoints.map { it.hostId }).toTypedArray()) { _, index ->
                    val host = endpoints.getOrNull(index - 1)
                    endpoint = host?.endpointId.orEmpty()
                    choose.text = host?.hostId ?: "全部主机"
                }.show()
        }
        box.addView(choose)
        fun filter(field: String, hint: String) = EditText(this).apply {
            this.hint = hint
            setText(prefs.getString("$id.$field", ""))
            setSingleLine()
            box.addView(this)
        }
        val engine = filter("provider", "Provider ID（可选）")
        val project = filter("project", "项目 ID（可选）")
        box.addView(scheduleButton("保存小组件") {
            prefs.edit().putString("$id.host", endpoint)
                .putString("$id.provider", engine.text.toString().trim().take(128))
                .putString("$id.project", project.text.toString().trim().take(128)).apply()
            agents.presentation.renderWidget(id, detailed)
            setResult(RESULT_OK, Intent().putExtra(key, id))
            finish()
        })
        setContentView(box)
    }
}
