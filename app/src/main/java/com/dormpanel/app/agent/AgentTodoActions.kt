package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.view.WindowManager
import android.widget.LinearLayout
import com.dormpanel.agent.core.AgentControlMessage
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.productivity.*
import com.dormpanel.app.schedule.*
import org.json.JSONObject
import java.util.UUID

data class AgentTodoLink(val dataset: String?, val owner: String, val task: String, val occurrence: Int?)

internal class AgentTodoActions(context: Context, private val local: ProductivitySource, private val shared: AndroidProductivity) {
    private val links = context.getSharedPreferences("agent-todo-links-v1", Context.MODE_PRIVATE)
    private fun key(host: String, task: String) = "$host/$task"
    private fun encode(link: AgentTodoLink) = JSONObject().put("dataset", link.dataset).put("owner", link.owner)
        .put("task", link.task).put("occurrence", link.occurrence).toString()

    @Synchronized
    fun link(host: String, task: String, link: AgentTodoLink?) {
        val key = key(host, task)
        check(links.contains(key) || links.all.size < 1024)
        check(links.edit().putString(key, link?.let(::encode) ?: "").commit())
    }

    @Synchronized
    fun restoreLink(host: String, task: String, link: AgentTodoLink) {
        val key = key(host, task)
        if (links.contains(key)) return
        link(host, task, link)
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

    fun render(context: Context, body: LinearLayout, palette: PanelPalette, host: String, task: String,
        messages: List<AgentControlMessage>) {
        val link = decode(links.getString(key(host, task), null))
        fun button(text: String, action: () -> Unit) = body.addView(context.agentButton(text, action).apply { agentButtonStyle(palette) })
        if (link != null) {
            button("查看关联 Todo${link.occurrence?.let { " · 期次 $it" }.orEmpty()}") { review(context, link) }
            button("解除 Todo 关联") {
                message(context, "解除 Todo 关联", "此操作只移除本机关联。", "解除") {
                    link(host, task, null)
                }
            }
        } else button("关联已有 Todo") {
            choose(context) { selected -> link(host, task, selected); message(context, "Todo 关联", "已保存本机关联。") }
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
