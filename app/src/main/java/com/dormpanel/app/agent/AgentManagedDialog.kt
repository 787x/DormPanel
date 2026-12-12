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
    private var page = AgentControlPage(emptyList(), 0, null)
    private var group = "queue"
    private var projectFilter: String? = null
    private var providerFilter: String? = null
    private var stateFilter: String? = null
    private val pages = mutableListOf<String?>(null)
    private var listUnavailable = false
    private var loadGeneration = 0L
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
        val generation = ++loadGeneration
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
            if (endpoint != id || generation != loadGeneration || !dialog.isShowing) return
            child?.dismiss()
            editing = false
            snapshot = null
            reset(ui.settings.hostName(host))
            label("此主机的托管控制暂不可用。")
            button("选择主机") { endpoint = null; chooseHost() }
            return
        }
        if (endpoint != id || !dialog.isShowing || generation != loadGeneration) return
        if (snapshot?.projects != current.projects && snapshot != null) {
            child?.dismiss()
            editing = false
        }
        snapshot = current
        if (editing) return
        val taskId = selected
        if (taskId == null) {
            val filters = mutableMapOf("group" to group)
            pages.last()?.let { filters["before"] = it }
            projectFilter?.let { filters["project"] = it }
            providerFilter?.let { filters["provider"] = it }
            stateFilter?.let { filters["state"] = it }
            val loaded = try { source.controlPage(id, filters) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
            if (endpoint != id || selected != null || !dialog.isShowing || generation != loadGeneration) return
            listUnavailable = loaded == null
            page = loaded ?: AgentControlPage(emptyList(), 0, null)
            queue(current, ui.settings.hostName(host))
        } else {
            val detail = try {
                if (observation) source.managedObservation(id, taskId) else source.controlTask(id, taskId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (endpoint != id || selected != taskId || generation != loadGeneration || !dialog.isShowing) return
                child?.dismiss()
                reset("无法读取托管详情")
                label("请核对任务归属与当前授权。")
                button("返回队列") { selected = null; observation = false; launch { load() } }
                return
            }
            if (endpoint == id && selected == taskId && generation == loadGeneration && dialog.isShowing) {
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
        label("主机管理员可用 control-queue 暂停或恢复调度")
        button("筛选列表 · ${when (group) { "queue" -> "队列"; "active" -> "执行中"; else -> "历史" }}") {
            val fields = context.agentColumn()
            val ranges = listOf("queue", "active", "history")
            val range = choice(fields, "范围", listOf("队列", "执行中", "历史"))
            val projects = state.projects.map { it.id }
            val project = choice(fields, "项目", listOf("全部项目") + projects)
            val providers = state.providers.keys.toList()
            val provider = choice(fields, "Provider", listOf("全部 Provider") + providers)
            val states = listOf(listOf("queued", "dependency", "resource"), listOf("starting", "running", "waiting", "interrupting"),
                listOf("succeeded", "failed", "cancelled", "unknown"))
            val statusChoice = choice(fields, "状态", listOf("全部状态"))
            fun showStates(index: Int, selected: String?) {
                statusChoice.adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                    listOf("全部状态") + states[index].map { status(it) })
                statusChoice.setSelection(states[index].indexOf(selected) + 1)
            }
            range.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, item: android.view.View?, position: Int, id: Long) {
                    showStates(position, stateFilter)
                }
            }
            range.setSelection(ranges.indexOf(group))
            showStates(range.selectedItemPosition, stateFilter)
            project.setSelection(projects.indexOf(projectFilter) + 1)
            provider.setSelection(providers.indexOf(providerFilter) + 1)
            val modal = showChild("筛选托管任务", fields, "应用")
            modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                group = ranges[range.selectedItemPosition]
                projectFilter = projects.getOrNull(project.selectedItemPosition - 1)
                providerFilter = providers.getOrNull(provider.selectedItemPosition - 1)
                stateFilter = states[range.selectedItemPosition].getOrNull(statusChoice.selectedItemPosition - 1)
                pages.clear()
                pages.add(null)
                modal.dismiss()
                launch { load() }
            }
        }
        button("选择主机") { endpoint = null; chooseHost() }
        button("核对命令回执") { launch { receiptList() } }
        controller.todoActions?.let { actions ->
            button("维护本机 Todo 关联") { actions.maintenance(context) { saved ->
                if (dialog.isShowing) notice("本机 Todo 关联", if (saved) "已解除关联。" else "关联未修改，请重新核对。")
            } }
        }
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
        label(if (listUnavailable) "暂时无法核对任务列表" else "本页 ${page.items.size} 项 · 共 ${page.total} 项")
        if (pages.size > 1) button("上一页") { pages.removeAt(pages.lastIndex); launch { load() } }
        page.next?.let { next -> button("下一页") { pages.add(next); launch { load() } } }
        page.items.forEach { task ->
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
        label("${status(task.state)} · 优先级 ${task.priority} · " +
            (task.tokens?.let { "$it tokens${if (task.tokensPartial) "（部分）" else ""}" } ?: "用量未知"))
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
                if (start.selectedItemPosition == 0) "queue" else "immediate"), modal,
                linkedTodo?.let { AgentTodoIntent(it.dataset, it.owner, it.task, it.occurrence) }) { result ->
                draft.title = ""
                draft.prompt = ""
                selected = result.target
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
                    CheckBox(context).apply {
                        text = question.descriptions[option]?.takeIf { it.isNotBlank() }?.let { "$option\n$it" } ?: option
                        setTextColor(palette.text)
                        fields.addView(this)
                    }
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

    private fun submit(command: AgentControlCommand, modal: AlertDialog? = null, todo: AgentTodoIntent? = null,
        success: (AgentControlReceipt) -> Unit = {}) {
        if (busy) return
        val host = endpoint ?: return
        busy = true
        modal?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        modal?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
        launch {
            try {
                val receipt = source.sendControl(host, "", command, todo)
                if (endpoint != host || !dialog.isShowing) return@launch
                if (receipt.state == "rejected") {
                    if (modal == null) notice("主机未接收", receipt.reason.orEmpty())
                    else modal.setTitle("主机未接收 · ${receipt.reason.orEmpty()}")
                    return@launch
                }
                receipts[receipt.operationId] = receipt
                if (receipt.state == "received" || command !is AgentControlCommand.Create) success(receipt)
                modal?.dismiss()
                if (command is AgentControlCommand.Create) root.smoothScrollTo(0, 0)
                load()
                notice("命令回执", "${status(receipt.state, receipt.reason)} · ${receipt.operationId}\n${receipt.reason.orEmpty()}" +
                    when {
                        receipt.associationPending -> "\n请保留原操作并核对本机日志或 Todo 关联。"
                        receipt.associationOutcome in setOf(AgentTodoRecovery.CONFLICT, AgentTodoRecovery.UNLINKED) ->
                            "\n旧 Todo 恢复意图已终结，保留现有本机关联决定。"
                        else -> ""
                    })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is AgentOperationCapacity) {
                    val message = if (error.critical) "关键控制日志已满。请打开回执，核对现有操作后继续。"
                        else "普通操作日志已满，关键控制仍有独立容量。请核对现有回执。"
                    if (modal == null) notice("本地日志容量", message) else modal.setTitle(message)
                    return@launch
                }
                val operation = (error as? AgentOperationPending)?.operationId
                if (operation != null) unchecked += operation
                if (modal == null) notice("命令待核对", operation ?: "请检查主机和本地操作日志。")
                else modal.setTitle(operation?.let { "命令待核对 · ${it.take(8)}" } ?: "无法提交，请检查本地状态")
            } finally {
                busy = false
                modal?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                modal?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
            }
        }
    }

    private fun LinearLayout.receiptButton(title: String, action: () -> Unit) {
        addView(context.agentButton(title, action).apply { agentButtonStyle(palette) })
    }

    private suspend fun receiptList(category: String = "active", offset: Int = 0, before: String? = null) {
        val id = requireNotNull(endpoint)
        val content = context.agentColumn()
        listOf("active" to "活动待核对", "archive" to "本地归档", "todo" to "Todo 待恢复", "remote" to "主机回执")
            .forEach { (key, label) -> if (key != category) content.receiptButton(label) { launch { receiptList(key) } } }
        if (category == "remote") {
            val page = source.controlReceiptPage(id, before)
            for (receipt in page.items) {
                val todo = if (receipt.associationOutcome in setOf(AgentTodoRecovery.CONFLICT, AgentTodoRecovery.UNLINKED))
                    " · 保留后续的 Todo 决定" else ""
                content.addView(context.agentText(
                    "${status(receipt.state, receipt.reason)} · ${receipt.action} · ${receipt.operationId}$todo", 17f, palette.text))
            }
            page.next?.let { next -> content.receiptButton("下一页") { launch { receiptList(category, before = next) } } }
            if (before != null) content.receiptButton("返回第一页") { launch { receiptList(category) } }
        } else {
            val rows = source.localControlOperations(id).filter {
                when (category) { "archive" -> it.archived; "todo" -> it.todo != null; else -> !it.archived }
            }
            val start = offset.coerceAtMost(((rows.size - 1).coerceAtLeast(0) / 12) * 12)
            content.addView(context.agentText("共 ${rows.size} 条", 17f, palette.text))
            rows.drop(start).take(12).forEach { entry ->
                val state = when {
                    entry.recoveryError -> " · 日志待修复"
                    entry.disposition.stopped -> " · 仅核对"
                    entry.disposition.retryNotAccepted -> " · 重试未接收"
                    else -> ""
                }
                content.receiptButton(entry.id + state + if (entry.todo != null) " · Todo" else "") {
                    launch { inspectReceipt(id, entry, category, start) }
                }
            }
            if (start > 0) content.receiptButton("上一页") { launch { receiptList(category, start - 12) } }
            if (start + 12 < rows.size) content.receiptButton("下一页") { launch { receiptList(category, start + 12) } }
        }
        if (endpoint != id || !dialog.isShowing) return
        showChild("命令回执", ScrollView(context).apply { addView(content) }, null, "关闭")
    }

    private suspend fun inspectReceipt(id: String, entry: AgentLocalOperation, category: String, offset: Int) {
        val result = try { source.controlReceipt(id, entry.id) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { null }
        if (endpoint != id || !dialog.isShowing) return
        val current = source.localControlOperations(id).find { it.id == entry.id }
        val content = context.agentColumn()
        val stateText = when {
            current?.recoveryError == true -> "本机原子日志无法恢复。原操作身份仍保留。"
            result == null && controller.currentUi().hosts[id]?.connection == AgentConnection.AUTH_FAILED -> "设备认证失效，回执无法读取。"
            result == null -> "连接或本机查询异常，结果待核对。"
            result.state == "notFound" && current?.disposition?.retryNotAccepted == true ->
                "重试时主机确认当时未接收。原命令仍在接收窗口内或尚未确认关闭。"
            else -> status(result.state, result.reason)
        }
        val timing = current?.takeUnless { it.disposition.windowClosed }?.windowRemainingMillis?.let {
            if (it > 0) "\n按主机同步时间估算，距窗口关闭约 ${(it + 59_999) / 60_000} 分钟。"
            else "\n已到预计关闭时间，等待主机确认。"
        }.orEmpty()
        val association = when (result?.associationOutcome) {
            AgentTodoRecovery.CONFLICT, AgentTodoRecovery.UNLINKED -> "\n保留现有关联决定，旧恢复意图已终结。"
            else -> ""
        }
        content.addView(context.agentText("${entry.id}\n$stateText$timing$association", 17f, palette.text))
        content.receiptButton("返回回执列表") { launch { receiptList(category, offset) } }
        if (current != null && !current.archived && !current.recoveryError && !current.disposition.stopped) {
            content.receiptButton("停止主动重试") {
                confirm("停止主动重试", "后续提交相同参数时只核对原命令。主机仍可能接收迟到请求。") {
                    launch { source.stopControlRetry(id, entry.id); inspectReceipt(id, entry, category, offset) }
                }
            }
        }
        val todo = current?.todo
        if (todo != null) {
            content.addView(context.agentText("原 Todo · ${todo.dataset ?: "本机"} / ${todo.owner} / ${todo.task}" +
                (todo.occurrence?.let { " · 期次 $it" } ?: ""), 17f, palette.text))
            if (current.disposition.windowClosed || current.target != null) {
                content.receiptButton("选择已有任务恢复关联") {
                    val link = AgentTodoLink(todo.dataset, todo.owner, todo.task, todo.occurrence)
                    controller.todoActions?.validate(link) { error ->
                        if (!dialog.isShowing || endpoint != id) return@validate
                        if (error == null) launch { chooseRecoveryTask(id, current, link) }
                        else notice("原 Todo 关联失效", error)
                    }
                }
            }
            content.receiptButton("放弃本地关联意图") {
                confirm("放弃 Todo 关联", "保留原命令核对记录，已有远端任务不会改变。") {
                    launch { source.recoverControlTodo(id, entry.id); receiptList(category, offset) }
                }
            }
        } else if (current?.archived == true && current.disposition.windowClosed && !current.recoveryError) {
            content.receiptButton("解除重试关联") {
                confirm("解除旧命令的重试关联", "先核对旧操作可能产生的效果。确认后保留记录，后续提交可以成为新操作。") {
                    launch { source.detachControlRetry(id, entry.id); receiptList(category, offset) }
                }
            }
        }
        showChild("核对操作", ScrollView(context).apply { addView(content) }, null, "关闭")
    }

    private suspend fun chooseRecoveryTask(id: String, entry: AgentLocalOperation, link: AgentTodoLink, before: String? = null) {
        val page = if (entry.target != null) AgentControlPage(listOf(source.controlTask(id, entry.target!!).task), 1, null)
        else source.controlPage(id, buildMap { put("limit", "12"); before?.let { put("before", it) } })
        if (endpoint != id || !dialog.isShowing) return
        val content = context.agentColumn()
        page.items.forEach { task ->
            content.receiptButton("${task.title ?: "托管任务"} · ${task.id}") {
                confirm("恢复本机关联", "关联到该已有任务 ${task.id}。") {
                    launch {
                        val result = source.recoverControlTodo(id, entry.id, task.id)
                        if (!dialog.isShowing || endpoint != id) return@launch
                        when (result) {
                            AgentTodoRecovery.SAVED, AgentTodoRecovery.ALREADY_LINKED -> receiptList("todo")
                            else -> {
                                val message = when (result) {
                                    AgentTodoRecovery.CONFLICT -> "目标任务已有不同关联或操作已有已知目标，原意图仍保留。"
                                    AgentTodoRecovery.UNLINKED -> "此任务的关联已由用户解除，原意图仍保留。"
                                    AgentTodoRecovery.INVALID -> "原 Todo、期次或恢复意图已失效，需重新核对。"
                                    else -> "本地关联写入未完成，原意图仍保留。"
                                }
                                val actions = context.agentColumn()
                                actions.addView(context.agentText(message, 17f, palette.text))
                                actions.receiptButton("返回选择任务") { launch { chooseRecoveryTask(id, entry, link, before) } }
                                actions.receiptButton("返回 Todo 待恢复") { launch { receiptList("todo") } }
                                showChild("关联未完成", actions, null, "关闭")
                            }
                        }
                    }
                }
            }
        }
        page.next?.let { next -> content.receiptButton("下一页已有任务") { launch { chooseRecoveryTask(id, entry, link, next) } } }
        content.receiptButton("返回 Todo 待恢复") { launch { receiptList("todo") } }
        showChild("同一主机的已有任务", ScrollView(context).apply { addView(content) }, null, "关闭")
    }

    private fun renderTodo(task: AgentManagedTask, messages: List<AgentControlMessage>) {
        val host = snapshot?.hostId ?: return
        val actions = controller.todoActions ?: return
        actions.render(context, body, palette, host, task.id, messages)
        val route = endpoint ?: return
        if (controller.settings.value.hosts.none { it.endpoint.endpointId == route && "collaboration" in it.scopes }) return
        button("协作 Todo 关联") {
            launch {
                val row = source.sharedTodo(route, task.id)
                val view = context.agentColumn()
                val linkedStatus = context.agentText(row.link?.let { "共享待办 ${it.task} · 修订 ${row.revision}" }
                    ?: "当前没有共享关联 · 修订 ${row.revision}", 17f, palette.text)
                view.addView(linkedStatus)
                row.link?.let { link ->
                    actions.validate(AgentTodoLink(link.dataset, link.owner, link.task, link.occurrence)) { issue ->
                        if (issue != null) linkedStatus.text = issue
                    }
                }
                val local = actions.linked(host, task.id)?.takeIf { it.dataset != null }
                if (local != null) view.receiptButton("共享本机已关联的待办") {
                    actions.validate(local) { issue ->
                        if (issue != null) notice("待办已变化", issue)
                        else launch {
                            val result = source.saveSharedTodo(route, task.id, row.revision, local)
                            notice("共享待办", if (result.conflict) "修订已变化，请重新读取。" else "已保存共享关联。")
                        }
                    }
                }
                if (row.link != null) view.receiptButton("解除共享关联") {
                    launch {
                        val result = source.saveSharedTodo(route, task.id, row.revision, null)
                        notice("共享待办", if (result.conflict) "修订已变化，请重新读取。" else "已保存解除标记。")
                    }
                }
                showChild("协作 Todo", view, null, "关闭")
            }
        }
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

    private fun status(value: String, reason: String? = null): String = when (value) {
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
        "archived" -> if (reason == "operator_closed_unknown") "管理员已结束核对，远端效果未知"
            else "命令接收窗口已关闭，远端效果待核对"
        "retryNotAccepted" -> "重试时主机未接收，原操作仍待核对"
        "notFound" -> "主机暂无回执，结果待核对"
        "forbidden" -> "当前权限无法读取回执"
        else -> value
    }
}
