package com.dormpanel.app.productivity

import com.dormpanel.app.schedule.SharedProductivity
import com.dormpanel.app.schedule.TodoPlan
import com.dormpanel.app.schedule.TodoRepeat
import java.util.UUID

interface ProductivityClock { fun wallMillis(): Long; fun elapsedMillis(): Long }
data class TodoItem(val id: String, val text: String, val completed: Boolean = false, val plan: TodoPlan = TodoPlan())
enum class TimerStatus { READY, RUNNING, PAUSED, FINISHED }
data class TimerState(val duration: Long = 300_000, val remaining: Long = duration,
    val status: TimerStatus = TimerStatus.READY, val wallDeadline: Long = 0)
data class ProductivityState(val todos: List<TodoItem> = emptyList(), val memo: String = "", val timer: TimerState = TimerState())
/** A failed write may still have an authoritative readback. Null means the owner must be reloaded. */
data class ProductivityWrite(val state: ProductivityState?, val failure: Throwable? = null)

internal data class TodoSaveRequest(val owner: String, val before: TodoItem?, val after: TodoItem)
internal data class MemoSaveRequest(val owner: String, val before: String, val after: String)
internal sealed interface LocalSaveResult {
    data object Saved : LocalSaveResult
    data class Failed(val message: String) : LocalSaveResult
    data object Uncertain : LocalSaveResult
}

private class LocalSaveRejected(message: String) : IllegalStateException(message)
private const val TODO_CHANGED = "任务已变化。请先复制草稿，再取消并重新打开任务核对。"
private const val MEMO_CHANGED = "备忘已由其他操作修改。请先复制草稿，再重新打开并核对当前正文。"
private const val SAVE_FAILED = "保存失败，草稿已保留。请重试。"
private const val SAVE_MISSING = "已核对，本次修改尚未保存。草稿已保留，可以重新保存。"

interface ProductivityStore {
    fun load(callback: (Result<Map<String, ProductivityState>>) -> Unit)
    /** Null result for a particular owner means the persisted identity no longer exists. */
    fun readReminderTodos(selected: Set<String>, discover: Boolean,
        callback: (Result<Map<String, Result<List<TodoItem>?>>>) -> Unit) = load { result ->
        callback(result.map { states ->
            val owners = if (discover) selected + states.filterValues { it.todos.isNotEmpty() }.keys else selected
            owners.associateWith { Result.success(states[it]?.todos) }
        })
    }
    fun loadOwner(owner: String, callback: (Result<ProductivityState>) -> Unit)
    // Apply edits to trusted storage in admission order. Deliver outcomes in the same order on the main thread.
    fun edit(owner: String, change: (ProductivityState) -> ProductivityState, callback: (ProductivityWrite) -> Unit)
    fun close()
}

/** Commands, visible state and listeners are main-thread confined. The Store owns persistence order. */
class ProductivitySource(private val store: ProductivityStore, private val clock: ProductivityClock) {
    private val states = mutableMapOf<String, ProductivityState>()
    // Timer anchors are accessed by the admitted Store edits and the main-thread display.
    private val deadlines = mutableMapOf<String, MutableMap<TimerState, Long>>()
    private val writes = mutableMapOf<String, Int>()
    private val untrusted = mutableSetOf<String>()
    private val writeErrors = mutableSetOf<String>()
    private val reloading = mutableSetOf<String>()
    private val listeners = mutableMapOf<String, MutableSet<() -> Unit>>()
    private val completing = mutableSetOf<Pair<String, String>>()
    private var closed = false
    var ready = false; private set
    var error = false; private set
    init {
        store.load { result ->
            if (!closed) {
                result.onSuccess { loaded ->
                    states.putAll(loaded)
                    loaded.forEach { (id, state) -> rememberTimer(id, state.timer) }
                    ready = true
                }.onFailure { error = true }
                listeners.values.flatMap { it.toList() }.forEach { it() }
            }
        }
    }
    fun state(owner: String): ProductivityState {
        val state = states[owner] ?: ProductivityState()
        if (state.timer.status != TimerStatus.RUNNING) return state
        return state.copy(timer = timerAt(owner, state.timer, clock.elapsedMillis(), clock.wallMillis()))
    }

    internal fun todoOwnerIds(): List<String> = states.filterValues { it.todos.isNotEmpty() }.keys.sorted()

    private fun timerAt(owner: String, timer: TimerState, elapsed: Long, wall: Long): TimerState {
        if (timer.status != TimerStatus.RUNNING) return timer
        val deadline = synchronized(deadlines) { deadlines[owner]?.get(timer) }
        val remaining = (deadline?.minus(elapsed) ?: (timer.wallDeadline - wall).coerceAtMost(timer.duration)).coerceAtLeast(0)
        return timer.copy(remaining = remaining, status = if (remaining == 0L) TimerStatus.FINISHED else TimerStatus.RUNNING)
    }

    private fun rememberTimer(owner: String, timer: TimerState, startDeadline: Long? = null) {
        synchronized(deadlines) {
            if (timer.status == TimerStatus.RUNNING) {
                val running = deadlines.getOrPut(owner, ::mutableMapOf)
                if (startDeadline != null) running[timer] = startDeadline
                else running.getOrPut(timer) {
                    clock.elapsedMillis() + (timer.wallDeadline - clock.wallMillis()).coerceIn(0, timer.duration)
                }
            }
        }
    }

    fun subscribe(owner: String, listener: () -> Unit) { if (!closed) listeners.getOrPut(owner) { linkedSetOf() }.add(listener) }
    fun unsubscribe(owner: String, listener: () -> Unit) { listeners[owner]?.let { it.remove(listener); if (it.isEmpty()) listeners.remove(owner) } }
    fun writable(owner: String) = ready && !closed && owner !in untrusted && owner !in reloading
    fun writeFailed(owner: String) = owner in writeErrors

    private fun accept(owner: String, result: ProductivityWrite) {
        if (result.failure != null) writeErrors.add(owner) else writeErrors.remove(owner)
        val state = result.state
        if (state == null) {
            untrusted.add(owner)
            return
        }
        states[owner] = state
        untrusted.remove(owner)
        rememberTimer(owner, state.timer)
        if (owner !in writes) synchronized(deadlines) {
            deadlines[owner]?.keys?.retainAll(setOf(state.timer))
            if (deadlines[owner].isNullOrEmpty()) deadlines.remove(owner)
        }
    }

    fun reloadOwner(owner: String) {
        if (owner in untrusted) readOwner(owner)
    }

    private fun readOwner(owner: String, received: (ProductivityState?) -> Unit = {}): Boolean {
        if (closed || !ready || owner in writes || !reloading.add(owner)) return false
        store.loadOwner(owner) { result ->
            if (!closed) {
                reloading.remove(owner)
                accept(owner, ProductivityWrite(result.getOrNull(), result.exceptionOrNull()))
                notify(owner)
                received(result.getOrNull())
            }
        }
        return true
    }

    private fun update(owner: String, completed: ((ProductivityWrite) -> Unit)? = null,
        change: (ProductivityState) -> ProductivityState): Boolean {
        if (!writable(owner)) return false
        writes[owner] = writes.getOrDefault(owner, 0) + 1
        store.edit(owner, change) { result ->
            if (!closed) {
                val remaining = writes.getValue(owner) - 1
                if (remaining == 0) writes.remove(owner) else writes[owner] = remaining
                accept(owner, result)
                completed?.invoke(result)
                notify(owner)
            }
        }
        return true
    }
    private fun notify(owner: String) { listeners[owner]?.toList()?.forEach { it() } }
    fun addTodo(owner: String, text: String, plan: TodoPlan = TodoPlan()) {
        if (text.isBlank()) return
        saveTodo(prepareTodo(owner, text, plan)) {}
    }
    fun editTodo(owner: String, id: String, text: String, plan: TodoPlan? = null, expected: TodoItem? = null) {
        if (text.isBlank()) return
        val before = expected ?: state(owner).todos.firstOrNull { it.id == id } ?: return
        check(before.id == id)
        saveTodo(prepareTodo(owner, text, plan ?: before.plan, before)) {}
    }

    internal fun prepareTodo(owner: String, text: String, plan: TodoPlan = TodoPlan(), before: TodoItem? = null): TodoSaveRequest {
        require(text.isNotBlank()) { "任务正文不能为空" }
        val normalized = if (before?.text == text) text else checkedTodoText(text.trim())
        val after = if (before == null) {
            TodoItem(UUID.randomUUID().toString(), normalized, plan = plan.copy(occurrence = 0))
        } else {
            val updated = before.plan.edited(plan)
            before.copy(text = normalized, completed = before.completed && !updated.activeRepeat, plan = updated)
        }
        return TodoSaveRequest(owner, before, after)
    }

    internal fun saveTodo(request: TodoSaveRequest, received: (LocalSaveResult) -> Unit): Boolean =
        update(request.owner, completed = { result ->
            received(saveResult(request.owner, result) { inspectTodo(request, it, SAVE_FAILED) })
        }) { state ->
            val before = request.before
            val after = request.after
            val current = state.todos.firstOrNull { it.id == after.id }
            if (before == null && current == after) return@update state
            if (current != before) throw LocalSaveRejected(TODO_CHANGED)
            if (before != null) state.copy(todos = state.todos.map { if (it.id == after.id) after else it })
            else {
                if (state.todos.size >= SharedProductivity.MAX_TASKS)
                    throw LocalSaveRejected("任务数量已达到上限（${SharedProductivity.MAX_TASKS} 项）。草稿已保留。")
                state.copy(todos = state.todos + after)
            }
        }

    internal fun checkTodo(request: TodoSaveRequest, received: (LocalSaveResult) -> Unit): Boolean =
        readOwner(request.owner) { state ->
            received(if (state == null) LocalSaveResult.Uncertain else
                inspectTodo(request, state, SAVE_MISSING))
        }

    private fun inspectTodo(request: TodoSaveRequest, state: ProductivityState, missing: String): LocalSaveResult {
        val current = state.todos.firstOrNull { it.id == request.after.id }
        return when (current) {
            request.after -> LocalSaveResult.Saved
            request.before -> LocalSaveResult.Failed(missing)
            else -> LocalSaveResult.Failed(TODO_CHANGED)
        }
    }
    fun completingTodo(owner: String, id: String) = (owner to id) in completing

    fun toggleTodo(owner: String, id: String, expected: TodoItem? = null, skip: Boolean = false, stop: Boolean = false) {
        if (!writable(owner)) return
        val task = state(owner).todos.firstOrNull { it.id == id } ?: return
        if (expected != null && task != expected || completingTodo(owner, id)) return
        val repeats = task.plan.repeat != TodoRepeat.NONE
        if (repeats && (expected == null || task.plan.ended && !stop) || !repeats && (skip || stop)) return
        val next = nextTodo(task, skip, stop)
        val key = owner to id
        if (repeats) completing.add(key)
        update(owner, completed = if (repeats) ({ completing.remove(key) }) else null) {
            it.copy(todos = it.todos.map { current ->
                if (current.id != id) current
                else if (expected == null && current.plan.repeat == TodoRepeat.NONE) current.copy(completed = !current.completed)
                else if (current == task) next else current
            })
        }
        if (key in completing) notify(owner)
    }

    private fun nextTodo(task: TodoItem, skip: Boolean, stop: Boolean) = when {
        stop -> task.copy(plan = task.plan.stopped())
        task.plan.repeat != TodoRepeat.NONE -> task.plan.advance(skip).let { task.copy(plan = it, completed = it.ended && !skip) }
        else -> task.copy(completed = !task.completed)
    }

    internal fun changeTodo(owner: String, before: TodoItem, action: String,
        received: (LocalSaveResult) -> Unit): Boolean {
        val after = when (action) {
            "delete" -> null
            "toggle" -> nextTodo(before, skip = false, stop = false)
            "skip" -> nextTodo(before, skip = true, stop = false)
            "stop" -> nextTodo(before, skip = false, stop = true)
            else -> error("Unknown task action")
        }
        return update(owner, completed = { result ->
            received(saveResult(owner, result) { checked ->
                val current = checked.todos.firstOrNull { it.id == before.id }
                when (current) {
                    after -> LocalSaveResult.Saved
                    before -> LocalSaveResult.Failed(SAVE_FAILED)
                    else -> LocalSaveResult.Failed(TODO_CHANGED)
                }
            })
        }) { state ->
            if (state.todos.firstOrNull { it.id == before.id } != before) throw LocalSaveRejected(TODO_CHANGED)
            state.copy(todos = state.todos.mapNotNull { if (it.id == before.id) after else it })
        }
    }

    private fun checkedTodoText(text: String) = text.also {
        val bytes = it.toByteArray(Charsets.UTF_8)
        require(bytes.size <= SharedProductivity.MAX_TASK_BYTES && bytes.toString(Charsets.UTF_8) == it && '\u0000' !in it) {
            "任务正文无效或超过 ${SharedProductivity.MAX_TASK_BYTES} UTF-8 字节"
        }
    }
    fun deleteTodo(owner: String, id: String) { update(owner) { it.copy(todos = it.todos.filterNot { task -> task.id == id }) } }
    fun saveMemo(owner: String, text: String) { update(owner) { it.copy(memo = text) } }

    internal fun saveMemo(request: MemoSaveRequest, received: (LocalSaveResult) -> Unit): Boolean =
        update(request.owner, completed = { result ->
            received(saveResult(request.owner, result) { inspectMemo(request, it.memo, SAVE_FAILED) })
        }) { state ->
            if (state.memo == request.after) return@update state
            if (state.memo != request.before) throw LocalSaveRejected(MEMO_CHANGED)
            state.copy(memo = request.after)
        }

    internal fun checkMemo(request: MemoSaveRequest, received: (LocalSaveResult) -> Unit): Boolean =
        readOwner(request.owner) { state ->
            received(if (state == null) LocalSaveResult.Uncertain else inspectMemo(request, state.memo, SAVE_MISSING))
        }

    private fun inspectMemo(request: MemoSaveRequest, current: String, missing: String): LocalSaveResult = when (current) {
        request.after -> LocalSaveResult.Saved
        request.before -> LocalSaveResult.Failed(missing)
        else -> LocalSaveResult.Failed(MEMO_CHANGED)
    }

    private fun saveResult(owner: String, result: ProductivityWrite, inspect: (ProductivityState) -> LocalSaveResult): LocalSaveResult {
        val rejection = result.failure as? LocalSaveRejected
        val outcome = when {
            result.state == null -> LocalSaveResult.Uncertain
            rejection != null -> LocalSaveResult.Failed(rejection.message.orEmpty())
            result.failure == null -> LocalSaveResult.Saved
            else -> inspect(result.state)
        }
        if (outcome == LocalSaveResult.Saved) writeErrors.remove(owner)
        return outcome
    }

    fun configureTimer(owner: String, duration: Long) {
        if (duration !in 1_000..86_400_000) return
        update(owner) { it.copy(timer = TimerState(duration)) }
    }
    fun startTimer(owner: String) {
        val elapsed = clock.elapsedMillis()
        val wall = clock.wallMillis()
        update(owner) {
            val timer = timerAt(owner, it.timer, elapsed, wall)
            if (timer.status == TimerStatus.RUNNING) it else {
                val remaining = if (timer.status == TimerStatus.PAUSED) timer.remaining else timer.duration
                val running = timer.copy(remaining = remaining, status = TimerStatus.RUNNING, wallDeadline = wall + remaining)
                rememberTimer(owner, running, elapsed + remaining)
                it.copy(timer = running)
            }
        }
    }
    fun pauseTimer(owner: String) {
        val elapsed = clock.elapsedMillis()
        val wall = clock.wallMillis()
        update(owner) {
            val timer = timerAt(owner, it.timer, elapsed, wall)
            if (timer.status != TimerStatus.RUNNING) it else
                it.copy(timer = timer.copy(status = TimerStatus.PAUSED, wallDeadline = 0))
        }
    }
    fun resetTimer(owner: String) { update(owner) { it.copy(timer = TimerState(it.timer.duration)) } }
    fun close() { if (!closed) { closed = true; listeners.clear(); store.close() } }
}
