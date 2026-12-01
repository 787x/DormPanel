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

interface ProductivityStore {
    fun load(callback: (Result<Map<String, ProductivityState>>) -> Unit)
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
        if (closed || owner !in untrusted || owner in writes || !reloading.add(owner)) return
        store.loadOwner(owner) { result ->
            if (!closed) {
                reloading.remove(owner)
                accept(owner, ProductivityWrite(result.getOrNull(), result.exceptionOrNull()))
                notify(owner)
            }
        }
    }

    private fun update(owner: String, completed: (() -> Unit)? = null, change: (ProductivityState) -> ProductivityState) {
        if (!writable(owner)) return
        writes[owner] = writes.getOrDefault(owner, 0) + 1
        store.edit(owner, change) { result ->
            if (!closed) {
                val remaining = writes.getValue(owner) - 1
                if (remaining == 0) writes.remove(owner) else writes[owner] = remaining
                completed?.invoke()
                accept(owner, result)
                notify(owner)
            }
        }
    }
    private fun notify(owner: String) { listeners[owner]?.toList()?.forEach { it() } }
    fun addTodo(owner: String, text: String, plan: TodoPlan = TodoPlan()) {
        if (text.isBlank()) return
        val normalized = checkedTodoText(text.trim())
        val task = TodoItem(UUID.randomUUID().toString(), normalized, plan = plan.copy(occurrence = 0))
        update(owner) {
            require(it.todos.size < SharedProductivity.MAX_TASKS) { "任务条数超过预算" }
            it.copy(todos = it.todos + task)
        }
    }
    fun editTodo(owner: String, id: String, text: String, plan: TodoPlan? = null, expected: TodoItem? = null) {
        if (text.isBlank()) return
        if (expected != null) check(state(owner).todos.any { it == expected }) { "任务已变化，请重新读取" }
        val normalized = if (expected?.text == text) text else checkedTodoText(text.trim())
        update(owner) {
            if (expected != null) check(it.todos.any { task -> task == expected }) { "任务已变化，请重新读取" }
            it.copy(todos = it.todos.map { task ->
                if (task.id != id) task else {
                    val updated = task.plan.edited(plan ?: task.plan)
                    val body = if (text == task.text) task.text else normalized
                    task.copy(text = body, completed = task.completed && updated.repeat == TodoRepeat.NONE, plan = updated)
                }
            })
        }
    }
    fun completingTodo(owner: String, id: String) = (owner to id) in completing

    fun toggleTodo(owner: String, id: String, expected: TodoItem? = null) {
        if (!writable(owner)) return
        val task = state(owner).todos.firstOrNull { it.id == id } ?: return
        if (expected != null && task != expected || completingTodo(owner, id)) return
        val repeats = task.plan.repeat != TodoRepeat.NONE
        if (repeats && expected == null) return
        val next = if (repeats) task.copy(plan = task.plan.advance()) else task.copy(completed = !task.completed)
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

    private fun checkedTodoText(text: String) = text.also {
        val bytes = it.toByteArray(Charsets.UTF_8)
        require(bytes.size <= SharedProductivity.MAX_TASK_BYTES && bytes.toString(Charsets.UTF_8) == it && '\u0000' !in it) {
            "任务正文无效或超过 ${SharedProductivity.MAX_TASK_BYTES} UTF-8 字节"
        }
    }
    fun deleteTodo(owner: String, id: String) = update(owner) { it.copy(todos = it.todos.filterNot { task -> task.id == id }) }
    fun saveMemo(owner: String, text: String) = update(owner) { it.copy(memo = text) }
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
    fun resetTimer(owner: String) = update(owner) { it.copy(timer = TimerState(it.timer.duration)) }
    fun close() { if (!closed) { closed = true; listeners.clear(); store.close() } }
}
