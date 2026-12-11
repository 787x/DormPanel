package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.view.WindowManager
import android.widget.LinearLayout
import com.dormpanel.agent.core.AgentControlMessage
import com.dormpanel.agent.core.AndroidAgentOperations
import com.dormpanel.agent.core.AgentTodoRecovery
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.productivity.*
import com.dormpanel.app.schedule.*
import org.json.JSONObject
import java.util.UUID

data class AgentTodoLink(val dataset: String?, val owner: String, val task: String, val occurrence: Int?)

internal class AgentTodoActions(context: Context, private val local: ProductivitySource, private val shared: AndroidProductivity,
    private val operations: AndroidAgentOperations, private val capacity: Int = 1024) {
    private val links = context.getSharedPreferences("agent-todo-links-v1", Context.MODE_PRIVATE)
    private val failedWrites = mutableSetOf<String>()
    private fun key(host: String, task: String) = "$host/$task"
    private fun encode(link: AgentTodoLink) = JSONObject().put("dataset", link.dataset).put("owner", link.owner)
        .put("task", link.task).put("occurrence", link.occurrence).toString()

    fun link(host: String, task: String, link: AgentTodoLink?) = synchronized(operations) {
        val key = key(host, task)
        val current = links.all
        if (!current.containsKey(key) && current.size >= capacity) compact(current)
        check(links.contains(key) || links.all.size < capacity) { "Todo 关联容量已满，请核对待恢复操作或解除无需保留的关联。" }
        if (!links.edit().putString(key, link?.let(::encode) ?: "").commit()) {
            failedWrites += key
            error("Todo 关联写入未确认")
        }
        failedWrites -= key
        if (link == null) compact(links.all)
        Unit
    }

    fun restoreLink(host: String, task: String, link: AgentTodoLink) = synchronized(operations) {
        val key = key(host, task)
        if (key in failedWrites) {
            if (decode(links.getString(key, null)) != link) return@synchronized AgentTodoRecovery.STORAGE_FAILED
            return@synchronized if (runCatching { link(host, task, link) }.isSuccess) AgentTodoRecovery.SAVED
            else AgentTodoRecovery.STORAGE_FAILED
        }
        when (val old = links.getString(key, null)) {
            null -> if (runCatching { link(host, task, link) }.isSuccess)
                AgentTodoRecovery.SAVED else AgentTodoRecovery.STORAGE_FAILED
            "" -> AgentTodoRecovery.UNLINKED
            else -> when (decode(old)) {
                null -> AgentTodoRecovery.STORAGE_FAILED
                link -> AgentTodoRecovery.ALREADY_LINKED
                else -> AgentTodoRecovery.CONFLICT
            }
        }
    }

    private fun compact(rows: Map<String, *>) {
        val protected = mutableMapOf<String, com.dormpanel.agent.core.AgentTodoProtection>()
        val removable = rows.filter { (key, value) ->
            if (value != "" || '/' !in key || key in failedWrites) false else {
                val retention = protected.getOrPut(key.substringBefore('/')) {
                    runCatching { operations.todoProtection(key.substringBefore('/')) }
                        .getOrElse { com.dormpanel.agent.core.AgentTodoProtection(true, emptySet()) }
                }
                !retention.unresolvedTarget && key.substringAfter('/') !in retention.targets
            }
        }
        if (removable.isNotEmpty()) {
            val edit = links.edit()
            removable.keys.forEach(edit::remove)
            check(edit.commit())
        }
    }

    fun validate(link: AgentTodoLink, callback: (String?) -> Unit) {
        if (link.dataset == null) {
            if (!local.ready) {
                callback("请等待本机 Todo 数据就绪后再核对。")
                return
            }
            val item = local.state(link.owner).todos.find { it.id == link.task }
            val occurrence = item?.plan?.occurrence?.takeIf { item.plan.repeat != TodoRepeat.NONE }
            callback(if (item != null && !item.plan.ended && occurrence == link.occurrence) null else "原本机 Todo 或期次已失效。")
        } else shared.load(link.dataset) { loaded ->
            val view = loaded.getOrNull()
            val item = view?.content?.tasks?.find { it.id == link.task && it.listId == link.owner }
            val plan = item?.let { view.content.plan(it.id) }
            val occurrence = plan?.occurrence?.takeIf { plan.repeat != TodoRepeat.NONE }
            callback(if (plan != null && !plan.ended && occurrence == link.occurrence) null else "无法核对原数据集、Todo 或期次。")
        }
    }

    private fun decode(row: String?): AgentTodoLink? = row?.let { value ->
        runCatching {
            val item = JSONObject(value)
            AgentTodoLink(item.optString("dataset").ifEmpty { null }, item.getString("owner"), item.getString("task"),
                item.optInt("occurrence", -1).takeIf { it >= 0 })
        }.getOrNull()
    }

    fun tasks(link: AgentTodoLink): List<Pair<String, String>> = links.all.entries.mapNotNull { (key, value) ->
        if (decode(value as? String) == link) key.substringBefore('/') to key.substringAfter('/') else null
    }

    fun maintenance(context: Context, offset: Int = 0, done: (Boolean) -> Unit) {
        val rows = links.all.entries.mapNotNull { (key, value) ->
            decode(value as? String)?.let { key to it }
        }.sortedBy { it.first }
        val start = offset.coerceAtMost(((rows.size - 1).coerceAtLeast(0) / 12) * 12)
        val page = rows.drop(start).take(12)
        val labels = page.map { (key, link) ->
            "${key.substringBefore('/').take(8)} / ${key.substringAfter('/').take(8)} · ${link.task}" +
                (link.occurrence?.let { " · 期次 $it" } ?: "")
        }
        val choices = labels + listOfNotNull("上一页".takeIf { start > 0 }, "下一页".takeIf { start + 12 < rows.size })
        if (choices.isEmpty()) {
            message(context, "本机 Todo 关联", "暂无保留的任务关联。")
            return
        }
        secure(AlertDialog.Builder(context).setTitle("解除历史或失效的关联")
            .setNegativeButton("关闭", null).setItems(choices.toTypedArray()) { _, index ->
                val row = page.getOrNull(index)
                if (row == null) {
                    maintenance(context, if (choices[index] == "上一页") start - 12 else start + 12, done)
                } else message(context, "解除本机关联", "AI 任务和 Todo 本身会保留。", "解除") {
                    val key = row.first
                    val changed = runCatching {
                        synchronized(operations) {
                            check(decode(links.getString(key, null)) == row.second) { "关联已经变化" }
                            link(key.substringBefore('/'), key.substringAfter('/'), null)
                        }
                    }.isSuccess
                    done(changed)
                }
            }.show())
    }

    fun render(context: Context, body: LinearLayout, palette: PanelPalette, host: String, task: String,
        messages: List<AgentControlMessage>) {
        val link = decode(links.getString(key(host, task), null))
        fun button(text: String, action: () -> Unit) = body.addView(context.agentButton(text, action).apply { agentButtonStyle(palette) })
        if (link != null) {
            button("查看关联 Todo${link.occurrence?.let { " · 期次 $it" }.orEmpty()}") { review(context, link) }
            button("解除 Todo 关联") {
                message(context, "解除 Todo 关联", "此操作只移除本机关联。", "解除") {
                    if (runCatching { link(host, task, null) }.isFailure) {
                        message(context, "本机 Todo 关联", "写入结果待核对，请检查本机存储。")
                    }
                }
            }
        } else button("关联已有 Todo") {
            choose(context) { selected ->
                val result = runCatching { link(host, task, selected) }
                message(context, "Todo 关联", if (result.isSuccess) "已保存本机关联。"
                    else "关联未保存，请核对本机存储及关联容量。")
            }
        }
        val result = messages.lastOrNull { it.role == "assistant" }?.text?.takeIf { it.isNotBlank() }
        if (result != null) button("保存回复为 Todo 或备忘") { saveResult(context, host, task, result) }
    }

    fun choose(context: Context, onSelect: (AgentTodoLink) -> Unit) {
        val items = local.todoOwnerIds().flatMap { owner ->
            local.state(owner).todos.map { it.text to AgentTodoLink(null, owner, it.id,
                it.plan.occurrence.takeIf { _ -> it.plan.repeat != TodoRepeat.NONE }) }
        }.take(64)
        shared.load(null) { loaded ->
            val view = loaded.getOrNull()
            val dataset = view?.version?.datasetId
            val remote = if (view == null || dataset == null) emptyList() else view.content.tasks.take(64).map { value ->
                val plan = view.content.plan(value.id)
                value.text to AgentTodoLink(dataset, value.listId, value.id,
                    plan.occurrence.takeIf { plan.repeat != TodoRepeat.NONE })
            }
            val all = items + remote
            if (all.isEmpty()) message(context, "关联 Todo", "当前没有可读取的 Todo。")
            else secure(AlertDialog.Builder(context).setTitle("选择已有 Todo")
                .setItems(all.map { it.first.take(100) }.toTypedArray()) { _, index -> onSelect(all[index].second) }
                .setNegativeButton("取消", null).show())
        }
    }

    private fun review(context: Context, link: AgentTodoLink) {
        if (link.dataset == null) {
            val item = local.state(link.owner).todos.find { it.id == link.task }
            val occurrence = item?.plan?.occurrence?.takeIf { item.plan.repeat != TodoRepeat.NONE }
            if (item == null || occurrence != link.occurrence || item.plan.ended) {
                message(context, "关联 Todo", "此任务或关联期次已失效。")
            } else message(context, "关联 Todo", item.text, if (item.completed) null else "确认完成") {
                if (!local.changeTodo(link.owner, item, "toggle") {
                    message(context, "Todo", if (it == LocalSaveResult.Saved) "已保存完成状态。" else "完成状态待核对。")
                }) message(context, "Todo", "本机待办暂不可写，请重新核对当前期次。")
            }
        } else shared.load(link.dataset) { loaded ->
            val view = loaded.getOrNull()
            val item = view?.content?.tasks?.find { it.id == link.task && it.listId == link.owner }
            val plan = item?.let { view.content.plan(it.id) }
            val occurrence = plan?.occurrence?.takeIf { plan.repeat != TodoRepeat.NONE }
            if (item == null || plan == null || occurrence != link.occurrence || plan.ended) {
                message(context, "关联 Todo", "数据集、任务或关联期次已失效。")
            } else message(context, "关联 Todo", item.text, if (item.completed || view.writeBlock != null) null else "确认完成") {
                shared.save(requireNotNull(view.version), listOf(ProductivityEdit.SetTaskCompleted(item.id, true, occurrence)), {
                    message(context, "Todo", if (it.isSuccess) "已保存完成状态。" else "完成状态待核对。")
                })
            }
        }
    }

    private fun saveResult(context: Context, host: String, task: String, result: String) {
        val locals = if (result.encodeToByteArray().size <= SharedProductivity.MAX_TASK_BYTES) local.todoOwnerIds().take(32) else emptyList()
        shared.load(null) { loaded ->
            val current = loaded.getOrNull()
            val version = current?.version
            val sharedWritable = current != null && version != null && current.writeBlock == null
            val todoLists = current?.content?.lists.takeIf { sharedWritable && result.encodeToByteArray().size <= SharedProductivity.MAX_TASK_BYTES }.orEmpty()
            val choices = locals.map { "本机 Todo · ${it.take(8)}" } +
                (if (sharedWritable) listOf("新建共享备忘") else emptyList()) + todoLists.map { "共享 Todo · ${it.name}" }
            if (choices.isEmpty()) {
                message(context, "保存 AI 回复", "当前没有合适的可编辑 Todo 清单或共享备忘。")
                return@load
            }
            secure(AlertDialog.Builder(context).setTitle("选择保存位置")
                .setItems(choices.toTypedArray()) { _, index ->
                    val owner = locals.getOrNull(index)
                    if (owner != null) {
                        val id = UUID.nameUUIDFromBytes("agent-result|$host|$task|local|$owner".encodeToByteArray()).toString()
                        if (local.state(owner).todos.any { it.id == id }) {
                            message(context, "保存 AI 回复", "此回复已保存到该位置。")
                            return@setItems
                        }
                        message(context, choices[index], result.take(400), "确认保存") {
                            val request = local.prepareTodo(owner, result)
                            if (!local.saveTodo(request.copy(after = request.after.copy(id = id))) {
                                message(context, "保存 AI 回复", if (it == LocalSaveResult.Saved) "已保存。" else "暂未确认保存。")
                            }) message(context, "保存 AI 回复", "本机待办暂不可写。")
                        }
                        return@setItems
                    }
                    checkNotNull(version)
                    checkNotNull(current)
                    val list = todoLists.getOrNull(index - locals.size - 1)
                    val id = UUID.nameUUIDFromBytes("agent-result|$host|$task|${version.datasetId}|${list?.id.orEmpty()}".encodeToByteArray()).toString()
                    val exists = current.content.tasks.any { it.id == id } || current.content.memos.any { it.id == id }
                    if (exists) message(context, "保存 AI 回复", "此回复已保存到该位置。")
                    else {
                        val record = if (list == null) ProductivityRecord.Memo(id, "AI 回复 ${task.take(8)}", result)
                        else ProductivityRecord.Task(id, list.id, result, false,
                            (current.content.tasks.filter { it.listId == list.id }.maxOfOrNull { it.position } ?: -1) + 1)
                        message(context, choices[index], result.take(400), "确认保存") {
                            shared.save(version, listOf(ProductivityEdit.Create(record)), {
                                message(context, "保存 AI 回复", if (it.isSuccess) "已保存。" else "暂未确认保存，请重新读取。")
                            })
                        }
                    }
                }.setNegativeButton("取消", null).show())
        }
    }

    private fun message(context: Context, title: String, text: String, accept: String? = null,
        action: () -> Unit = {}) {
        secure(AlertDialog.Builder(context).setTitle(title).setMessage(text).setNegativeButton("关闭", null).apply {
            if (accept != null) setPositiveButton(accept) { _, _ -> action() }
        }.show())
    }

    private fun secure(dialog: AlertDialog) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
