package com.dormpanel.app.today

import android.content.Context
import com.dormpanel.app.productivity.ProductivityStore
import com.dormpanel.app.productivity.ProductivityStores
import com.dormpanel.app.productivity.TodoItem
import com.dormpanel.app.schedule.*

internal enum class TodoReminderAvailability(val reason: String) {
    READABLE("可读取"),
    TEMPORARY("暂时无法读取"),
    MISSING("本机待办记录已不存在"),
    CHANGED("共享数据集或清单已变化，请重新选择")
}

internal data class TodoReminderSource(val id: String, val label: String,
    val availability: TodoReminderAvailability, val items: List<DeadlineItem> = emptyList())

internal class ReminderSources(context: Context, private val storeFactory: () -> ProductivityStore = {
    ProductivityStores.create(context)
}) {
    fun local(selected: Set<String>, discover: Boolean, done: (List<TodoReminderSource>) -> Unit) {
        val owners = selected.filter { it.startsWith("local:") }.mapTo(linkedSetOf()) { it.removePrefix("local:") }
        val store = storeFactory()
        store.readReminderTodos(owners, discover) { result ->
            store.close()
            done(result.fold({ rows -> rows.toSortedMap().map { (owner, read) ->
                localTodoSource(owner, read)
            } }, { error -> owners.map { localTodoSource(it, Result.failure(error)) } }))
        }
    }

    fun choices(state: ScheduleState?, selected: Set<String>, done: (List<TodoReminderSource>) -> Unit) {
        local(selected, discover = true) { local ->
            done(local + sharedTodoChoices(state, selected))
        }
    }
}

internal fun localTodoSource(owner: String, read: Result<List<TodoItem>?>): TodoReminderSource {
    val rows = read.getOrNull()
    val id = "local:$owner"
    val availability = when {
        read.isFailure -> TodoReminderAvailability.TEMPORARY
        rows == null -> TodoReminderAvailability.MISSING
        else -> TodoReminderAvailability.READABLE
    }
    val name = rows?.firstOrNull()?.text?.lineSequence()?.firstOrNull()?.take(28)
    val label = listOfNotNull("本机待办", name, owner.takeLast(8)).joinToString(" · ")
    val items = rows.orEmpty().mapNotNull { task ->
        todoDeadline(id, task.id, task.text, task.completed, task.plan)
    }
    return TodoReminderSource(id, label, availability, items)
}

private fun todoDeadline(source: String, id: String, text: String, completed: Boolean, plan: TodoPlan): DeadlineItem? =
    if (completed || plan.ended) null else plan.due()?.let {
        DeadlineItem(source, id, ReminderKind.TODO, text, it, plan.occurrenceIdentity)
    }

private fun sharedTodoSources(state: ScheduleState?, projected: Pair<String, SharedProductivity.Content>?,
    selected: Set<String>, discover: Boolean): List<TodoReminderSource> {
    val saved = selected.filterNot { it.startsWith("local:") }.toSet()
    val readable = projected?.takeIf { todoReadable(it.second) }
    val dataset = state?.sync?.datasetId
    val known = readable?.let { (current, content) ->
        val tasks = if (discover) emptyMap() else content.tasks.groupBy { it.listId }
        content.lists.mapNotNull { list ->
            val id = ProductivityTarget(current, list.id).encode()
            if (discover || id in saved) id to TodoReminderSource(id, "共享 · ${list.name}", TodoReminderAvailability.READABLE,
                tasks[list.id].orEmpty().mapNotNull { todoDeadline(id, it.id, it.text, it.completed, content.plan(it.id)) })
            else null
        }.toMap()
    }.orEmpty()
    return known.values.toList() + (saved - known.keys).sorted().map { id ->
        val target = ProductivityTarget.decode(id)
        val status = when {
            target == null || dataset != null && target.datasetId != dataset || readable != null -> TodoReminderAvailability.CHANGED
            else -> TodoReminderAvailability.TEMPORARY
        }
        TodoReminderSource(id, "共享待办 · ${id.takeLast(8)}", status)
    }
}

internal fun sharedTodoChoices(state: ScheduleState?, selected: Set<String>) =
    sharedTodoSources(state, shared(state), selected, discover = true)

internal fun sharedDeadlineItems(state: ScheduleState?, settings: ReminderSettings): List<DeadlineItem> {
    val projection = shared(state) ?: return emptyList()
    val (dataset, content) = projection
    val tasks = if (settings.todo.enabled) sharedTodoSources(state, projection, settings.todoSources, discover = false)
        .flatMap { it.items } else emptyList()
    val academic = if (SharedProductivity.ACADEMIC in content.unreadableTypes) emptyList() else
        content.academics.filterNot { it.completed }.map {
            DeadlineItem(dataset, it.id, if (it.kind == AcademicKind.EXAM) ReminderKind.EXAM else ReminderKind.HOMEWORK,
                it.title, it.due)
        }
    return tasks + academic
}

private fun todoReadable(content: SharedProductivity.Content) =
    content.unreadableTypes.none { it in setOf(SharedProductivity.LIST, SharedProductivity.TASK, SharedProductivity.PLAN) }

private fun shared(state: ScheduleState?): Pair<String, SharedProductivity.Content>? {
    val dataset = state?.takeIf { it.invalidRecords == 0 }?.sync?.datasetId ?: return null
    val records = state.sharedRecords ?: return null
    return runCatching {
        SharedTypes.registry().validateState(state)
        dataset to SharedProductivity.project(records)
    }.getOrNull()
}
