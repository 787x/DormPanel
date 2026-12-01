package com.dormpanel.app.schedule

import org.json.JSONObject
import java.util.Base64

sealed interface ProductivityEdit {
    data class Create(val value: ProductivityRecord, val plan: TodoPlan = TodoPlan()) : ProductivityEdit
    data class RenameList(val id: String, val name: String) : ProductivityEdit
    data class EditTask(val id: String, val text: String, val plan: TodoPlan? = null) : ProductivityEdit
    data class SetTaskCompleted(val id: String, val completed: Boolean, val occurrence: Int? = null) : ProductivityEdit
    data class SkipTask(val id: String, val occurrence: Int) : ProductivityEdit
    data class StopTaskRepeat(val id: String, val occurrence: Int) : ProductivityEdit
    data class EditAcademic(val value: ProductivityRecord.Academic) : ProductivityEdit
    data class DeleteAcademic(val id: String) : ProductivityEdit
    data class RenameMemo(val id: String, val title: String) : ProductivityEdit
    data class EditMemo(val id: String, val body: String) : ProductivityEdit
    data class DeleteList(val id: String, val taskIds: Set<String> = emptySet()) : ProductivityEdit
    data class DeleteTask(val id: String) : ProductivityEdit
    data class DeleteMemo(val id: String) : ProductivityEdit
}

internal fun ScheduleState.editProductivity(edit: ProductivityEdit): ScheduleState {
    val rows = requireNotNull(sharedRecords) { "共享效率数据需要 DPV3/4" }
    val registry = SharedTypes.registry()
    fun record(type: String, id: String) = requireNotNull(rows.find { it.typeId == type && it.recordId == id }) {
        "记录已不存在"
    }
    fun read(type: String, id: String) = SharedProductivity.decode(record(type, id))
    fun put(value: ProductivityRecord) = registry.replace(rows, SharedProductivity.encode(value))
    fun delete(type: String, id: String): List<SharedRecord> {
        read(type, id)
        return registry.remove(rows, type, id)
    }
    fun taskPlan(id: String) = rows.find { it.typeId == SharedProductivity.PLAN && it.recordId == id }?.let {
        (SharedProductivity.decode(it) as ProductivityRecord.TaskPlan).plan
    } ?: TodoPlan()
    fun writeTask(task: ProductivityRecord.Task, plan: TodoPlan): List<SharedRecord> {
        val additions = listOf(SharedProductivity.encode(task)) +
            listOfNotNull(plan.takeUnless { it == TodoPlan() }?.let {
                SharedProductivity.encode(ProductivityRecord.TaskPlan(task.id, it))
            })
        return (rows.filterNot { it.recordId == task.id && it.typeId in setOf(SharedProductivity.PLAN, SharedProductivity.TASK) } +
            additions).sortedBy { it.key }.also(registry::writable)
    }

    fun act(id: String, occurrence: Int?, complete: Boolean, stop: Boolean = false): List<SharedRecord> {
        val task = read(SharedProductivity.TASK, id) as ProductivityRecord.Task
        val plan = taskPlan(id)
        require(occurrence == plan.occurrence && plan.repeat != TodoRepeat.NONE && (stop || plan.activeRepeat)) {
            "重复任务期次已变化，请重新读取"
        }
        val next = if (stop) plan.stopped() else plan.advance(skip = !complete)
        return writeTask(task.copy(completed = if (stop) task.completed else complete && next.ended), next)
    }

    registry.writable(rows)
    val next = when (edit) {
        is ProductivityEdit.Create -> {
            val value = edit.value
            val record = SharedProductivity.encode(value)
            require(rows.none { it.key == record.key }) { "创建 ID 已使用，请重新读取" }
            if (value is ProductivityRecord.Task) {
                require(edit.plan.occurrence == 0 && !edit.plan.ended && edit.plan.occurrenceBase == 0L) { "新任务必须从第一期开始" }
                writeTask(value, edit.plan)
            } else registry.replace(rows, record)
        }
        is ProductivityEdit.RenameList -> put((read(SharedProductivity.LIST, edit.id) as ProductivityRecord.TodoList).copy(name = edit.name))
        is ProductivityEdit.EditTask -> {
            val task = read(SharedProductivity.TASK, edit.id) as ProductivityRecord.Task
            val previous = taskPlan(edit.id)
            val plan = previous.edited(edit.plan ?: previous)
            writeTask(task.copy(text = edit.text, completed = task.completed && !plan.activeRepeat), plan)
        }
        is ProductivityEdit.SetTaskCompleted -> {
            val task = read(SharedProductivity.TASK, edit.id) as ProductivityRecord.Task
            val plan = taskPlan(edit.id)
            if (plan.repeat == TodoRepeat.NONE) {
                require(edit.occurrence == null) { "任务已变化，请重新读取" }
                put(task.copy(completed = edit.completed))
            } else {
                require(edit.completed) { "重复任务只能完成当前期次" }
                act(edit.id, edit.occurrence, complete = true)
            }
        }
        is ProductivityEdit.SkipTask -> act(edit.id, edit.occurrence, complete = false)
        is ProductivityEdit.StopTaskRepeat -> act(edit.id, edit.occurrence, complete = false, stop = true)
        is ProductivityEdit.EditAcademic -> {
            read(SharedProductivity.ACADEMIC, edit.value.id)
            put(edit.value)
        }
        is ProductivityEdit.DeleteAcademic -> delete(SharedProductivity.ACADEMIC, edit.id)
        is ProductivityEdit.RenameMemo -> put((read(SharedProductivity.MEMO, edit.id) as ProductivityRecord.Memo).copy(title = edit.title))
        is ProductivityEdit.EditMemo -> put((read(SharedProductivity.MEMO, edit.id) as ProductivityRecord.Memo).copy(body = edit.body))
        is ProductivityEdit.DeleteTask -> {
            read(SharedProductivity.TASK, edit.id)
            taskPlan(edit.id)
            rows.filterNot { it.recordId == edit.id && it.typeId in setOf(SharedProductivity.TASK, SharedProductivity.PLAN) }
                .also(registry::writable)
        }
        is ProductivityEdit.DeleteMemo -> delete(SharedProductivity.MEMO, edit.id)
        is ProductivityEdit.DeleteList -> {
            val parent = record(SharedProductivity.LIST, edit.id)
            SharedProductivity.decode(parent)
            val tasks = rows.filter { it.typeId == SharedProductivity.TASK }.map {
                require(SharedProductivity.supports(it)) { "有未知任务版本，无法验证清单删除范围" }
                SharedProductivity.decode(it) as ProductivityRecord.Task
            }.filter { it.listId == edit.id }
            require(tasks.map { it.id }.toSet() == edit.taskIds) { "请明确选择清单下的所有任务" }
            rows.filter { it.typeId == SharedProductivity.PLAN && it.recordId in edit.taskIds }.forEach {
                check(SharedProductivity.supports(it)) { "任务属性版本不受支持" }
            }
            rows.filterNot { it.key == parent.key || it.typeId in setOf(SharedProductivity.TASK, SharedProductivity.PLAN) && it.recordId in edit.taskIds }
                .also(registry::writable)
        }
    }
    return copy(sharedRecords = next).also(registry::validateState)
}

data class ProductivityVersion(val datasetId: String, val revision: Long, val businessHash: String)
data class ProductivityConflict(val token: String, val revision: Long, val rows: List<SharedProductivity.ConflictRow>,
    val includesOtherRecords: Boolean = false)
data class ProductivityView(val content: SharedProductivity.Content, val version: ProductivityVersion?,
    val writeBlock: String?, val conflict: ProductivityConflict?, val pending: Boolean,
    val baselineReadback: Boolean = false, val courses: List<AcademicCourseChoice> = emptyList())

data class ProductivityBindingSnapshot(val version: ProductivityVersion, val records: List<SharedRecord>)

internal fun productivityFrameState(frame: JSONObject, key: String): ScheduleState =
    requireNotNull(SyncV3Codec.decode(Base64.getDecoder().decode(frame.getString(key))).state)

internal fun productivityVersion(frame: JSONObject, state: ScheduleState): ProductivityVersion? =
    frame.optJSONObject("binding")?.takeIf { it.optInt("format") == 4 }?.let {
        ProductivityVersion(it.getString("datasetId"), frame.getLong("revision"), SyncV3Codec.businessHash(state))
    }
