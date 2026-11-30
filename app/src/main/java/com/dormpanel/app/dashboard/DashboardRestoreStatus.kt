package com.dormpanel.app.dashboard

import android.content.Context

internal enum class DashboardRestoreOutcome { SUCCESS, CANCELLED, NOT_STARTED, CONFLICT, STORAGE_FAILED }

internal data class DashboardRestoreStatus(val outcome: DashboardRestoreOutcome, val time: Long)

/** Best-effort diagnostic history. The layout transaction never depends on this preference. */
internal class DashboardRestoreHistory(context: Context) {
    private val prefs = context.getSharedPreferences("dashboard-restore-diagnostics", Context.MODE_PRIVATE)

    fun read(): DashboardRestoreStatus? = runCatching {
        val time = prefs.getLong("time", 0)
        val outcome = DashboardRestoreOutcome.entries.find { it.name == prefs.getString("outcome", null) }
        if (outcome == null || time <= 0) null else DashboardRestoreStatus(outcome, time)
    }.getOrNull()

    fun record(status: DashboardRestoreStatus) {
        runCatching { prefs.edit().putLong("time", status.time).putString("outcome", status.outcome.name).apply() }
    }
}
