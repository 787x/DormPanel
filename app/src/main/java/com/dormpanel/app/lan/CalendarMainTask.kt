package com.dormpanel.app.lan

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Timeout and the main thread compete only for the right to start the task. */
internal class CalendarMainTask<T>(action: () -> T) : Runnable {
    sealed interface Result<out T> {
        data class Done<T>(val value: T) : Result<T>
        data object NotStarted : Result<Nothing>
        data object InProgress : Result<Nothing>
    }

    private val claimed = AtomicBoolean()
    private val future = FutureTask(action)

    override fun run() {
        if (claimed.compareAndSet(false, true)) future.run()
    }

    fun preventStart() = claimed.compareAndSet(false, true)

    fun await(timeout: Long, unit: TimeUnit): Result<T> = try {
        Result.Done(future.get(timeout, unit))
    } catch (_: TimeoutException) {
        if (preventStart()) Result.NotStarted
        else if (future.isDone) Result.Done(future.get())
        else Result.InProgress
    }
}
