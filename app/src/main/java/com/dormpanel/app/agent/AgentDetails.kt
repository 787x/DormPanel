package com.dormpanel.app.agent

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

internal val agentExecutionStates = listOf(null, "IDLE", "THINKING", "WORKING", "WAITING_USER", "COMPLETED", "FAILED", "CANCELLED", "UNKNOWN")

private val dateFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
internal fun agentDate(time: Long?) = time?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(dateFormat) } ?: "未知"

internal fun gitText(info: JSONObject) = buildString {
    appendLine("当前工作区 · ${agentDate(info.optLong("checkedAt"))}")
    appendLine("仓库 ${info.getString("repositoryId")} · 工作区 ${info.getString("worktreeId")}")
    appendLine("分支 ${info.optString("branch").takeUnless { info.isNull("branch") } ?: "未公开或分离 HEAD"}")
    appendLine("HEAD ${info.optString("head").takeUnless { info.isNull("head") } ?: "未知"}")
    appendLine("修改 ${info.getInt("changed")} · 暂存 ${info.getInt("staged")} · 未跟踪 ${info.getInt("untracked")} · 冲突 ${info.getInt("conflicted")}")
    if (info.optBoolean("diffAvailable")) appendLine("跟踪文件变更统计 +${info.getLong("insertions")} / -${info.getLong("deletions")} 行")
    else appendLine("跟踪文件变更统计不可用")
    val gaps = info.optJSONArray("coverageGaps")
    val missing = (0 until (gaps?.length() ?: 0)).mapNotNull { gaps?.optString(it) }
    appendLine("覆盖：仅受限工作区扫描，未检查子模块变化及全局忽略规则。")
    if ("LOCAL_EXCLUDE_UNAVAILABLE" in missing) appendLine("仓库本地排除规则不可安全读取，未跟踪数量可能偏高。")
    append("测试或构建证据未知。工作区信息为本次查询的快照。")
}
