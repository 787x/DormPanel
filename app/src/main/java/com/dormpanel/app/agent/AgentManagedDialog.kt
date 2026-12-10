package com.dormpanel.app.agent

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.widget.doAfterTextChanged
import com.dormpanel.agent.core.*
import com.dormpanel.app.appearance.PanelPalette
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class ManagedTarget(val endpoint: String, val id: String, val observation: Boolean = false, val request: String? = null)
internal data class ManagedDraft(var title: String = "", var prompt: String = "")

internal fun Context.openManagedAgent(scope: CoroutineScope, controller: AgentController, palette: PanelPalette,
    draft: ManagedDraft, target: ManagedTarget? = null, todo: AgentTodoLink? = null): AlertDialog =
    AgentManagedDialog(this, scope, controller, palette, draft, target, todo).show()

private class AgentManagedDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val controller: AgentController,
    private val palette: PanelPalette,
    private val draft: ManagedDraft,
    target: ManagedTarget?,
    private val todo: AgentTodoLink?,
) {
    private val source = controller.source
    private val body = context.agentColumn().apply { setPadding(20, 8, 20, 12) }
    private val root = ScrollView(context).apply { addView(body) }
    private val jobs = mutableListOf<Job>()
    private lateinit var dialog: AlertDialog
    private var endpoint = target?.endpoint
    private var selected = target?.id
    private var observation = target?.observation == true
    private var requestedDetail = target?.request
    private var viewingRequest: String? = null
    private var editing = false
    private var snapshot: AgentControlSnapshot? = null
    private var child: AlertDialog? = null
    private var busy = false
    private val receipts = linkedMapOf<String, AgentControlReceipt>()
    private var unchecked = emptySet<String>()
    private val compositions = mutableMapOf<String, String>()
    private var binding: Triple<String, String?, Long?>? = null

    fun show(): AlertDialog {
        dialog = AlertDialog.Builder(context).setTitle("托管任务").setView(root).setNegativeButton("关闭", null).show()
        secure(dialog)
        dialog.setOnDismissListener {
            child?.dismiss()
            jobs.forEach(Job::cancel)
            body.removeAllViews()
            snapshot = null
        }
        jobs += scope.launch {
            controller.ui.map { ui ->
                val hosts = ui.hosts.values.associateBy { it.endpointId }
                ui.settings.enabled to hosts.mapValues { (_, host) ->
                    Triple(host.connection, host.snapshot?.epoch, host.snapshot?.controlRevision)
                }
            }.distinctUntilChanged().collectLatest { (enabled, _) ->
                if (!enabled && !controller.settings.value.enabled) {
                    dialog.dismiss()
                    return@collectLatest
                }
                delay(180)
                if (!busy) load()
            }
        }
        chooseHost(initial = true)
        return dialog
    }

    private fun secure(item: AlertDialog) {
        item.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        item.window?.decorView?.setBackgroundColor(palette.surface)
    }

    private fun launch(block: suspend () -> Unit) {
        jobs.removeAll { it.isCompleted }
        jobs += scope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (dialog.isShowing) notice("操作未确认", "请核对授权、主机连接或命令回执。")
            }
        }
    }

    private fun chooseHost(initial: Boolean = false) {
        if (endpoint != null && initial) {
            label("正在核对主机授权…")
            return
        }
        val ui = controller.currentUi()
        val hosts = ui.hosts.values.filter { it.current }
        reset("选择主机")
        if (hosts.isEmpty()) label("等待主机认证与同步")
        hosts.forEach { host ->
            button(ui.settings.hostName(host)) {
                endpoint = host.endpointId
                binding = null
                selected = null
                observation = false
                receipts.clear()
                unchecked = emptySet()
                launch { load() }
            }
        }
    }

    private suspend fun load() {
        val id = endpoint ?: return chooseHost()
        val ui = controller.currentUi()
        val host = ui.hosts[id]
        val identity = Triple(id, host?.snapshot?.epoch, ui.bindings[id])
        if (host?.current != true || binding?.let { it.first == id && it.third != identity.third } == true) {
            child?.dismiss()
            editing = false
            snapshot = null
            reset("主机连接已失效")
            label("等待认证同步后重新查询。")
            button("选择主机") { endpoint = null; chooseHost() }
            return
        }
        if (binding?.second != identity.second) {
            child?.dismiss()
            editing = false
        }
        binding = identity
        val current = try {
            source.control(id)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            child?.dismiss()
            editing = false
            snapshot = null
            reset(ui.settings.hostName(host))
            label("此主机的托管控制暂不可用。")
            button("选择主机") { endpoint = null; chooseHost() }
            return
        }
        if (endpoint != id || !dialog.isShowing) return
        if (snapshot?.projects != current.projects && snapshot != null) {
            child?.dismiss()
            editing = false
        }
        snapshot = current
        if (editing) return
        val taskId = selected
        if (taskId == null) {
            queue(current, ui.settings.hostName(host))
        } else {
            val detail = try {
                if (observation) source.managedObservation(id, taskId) else source.controlTask(id, taskId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                child?.dismiss()
                reset("无法读取托管详情")
                label("请核对任务归属与当前授权。")
                button("返回队列") { selected = null; observation = false; launch { load() } }
                return
            }
            if (endpoint == id && selected == taskId) {
                selected = detail.task.id
                observation = false
                renderTask(detail, current, ui.settings.hostName(host))
                if (viewingRequest != null && detail.requests.none { it.id == viewingRequest }) child?.dismiss()
                requestedDetail?.let { id ->
                    requestedDetail = null
                    detail.requests.firstOrNull { it.id == id }?.let { request(detail.task, it) }
                }
            }
        }
    }

    private fun queue(state: AgentControlSnapshot, name: String) {
        reset(name)
        label("调度${if (state.paused) "暂停" else "启用"} · 主机并发上限 ${state.parallel}")
        button("选择主机") { endpoint = null; chooseHost() }
        button("核对命令回执") { launch { receiptList() } }
        if (state.projects.isEmpty()) label("此设备暂无托管项目权限，可在主机端授权。")
        state.providers.forEach { (key, value) -> label("${providerLabel(key)} ${value.version} · ${value.mode}") }
        state.projects.forEach { project ->
            label("项目 ${project.id} · ${project.scopes.joinToString("、")}")
            project.providers.forEach { provider ->
                project.workspaces.forEach { workspace ->
                    if ("task_control" in project.scopes) button("新建任务 · $workspace · ${providerLabel(provider)}") {
                        form(state, project, workspace, provider)
                    }
                }
            }
            project.workspaces.forEach { workspace -> button("工作区 · $workspace") { workspace(project, workspace) } }
            if ("git_write" in project.scopes && project.worktree) button("创建独立 Worktree · ${project.id}") {
                edit("创建 Git Worktree", "本地分支或完整提交 ID", project.base) { base ->
                    submit(AgentControlCommand.WorktreeCreate(project.id, base))
                }
            }
        }
        button("查看控制审计") {
            launch { notice("控制审计", source.controlAudit(requireNotNull(endpoint)).getJSONArray("items").toString(2)) }
        }
        state.tasks.forEach { task ->
            button("${task.title ?: providerLabel(task.provider)} · ${status(task.state)} · ${task.id.take(8)} · ${task.workspace}") {
                selected = task.id
                launch { load() }
            }
        }
    }

    private fun renderTask(detail: AgentControlDetail, state: AgentControlSnapshot, host: String) {
        val task = detail.task
        val project = state.projects.firstOrNull { it.id == task.project }
        val provider = state.providers[task.provider]
        reset(detail.task.title ?: "${providerLabel(task.provider)} · 托管任务")
        label("$host · ${task.project} / ${task.workspace} · ${task.id.take(8)}")
        label("${status(task.state)} · 优先级 ${task.priority}${task.tokens?.let { " · $it tokens" }.orEmpty()}")
        task.reason?.let { label(it) }
        if (task.dependencies.isNotEmpty()) {
            label("前序${if (task.dependencyMode == "verified") "验收" else "执行成功"} · ${task.dependencies.joinToString("、") { it.take(8) }}")
        }
        label(if (task.verified) "业务结果已由用户验收" else "业务结果待验收")
        button("返回队列") { selected = null; launch { load() } }
        button("核对命令回执") { launch { receiptList() } }
        if (task.state in setOf("queued", "resource", "dependency")) {
            action(task, "取消排队", AgentControlCommand.TaskAction.CANCEL)
            button("调整优先级") {
                edit("调整尚未执行的任务", "优先级 −5 至 5", task.priority.toString()) {
                    it.toIntOrNull()?.let { value -> submit(AgentControlCommand.Priority(task.id, value)) }
                }
            }
        }
        if (task.state in setOf("running", "waiting")) {
            if (provider?.interrupt == true) action(task, "中断当前执行", AgentControlCommand.TaskAction.INTERRUPT)
            if (provider?.steer == true) button("补充当前轮指令") { edit("补充当前轮指令", "补充指令", "") { text ->
                submit(AgentControlCommand.Steer(task.id, text))
            } }
        }
        if (task.state in setOf("succeeded", "failed", "cancelled") && project != null && provider != null) {
            button("继续会话") { form(state, project, task.workspace, task.provider, task.session) }
            if (task.state != "succeeded") action(task, "用原任务内容创建新尝试", AgentControlCommand.TaskAction.RETRY)
            if (task.state == "succeeded" && !task.verified) action(task, "确认业务验收", AgentControlCommand.TaskAction.VERIFY)
        }
        if (project != null && task.workspace in project.workspaces) button("读取当前工作区") { workspace(project, task.workspace) }
        if (detail.historicalGit.isNotEmpty()) button("查看执行前后 Git 记录") {
            val facts = listOf("before" to "执行前", "after" to "执行后").mapNotNull { (edge, title) ->
                detail.historicalGit[edge]?.let { "$title\n$it" }
            }
            notice("工作区历史观察", facts.joinToString("\n\n"))
        }
        detail.requests.forEach { request ->
            label("${if (request.kind == "permission") "权限审批" else "用户输入"} · ${agentDate(request.expires)} 截止")
            button(if (request.kind == "permission") "核对具体操作" else "打开问题") { request(task, request) }
        }
        detail.messages.forEach { label("${if (it.role == "user") "用户" else "Agent"}\n${it.text}") }
        renderTodo(task, detail.messages)
    }

    private fun action(task: AgentManagedTask, title: String, action: AgentControlCommand.TaskAction) =
        button(title) { confirm(title, "任务 ${task.id.take(8)} · ${task.workspace}") {
            submit(AgentControlCommand.Task(task.id, action))
        } }

    private fun form(state: AgentControlSnapshot, project: AgentControlProject, workspace: String, provider: String,
        session: String? = null) {
        editing = true
        val fields = context.agentColumn()
        val mode = state.providers[provider]?.mode.orEmpty()
        val name = controller.currentUi().hosts[endpoint]?.let { controller.currentUi().settings.hostName(it) }
        fields.addView(context.agentText("$name · ${project.id} / $workspace · ${providerLabel(provider)} · $mode", 16f, palette.text))
        val title = input("任务标题", draft.title, 160)
        val prompt = input("任务指令", draft.prompt, 12_000, true)
        title.doAfterTextChanged { draft.title = it.toString() }
        prompt.doAfterTextChanged { draft.prompt = it.toString() }
        val priority = input("优先级 −5 至 5", "0", 2)
        listOf(title, prompt, priority).forEach(fields::addView)
        val capability = state.providers[provider]
        val models = capability?.models.orEmpty()
        val hostModel = capability?.defaultModel?.let { "主机默认（$it）" } ?: "主机默认"
        val model = choice(fields, "模型", listOf(hostModel) + models.map { it.id })
        val effort = choice(fields, "推理等级", listOf("主机默认"))
        model.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val values = listOf("主机默认") + models.getOrNull(position - 1)?.efforts.orEmpty()
                effort.adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values)
            }
        }
        val start = choice(fields, "执行方式", listOf("加入队列", "资源空闲时直接执行"))
        val dependencyMode = choice(fields, "依赖满足条件", listOf("前序执行成功", "前序已人工验收"))
        var linkedTodo = todo
        controller.todoActions?.let { actions ->
            val linkButton = android.widget.Button(context).apply {
                text = if (linkedTodo == null) "关联已有 Todo" else "已选 Todo · ${linkedTodo?.task?.take(8)}"
                agentButtonStyle(palette)
            }
            linkButton.setOnClickListener {
                actions.choose(context) {
                    linkedTodo = it
                    linkButton.text = "已选 Todo · ${it.task.take(8)}"
                }
            }
            fields.addView(linkButton)
        }
        val dependencies = state.tasks.filter { it.workspace == workspace && it.id != selected }.take(16).associateWith {
            CheckBox(context).apply {
                text = "依赖 ${it.id.take(8)} · ${providerLabel(it.provider)} · ${status(it.state)}"
                setTextColor(palette.text)
                fields.addView(this)
            }
        }
        val modal = showChild(if (session == null) "提交托管任务" else "继续托管会话",
            ScrollView(context).apply { addView(fields) }, "确认提交")
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val rank = priority.text.toString().toIntOrNull()
            val modelOption = models.getOrNull(model.selectedItemPosition - 1)
            val effortOption = effort.selectedItem?.toString()?.takeIf { effort.selectedItemPosition > 0 }
            val depends = dependencies.filterValues { it.isChecked }.keys.map { it.id }
            if (title.text.isBlank() || prompt.text.isBlank() || rank == null || rank !in -5..5 || depends.size > 8 ||
                effortOption != null && effortOption !in modelOption?.efforts.orEmpty()) {
                priority.error = "请核对标题、指令、优先级、模型选项与依赖"
                return@setOnClickListener
            }
            submit(AgentControlCommand.Create(workspace, provider, title.text.toString(), prompt.text.toString(),
                rank, session, depends, modelOption?.id, effortOption,
                if (dependencyMode.selectedItemPosition == 0) "success" else "verified",
                if (start.selectedItemPosition == 0) "queue" else "immediate"), modal) { result ->
                draft.title = ""
                draft.prompt = ""
                selected = result.target
                linkedTodo?.let { link -> result.target?.let { controller.todoActions?.link(state.hostId, it, link) } }
            }
        }
    }

    private fun request(task: AgentManagedTask, item: AgentControlRequest) {
        val fields = context.agentColumn()
        fields.addView(context.agentText("${providerLabel(task.provider)} · ${task.workspace} · ${task.id.take(8)}", 16f, palette.text))
        if (item.kind == "permission") {
            fields.addView(context.agentText(item.description, 17f, palette.text))
            val modal = showChild("本次权限请求", ScrollView(context).apply { addView(fields) },
                if (item.canApprove) "批准本次" else null, "稍后处理", "拒绝本次")
            viewingRequest = item.id
            modal.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                submit(AgentControlCommand.Decide(task.id, item, true), modal)
            }
            modal.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                submit(AgentControlCommand.Decide(task.id, item, false), modal)
            }
        } else {
            val answers = item.questions.associateWith { question ->
                fields.addView(context.agentText(question.text, 18f, palette.text))
                val checks = question.options.associateWith { option ->
                    CheckBox(context).apply { text = option; setTextColor(palette.text); fields.addView(this) }
                }
                val custom = if (question.custom) input("自定义回答", "", 1024).also(fields::addView) else null
                checks to custom
            }
            val modal = showChild("回答当前问题", ScrollView(context).apply { addView(fields) }, "提交回答", "稍后处理", "取消回答")
            viewingRequest = item.id
            modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val values = answers.entries.associate { (question, controls) ->
                    val (checks, custom) = controls
                    question.id to (checks.filterValues { it.isChecked }.keys.toList() +
                        listOfNotNull(custom?.text?.toString()?.takeIf { it.isNotBlank() }))
                }
                if (item.questions.any { values.getValue(it.id).size !in 1..(if (it.multiple) 8 else 1) }) {
                    modal.setTitle("请核对每一题的选项数量")
                } else submit(AgentControlCommand.Answer(task.id, item, values), modal)
            }
            modal.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                submit(AgentControlCommand.Answer(task.id, item, null), modal)
            }
        }
    }

    private fun workspace(project: AgentControlProject, workspace: String) {
        reset("当前工作区 · $workspace")
        button("返回") { launch { load() } }
        launch {
            val value = source.controlWorkspace(requireNotNull(endpoint), workspace, false)
            label(value.toString(2))
        }
        if (project.diff && "session_content" in project.scopes) button("读取当前 Diff") {
            launch { notice("当前工作区 Diff", source.controlWorkspace(requireNotNull(endpoint), workspace, true).getString("diff")) }
        }
        if (workspace != project.id && "git_write" in project.scopes) button("移除空闲 Worktree") {
            confirm("移除 Worktree", workspace) { submit(AgentControlCommand.WorktreeRemove(workspace)) }
        }
    }

    private fun submit(command: AgentControlCommand, modal: AlertDialog? = null, success: (AgentControlReceipt) -> Unit = {}) {
        if (busy) return
        val host = endpoint ?: return
        val key = command.payload().toString()
        val operation = compositions.getOrPut(key) { UUID.randomUUID().toString() }
        busy = true
        modal?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        modal?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
        launch {
            try {
                val receipt = source.sendControl(host, operation, command)
                receipts[operation] = receipt
                compositions.remove(key)
                success(receipt)
                modal?.dismiss()
                if (command is AgentControlCommand.Create) root.smoothScrollTo(0, 0)
                load()
                notice("命令回执", "${status(receipt.state)} · ${receipt.operationId}\n${receipt.reason.orEmpty()}")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                unchecked += operation
                if (modal == null) notice("命令待核对", operation)
                else modal.setTitle("命令待核对 · ${operation.take(8)}")
            } finally {
                busy = false
                modal?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                modal?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
            }
        }
    }

    private suspend fun receiptList() {
        val id = requireNotNull(endpoint)
        val recent = source.controlReceipts(id).associateBy { it.operationId }
        val operations = (source.pendingControl(id) + unchecked + receipts.keys + recent.keys).take(64)
        val items = operations.map { operation ->
            val result = recent[operation] ?: try { source.controlReceipt(id, operation) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
            if (result == null) "待核对 · $operation" else "${status(result.state)} · ${result.action} · $operation"
        }
        notice("命令回执", items.joinToString("\n").ifEmpty { "暂无待核对的操作。" })
    }

    private fun renderTodo(task: AgentManagedTask, messages: List<AgentControlMessage>) {
        val host = snapshot?.hostId ?: return
        controller.todoActions?.render(context, body, palette, host, task.id, messages)
    }

    private fun input(hint: String, value: String, max: Int, multi: Boolean = false) = EditText(context).apply {
        setTextColor(palette.text)
        setHintTextColor(palette.secondary)
        textSize = 18f
        this.hint = hint
        filters = arrayOf(InputFilter.LengthFilter(max))
        setSingleLine(!multi)
        if (multi) minLines = 4
        setText(value)
        isSaveEnabled = false
    }

    private fun choice(fields: LinearLayout, title: String, values: List<String>) = android.widget.Spinner(context).apply {
        fields.addView(context.agentText(title, 16f, palette.text))
        adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values)
        fields.addView(this)
    }

    private fun edit(title: String, hint: String, initial: String, result: (String) -> Unit) {
        val field = input(hint, initial, 12_000, true)
        showChild(title, field, "确认").apply {
            getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { result(field.text.toString()); dismiss() }
        }
    }

    private fun confirm(title: String, message: String, result: () -> Unit) {
        val modal = showChild(title, context.agentText(message, 18f, palette.text), "确认")
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { modal.dismiss(); result() }
    }

    private fun notice(title: String, text: String) {
        val value = context.agentText(text, 17f, palette.text)
        showChild(title, ScrollView(context).apply { addView(value) }, null, "关闭")
    }

    private fun showChild(title: String, view: android.view.View, positive: String?, negative: String = "取消",
        neutral: String? = null): AlertDialog {
        child?.dismiss()
        return AlertDialog.Builder(context).setTitle(title).setView(view).setNegativeButton(negative, null).apply {
            if (positive != null) setPositiveButton(positive, null)
            if (neutral != null) setNeutralButton(neutral, null)
        }.show().also { modal ->
            secure(modal)
            listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { action ->
                modal.getButton(action)?.apply { textSize = 17f; minHeight = context.agentDp(48) }
            }
            child = modal
            modal.setOnDismissListener { if (child === modal) { child = null; editing = false; viewingRequest = null } }
        }
    }

    private fun reset(title: String) { body.removeAllViews(); label(title, 22f) }
    private fun label(text: String, size: Float = 17f) { body.addView(context.agentText(text, size, palette.text)) }
    private fun button(text: String, action: () -> Unit) {
        body.addView(context.agentButton(text, action).apply { agentButtonStyle(palette); minHeight = context.agentDp(48) })
    }

    private fun status(value: String): String = when (value) {
        "queued" -> "排队中"
        "resource" -> "等待运行资源"
        "dependency" -> "等待前序任务成功"
        "running" -> "执行中"
        "starting" -> "启动中"
        "waiting" -> "等待用户"
        "interrupting" -> "已请求中断"
        "succeeded" -> "执行成功"
        "failed" -> "失败"
        "cancelled" -> "已取消"
        "unknown" -> "结果未知"
        "received" -> "主机已持久化接收"
        "accepted" -> "Provider 已接收"
        "observed" -> "已核实生效"
        "dispatching" -> "派送待核对"
        "expired" -> "已过期"
        else -> value
    }
}
