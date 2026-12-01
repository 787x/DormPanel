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
interface ProductivityStore {
    fun load(callback: (Result<Map<String, ProductivityState>>) -> Unit)
    fun save(owner: String, state: ProductivityState, callback: (Result<Unit>) -> Unit)
    fun close()
}

/** Main-thread confined commands and listeners. Store completions must use that same thread.
 * No scheduler: only a visible card requests countdown display updates. */
class ProductivitySource(private val store: ProductivityStore, private val clock: ProductivityClock) {
    private val states = mutableMapOf<String, ProductivityState>()
    private val deadlines = mutableMapOf<String, Long>()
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
                    loaded.forEach { (id, state) ->
                        if (state.timer.status == TimerStatus.RUNNING) deadlines[id] = clock.elapsedMillis() +
                            (state.timer.wallDeadline - clock.wallMillis()).coerceIn(0, state.timer.duration)
                    }
                    ready = true
                }.onFailure { error = true }
                listeners.values.flatMap { it.toList() }.forEach { it() }
            }
        }
    }
    fun state(owner: String): ProductivityState {
        val state = states[owner] ?: ProductivityState()
        if (state.timer.status != TimerStatus.RUNNING) return state
        val remaining = ((deadlines[owner] ?: clock.elapsedMillis()) - clock.elapsedMillis()).coerceAtLeast(0)
        return state.copy(timer = state.timer.copy(remaining = remaining,
            status = if (remaining == 0L) TimerStatus.FINISHED else TimerStatus.RUNNING))
    }
    fun subscribe(owner: String, listener: () -> Unit) { if (!closed) listeners.getOrPut(owner) { linkedSetOf() }.add(listener) }
    fun unsubscribe(owner: String, listener: () -> Unit) { listeners[owner]?.let { it.remove(listener); if (it.isEmpty()) listeners.remove(owner) } }
    private fun update(owner: String, saved: (() -> Unit)? = null, change: (ProductivityState) -> ProductivityState) {
        if (closed || !ready) return
        val before = state(owner)
        val next = change(before)
        if (next == before) return
        states[owner] = next
        store.save(owner, next) { result ->
            if (!closed) {
                if (result.isFailure) error = true
                saved?.invoke()
                if (saved != null || result.isFailure) notify(owner)
            }
        }
        notify(owner)
    }
    private fun notify(owner: String) { listeners[owner]?.toList()?.forEach { it() } }
    fun addTodo(owner: String, text: String, plan: TodoPlan = TodoPlan()) {
        if (text.isBlank()) return
        val normalized = checkedTodoText(text.trim())
        update(owner) {
            require(it.todos.size < SharedProductivity.MAX_TASKS) { "任务条数超过预算" }
            it.copy(todos = it.todos + TodoItem(UUID.randomUUID().toString(), normalized, plan = plan.copy(occurrence = 0)))
        }
    }
    fun editTodo(owner: String, id: String, text: String, plan: TodoPlan? = null, expected: TodoItem? = null) {
        if (text.isBlank()) return
        update(owner) {
            if (expected != null) check(it.todos.any { task -> task == expected }) { "任务已变化，请重新读取" }
            it.copy(todos = it.todos.map { task ->
                if (task.id != id) task else {
                    val updated = task.plan.edited(plan ?: task.plan)
                    val body = if (text == task.text) task.text else checkedTodoText(text.trim())
                    task.copy(text = body, completed = task.completed && updated.repeat == TodoRepeat.NONE, plan = updated)
                }
            })
        }
    }
    fun completingTodo(owner: String, id: String) = (owner to id) in completing

    fun toggleTodo(owner: String, id: String, expected: TodoItem? = null) {
        if (closed || !ready) return
        val task = state(owner).todos.firstOrNull { it.id == id } ?: return
        if (expected != null && task != expected || completingTodo(owner, id)) return
        val repeats = task.plan.repeat != TodoRepeat.NONE
        if (repeats && expected == null) return
        val next = if (repeats) task.copy(plan = task.plan.advance()) else task.copy(completed = !task.completed)
        val key = owner to id
        if (repeats) completing.add(key)
        update(owner, saved = if (repeats) ({ completing.remove(key) }) else null) {
            it.copy(todos = it.todos.map { current -> if (current.id == id) next else current })
        }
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
        update(owner) { deadlines.remove(owner); it.copy(timer = TimerState(duration)) }
    }
    fun startTimer(owner: String) = update(owner) {
        if (it.timer.status == TimerStatus.RUNNING) it else {
            val remaining = if (it.timer.status == TimerStatus.PAUSED) it.timer.remaining else it.timer.duration
            deadlines[owner] = clock.elapsedMillis() + remaining
            it.copy(timer = it.timer.copy(remaining = remaining, status = TimerStatus.RUNNING, wallDeadline = clock.wallMillis() + remaining))
        }
    }
    fun pauseTimer(owner: String) = update(owner) {
        if (it.timer.status != TimerStatus.RUNNING) it else {
            deadlines.remove(owner); it.copy(timer = it.timer.copy(status = TimerStatus.PAUSED, wallDeadline = 0))
        }
    }
    fun resetTimer(owner: String) = update(owner) { deadlines.remove(owner); it.copy(timer = TimerState(it.timer.duration)) }
    fun close() { if (!closed) { closed = true; listeners.clear(); store.close() } }
}
