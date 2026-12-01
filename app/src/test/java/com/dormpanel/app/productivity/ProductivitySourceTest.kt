package com.dormpanel.app.productivity

import com.dormpanel.app.schedule.ProductivityDate
import com.dormpanel.app.schedule.TodoPlan
import com.dormpanel.app.schedule.TodoRepeat
import org.junit.Assert.*
import org.junit.Test

class ProductivitySourceTest {
    private class Clock(var wall: Long = 100_000, var elapsed: Long = 5000) : ProductivityClock {
        override fun wallMillis() = wall
        override fun elapsedMillis() = elapsed
        fun advance(ms: Long) { wall += ms; elapsed += ms }
    }
    private class Store : ProductivityStore {
        val rows = mutableMapOf<String, ProductivityState>()
        var writes = 0
        var loadCallback: ((Result<Map<String, ProductivityState>>) -> Unit)? = null
        data class Edit(val owner: String, val change: (ProductivityState) -> ProductivityState,
            val callback: (ProductivityWrite) -> Unit)
        val pending = ArrayDeque<Edit>()
        var delayEdits = false
        var delayLoad = false
        var ownerReadFails = false
        override fun load(callback: (Result<Map<String, ProductivityState>>) -> Unit) {
            if (delayLoad) loadCallback = callback else callback(Result.success(rows.toMap()))
        }
        override fun loadOwner(owner: String, callback: (Result<ProductivityState>) -> Unit) {
            callback(if (ownerReadFails) Result.failure(IllegalStateException("read")) else Result.success(row(owner)))
        }
        fun row(owner: String) = rows[owner] ?: ProductivityState()
        override fun edit(owner: String, change: (ProductivityState) -> ProductivityState, callback: (ProductivityWrite) -> Unit) {
            pending.addLast(Edit(owner, change, callback))
            if (!delayEdits) finish()
        }
        fun finish(commit: Boolean = true, reportFailure: Boolean = !commit, notify: Boolean = true): () -> Unit {
            val (owner, change, callback) = pending.removeFirst()
            var failure: Throwable? = if (reportFailure) IllegalStateException("write") else null
            if (commit) {
                val before = row(owner)
                runCatching { change(before) }.onSuccess { next ->
                    if (next != before) { rows[owner] = next; writes++ }
                }.onFailure { failure = it }
            }
            val result = ProductivityWrite(row(owner).takeUnless { failure != null && ownerReadFails }, failure)
            return { callback(result) }.also { if (notify) it() }
        }
        override fun close() = Unit
    }

    @Test fun todoRequestsReportTheirOwnDeferredResultIncludingLimitAndVersionConflict() {
        val max = com.dormpanel.app.schedule.SharedProductivity.MAX_TASKS
        val existing = TodoItem("existing", "旧版本")
        val store = Store().apply {
            rows["a"] = ProductivityState(listOf(existing))
            rows["full"] = ProductivityState(List(max) { TodoItem("task-$it", "满") })
            delayEdits = true
        }
        val source = ProductivitySource(store, Clock())
        val results = mutableListOf<Pair<String, LocalSaveResult>>()
        fun save(request: TodoSaveRequest, key: String) = source.saveTodo(request) { results += key to it }
        val add = source.prepareTodo("a", "新增")
        assertTrue(save(add, "add"))
        assertTrue(save(source.prepareTodo("full", "溢出"), "limit"))
        assertTrue(save(source.prepareTodo("a", "新版本", before = existing), "new-edit"))
        assertTrue(save(source.prepareTodo("a", "过期草稿", before = existing), "old-edit"))
        assertTrue(results.isEmpty())
        assertEquals(listOf(existing), source.state("a").todos)
        repeat(4) { store.finish() }
        assertEquals(listOf("add", "limit", "new-edit", "old-edit"), results.map { it.first })
        assertEquals(LocalSaveResult.Saved, results[0].second)
        assertTrue((results[1].second as LocalSaveResult.Failed).message.contains("$max"))
        assertEquals(LocalSaveResult.Saved, results[2].second)
        assertTrue((results[3].second as LocalSaveResult.Failed).message.contains("任务已变化"))
        assertEquals(listOf("新版本", "新增"), store.row("a").todos.map { it.text })
    }

    @Test fun todoUnknownCommitRequiresReadbackAndSameCreationIdentityCannotDuplicate() {
        val store = Store().apply { delayEdits = true; ownerReadFails = true }
        val source = ProductivitySource(store, Clock())
        val request = source.prepareTodo("a", "需核对", TodoPlan(ProductivityDate("2024-01-31"), repeat = TodoRepeat.MONTHLY))
        val results = mutableListOf<LocalSaveResult>()
        assertTrue(source.saveTodo(request, results::add))
        store.finish(commit = true, reportFailure = true)
        assertEquals(listOf(LocalSaveResult.Uncertain), results)
        assertFalse(source.saveTodo(request, results::add))
        assertTrue(store.pending.isEmpty())
        assertTrue(source.checkTodo(request, results::add))
        assertEquals(LocalSaveResult.Uncertain, results.last())
        store.ownerReadFails = false
        assertTrue(source.checkTodo(request, results::add))
        assertEquals(LocalSaveResult.Saved, results.last())
        assertTrue(source.saveTodo(request, results::add))
        store.finish()
        assertEquals(listOf(request.after), store.row("a").todos)
        assertEquals(LocalSaveResult.Saved, results.last())
        val recovered = source.prepareTodo("b", "首次回读确认")
        assertTrue(source.saveTodo(recovered, results::add))
        store.finish(commit = true, reportFailure = true)
        assertEquals(LocalSaveResult.Saved, results.last())
        assertFalse(source.writeFailed("b"))
    }

    @Test fun todoMissingAfterReadbackAllowsRetryAndDropLateReceiptAfterClose() {
        val store = Store().apply { delayEdits = true; ownerReadFails = true }
        val source = ProductivitySource(store, Clock())
        val request = source.prepareTodo("a", "未保存")
        val results = mutableListOf<LocalSaveResult>()
        assertTrue(source.saveTodo(request, results::add))
        store.finish(commit = false)
        assertEquals(LocalSaveResult.Uncertain, results.single())
        store.ownerReadFails = false
        assertTrue(source.checkTodo(request, results::add))
        assertTrue(results.last() is LocalSaveResult.Failed)
        assertTrue(source.saveTodo(request, results::add))
        val late = store.finish(notify = false)
        source.close()
        late()
        assertEquals(2, results.size)
        assertEquals(listOf(request.after), ProductivitySource(store, Clock()).state("a").todos)
    }
    @Test fun todoCommandsAreIndependentOrderedAndPersisted() {
        val store = Store(); val clock = Clock(); val source = ProductivitySource(store, clock)
        source.addTodo("a", "  "); assertEquals(0, store.writes)
        source.addTodo("a", " first "); source.addTodo("a", "second"); source.addTodo("b", "separate")
        val first = source.state("a").todos.first()
        assertEquals("first", first.text)
        source.toggleTodo("a", first.id); assertTrue(source.state("a").todos.first().completed)
        source.toggleTodo("a", first.id); assertFalse(source.state("a").todos.first().completed)
        source.editTodo("a", first.id, " changed "); source.editTodo("a", first.id, " ")
        assertEquals(listOf("changed", "second"), source.state("a").todos.map { it.text })
        source.close()
        val restored = ProductivitySource(store, clock)
        assertEquals(listOf("changed", "second"), restored.state("a").todos.map { it.text })
        restored.deleteTodo("a", first.id)
        assertEquals(listOf("second"), restored.state("a").todos.map { it.text })
        assertEquals("separate", restored.state("b").todos.single().text)
    }
    @Test fun memoMultilineSaveCancelAndClear() {
        val store = Store(); val source = ProductivitySource(store, Clock())
        source.saveMemo("a", "line 1\nline 2"); source.saveMemo("b", "other")
        // An editor draft is never sent to the source until Save.
        val draft = source.state("a").memo + "discarded"
        assertNotEquals(draft, source.state("a").memo)
        source.close()
        val restored = ProductivitySource(store, Clock())
        assertEquals("line 1\nline 2", restored.state("a").memo)
        restored.saveMemo("a", ""); assertEquals("", restored.state("a").memo)
        assertEquals("other", restored.state("b").memo)
    }

    @Test fun memoClearPublishesOnlyAfterSuccessfulReceiptAndKeepsOriginalOnFailure() {
        val before = "原文\n第二行"
        val store = Store().apply { rows["a"] = ProductivityState(memo = before); delayEdits = true }
        val source = ProductivitySource(store, Clock())
        val request = MemoSaveRequest("a", before, "")
        val results = mutableListOf<LocalSaveResult>()
        assertTrue(source.saveMemo(request, results::add))
        assertTrue(results.isEmpty())
        store.finish(commit = false)
        assertTrue(results.single() is LocalSaveResult.Failed)
        assertEquals(before, source.state("a").memo)
        assertEquals(before, store.row("a").memo)
        assertTrue(source.saveMemo(request, results::add))
        val receipt = store.finish(notify = false)
        assertEquals("", store.row("a").memo)
        assertEquals(before, source.state("a").memo)
        receipt()
        assertEquals(LocalSaveResult.Saved, results.last())
        assertEquals("", source.state("a").memo)
    }

    @Test fun memoUncertainWriteUsesReadbackAndRejectsAnInterveningEdit() {
        val request = MemoSaveRequest("a", "旧正文", "准备保存\n第二行")
        for (current in listOf(request.after, request.before, "其他操作的正文")) {
            val store = Store().apply {
                rows["a"] = ProductivityState(memo = request.before)
                delayEdits = true
                ownerReadFails = true
            }
            val source = ProductivitySource(store, Clock())
            val results = mutableListOf<LocalSaveResult>()
            assertTrue(source.saveMemo(request, results::add))
            store.finish(commit = current == request.after, reportFailure = true)
            assertEquals(LocalSaveResult.Uncertain, results.single())
            assertFalse(source.saveMemo(request, results::add))
            assertTrue(store.pending.isEmpty())
            assertTrue(source.checkMemo(request, results::add))
            assertEquals(LocalSaveResult.Uncertain, results.last())
            assertFalse(source.writable("a"))
            store.rows["a"] = ProductivityState(memo = current)
            store.ownerReadFails = false
            val writes = store.writes
            assertTrue(source.checkMemo(request, results::add))
            assertEquals(writes, store.writes)
            assertEquals(current, source.state("a").memo)
            when (current) {
                request.after -> assertEquals(LocalSaveResult.Saved, results.last())
                request.before -> {
                    assertTrue((results.last() as LocalSaveResult.Failed).message.contains("尚未保存"))
                    assertTrue(source.saveMemo(request, results::add))
                    store.finish()
                    assertEquals(LocalSaveResult.Saved, results.last())
                    assertEquals(request.after, store.row("a").memo)
                }
                else -> {
                    assertTrue((results.last() as LocalSaveResult.Failed).message.contains("其他操作修改"))
                    assertTrue(source.saveMemo(request, results::add))
                    store.finish()
                    assertTrue(results.last() is LocalSaveResult.Failed)
                    assertEquals(current, store.row("a").memo)
                }
            }
        }
    }

    @Test fun memoLateReceiptAfterCloseLeavesTheReplacementSourceInCharge() {
        val store = Store().apply { delayEdits = true }
        val source = ProductivitySource(store, Clock())
        val results = mutableListOf<LocalSaveResult>()
        assertTrue(source.saveMemo(MemoSaveRequest("a", "", "保存的正文"), results::add))
        val receipt = store.finish(notify = false)
        source.close()
        receipt()
        assertTrue(results.isEmpty())
        assertEquals("", source.state("a").memo)
        assertEquals("保存的正文", ProductivitySource(store, Clock()).state("a").memo)
    }
    @Test fun timerPauseResumeResetExpiryAndIndependentOwners() {
        val clock = Clock(); val store = Store(); val source = ProductivitySource(store, clock)
        assertEquals(TimerStatus.READY, source.state("a").timer.status)
        assertEquals(0, store.writes)
        source.configureTimer("a", 10_000); source.configureTimer("b", 20_000)
        source.startTimer("a"); source.startTimer("b"); clock.advance(3000)
        source.pauseTimer("a"); clock.advance(4000)
        assertEquals(7000L, source.state("a").timer.remaining)
        assertEquals(13000L, source.state("b").timer.remaining)
        source.startTimer("a"); clock.advance(2000)
        assertEquals(5000L, source.state("a").timer.remaining)
        source.resetTimer("b"); assertEquals(TimerStatus.READY, source.state("b").timer.status)
        clock.advance(5000); assertEquals(TimerStatus.FINISHED, source.state("a").timer.status)
        source.resetTimer("a"); assertEquals(10000L, source.state("a").timer.remaining)
    }
    @Test fun monotonicWithinProcessWallDeadlineOnRecreationAndNoTickWrites() {
        val clock = Clock(); val store = Store(); var source = ProductivitySource(store, clock)
        source.configureTimer("a", 10_000); source.startTimer("a")
        val writes = store.writes
        repeat(4) { clock.advance(1000); source.state("a") }
        assertEquals(writes, store.writes)
        clock.wall += 3000
        assertEquals(6000L, source.state("a").timer.remaining)
        source.close(); source = ProductivitySource(store, clock)
        assertEquals(3000L, source.state("a").timer.remaining)
        source.close(); clock.advance(4000); source = ProductivitySource(store, clock)
        assertEquals(TimerStatus.FINISHED, source.state("a").timer.status)
        assertEquals(writes, store.writes)
    }
    @Test fun ownerNotificationsAndLateCallbacksAreSafe() {
        val store = Store(); val source = ProductivitySource(store, Clock())
        var a = 0; var b = 0
        source.subscribe("a") { a++ }; source.subscribe("b") { b++ }
        source.saveMemo("a", "note"); assertEquals(1, a); assertEquals(0, b)
        store.delayEdits = true
        source.saveMemo("a", "admitted")
        val late = store.finish(notify = false)
        source.close(); late()
        source.saveMemo("a", "closed"); assertEquals(1, a); assertFalse(source.error)
        val delayed = Store().apply { delayLoad = true }
        val closed = ProductivitySource(delayed, Clock()); closed.subscribe("a") { a++ }; closed.close()
        delayed.loadCallback!!(Result.success(mapOf("a" to ProductivityState(memo = "late"))))
        assertFalse(closed.ready); assertEquals(1, a)
    }

    private val recurring = TodoItem("repeat", "月末", plan = TodoPlan(ProductivityDate("2024-01-31"), repeat = TodoRepeat.MONTHLY))

    @Test fun repeatingTodoPublishesOnlyAfterCommitAndRejectsOldClick() {
        val store = Store().apply { rows["a"] = ProductivityState(listOf(recurring)); delayEdits = true }
        val source = ProductivitySource(store, Clock())
        source.toggleTodo("a", recurring.id, recurring)
        source.toggleTodo("a", recurring.id, recurring)
        assertTrue(source.completingTodo("a", recurring.id))
        assertEquals(1, store.pending.size)
        val receipt = store.finish(notify = false)
        assertEquals(1, store.row("a").todos.single().plan.occurrence)
        assertEquals(recurring, source.state("a").todos.single())
        receipt()
        assertFalse(source.completingTodo("a", recurring.id))
        assertEquals(1, source.state("a").todos.single().plan.occurrence)
        source.toggleTodo("a", recurring.id, recurring)
        assertTrue(store.pending.isEmpty())
        source.close()
        assertEquals(store.row("a"), ProductivitySource(store, Clock()).state("a"))
    }

    @Test fun failedRepeatCannotLeakIntoQueuedEditsAndOtherOwnersRemainIndependent() {
        val store = Store().apply { rows["a"] = ProductivityState(listOf(recurring)); delayEdits = true }
        val source = ProductivitySource(store, Clock())
        source.toggleTodo("a", recurring.id, recurring)
        source.saveMemo("b", "second owner")
        source.saveMemo("a", "durable memo")
        source.addTodo("a", "independent task")
        source.configureTimer("a", 20_000)
        val failed = store.finish(commit = false, notify = false)
        val other = store.finish(notify = false)
        val memo = store.finish(notify = false)
        assertEquals("durable memo", store.row("a").memo)
        failed()
        assertEquals(recurring, source.state("a").todos.single())
        assertTrue(source.writeFailed("a"))
        assertFalse(source.writeFailed("b"))
        other()
        memo()
        repeat(2) { store.finish() }
        assertEquals(recurring, store.row("a").todos.first())
        assertEquals(listOf("月末", "independent task"), source.state("a").todos.map { it.text })
        assertEquals("durable memo", source.state("a").memo)
        assertEquals(20_000L, source.state("a").timer.duration)
        assertEquals("second owner", source.state("b").memo)
        source.toggleTodo("a", recurring.id, recurring)
        store.finish()
        source.close()
        val reopened = ProductivitySource(store, Clock())
        assertEquals(1, reopened.state("a").todos.first().plan.occurrence)
        assertEquals("durable memo", reopened.state("a").memo)
    }

    @Test fun uncertainWriteBlocksUntilReadbackAndLateReceiptCannotChangeClosedSource() {
        val store = Store().apply { rows["a"] = ProductivityState(listOf(recurring)); delayEdits = true; ownerReadFails = true }
        val source = ProductivitySource(store, Clock())
        source.toggleTodo("a", recurring.id, recurring)
        store.finish(commit = true, reportFailure = true)
        assertEquals(recurring, source.state("a").todos.single())
        assertFalse(source.writable("a"))
        source.reloadOwner("a")
        source.toggleTodo("a", recurring.id, recurring)
        assertTrue(store.pending.isEmpty())
        store.ownerReadFails = false
        source.reloadOwner("a")
        assertTrue(source.writable("a"))
        val actual = source.state("a").todos.single()
        assertEquals(1, actual.plan.occurrence)
        source.toggleTodo("a", recurring.id, actual)
        val late = store.finish(notify = false)
        source.close()
        val replacement = ProductivitySource(store, Clock())
        late()
        assertEquals(1, source.state("a").todos.single().plan.occurrence)
        assertEquals(2, replacement.state("a").todos.single().plan.occurrence)
    }
    @Test fun displayTickerNeverSchedulesIdleAndCancelsHiddenOrDetachedWork() {
        val pending = mutableSetOf<Runnable>(); var renders = 0; var delay = 0L
        val ticker = CountdownDisplayTicker({ task, ms -> pending += task; delay = ms }, { pending -= it }) { renders++ }
        listOf(TimerStatus.READY, TimerStatus.PAUSED, TimerStatus.FINISHED).forEach { ticker.update(true, it, 9000); assertTrue(pending.isEmpty()) }
        ticker.update(true, TimerStatus.RUNNING, 9500)
        assertEquals(500L, delay); assertEquals(1, pending.size)
        val late = pending.single()
        ticker.update(false, TimerStatus.RUNNING, 9000)
        assertTrue(pending.isEmpty()); late.run(); assertEquals(0, renders)
        ticker.update(true, TimerStatus.RUNNING, 8000)
        assertEquals(1000L, delay); ticker.stop(); assertTrue(pending.isEmpty())
        ticker.update(true, TimerStatus.RUNNING, 1000)
        pending.single().run(); assertEquals(1, renders)
    }
    @Test fun loadFailureDoesNotOverwriteExistingStorage() {
        val store = Store().apply { delayLoad = true }; val source = ProductivitySource(store, Clock())
        source.saveMemo("a", "too early"); assertEquals(0, store.writes)
        store.loadCallback!!(Result.failure(Exception("disk")))
        source.saveMemo("a", "unavailable"); assertEquals(0, store.writes); assertTrue(source.error)
    }
}
