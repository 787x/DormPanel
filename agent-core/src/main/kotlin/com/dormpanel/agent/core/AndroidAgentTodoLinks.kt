package com.dormpanel.agent.core

import android.content.Context
import org.json.JSONObject

/** Durable local association. An empty value is an explicit unlink witness. */
class AndroidAgentTodoLinks(context: Context, private val operations: AndroidAgentOperations, private val capacity: Int = 1024) {
    private val preferences = context.getSharedPreferences("agent-todo-links-v1", Context.MODE_PRIVATE)
    private val failedWrites = mutableSetOf<String>()
    private fun key(host: String, task: String) = "$host/$task"

    fun linked(host: String, task: String): AgentTodoIntent? = synchronized(operations) {
        decode(preferences.getString(key(host, task), null))
    }

    fun all(): Map<Pair<String, String>, AgentTodoIntent> = synchronized(operations) {
        preferences.all.mapNotNull { (key, value) -> decode(value as? String)?.let {
            (key.substringBefore('/') to key.substringAfter('/')) to it
        } }.toMap()
    }

    fun replace(host: String, task: String, link: AgentTodoIntent?) = synchronized(operations) {
        val key = key(host, task)
        val current = preferences.all
        if (key !in current && current.size >= capacity) compact(current)
        check(preferences.contains(key) || preferences.all.size < capacity) { "Todo 关联容量已满" }
        if (!preferences.edit().putString(key, link?.json()?.toString() ?: "").commit()) {
            failedWrites += key
            error("Todo 关联写入未确认")
        }
        failedWrites -= key
        if (link == null) compact(preferences.all)
    }

    fun restore(host: String, task: String, link: AgentTodoIntent) = synchronized(operations) {
        val key = key(host, task)
        fun save() = if (runCatching { replace(host, task, link) }.isSuccess) AgentTodoRecovery.SAVED
        else AgentTodoRecovery.STORAGE_FAILED
        val old = preferences.getString(key, null)
        if (key in failedWrites) {
            if (decode(old) == link) save() else AgentTodoRecovery.STORAGE_FAILED
        } else when (old) {
            null -> save()
            "" -> AgentTodoRecovery.UNLINKED
            else -> when (decode(old)) {
                null -> AgentTodoRecovery.STORAGE_FAILED
                link -> AgentTodoRecovery.ALREADY_LINKED
                else -> AgentTodoRecovery.CONFLICT
            }
        }
    }

    private fun compact(rows: Map<String, *>) {
        val protected = mutableMapOf<String, AgentTodoProtection>()
        val removable = rows.filter { (key, value) ->
            if (value != "" || '/' !in key || key in failedWrites) false else {
                val retention = protected.getOrPut(key.substringBefore('/')) {
                    runCatching { operations.todoProtection(key.substringBefore('/')) }
                        .getOrElse { AgentTodoProtection(true, emptySet()) }
                }
                !retention.unresolvedTarget && key.substringAfter('/') !in retention.targets
            }
        }
        if (removable.isNotEmpty()) {
            val edit = preferences.edit()
            removable.keys.forEach(edit::remove)
            check(edit.commit())
        }
    }

    private fun decode(row: String?): AgentTodoIntent? =
        row?.let { runCatching { AgentTodoIntent(JSONObject(it)) }.getOrNull() }
}
