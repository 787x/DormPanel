package com.dormpanel.app.agent

import com.dormpanel.agent.core.*

data class AgentTaskRef(val host: String, val task: String)
internal data class AgentFilter(val host: String? = null, val provider: String? = null, val project: String? = null) {
    fun matches(task: AgentTask) = (host == null || host == task.hostId) &&
        (provider == null || provider == task.provider) && (project == null || project == task.projectId)
}

internal fun AgentConnection.title() = when (this) {
    AgentConnection.UNCONFIGURED -> "未配对"
    AgentConnection.CONNECTING -> "正在连接"
    AgentConnection.SYNCHRONIZING -> "正在同步"
    AgentConnection.ONLINE -> "已同步"
    AgentConnection.RECONNECTING -> "正在重连"
    AgentConnection.OFFLINE -> "离线"
    AgentConnection.AUTH_FAILED -> "授权失效"
    AgentConnection.TLS_FAILED -> "证书或主机身份校验失败"
    AgentConnection.CACHE_FAILED -> "缓存读写失败"
    AgentConnection.INCOMPATIBLE -> "协议不兼容"
}

internal fun agentState(state: String) = when (state) {
    "IDLE" -> "空闲"
    "THINKING" -> "思考中"
    "WAITING_USER" -> "等待用户处理"
    "WORKING" -> "执行中"
    "WAITING_PERMISSION" -> "等待权限确认"
    "WAITING_INPUT" -> "等待输入"
    "COMPLETED" -> "本轮执行结束"
    "FAILED" -> "执行异常"
    "CANCELLED" -> "已取消"
    else -> "状态待确认"
}

internal fun alertTitle(kind: String) = when (kind) {
    "PERMISSION" -> "等待权限确认"
    "INPUT" -> "等待用户输入"
    "OFFLINE" -> "主机连接持续异常"
    else -> agentState(kind)
}

internal data class AgentTaskUi(
    val task: AgentTask, val host: AgentHostState?, val hostName: String, val hasCandidate: Boolean = false,
) {
    val ref = AgentTaskRef(task.hostId, task.id)
    val active = host?.current == true && task.observation == AgentObservation.ACTIVE && task.observedRecently()
    val waiting = active && (task.requests.isNotEmpty() || task.wait != null)
    val status = when {
        waiting -> task.requests.map { alertTitle(it.kind) }.distinct().joinToString(" · ").ifEmpty { agentState(task.state) }
        task.observation == AgentObservation.TERMINAL && host?.snapshot?.recentResultsTimeConfirmed == false ->
            "缓存 · ${agentState(task.state)}"
        task.observation == AgentObservation.TERMINAL -> agentState(task.state)
        active -> agentState(task.state)
        task.observation == AgentObservation.HISTORICAL -> "历史 · ${agentState(task.state)}"
        else -> "最后已知 · ${agentState(task.state)}（缺少近期观测）"
    }
    val elapsedSeconds = (task.endedAt?.minus(task.startedAt) ?: if (active)
        task.observedAt?.minus(task.startedAt)?.plus(task.observationAgeMillis() ?: 0) else null)
        ?.coerceAtLeast(0)?.div(1000)
    val name = if (task.managed) "托管执行" else task.title ?: "任务（未公开名称）"
    val project = task.projectLabel ?: if (task.projectId == null) "项目未知" else "项目（未公开名称）"
    val priority = when {
        waiting -> 0
        task.state == "FAILED" && hasCandidate -> 1
        hasCandidate -> 2
        active -> 3
        task.observation in setOf(AgentObservation.ACTIVE, AgentObservation.STALE) -> 4
        else -> 5
    }
}

internal fun agentTasks(hosts: Map<String, AgentHostState>, settings: AgentSettings, filter: AgentFilter = AgentFilter()) =
    hosts.values.flatMap { host ->
        val pending = host.notificationCandidates().mapTo(hashSetOf()) { it.taskId }
        host.snapshot?.tasks?.values.orEmpty().filter(filter::matches)
            .map { AgentTaskUi(it, host, settings.hostName(host), it.id in pending) }
    }.sortedWith(compareBy<AgentTaskUi> { it.priority }.thenBy { it.task.startedAt }
        .thenBy { it.ref.host }.thenBy { it.ref.task })
