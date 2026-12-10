package com.dormpanel.app.agent

import android.view.Gravity
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import com.dormpanel.app.appearance.PanelPalette
import org.json.JSONObject

internal fun LinearLayout.agentFact(label: String, value: String, palette: PanelPalette, tone: AgentTone? = null) {
    addView(context.agentText(label, 13f, palette.secondary, true))
    agentGap(3)
    addView(context.agentText(value, 19f, tone?.color(palette) ?: palette.text, true))
}

internal fun LinearLayout.agentFacts(palette: PanelPalette, vararg facts: Pair<String, String>) {
    addView(context.agentRow().apply {
        facts.forEachIndexed { index, (label, value) ->
            if (index != 0) agentGap(10)
            addView(context.agentColumn().apply {
                setPadding(context.agentDp(12), context.agentDp(9), context.agentDp(12), context.agentDp(9))
                background = context.agentSurface(mixAgentColor(palette.surface, palette.text, 0.065f))
                agentFact(label, value, palette)
            }, LayoutParams(0, -2, 1f))
        }
    })
}

internal fun LinearLayout.agentSection(title: String, palette: PanelPalette, body: LinearLayout.() -> Unit) {
    addView(context.agentText(title, 18f, palette.text, true))
    agentGap(7)
    body()
}

internal fun LinearLayout.agentDetailHeader(title: String, subtitle: String, palette: PanelPalette) {
    addView(context.agentText(title, 29f, palette.text, true, 3))
    if (subtitle.isNotBlank()) {
        agentGap(4)
        addView(context.agentText(subtitle, 15f, palette.secondary))
    }
}

internal fun LinearLayout.agentTaskDetails(row: AgentTaskUi, palette: PanelPalette) {
    val task = row.task
    val raw = task.details()
    val activity = raw.optJSONArray("activity")
    val tone = row.tone
    val info = "${providerLabel(task.provider)}  ·  ${row.project}  ·  ${row.hostName}"
    agentDetailHeader(row.name, info, palette)
    agentGap(11)
    addView(context.agentRow().apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(context.agentText(row.status, 15f, palette.text, true, 2).apply { agentBadge(palette, tone) })
        val age = task.observationAgeMillis()?.let { "观测于 ${it / 1000} 秒前" }
        if (age != null) {
            agentGap(10)
            addView(context.agentText(age, 14f, palette.secondary))
        }
    })
    agentGap(13)
    val action = task.actionLabel ?: if (row.active) "动作未公开" else "无可用动作"
    agentFacts(palette, "最近动作" to action,
        "本轮耗时" to (row.elapsedSeconds?.let { "$it 秒" } ?: "未知"),
        "业务验证" to (if (task.verification == "UNKNOWN") "未知" else task.verification))
    if (task.managed && !raw.isNull("waitingMs")) {
        val duration = raw.getLong("waitingMs") / 1000
        val coverage = if (raw.optBoolean("waitingPartial")) "（部分）" else ""
        addView(context.agentText("已计等待 $duration 秒$coverage", 15f, palette.secondary))
    }
    if (task.requests.isNotEmpty() || task.requestsOverflow || row.waiting) {
        agentGap(12)
        addView(context.agentColumn().apply {
            setPadding(context.agentDp(12), context.agentDp(9), context.agentDp(12), context.agentDp(9))
            val ink = AgentTone.ATTENTION.color(palette)
            background = context.agentSurface(mixAgentColor(palette.surface, ink, 0.10f), border = mixAgentColor(palette.surface, ink, 0.50f))
            addView(context.agentText(if (row.waiting) "等待处理" else "最后已知请求", 18f, ink, true))
            task.requests.forEach {
                addView(context.agentText("${alertTitle(it.kind)}  ·  ${it.id}${if (it.ambiguous) "（关联待确认）" else ""}", 15f, palette.text))
            }
            if (task.requestsOverflow) addView(context.agentText("等待请求覆盖不完整", 15f, ink))
            addView(context.agentText("请在原 Agent 中处理。", 14f, palette.secondary))
        })
    }
    agentGap(16)
    addView(context.agentRow().apply {
        addView(context.agentColumn().apply {
            val plan = task.plan
            val count = plan.orEmpty().count { it.status == "completed" }
            agentSection(if (plan.isNullOrEmpty()) "计划" else "计划 · $count / ${plan.size} 步", palette) {
                if (plan.isNullOrEmpty()) addView(context.agentText("无可用计划", 15f, palette.secondary))
                plan.orEmpty().forEach { step ->
                    addView(context.agentText(step.title ?: "步骤 ${step.id}", 16f, palette.text, true))
                    val color = when (step.status) {
                        "completed" -> AgentTone.COMPLETE.color(palette)
                        "in_progress" -> palette.accent
                        "failed" -> AgentTone.ERROR.color(palette)
                        else -> palette.secondary
                    }
                    addView(context.agentText(planState(step.status), 13f, color))
                    agentGap(6)
                }
            }
        }, LayoutParams(0, -2, 0.44f))
        agentGap(20)
        addView(context.agentColumn().apply {
            agentSection("最近活动", palette) {
                if (activity == null || activity.length() == 0) addView(context.agentText("暂无活动记录", 15f, palette.secondary))
                else for (i in activity.length() - 1 downTo maxOf(0, activity.length() - 12)) {
                    val event = activity.optJSONObject(i) ?: continue
                    val failed = event.optBoolean("error")
                    val label = agentActivityTitle(event)
                    val tool = event.optString("tool").takeIf(String::isNotBlank)
                    addView(context.agentText(listOfNotNull(label, tool).joinToString(" · "), 16f,
                        if (failed) AgentTone.ERROR.color(palette) else palette.text, true))
                    addView(context.agentText(agentDate(event.optLong("time")), 13f, palette.secondary))
                    agentGap(6)
                }
            }
        }, LayoutParams(0, -2, 0.56f))
    })

    if (task.files.isNotEmpty()) {
        agentGap(11)
        agentSection("文件访问", palette) {
            task.files.forEach {
                val access = when (it.access) {
                    "READ" -> "读取"
                    "INTENDED_WRITE" -> "拟写入"
                    "REPORTED_WRITE" -> "已报告写入"
                    else -> it.access
                }
                addView(context.agentText("$access  ·  ${it.label ?: "文件 ${it.id.take(8)}（未公开名称）"}", 16f, palette.text))
            }
        }
    }
    agentGap(14)
    agentSection("结果与用量", palette) {
        addView(context.agentText(task.resultSummary ?: "未提供结果摘要", 17f, palette.text))
        agentGap(6)
        addView(context.agentText("Token ${task.tokens ?: "未知"}${if (task.tokensPartial) "（部分）" else ""}  ·  工具调用 ${raw.opt("toolCalls")?.takeUnless { it == JSONObject.NULL } ?: "未知"}", 15f, palette.secondary))
    }
    agentGap(14)
    agentSection("执行与来源", palette) {
        agentFacts(palette, "开始" to agentDate(task.startedAt), "最近观察" to agentDate(task.observedAt), "结束" to agentDate(task.endedAt))
        agentGap(7)
        addView(context.agentText("阶段 ${task.phase ?: "未知"}  ·  观测 ${task.observation.name}  ·  证据 ${task.confidence}  ·  来源 ${task.origin}\nSession ${task.sessionId}\nTurn ${task.turnId}\n项目 ID ${task.projectId ?: "未知"}", 14f, palette.secondary))
    }
}

internal fun agentActivityTitle(event: JSONObject) = when (event.optString("type")) {
    "tool.started" -> "工具开始"
    "tool.completed" -> if (event.optBoolean("error")) "工具调用失败" else "工具调用结束"
    "approval.requested" -> "观测到权限请求"
    "approval.resolved" -> "权限请求已在来源中结束"
    else -> "活动"
}
