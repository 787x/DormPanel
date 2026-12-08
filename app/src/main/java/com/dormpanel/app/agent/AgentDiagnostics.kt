package com.dormpanel.app.agent

import com.dormpanel.agent.core.AgentConnection
import com.dormpanel.app.diagnostics.*

internal fun AgentController.diagnostics(): List<DiagnosticRow> = buildList {
    val config = settings.value
    val states = if (config.enabled) source.hosts.value else emptyMap()
    val errorStates = setOf(AgentConnection.AUTH_FAILED, AgentConnection.TLS_FAILED, AgentConnection.CACHE_FAILED, AgentConnection.INCOMPATIBLE)
    val offline = states.values.count { it.connection in setOf(AgentConnection.RECONNECTING, AgentConnection.OFFLINE) }
    val issues = states.values.count { it.connection in errorStates }
    val description = "配置 ${config.hosts.size} · 已同步 ${states.values.count { it.current }} · 离线或重连 $offline · 异常 $issues"
    val health = when {
        issue.value != null || issues > 0 -> Health.ERROR
        !config.ready -> Health.UNKNOWN
        !config.enabled || config.hosts.isEmpty() -> Health.UNCONFIGURED
        offline > 0 -> Health.NOTICE
        else -> Health.OK
    }
    add(DiagnosticRow("AI 智能体", health, "${if (config.enabled) "已启用" else "已关闭"} · $description" +
        issue.value?.let { "\n$it" }.orEmpty(), module = DiagnosticModule.AGENT))
    if (!config.enabled) return@buildList
    config.hosts.forEachIndexed { i, entry ->
        val host = states[entry.endpoint.endpointId]
        val snapshot = host?.snapshot
        val status = host?.connection ?: AgentConnection.UNCONFIGURED
        val providers = snapshot?.providers?.values.orEmpty().groupingBy { it.state }.eachCount()
        val capabilityCounts = snapshot?.providers?.values.orEmpty().flatMap { it.capabilities }.groupingBy { it }.eachCount()
        val stale = host != null && agentTasks(mapOf(host.endpointId to host), config).any { it.priority == 4 }
        val gaps = snapshot?.alertCoverageGaps ?: 0
        val pressure = snapshot?.alertCapacityPressure == true
        val overflow = snapshot?.notificationsOverflow == true
        val severity = when {
            !entry.enabled -> Health.UNCONFIGURED
            status in errorStates -> Health.ERROR
            status == AgentConnection.UNCONFIGURED -> Health.UNCONFIGURED
            status == AgentConnection.OFFLINE || stale || gaps > 0 || pressure || overflow -> Health.NOTICE
            status == AgentConnection.ONLINE -> Health.OK
            else -> Health.UNKNOWN
        }
        val recovery = when (status) {
            AgentConnection.AUTH_FAILED -> "请本机重新配对并核对 Bridge 授权。"
            AgentConnection.TLS_FAILED -> "请核对 HTTPS 地址、SAN 及证书指纹。"
            AgentConnection.CACHE_FAILED -> "请检查本机剩余存储并重连。"
            AgentConnection.INCOMPATIBLE -> "请核对 Bridge 与应用协议版本。"
            AgentConnection.OFFLINE, AgentConnection.RECONNECTING -> "请检查网络、Bridge 进程及监听地址。"
            else -> ""
        }
        val text = buildString {
            appendLine(if (entry.enabled) status.title() else "已停用")
            appendLine("近期观测缺失 ${if (stale) "有" else "无"} · Provider ${providers.entries.joinToString().ifBlank { "未知" }}")
            if (capabilityCounts.isNotEmpty()) appendLine("采集能力 ${capabilityCounts.entries.joinToString()}")
            appendLine("请求覆盖缺口 $gaps · 当前提醒容量压力 ${if (pressure) "有" else "无"} · 候选溢出 ${if (overflow) "有" else "无"}")
            append("累计本地候选丢弃 ${snapshot?.notificationDiscards ?: 0}")
            if (recovery.isNotEmpty()) append("\n$recovery")
        }
        add(DiagnosticRow("AI 主机 ${i + 1}", severity, text, host?.lastSynchronizedAt ?: 0, DiagnosticModule.AGENT))
    }
}
