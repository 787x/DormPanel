package com.dormpanel.app.lan

import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.productivity.LocalSaveResult
import com.dormpanel.app.productivity.MemoSaveRequest
import com.dormpanel.app.productivity.ProductivityLayoutSource
import com.dormpanel.app.productivity.ProductivitySource
import com.dormpanel.app.productivity.TodoItem
import com.dormpanel.app.schedule.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

internal class ProductivityManagement(
    private val kind: String,
    private val layout: DashboardStateHolder,
    private val local: ProductivitySource,
    private val shared: AndroidProductivity,
    private val bindings: ProductivityBindings,
) : SourcedManagementModule {
    private fun localCards() = layout.state.cards.filter { card -> kind == card.providerType && localBinding(card) }
    private fun localBinding(card: PlacedCard) =
        runCatching { ProductivityLayoutSource.binding(card).read(bindings) == null }.getOrDefault(false)

    private fun localCard(target: String): PlacedCard = localCards().firstOrNull { "local:${it.id}" == target }
        ?: throw SettingsEntryError("", "本机卡片已删除、改绑或暂不可读取，请重新选择来源")

    override fun read(target: String, done: (Result<JSONObject>) -> Unit) {
        val page = target.substringAfter('~', "0").toIntOrNull()?.takeIf { it in 0..64 }
        portalRequire(page != null, "分页参数无效")
        val identity = target.substringBefore('~')
        if (identity.startsWith("local:")) {
            done(runCatching { localState(localCard(identity), checkNotNull(page)) })
            return
        }
        if (target.isEmpty() && kind != "academic") {
            shared.load(null) { result -> done(runCatching { sourceList(result.getOrNull()) }) }
            return
        }
        val selected = if (kind == "academic" && identity.isEmpty()) null else targetIdentity(identity)
        shared.load(selected?.datasetId) { result ->
            val view = result.getOrNull()
            val version = view?.version
            if (version == null) {
                done(Result.failure(SettingsEntryError("", view?.writeBlock ?: "共享数据暂不可读取")))
            } else shared.syncFacts { facts ->
                done(checkedInput {
                    sharedState(view, selected ?: ProductivityTarget(version.datasetId, "academic"), checkNotNull(page),
                        facts.getOrNull()?.takeIf { it.bindingId == version.datasetId })
                })
            }
        }
    }

    private fun sourceList(view: ProductivityView?): JSONObject {
        val sources = localCards().map { card ->
            JSONObject().put("id", "local:${card.id}").put("label", "本机 · 第 ${card.row + 1} 行第 ${card.column + 1} 列")
        } + view?.version?.datasetId?.let { dataset ->
            if (kind == "todo") view.content.lists.map { option(dataset, it.id, it.name) }
            else view.content.memos.map { option(dataset, it.id, it.title) }
        }.orEmpty()
        return JSONObject().put("sources", JSONArray(sources)).put("sourced", true)
            .put("detail", view?.status(false) ?: "共享来源暂不可读取")
    }

    private fun option(dataset: String, id: String, name: String) = JSONObject()
        .put("id", ProductivityTarget(dataset, id).encode()).put("label", "共享 · $name")

    private fun localState(card: PlacedCard, page: Int = 0): JSONObject {
        if (!local.writable(card.id)) {
            local.reloadOwner(card.id)
            throw SettingsEntryError("", "本机数据暂不可读取，请稍后重新读取")
        }
        val state = local.state(card.id)
        val body = if (kind == "memo") JSONObject().put("body", state.memo) else
            JSONObject().put("items", JSONArray(state.todos.drop(page * PAGE_SIZE).take(PAGE_SIZE).map(::taskJson)))
                .put("total", state.todos.size).put("page", page)
        val version = if (kind == "memo") state.memo.toByteArray().sha256() else {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            state.todos.forEach { digest.update(taskJson(it).toString().toByteArray()); digest.update(0.toByte()) }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        return body.put("version", version).put("target", "local:${card.id}").put("sourced", true)
            .put("detail", "仅本机 · 已读取 X08E 数据").put("writable", true)
            .put("zone", ZoneId.systemDefault().id)
    }

    private fun sharedState(view: ProductivityView, target: ProductivityTarget, page: Int, facts: SharedSchedulePresentation?): JSONObject {
        val content = view.content
        val body = when (kind) {
            "todo" -> {
                portalRequire(content.lists.any { it.id == target.recordId }, "共享清单已变化，请重新选择")
                val tasks = content.tasks(target.recordId)
                JSONObject().put("items", JSONArray(tasks.drop(page * PAGE_SIZE).take(PAGE_SIZE).map {
                    taskJson(TodoItem(it.id, it.text, it.completed, content.plan(it.id)))
                })).put("total", tasks.size).put("page", page)
            }
            "memo" -> JSONObject().put("body", content.memos.firstOrNull { it.id == target.recordId }?.body
                ?: throw SettingsEntryError("", "共享备忘已变化，请重新选择"))
            else -> {
                val courseIds = view.courses.map { it.course }
                JSONObject().put("items", JSONArray(content.academics.drop(page * PAGE_SIZE).take(PAGE_SIZE).map {
                    JSONObject().put("id", it.id).put("kind", it.kind.name).put("text", it.title)
                        .put("note", it.note ?: JSONObject.NULL).put("due", it.due.json())
                        .put("day", it.due.onDate(ZoneId.systemDefault()).toString())
                        .put("completed", it.completed).put("course", courseIds.indexOf(it.course))
                        .put("missingCourse", it.course != null && it.course !in courseIds)
                })).put("total", content.academics.size).put("page", page)
                    .put("courses", JSONArray(view.courses.map {
                        "${it.title} · ${it.course.sourceId?.let { id -> "$id / " }.orEmpty()}${it.course.seriesId}"
                    }))
            }
        }
        return body.put("target", target.encode()).put("sourced", true).put("version", sharedVersion(view))
            .put("detail", view.status(false, facts)).put("writable", view.writeBlock == null && view.conflict == null)
            .put("zone", ZoneId.systemDefault().id)
    }

    override fun prepare(target: String, version: String, key: String, value: String,
        done: (Result<ReviewedPortalOperations.Operation>) -> Unit) {
        if (target.startsWith("local:")) {
            done(checkedInput { prepareLocal(target, version, key, JSONObject(value)) })
            return
        }
        val selected = targetIdentity(target)
        shared.load(selected.datasetId) { result ->
            done(checkedInput {
                val view = result.getOrThrow()
                val expected = view.version ?: throw SettingsEntryError("", "共享版本不可用")
                portalRequire(sharedVersion(view) == version && view.writeBlock == null && view.conflict == null,
                    "共享数据已变化或只读，请读取当前数据")
                val edits = sharedEdit(view, selected, key, JSONObject(value))
                ReviewedPortalOperations.Operation(actionLabel(key), "共享资料 · ${edits.second}",
                    unknownOnNull = true, pendingOnSuccess = true) { finish ->
                    shared.save(expected, listOf(edits.first), { saved ->
                        when (saved.exceptionOrNull()) {
                            null -> finish(true, "本机 Writer 已保存，请查看共享同步状态")
                            is ScheduleCommitUnconfirmed -> finish(null, "提交结果待核对，请重新读取共享数据")
                            else -> finish(false, "共享写入失败或版本已变化，请重新读取")
                        }
                    })
                    null
                }
            })
        }
    }

    private fun prepareLocal(target: String, version: String, key: String, data: JSONObject): ReviewedPortalOperations.Operation {
        val card = localCard(target)
        portalRequire(localState(card).getString("version") == version, "本机数据已变化，请重新读取")
        val state = local.state(card.id)
        val caption: String
        val apply: ((LocalSaveResult) -> Unit) -> Boolean
        if (kind == "memo" && key == "save") {
            data.requireKeys("body")
            val body = memoBody(data)
            val request = MemoSaveRequest(card.id, state.memo, body)
            caption = "更新本机备忘正文（${body.length} 字符）"
            apply = { result -> local.saveMemo(request) { saved ->
                if (saved == LocalSaveResult.Uncertain && local.checkMemo(request, result)) Unit else result(saved)
            } }
        } else {
            portalRequire(kind == "todo", "操作无效")
            val id = data.get("id") as String
            val before = state.todos.firstOrNull { it.id == id }
            portalRequire(id.isEmpty() && key == "save" || before != null, "任务已变化，请重新读取")
            if (key == "save") {
                data.requireKeys("id", "text", "plan")
                val request = local.prepareTodo(card.id, data.get("text") as String, parsePlan(data.getJSONObject("plan")), before)
                caption = request.after.text
                apply = { result -> local.saveTodo(request) { saved ->
                    if (saved == LocalSaveResult.Uncertain && local.checkTodo(request, result)) Unit else result(saved)
                } }
            } else {
                val item = checkNotNull(before)
                data.requireKeys("id", "occurrence")
                checkTaskAction(key, item.plan, data)
                caption = item.text
                apply = { done -> local.changeTodo(card.id, item, key, done) }
            }
        }
        return ReviewedPortalOperations.Operation(actionLabel(key), "本机 · $caption", unknownOnNull = true) { finish ->
            portalRequire(localCard(target).id == card.id && localState(card).getString("version") == version,
                "本机来源或正文已变化，请重新读取")
            val started = apply {
                when (it) {
                    LocalSaveResult.Saved -> finish(true, "已保存到 X08E")
                    LocalSaveResult.Uncertain -> finish(null, "结果暂不可核对，请重新读取本机数据")
                    is LocalSaveResult.Failed -> finish(false, it.message)
                }
            }
            if (!started) finish(false, "本机暂不可写，请重新读取")
            null
        }
    }

    private fun sharedEdit(view: ProductivityView, target: ProductivityTarget, key: String,
        data: JSONObject): Pair<ProductivityEdit, String> {
        val content = view.content
        if (kind == "memo") {
            data.requireKeys("body")
            val row = content.memos.firstOrNull { it.id == target.recordId }
                ?: throw SettingsEntryError("", "共享备忘已不存在")
            val body = memoBody(data)
            portalRequire(key == "save", "操作无效")
            SharedProductivity.encode(row.copy(body = body))
            return ProductivityEdit.EditMemo(row.id, body) to "${row.title} · 更新正文（${body.length} 字符）"
        }
        val id = data.get("id") as String
        if (kind == "academic") {
            portalRequire(target.recordId == "academic", "资料来源无效")
            val before = content.academics.firstOrNull { it.id == id }
            portalRequire(id.isEmpty() && key == "save" || before != null, "事项已变化")
            if (key == "delete") {
                data.requireKeys("id")
                return ProductivityEdit.DeleteAcademic(id) to checkNotNull(before).title
            }
            portalRequire(key == "save", "操作无效")
            data.requireKeys("id", "kind", "text", "note", "due", "course", "completed")
            val course = data.get("course") as Int
            portalRequire(course in -2 until view.courses.size && (course != -2 || before?.course != null), "所选课程已变化")
            val row = ProductivityRecord.Academic(before?.id ?: AndroidProductivity.id(),
                AcademicKind.valueOf(data.get("kind") as String), (data.get("text") as String).trim(),
                data.get("note").let { if (it === JSONObject.NULL) null else it as String },
                parseDate(data.getJSONObject("due")), if (course == -2) before?.course else view.courses.getOrNull(course)?.course,
                data.get("completed") as Boolean)
            SharedProductivity.encode(row)
            return (if (before == null) ProductivityEdit.Create(row) else ProductivityEdit.EditAcademic(row)) to row.title
        }
        val list = content.lists.firstOrNull { it.id == target.recordId } ?: throw SettingsEntryError("", "共享清单已不存在")
        val before = content.tasks(list.id).firstOrNull { it.id == id }
        portalRequire(id.isEmpty() && key == "save" || before != null, "任务已变化")
        if (key == "save") {
            data.requireKeys("id", "text", "plan")
            val body = (data.get("text") as String).trim()
            val plan = parsePlan(data.getJSONObject("plan"))
            val item = before?.copy(text = body) ?: ProductivityRecord.Task(AndroidProductivity.id(), list.id,
                body, false, (content.tasks(list.id).maxOfOrNull { it.position } ?: -1) + 1)
            SharedProductivity.encode(item)
            return (if (before == null) ProductivityEdit.Create(item, plan)
                else ProductivityEdit.EditTask(id, body, plan)) to "${list.name} · $body"
        }
        data.requireKeys("id", "occurrence")
        val plan = content.plan(id)
        checkTaskAction(key, plan, data)
        val row = checkNotNull(before)
        val command = when (key) {
            "delete" -> ProductivityEdit.DeleteTask(id)
            "skip" -> ProductivityEdit.SkipTask(id, plan.occurrence)
            "stop" -> ProductivityEdit.StopTaskRepeat(id, plan.occurrence)
            else -> ProductivityEdit.SetTaskCompleted(id, !row.completed, plan.occurrence.takeIf { plan.activeRepeat })
        }
        return command to "${list.name} · ${row.text}"
    }

    private fun checkTaskAction(key: String, plan: TodoPlan, data: JSONObject) {
        portalRequire(key in setOf("delete", "toggle", "skip", "stop") &&
            data.get("occurrence") == plan.occurrenceIdentity.toString() &&
            when (key) {
                "skip" -> plan.activeRepeat
                "stop" -> plan.repeat != TodoRepeat.NONE
                "toggle" -> plan.repeat == TodoRepeat.NONE || plan.activeRepeat
                else -> true
            }, "任务期次已变化，或该任务不支持此操作")
    }

    private fun targetIdentity(value: String): ProductivityTarget {
        val parts = value.split('/')
        val uuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        portalRequire(parts.size == 2 && parts[0].matches(uuid) &&
            (parts[1].matches(uuid) || kind == "academic" && parts[1] == "academic"), "来源身份无效")
        return ProductivityTarget(parts[0], parts[1])
    }

    private fun sharedVersion(view: ProductivityView) = view.version?.let { "${it.datasetId}:${it.revision}:${it.businessHash}" }.orEmpty()

    private fun memoBody(data: JSONObject): String = (data.get("body") as String).also {
        portalRequire(it.none { char -> char.isISOControl() && char !in "\r\n\t" } &&
            it.toByteArray().size <= SharedProductivity.MAX_MEMO_BYTES, "备忘正文无效或超出大小限制")
    }

    private fun actionLabel(key: String) = when (key) {
        "save" -> "保存资料"
        "delete" -> "删除资料"
        "toggle" -> "更新任务完成状态"
        "skip" -> "跳过本期"
        "stop" -> "停止重复"
        else -> "管理学习资料"
    }

    companion object {
        private const val PAGE_SIZE = 48
    }
}

private fun taskJson(item: TodoItem): JSONObject {
    val plan = item.plan
    return JSONObject().put("id", item.id).put("text", item.text).put("completed", item.completed)
        .put("due", plan.due()?.json()).put("day", plan.due()?.onDate(ZoneId.systemDefault())?.toString())
        .put("ended", plan.ended).put("skippedFinal", plan.skippedFinal)
        .put("occurrence", plan.occurrenceIdentity.toString())
        .put("plan", JSONObject().put("anchor", plan.anchor?.json() ?: JSONObject.NULL)
            .put("priority", plan.priority.name).put("repeat", plan.repeat.name)
            .put("interval", plan.rule.interval).put("weekdays", plan.rule.weekdays).put("monthEnd", plan.rule.monthEnd)
            .put("until", plan.rule.until.orEmpty()).put("count", plan.rule.count?.toString().orEmpty())
            .put("zone", plan.rule.zone.orEmpty()))
}

private fun ProductivityDate.json() = JSONObject().put("date", date).put("time", time.orEmpty()).put("offset", offset.orEmpty())

private fun parseDate(value: JSONObject): ProductivityDate {
    value.requireKeys("date", "time", "offset")
    return ProductivityDate(value.get("date") as String, (value.get("time") as String).ifEmpty { null },
        (value.get("offset") as String).ifEmpty { null })
}

private fun parsePlan(value: JSONObject): TodoPlan {
    value.requireKeys("anchor", "priority", "repeat", "interval", "weekdays", "monthEnd", "until", "count", "zone")
    val count = (value.get("count") as String).takeIf { it.isNotEmpty() }?.toInt()
    return TodoPlan(value.get("anchor").let { if (it === JSONObject.NULL) null else parseDate(it as JSONObject) },
        TodoPriority.valueOf(value.get("priority") as String), TodoRepeat.valueOf(value.get("repeat") as String),
        rule = TodoRecurrence(value.get("interval") as Int, value.get("weekdays") as Int, value.get("monthEnd") as Boolean,
            (value.get("until") as String).ifEmpty { null }, count, (value.get("zone") as String).ifEmpty { null }))
}

internal fun JSONObject.requireKeys(vararg names: String) =
    portalRequire(keys().asSequence().toSet() == names.toSet(), "字段不完整或包含未知字段")

internal fun <T> checkedInput(block: () -> T): Result<T> = runCatching(block).recoverCatching {
    throw it as? SettingsEntryError ?: SettingsEntryError("", "字段无效、记录已变化或暂不可读取")
}
