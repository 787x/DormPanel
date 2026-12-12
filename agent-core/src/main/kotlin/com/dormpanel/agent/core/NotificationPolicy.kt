package com.dormpanel.agent.core

/** Pure local dispatch policy shared by the real and simulated data sources. */
internal object NotificationPolicy {
    private const val CAPACITY = 128
    private const val NORMAL_CAPACITY = 96
    private const val NORMAL_TTL = 5 * 60_000L
    private const val IMPORTANT_TTL = 30 * 60_000L

    private fun ordinary(alert: AgentAlert) = alert.kind == "COMPLETED" || alert.kind == "CANCELLED"

    fun valid(state: AgentSnapshot, now: Long): Map<String, AgentAlert> =
        state.pendingNotifications.filterValues { candidate ->
            val withinAge = now - candidate.time < if (ordinary(candidate)) NORMAL_TTL else IMPORTANT_TTL
            val request = candidate.requestKey
            val authority = state.alerts[candidate.id]
            candidate.id !in state.sharedHandled && authority != null && authority.taskId == candidate.taskId && authority.kind == candidate.kind &&
                authority.requestKey == request &&
                (candidate.provider == null || authority.provider == null || candidate.provider == authority.provider) && withinAge && (request == null ||
                    state.tasks[candidate.taskId]?.requests?.any { it.key(candidate.taskId) == request } == true)
        }

    fun reconcile(authority: AgentSnapshot, previous: AgentSnapshot?): AgentSnapshot {
        if (previous == null) return authority
        return update(authority.copy(pendingNotifications = previous.pendingNotifications.mapValues { (id, alert) ->
                if (alert.provider == null) alert.copy(provider = authority.alerts[id]?.provider) else alert
            },
            notificationDiscards = previous.notificationDiscards,
            notificationsOverflow = previous.notificationsOverflow), authority.bridgeTime?.referenceTime)
    }

    fun update(state: AgentSnapshot, now: Long?, candidate: AgentAlert? = null): AgentSnapshot {
        val queue = (now?.let { valid(state, it) } ?: state.pendingNotifications).toMutableMap()
        var discarded = state.notificationDiscards + state.pendingNotifications.size - queue.size
        var overflow = state.notificationsOverflow && queue.size >= CAPACITY && queue.values.none(::ordinary)
        if (candidate != null && candidate.id !in queue) {
            val normal = ordinary(candidate)
            val crowded = queue.size >= CAPACITY || normal && queue.values.count(::ordinary) >= NORMAL_CAPACITY
            if (crowded) {
                val victim = queue.values.filter(::ordinary).minWithOrNull(compareBy(AgentAlert::time, AgentAlert::id))
                if (victim != null) {
                    queue.remove(victim.id)
                    discarded++
                }
            }
            if (queue.size < CAPACITY) {
                val trial = state.copy(pendingNotifications = mapOf(candidate.id to candidate))
                if (now == null || candidate.id in valid(trial, now)) queue[candidate.id] = candidate
                else discarded++
            } else {
                overflow = true
                discarded++
            }
        }
        return state.copy(pendingNotifications = queue, notificationDiscards = discarded,
            notificationsOverflow = overflow)
    }

    fun committedNotices(
        notices: List<AgentNotice>, final: AgentHostState, monotonicNow: Long = monotonicMillis(),
    ): List<AgentNotice> {
        val candidates = final.notificationCandidates(monotonicNow).mapTo(mutableSetOf(), AgentAlert::id)
        return notices.map { notice ->
            notice.copy(newLiveAlert = notice.newLiveAlert && candidates.remove(notice.alertId))
        }
    }

    fun consume(state: AgentSnapshot, id: String, now: Long?): AgentSnapshot =
        update(state.copy(pendingNotifications = state.pendingNotifications - id), now)
}
