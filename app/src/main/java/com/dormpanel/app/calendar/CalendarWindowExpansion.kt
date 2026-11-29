package com.dormpanel.app.calendar

import com.dormpanel.app.icloud.CalDavFailure
import com.dormpanel.app.icloud.CalDavProblem
import com.dormpanel.app.icloud.ExpansionBudget
import com.dormpanel.app.icloud.MAX_EXPANSION_DATE_CHECKS
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.createCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Rotate through sources at recurrence-period boundaries on the existing window worker. */
internal fun <S, T : Any> expandCalendarWindow(
    sources: List<S>,
    expand: suspend (S, ExpansionBudget) -> T,
): List<T?> {
    val results = MutableList<T?>(sources.size) { null }
    val ready = ArrayDeque<Continuation<Unit>>()
    var remaining = MAX_EXPANSION_DATE_CHECKS
    var turnRemaining = 0L
    sources.forEachIndexed { index, source ->
        val work: suspend () -> T = {
            expand(source, ExpansionBudget(reserveDates = { days ->
                if (days > turnRemaining && days <= remaining) {
                    suspendCoroutine<Unit> { ready.addLast(it) }
                }
                if (days > remaining) throw CalDavFailure(CalDavProblem.CAPACITY)
                remaining -= days
                turnRemaining -= days
            }))
        }
        ready.addLast(work.createCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { results[index] = result.getOrNull() }
        }))
    }
    while (ready.isNotEmpty()) {
        val next = ready.removeFirst()
        // A lone source can consume the remainder without queueing further turns.
        turnRemaining = if (ready.isEmpty()) remaining else minOf(remaining, 4_096L)
        next.resume(Unit)
    }
    return results
}
