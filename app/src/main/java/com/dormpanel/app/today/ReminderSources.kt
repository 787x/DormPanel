package com.dormpanel.app.today

import android.content.Context
import com.dormpanel.app.dashboard.persistence.DashboardStores
import com.dormpanel.app.productivity.ProductivityLayoutSource
import com.dormpanel.app.productivity.ProductivityStores
import com.dormpanel.app.schedule.*
import org.json.JSONObject

internal class ReminderSources(private val context: Context) {
    private val bindings = ProductivityBindings(context, "dashboard-productivity-bindings")

    fun localChoices(done: (Result<List<Pair<String, String>>>) -> Unit) {
        val layout = DashboardStores.create(context)
        layout.load { result ->
            layout.close()
            done(result.mapCatching { snapshot ->
                val persisted = bindings.backupSnapshot().persisted?.let { JSONObject(it.toString(Charsets.UTF_8)) } ?: JSONObject()
                snapshot.cards.filter { card ->
                    card.providerType == "todo" && runCatching {
                        ProductivityLayoutSource.binding(card).isLocalIn(persisted)
                    }.getOrDefault(false)
                }.map { "local:${it.id}" to "本机待办 · 第 ${it.row + 1} 行 / 第 ${it.column + 1} 列" }
            })
        }
    }

    fun localItems(sources: Set<String>, done: (Result<List<DeadlineItem>>) -> Unit) {
        localChoices { result ->
            val choices = result.getOrElse { done(Result.failure(it)); return@localChoices }
            val selected = choices.map { it.first }.filter { it in sources }
            if (selected.isEmpty()) { done(Result.success(emptyList())); return@localChoices }
            val store = ProductivityStores.create(context)
            val items = mutableListOf<DeadlineItem>()
            var remaining = selected.size
            var failure: Throwable? = null
            for (source in selected) store.loadOwner(source.removePrefix("local:")) { read ->
                read.onSuccess { state ->
                    state.todos.filter { !it.completed && !it.plan.ended }.mapNotNullTo(items) { task ->
                        task.plan.due()?.let { DeadlineItem(source, task.id, ReminderKind.TODO, task.text, it, task.plan.occurrenceIdentity) }
                    }
                }.onFailure { failure = it }
                if (--remaining == 0) {
                    store.close()
                    done(failure?.let { Result.failure(it) } ?: Result.success(items.toList()))
                }
            }
        }
    }

    fun choices(state: ScheduleState?, done: (List<Pair<String, String>>) -> Unit) {
        localChoices { local ->
            val (dataset, content) = shared(state) ?: return@localChoices done(local.getOrDefault(emptyList()))
            val lists = if (todoReadable(content)) content.lists.map { ProductivityTarget(dataset, it.id).encode() to "共享 · ${it.name}" }
                else emptyList()
            done(local.getOrDefault(emptyList()) + lists)
        }
    }

}

internal fun sharedDeadlineItems(state: ScheduleState?, settings: ReminderSettings): List<DeadlineItem> {
    val (dataset, content) = shared(state) ?: return emptyList()
    val tasks = if (settings.todo.enabled && todoReadable(content)) {
        val selected = content.lists.map { it.id }.filterTo(hashSetOf()) {
            ProductivityTarget(dataset, it).encode() in settings.todoSources
        }
        content.tasks.filter { !it.completed && it.listId in selected }.mapNotNull { task ->
            val plan = content.plan(task.id)
            plan.due()?.takeUnless { plan.ended }?.let {
                DeadlineItem(ProductivityTarget(dataset, task.listId).encode(), task.id,
                    ReminderKind.TODO, task.text, it, plan.occurrenceIdentity)
            }
        }
    } else emptyList()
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
