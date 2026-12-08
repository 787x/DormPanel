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
    // Claim before an external side effect. A crash between the two can omit a sound.
    suspend fun claim(item: AgentDelivery) = withContext(Dispatchers.IO) {
        val key = "sent|${item.host}|${item.id}"
        if (store.contains(key)) return@withContext false
        val edit = store.edit()
        val cutoff = System.currentTimeMillis() - 86_400_000
        store.all.entries.filter { it.key.startsWith("sent|") }
            .sortedByDescending { it.value as? Long ?: 0L }
            .filterIndexed { index, entry -> index >= 8191 || (entry.value as? Long ?: 0L) < cutoff }
            .forEach { edit.remove(it.key) }
        check(edit.putLong(key, System.currentTimeMillis()).commit())
        true
    }

    suspend fun suppress(items: List<Pair<String, String>>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        val edit = store.edit()
        val now = System.currentTimeMillis()
        for ((host, alert) in items) edit.putLong("sent|$host|$alert", now)
        check(edit.commit())
    }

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

internal data class AgentStats(val data: JSONObject, val cached: Boolean)
internal class AgentStatisticsCache(private val source: AgentDataSource) {
    private data class Entry(val value: JSONObject, val time: Long)
    private val cache = linkedMapOf<Pair<String, AgentStatisticsQuery>, Entry>()
    private val lock = Mutex()
    val today = MutableStateFlow<Map<String, AgentStats>>(emptyMap())

    suspend fun load(endpoint: String, query: AgentStatisticsQuery): AgentStats = lock.withLock {
        val key = endpoint to query
        val previous = cache[key]
        val now = SystemClock.elapsedRealtime()
        val current = source.hosts.value[endpoint]?.current == true
        val result = when {
            previous != null && current && now - previous.time < 60_000 -> AgentStats(previous.value, false)
            !current && previous != null -> AgentStats(previous.value, true)
            else -> try {
                val value = source.statistics(endpoint, query)
                cache[key] = Entry(value, now)
                while (cache.size > 48) cache.remove(cache.keys.first())
                AgentStats(value, false)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException || previous == null) throw error
                AgentStats(previous.value, true)
            }
        }
        if (query.period == "today") today.value = today.value + (endpoint to result)
        result
    }

    fun clear() {
        cache.clear()
        today.value = emptyMap()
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
            if (data.optLong(samples) < executions || key == "tokens" && data.optLong("partialTokenSamples") > 0) append("（部分）")
        }
        append("  ")
    }
    metric("executionMs", "executionSamples", "累计执行", " 秒", 1000)
    metric("waitingMs", "waitingSamples", "等待输入", " 秒", 1000)
    appendLine()
    metric("toolCalls", "toolSamples", "工具调用")
    metric("tokens", "tokenSamples", "Token")
}
