package com.dormpanel.agent.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentControlRecoveryTest {
    private class Journal : AgentOperationJournal {
        val entries = mutableMapOf<String, AgentTodoIntent?>()
        val archived = mutableSetOf<String>()
        val targets = mutableMapOf<String, String>()
        override fun reserve(binding: String, operation: String, fingerprint: String, todo: AgentTodoIntent?): String {
            entries[operation] = todo
            return operation
        }
        override fun entries(binding: String) = entries.keys.toSet()
        override fun todo(binding: String, operation: String) = entries[operation]
        override fun target(binding: String, operation: String) = targets[operation]
        override fun rememberTarget(binding: String, operation: String, task: String) { targets[operation] = task }
        override fun remove(binding: String, operation: String) { entries.remove(operation) }
        override fun archive(binding: String, operation: String) { archived += operation }
    }

    private fun repository(journal: Journal) = AgentRepository(object : AgentCredentials {
        override fun read(endpointId: String): AgentCredential? = null
        override fun write(endpointId: String, value: AgentCredential?) = Unit
    }, object : AgentCache {
        override fun read(key: String): String? = null
        override fun write(key: String, snapshot: String) = Unit
    }, journal)

    @Test fun acceptedCreateRetainsTodoIntentAcrossWriteFailureAndRepositoryRestart() {
        val journal = Journal()
        val op = newOperationId(1_790_000_000_100)
        val todo = AgentTodoIntent("dataset", "owner", "todo", 5)
        journal.reserve("binding", op, "fingerprint", todo)
        fun receipt() = JSONObject().put("operationId", op).put("target", "remote-task")
            .put("action", "create").put("state", "received")
        val failed = receipt()
        repository(journal).use { repo ->
            repo.completeTodo = { _, _, _ -> error("fixture storage failure") }
            repo.reconcileReceipt("binding", "host", failed)
        }
        assertTrue(failed.getBoolean("associationPending"))
        assertEquals("remote-task", journal.targets[op])
        assertTrue(op in journal.entries)
        repository(journal).use { repo ->
            val links = mutableSetOf<Triple<String, String, AgentTodoIntent>>()
            repo.completeTodo = { host, task, intent -> links += Triple(host, task, intent) }
            repeat(2) { repo.reconcileReceipt("binding", "host", receipt()) }
            assertEquals(setOf(Triple("host", "remote-task", todo)), links)
        }
        assertFalse(op in journal.entries)
    }

    @Test fun knownReceiptsReleaseBudgetWhileUnknownRetainsEvidence() {
        val journal = Journal()
        repository(journal).use { repo ->
            repeat(80) {
                val op = newOperationId(1_790_000_000_100)
                journal.reserve("binding", op, "fingerprint", null)
                repo.reconcileReceipt("binding", "host", JSONObject().put("operationId", op)
                    .put("action", "create").put("target", "task-$it").put("state", "received"))
            }
            assertTrue(journal.entries.isEmpty())
            val op = newOperationId(1_790_000_000_100)
            journal.reserve("binding", op, "fingerprint", null)
            repo.reconcileReceipt("binding", "host", JSONObject().put("operationId", op)
                .put("action", "worktreeCreate").put("state", "unknown"))
            assertTrue(op in journal.archived)
        }
    }
}
