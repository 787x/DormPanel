package com.dormpanel.app.f1

import android.os.Handler
import android.os.Looper

/** Owns UI subscriptions and a bounded refresh operation for the currently rendered target. */
internal class F1Subscriptions(private val repository: F1Repository, private val render: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val queries = linkedMapOf<F1Query, AutoCloseable>()
    private val years = linkedMapOf<Int, AutoCloseable>()
    private var active = false
    private var target: Any? = null
    private var session: Refresh? = null
    private var feedback: String? = null
    private val redraw = Runnable { if (active) render() }
    private val expire = Runnable {
        if (session != null) {
            endRefresh("本次刷新已超时")
            render()
        }
    }
    private val invalidate: () -> Unit = {
        if (active) {
            handler.removeCallbacks(redraw)
            handler.post(redraw)
        }
    }

    private class Refresh {
        val submitted = mutableMapOf<F1Query, MutableSet<F1RefreshEvidence?>>()
        var queryCount = 0
        val seenYears = mutableSetOf<Int>()
        val pendingQueries = mutableSetOf<F1Query>()
        val pendingYears = mutableSetOf<Int>()
        var successes = 0
        var failures = 0
    }

    fun activate() {
        if (active) return
        active = true
        repository.calendar.addStatusListener(invalidate)
    }

    fun bind(wantedYears: Set<Int>, wantedQueries: Set<F1Query>, refreshTarget: Any? = null) {
        if (!active) return
        if (target != refreshTarget) {
            endRefresh()
            target = refreshTarget
        }
        // Acquire first so changing year does not transiently deactivate the calendar service.
        wantedYears.forEach { year -> years.getOrPut(year) { repository.calendar.observeSeason(year) } }
        val requiredQueries = wantedQueries + repository.validationQueries(wantedQueries, queries.keys)
        requiredQueries.forEach { query -> queries.getOrPut(query) { repository.watch(query, invalidate) } }
        session?.let { request ->
            collectResponses(request)
            val removedQueries = request.pendingQueries - requiredQueries
            val removedYears = request.pendingYears - wantedYears
            repository.cancelRefresh(request, removedQueries, removedYears)
            request.pendingQueries.removeAll(removedQueries)
            request.pendingYears.removeAll(removedYears)
        }
        (years.keys - wantedYears).forEach { years.remove(it)?.close() }
        (queries.keys - requiredQueries).forEach { queries.remove(it)?.close() }
        advance()
    }

    fun refresh(): Boolean {
        if (!active || (queries.isEmpty() && years.isEmpty())) return false
        if (session == null) {
            feedback = null
            session = Refresh()
            handler.postDelayed(expire, 2 * 60 * 60_000L)
            advance()
        }
        return true
    }

    private fun advance() {
        val request = session ?: return
        val newQueries = queries.keys.filter { query ->
            if (!query.supported || query in request.pendingQueries) return@filter false
            val proofs = request.submitted.getOrPut(query, ::mutableSetOf)
            val proof = repository.refreshEvidence(query)
            (proof != null || proofs.isEmpty()) && proofs.add(proof)
        }.toSet()
        val newYears = years.keys.filter { repository.calendar.canRefresh(it) && request.seenYears.add(it) }.toSet()
        request.queryCount += newQueries.size
        if (request.queryCount + request.seenYears.size > 96) {
            endRefresh("已达到本次刷新查询上限")
            return
        }
        request.pendingQueries += newQueries
        request.pendingYears += newYears
        if (newQueries.isNotEmpty() || newYears.isNotEmpty()) {
            repository.refresh(newQueries, newYears, request)
        }
        collectResponses(request)
        // This runs after the page has rendered and bound any dependencies from the
        // latest responses. A completed parent alone never closes the operation.
        if (request.pendingQueries.isEmpty() && request.pendingYears.isEmpty()) {
            endRefresh(when {
                request.failures > 0 && request.successes > 0 -> "部分数据已刷新"
                request.failures > 0 -> F1RefreshStatus.FAILED.label
                request.successes > 0 -> "当前内容已完成刷新"
                else -> "没有可刷新的数据"
            })
        }
    }

    private fun collectResponses(request: Refresh) {
        fun terminal(status: F1RefreshStatus?): Boolean = when (status) {
            F1RefreshStatus.SUCCESS -> { request.successes++; true }
            F1RefreshStatus.FAILED, F1RefreshStatus.CANCELLED -> { request.failures++; true }
            else -> false
        }
        request.pendingQueries.removeAll { terminal(repository.refreshStatus(it)) }
        request.pendingYears.removeAll { terminal(repository.calendar.refreshStatus(it)) }
    }

    fun refreshSummary(): String? {
        val request = session ?: return feedback
        val states = request.pendingYears.mapNotNull(repository.calendar::refreshStatus) +
            request.pendingQueries.mapNotNull(repository::refreshStatus)
        val progress = listOf(F1RefreshStatus.READING, F1RefreshStatus.BACKOFF, F1RefreshStatus.NETWORK,
            F1RefreshStatus.RUNNING, F1RefreshStatus.QUEUED).firstOrNull { it in states } ?: F1RefreshStatus.QUEUED
        return if (request.successes > 0) "部分已取得 · " + progress.label else progress.label
    }

    fun endRefresh(message: String? = null) {
        feedback = message
        handler.removeCallbacks(expire)
        val request = session ?: return
        session = null
        repository.cancelRefresh(request, request.pendingQueries, request.pendingYears)
    }

    fun release() {
        if (!active) return
        active = false
        repository.calendar.removeStatusListener(invalidate)
        endRefresh()
        queries.values.forEach(AutoCloseable::close)
        years.values.forEach(AutoCloseable::close)
        queries.clear()
        years.clear()
        target = null
        handler.removeCallbacks(redraw)
    }
}
