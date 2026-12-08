package com.dormpanel.app.agent

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

internal val agentExecutionStates = listOf(null, "IDLE", "THINKING", "WORKING", "WAITING_USER", "COMPLETED", "FAILED", "CANCELLED", "UNKNOWN")

private val dateFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
internal fun agentDate(time: Long?) = time?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(dateFormat) } ?: "未知"

internal fun taskText(row: AgentTaskUi): String = with(row.task) {
    val data = details()
    buildString {
        appendLine("${row.status} · ${row.hostName} · $provider")
        appendLine("${row.project} · ${projectId ?: "标识未知"}")
        appendLine("Session $sessionId\nTurn $turnId")
        appendLine("开始 ${agentDate(startedAt)} · 观察 ${agentDate(observedAt)} · 结束 ${agentDate(endedAt)}")
        val age = observationAgeMillis()?.let { " · ${it / 1000} 秒前" }.orEmpty()
        appendLine("观测 ${observation.name}$age · 证据 $confidence · 来源 $origin")
        appendLine("阶段 ${phase ?: "未知"} · ${actionLabel ?: "动作未公开"}")
        row.elapsedSeconds?.let { appendLine("本轮耗时 $it 秒") }
        appendLine("\n计划 ${plan?.let { "${it.count { step -> step.status == "completed" }}/${it.size} 步" } ?: "无可用计划"}")
        plan.orEmpty().forEach { appendLine("   ${it.title ?: "步骤 ${it.id}"} · ${it.status}") }
        if (requests.isNotEmpty()) {
            requests.forEach { appendLine("${alertTitle(it.kind)} · ${it.id}${if (it.ambiguous) "（关联待确认）" else ""}") }
            appendLine("请在原 Agent 中处理。")
        }
        if (requestsOverflow) appendLine("等待请求覆盖不完整")
        val activity = data.optJSONArray("activity")
        if (activity != null && activity.length() > 0) {
            appendLine("\n最近活动")
            for (i in activity.length() - 1 downTo maxOf(0, activity.length() - 12)) {
                val item = activity.optJSONObject(i) ?: continue
                val kind = when (item.optString("type")) {
                    "tool.started" -> "工具开始"
                    "tool.completed" -> if (item.optBoolean("error")) "工具调用失败" else "工具调用结束"
                    "approval.requested" -> "观测到权限请求"
                    "approval.resolved" -> "权限请求已在来源中结束"
                    else -> "活动"
                }
                appendLine("${agentDate(item.optLong("time"))} · $kind ${item.optString("tool")}")
            }
        }
        if (files.isNotEmpty()) {
            appendLine("\n文件访问")
            files.take(40).forEach {
                val access = when (it.access) {
                    "READ" -> "读取"
                    "INTENDED_WRITE" -> "拟写入"
                    "REPORTED_WRITE" -> "已报告写入"
                    else -> it.access
                }
                appendLine("$access · ${it.label ?: "文件 ${it.id.take(8)}（未公开名称）"}")
            }
        }
        appendLine("\n${resultSummary ?: "未提供结果摘要"}")
        appendLine("Token ${tokens ?: "未知"}${if (tokensPartial) "（部分）" else ""} · 工具调用 ${data.opt("toolCalls")?.takeUnless { it == JSONObject.NULL } ?: "未知"}")
        appendLine("业务验证 ${if (verification == "UNKNOWN") "未知" else verification}")
    }
}

internal fun gitText(info: JSONObject) = buildString {
    appendLine("当前工作区 · ${agentDate(info.optLong("checkedAt"))}")
    appendLine("仓库 ${info.getString("repositoryId")} · 工作区 ${info.getString("worktreeId")}")
    appendLine("分支 ${info.optString("branch").takeUnless { info.isNull("branch") } ?: "未公开或分离 HEAD"}")
    appendLine("HEAD ${info.optString("head").takeUnless { info.isNull("head") } ?: "未知"}")
    appendLine("修改 ${info.getInt("changed")} · 暂存 ${info.getInt("staged")} · 未跟踪 ${info.getInt("untracked")} · 冲突 ${info.getInt("conflicted")}")
    if (info.optBoolean("diffAvailable")) appendLine("跟踪文件变更统计 +${info.getLong("insertions")} / -${info.getLong("deletions")} 行")
    else appendLine("跟踪文件变更统计不可用")
    append("测试或构建证据未知。工作区信息为本次查询的快照。")
}
