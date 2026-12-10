package com.dormpanel.app.agent

import android.content.SharedPreferences
import android.os.SystemClock
import com.dormpanel.agent.core.AgentDataSource
import com.dormpanel.agent.core.AgentStatisticsQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class AgentLocalJournal(private val store: SharedPreferences) {
    // A persistent insertion sequence is independent of wall time and boot.
    suspend fun claim(item: AgentDelivery, protected: Set<String>) = withContext(Dispatchers.IO) {
        val key = key(item.host, item.id)
        if (store.contains(key)) return@withContext false
        saveClaims(listOf(key), protected)
        true
    }

    suspend fun releaseUnsent(item: AgentDelivery) = withContext(Dispatchers.IO) {
        check(store.edit().remove(key(item.host, item.id)).commit())
    }

    fun claimed(item: AgentDelivery) = store.contains(key(item.host, item.id))

    suspend fun suppress(items: List<Pair<String, String>>, protected: Set<String>) = withContext(Dispatchers.IO) {
        saveClaims(items.map { key(it.first, it.second) }, protected)
    }

    private fun saveClaims(keys: List<String>, protected: Set<String>) {
        val existing = store.all.filterKeys { it.startsWith("sent|") }
        val added = keys.distinct().filterNot { it in existing }
        if (added.isEmpty()) return
        var sequence = maxOf(store.getLong("sentSequence", 0L), existing.values.maxOfOrNull { it as? Long ?: 0L } ?: 0L)
        val edit = store.edit()
        val excess = (existing.size + added.size - 8192).coerceAtLeast(0)
        val removals = if (excess == 0) emptyList() else existing.entries.filterNot { it.key in protected }
            .sortedBy { it.value as? Long ?: 0L }.take(excess)
        check(removals.size == excess)
        removals.forEach { edit.remove(it.key) }
        added.forEach { edit.putLong(it, ++sequence) }
        check(edit.putLong("sentSequence", sequence).commit())
    }

    fun key(host: String, id: String) = "sent|$host|$id"

    private fun archiveKey(ref: AgentTaskRef) = "archive|${ref.host}|${ref.task}"
    fun archived(ref: AgentTaskRef) = store.getBoolean(archiveKey(ref), false)
    suspend fun archive(ref: AgentTaskRef, value: Boolean) = write(archiveKey(ref), value)
    fun dismissed(host: String, alert: String) = store.getBoolean("dismiss|$host|$alert", false)
    suspend fun dismiss(item: AgentDelivery) = write("dismiss|${item.host}|${item.id}", true)
    private suspend fun write(key: String, value: Boolean) = withContext(Dispatchers.IO) {
        val edit = store.edit()
        if (value) {
            val prefix = key.substringBefore('|') + "|"
            require(store.contains(key) || store.all.keys.count { it.startsWith(prefix) } < 4096) { "本地记录已满" }
            edit.putBoolean(key, true)
        } else edit.remove(key)
        check(edit.commit())
    }
}

internal data class AgentStats(val data: JSONObject, val cached: Boolean, val fetchedAt: Long = 0L, val fetchedWallTime: Long? = null)
internal fun statisticsPeriodStart(query: AgentStatisticsQuery, now: java.time.Instant): Long? {
    if (query.period == "range") return query.start
    val zone = java.time.ZoneId.of(query.zone)
    val date = now.atZone(zone).toLocalDate()
    val start = when (query.period) {
        "week" -> date.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        "month" -> date.withDayOfMonth(1)
        else -> date
    }
    return start.atStartOfDay(zone).toInstant().toEpochMilli()
}

/** Cache writes and generation reconciliation are confined to the controller's Main dispatcher. */
internal class AgentStatisticsCache(private val source: AgentDataSource) {
    private data class Key(val endpoint: String, val query: AgentStatisticsQuery, val start: Long?)
    private data class Entry(val value: JSONObject, val time: Long, val wall: Long, val stale: Boolean = false)
    private val cache = linkedMapOf<Key, Entry>()
    private val gates = mutableMapOf<String, Mutex>()
    private val generations = mutableMapOf<String, Long>()
    private var serial = 0L
    val today = MutableStateFlow<Map<String, AgentStats>>(emptyMap())

    fun reconcile(valid: Set<String>, zone: String, start: Long?) {
        val removed = generations.keys - valid
        removed.forEach { generations.remove(it); gates.remove(it) }
        valid.forEach { if (it !in generations) generations[it] = ++serial }
        cache.keys.removeAll { it.endpoint in removed }
        cache.replaceAll { key, entry ->
            if (source.hosts.value[key.endpoint]?.current != true) entry.copy(stale = true) else entry
        }
        today.value = today.value.filterKeys { it in valid }.mapNotNull { (endpoint, stats) ->
            if (stats.data.optString("zone") != zone || stats.data.optLong("start") != start) null
            else endpoint to stats.copy(cached = stats.cached || source.hosts.value[endpoint]?.current != true)
        }.toMap()
    }

    suspend fun load(endpoint: String, query: AgentStatisticsQuery, automatic: Boolean = false): AgentStats {
        val generation = checkNotNull(generations[endpoint])
        return gates.getOrPut(endpoint, ::Mutex).withLock {
            check(generations[endpoint] == generation)
            val start = statisticsPeriodStart(query, java.time.Instant.now())
            val key = Key(endpoint, query, start)
            val previous = cache[key]
            val now = SystemClock.elapsedRealtime()
            val current = source.hosts.value[endpoint]?.current == true
            val result = when {
                previous != null && !previous.stale && current && now - previous.time < (if (automatic) 20_000L else 1_000L) ->
                    AgentStats(previous.value, false, previous.time, previous.wall)
                !current && previous != null -> AgentStats(previous.value, true, previous.time, previous.wall)
                !current -> error("主机统计暂不可用")
                else -> try {
                    val value = source.statistics(endpoint, query)
                    check(generations[endpoint] == generation && statisticsPeriodStart(query, java.time.Instant.now()) == start)
                    check(value.optLong("start") == start)
                    val wall = System.currentTimeMillis()
                    val stale = source.hosts.value[endpoint]?.current != true
                    cache[key] = Entry(value, now, wall, stale)
                    while (cache.size > 48) cache.remove(cache.keys.first())
                    AgentStats(value, stale, now, wall)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException || previous == null || generations[endpoint] != generation ||
                        statisticsPeriodStart(query, java.time.Instant.now()) != start) throw error
                    cache[key] = previous.copy(stale = true)
                    AgentStats(previous.value, true, previous.time, previous.wall)
                }
            }
            check(generations[endpoint] == generation && source.hosts.value[endpoint]?.connection !=
                com.dormpanel.agent.core.AgentConnection.AUTH_FAILED)
            if (query.period == "today" && query.zone == java.time.ZoneId.systemDefault().id) {
                today.value = today.value + (endpoint to result)
            }
            result
        }
    }
}

internal fun statsText(data: JSONObject): String = buildString {
    val executions = data.optLong("executions")
    append("执行 $executions  ·  结束 ${data.optLong("ended")}  ·  异常 ${data.optLong("failed")}  ·  取消 ${data.optLong("cancelled")}\n")
    append("确认活动 ${data.optLong("observedActive")}  ·  结果未知 ${data.optLong("unknownOutcome")}\n")
    fun metric(key: String, samples: String, label: String, unit: String = "", divisor: Long = 1) {
        append("$label ")
        if (data.isNull(key)) append("未知")
        else {
            append("${data.optLong(key) / divisor}$unit")
            if (data.optLong(samples) < executions ||
                key == "tokens" && data.optLong("partialTokenSamples") > 0 ||
                key == "waitingMs" && data.optLong("partialWaitingSamples") > 0) append("（部分）")
        }
        append("  ")
    }
    metric("executionMs", "executionSamples", "累计执行", " 秒", 1000)
    metric("waitingMs", "waitingSamples", "等待输入", " 秒", 1000)
    appendLine()
    metric("toolCalls", "toolSamples", "工具调用")
    metric("tokens", "tokenSamples", "Token")
}
