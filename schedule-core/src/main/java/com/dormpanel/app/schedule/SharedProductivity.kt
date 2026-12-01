package com.dormpanel.app.schedule

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

sealed interface ProductivityRecord {
    val id: String
    data class TodoList(override val id: String, val name: String) : ProductivityRecord
    data class Task(override val id: String, val listId: String, val text: String, val completed: Boolean,
        val position: Int) : ProductivityRecord
    data class Memo(override val id: String, val title: String, val body: String) : ProductivityRecord
    data class TaskPlan(override val id: String, val plan: TodoPlan) : ProductivityRecord
    data class Academic(override val id: String, val kind: AcademicKind, val title: String, val note: String?,
        val due: ProductivityDate, val course: AcademicCourse? = null, val completed: Boolean = false) : ProductivityRecord
}

object SharedProductivity {
    const val LIST = "todo.list"
    const val TASK = "todo.task"
    const val MEMO = "memo.text"
    const val PLAN = "todo.plan"
    const val ACADEMIC = "academic.item"
    private const val TITLE_BYTES = 256
    const val MAX_TASK_BYTES = 4096
    const val MAX_MEMO_BYTES = 32768
    const val MAX_TASKS = 2048
    private val uuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    private fun identity(id: String) = id.also {
        require(uuid.matches(it) && it != SyncV3Codec.ZERO) { "共享效率记录 ID 无效" }
    }

    private fun text(value: String, limit: Int, nonBlank: Boolean): ByteArray {
        require(value.length <= limit) { "文本超过 $limit UTF-8 字节" }
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= limit) { "文本超过 $limit UTF-8 字节" }
        require(bytes.toString(Charsets.UTF_8) == value && '\u0000' !in value) { "无效的纯文本" }
        require(!nonBlank || value.any { it != ' ' && it !in '\t'..'\r' }) { "文本不能为空" }
        return bytes
    }

    fun encode(value: ProductivityRecord): SharedRecord {
        val bytes = ByteArrayOutputStream()
        val type = DataOutputStream(bytes).use { out ->
            fun field(value: String, limit: Int, nonBlank: Boolean = true) {
                val raw = text(value, limit, nonBlank)
                out.writeInt(raw.size)
                out.write(raw)
            }
            fun date(value: ProductivityDate?) {
                field(value?.date.orEmpty(), 10, false)
                field(value?.time.orEmpty(), 5, false)
                field(value?.offset.orEmpty(), 6, false)
            }
            when (value) {
                is ProductivityRecord.TodoList -> { field(value.name, TITLE_BYTES); LIST }
                is ProductivityRecord.Task -> {
                    out.write(identity(value.listId).toByteArray(Charsets.US_ASCII))
                    require(value.position >= 0) { "任务顺序无效" }
                    out.writeInt(value.position)
                    out.writeByte(if (value.completed) 1 else 0)
                    field(value.text, MAX_TASK_BYTES)
                    TASK
                }
                is ProductivityRecord.Memo -> { field(value.title, TITLE_BYTES); field(value.body, MAX_MEMO_BYTES, false); MEMO }
                is ProductivityRecord.TaskPlan -> {
                    require(value.plan != TodoPlan()) { "默认任务属性应省略" }
                    date(value.plan.anchor)
                    out.writeByte(value.plan.priority.ordinal)
                    out.writeByte(value.plan.repeat.ordinal)
                    out.writeInt(value.plan.occurrence)
                    if (value.plan.schemaVersion == 2) {
                        val rule = value.plan.rule
                        out.writeShort(rule.interval)
                        out.writeByte(rule.weekdays)
                        out.writeBoolean(rule.monthEnd)
                        field(rule.until.orEmpty(), 10, false)
                        out.writeInt(rule.count ?: 0)
                        field(rule.zone.orEmpty(), 64, false)
                        out.writeByte(if (value.plan.skippedFinal) 2 else if (value.plan.ended) 1 else 0)
                        out.writeLong(value.plan.occurrenceBase)
                    }
                    PLAN
                }
                is ProductivityRecord.Academic -> {
                    require(value.kind == AcademicKind.HOMEWORK || !value.completed) { "考试无完成状态" }
                    out.writeByte(value.kind.ordinal)
                    out.writeByte(if (value.completed) 1 else 0)
                    field(value.title, TITLE_BYTES)
                    out.writeByte(if (value.note == null) 0 else 1)
                    value.note?.let { field(it, MAX_TASK_BYTES, false) }
                    date(value.due)
                    field(value.course?.sourceId.orEmpty(), 200, value.course?.sourceId != null)
                    field(value.course?.seriesId.orEmpty(), 200, value.course != null)
                    ACADEMIC
                }
            }
        }
        return SharedRecord(type, identity(value.id), (value as? ProductivityRecord.TaskPlan)?.plan?.schemaVersion ?: 1, required = type != MEMO,
            dependencies = when (type) { TASK -> listOf(LIST); PLAN -> listOf(TASK); else -> emptyList() },
            payload = bytes.toByteArray().toList())
    }

    private val types = setOf(LIST, TASK, MEMO, PLAN, ACADEMIC)
    fun supports(record: SharedRecord) = record.schemaVersion == 1 && record.typeId in types || record.typeId == PLAN && record.schemaVersion == 2

    fun decode(record: SharedRecord): ProductivityRecord {
        require(supports(record))
        val id = identity(record.recordId)
        val result = DataInputStream(record.payload.toByteArray().inputStream()).use { input ->
            fun take(size: Int): ByteArray {
                require(size in 0..input.available()) { "共享效率记录数据截断" }
                return ByteArray(size).also(input::readFully)
            }
            fun field(limit: Int): String {
                val size = input.readInt()
                require(size in 0..limit) { "文本超过 $limit UTF-8 字节" }
                return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(take(size))).toString()
            }
            fun flag(): Boolean = input.readUnsignedByte().also { require(it in 0..1) } == 1
            fun date(): ProductivityDate? {
                val day = field(10).ifEmpty { null }
                val time = field(5).ifEmpty { null }
                val offset = field(6).ifEmpty { null }
                require(day != null || time == null && offset == null)
                return day?.let { ProductivityDate(it, time, offset) }
            }
            val value = when (record.typeId) {
                LIST -> ProductivityRecord.TodoList(id, field(TITLE_BYTES))
                TASK -> {
                    val listId = take(36).toString(Charsets.US_ASCII)
                    val position = input.readInt()
                    val flag = input.readUnsignedByte()
                    require(flag in 0..1)
                    ProductivityRecord.Task(id, listId, field(MAX_TASK_BYTES), flag == 1, position)
                }
                MEMO -> ProductivityRecord.Memo(id, field(TITLE_BYTES), field(MAX_MEMO_BYTES))
                PLAN -> {
                    val anchor = date()
                    val priority = TodoPriority.entries[input.readUnsignedByte()]
                    val repeat = TodoRepeat.entries[input.readUnsignedByte()]
                    val occurrence = input.readInt()
                    val rule = if (record.schemaVersion == 2) TodoRecurrence(input.readUnsignedShort(),
                        input.readUnsignedByte(), flag(), field(10).ifEmpty { null }, input.readInt().takeUnless { it == 0 },
                        field(64).ifEmpty { null }) else TodoRecurrence()
                    val terminal = if (record.schemaVersion == 2) input.readUnsignedByte() else 0
                    require(terminal in 0..2)
                    ProductivityRecord.TaskPlan(id, TodoPlan(anchor, priority, repeat, occurrence, rule,
                        ended = terminal != 0, skippedFinal = terminal == 2,
                        occurrenceBase = if (record.schemaVersion == 2) input.readLong() else 0))
                }
                else -> {
                    val kind = AcademicKind.entries[input.readUnsignedByte()]
                    val completed = flag()
                    val title = field(TITLE_BYTES)
                    val note = if (flag()) field(MAX_TASK_BYTES) else null
                    val due = requireNotNull(date())
                    val source = field(200).ifEmpty { null }
                    val series = field(200).ifEmpty { null }
                    require(source == null || series != null)
                    ProductivityRecord.Academic(id, kind, title, note, due, series?.let { AcademicCourse(source, it) }, completed)
                }
            }
            require(input.available() == 0)
            value
        }
        require(encode(result) == record) { "共享效率记录编码不规范" }
        return result
    }

    val adapters: List<SharedTypeAdapter> = listOf(
        adapter(LIST, 128, 4 + TITLE_BYTES),
        adapter(TASK, MAX_TASKS, 45 + MAX_TASK_BYTES),
        adapter(MEMO, 256, 8 + TITLE_BYTES + MAX_MEMO_BYTES),
        adapter(PLAN, MAX_TASKS, 39),
        adapter(PLAN, MAX_TASKS, 138, 2),
        adapter(ACADEMIC, 2048, 4804)
    )

    private fun adapter(type: String, count: Int, bytes: Int, version: Int = 1) = object : SharedTypeAdapter {
        override val typeId = type
        override val schemaVersion = version
        override val maxRecords = count
        override val maxPayload = bytes
        override fun validate(record: SharedRecord, records: List<SharedRecord>) {
            val value = decode(record)
            if (value is ProductivityRecord.Task) {
                require(records.any { it.typeId == LIST && it.recordId == value.listId && it.schemaVersion == 1 }) {
                    "任务引用的 Todo 清单不存在"
                }
            }
            if (value is ProductivityRecord.TaskPlan) {
                val task = records.find { it.typeId == TASK && it.recordId == value.id && it.schemaVersion == 1 }
                require(task != null) { "任务属性引用的 Todo 不存在" }
                if (value.plan.repeat != TodoRepeat.NONE) {
                    val completed = (decode(task) as ProductivityRecord.Task).completed
                    require(completed == (value.plan.ended && !value.plan.skippedFinal)) { "重复任务的完成状态无效" }
                }
            }
        }
        override fun relatedKeys(record: SharedRecord, state: ScheduleState): Set<String> = when (type) {
            TASK -> setOf("shared:$LIST/${(decode(record) as ProductivityRecord.Task).listId}")
            PLAN -> setOf("shared:$TASK/${record.recordId}")
            ACADEMIC -> setOfNotNull((decode(record) as ProductivityRecord.Academic).course?.parentKey)
            else -> emptySet()
        }
        override fun validateState(state: ScheduleState) {
            if (type != ACADEMIC) return
            val items = state.sharedRecords.orEmpty().filter { it.typeId == ACADEMIC && supports(it) }
            if (items.isEmpty()) return
            val local = state.entries.mapTo(hashSetOf()) { it.id }
            val sources = state.sources.mapTo(hashSetOf()) { it.id }
            val imported = state.imported.mapTo(hashSetOf()) { it.sourceId to it.seriesId }
            items.forEach { record ->
                (decode(record) as ProductivityRecord.Academic).course?.let {
                    require(if (it.sourceId == null) it.seriesId in local else
                        it.sourceId in sources && (it.sourceId to it.seriesId) in imported) {
                        "课程关联不存在，请先解绑、重绑或删除相关作业／考试"
                    }
                }
            }
        }
    }

    data class Content(val lists: List<ProductivityRecord.TodoList>, val tasks: List<ProductivityRecord.Task>,
        val memos: List<ProductivityRecord.Memo>, val plans: Map<String, TodoPlan> = emptyMap(),
        val academics: List<ProductivityRecord.Academic> = emptyList(), val unreadableTypes: Set<String> = emptySet()) {
        fun tasks(listId: String) = tasks.filter { it.listId == listId }
        fun plan(id: String) = plans[id] ?: TodoPlan()
        fun academicFor(course: AcademicCourse) = academics.filter { it.course == course }
        fun academicOn(date: java.time.LocalDate, zone: java.time.ZoneId) = academics.filter { it.due.onDate(zone) == date }
    }

    fun project(records: List<SharedRecord>): Content {
        val values = records.filter(::supports).map(::decode)
        return Content(values.filterIsInstance<ProductivityRecord.TodoList>().sortedBy { it.id },
            values.filterIsInstance<ProductivityRecord.Task>().sortedWith(
                compareBy<ProductivityRecord.Task> { it.listId }.thenBy { it.position }.thenBy { it.id }),
            values.filterIsInstance<ProductivityRecord.Memo>().sortedBy { it.id },
            values.filterIsInstance<ProductivityRecord.TaskPlan>().associate { it.id to it.plan },
            values.filterIsInstance<ProductivityRecord.Academic>().sortedWith(compareBy({ it.due.date }, { it.due.time }, { it.id })),
            records.filter { it.typeId in types && !supports(it) }.mapTo(hashSetOf()) { it.typeId })
    }

    fun conflictRows(keys: Set<String>, base: ScheduleState, local: ScheduleState, remote: ScheduleState): List<ConflictRow> {
        val sides = listOf(base, local, remote).map { state ->
            state.sharedRecords.orEmpty().filter(::supports).associateBy { "shared:${it.key}" }
        }
        return keys.sorted().mapNotNull { key ->
            val (before, left, right) = sides.map { it[key]?.let(::decode) }
            if (before == null && left == null && right == null) null else ConflictRow(key, before, left, right)
        }
    }

    data class ConflictRow(val key: String, val base: ProductivityRecord?, val local: ProductivityRecord?,
        val remote: ProductivityRecord?)

    /** Only adds new identities. Repeating identical input preserves existing bytes. */
    fun importRecords(state: ScheduleState, additions: List<SharedRecord>): ScheduleState {
        val current = requireNotNull(state.sharedRecords).associateBy { it.key }
        require(additions.all(::supports) && additions.distinctBy { it.key }.size == additions.size)
        additions.forEach { require(current[it.key].let { old -> old == null || old == it }) { "导入身份已有不同内容" } }
        return state.copy(sharedRecords = (current.values + additions.filter { it.key !in current }).sortedBy { it.key })
            .also { SyncV3Codec.stateBytes(it) }
    }
}
