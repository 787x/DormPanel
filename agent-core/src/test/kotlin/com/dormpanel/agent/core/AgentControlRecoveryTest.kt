package com.dormpanel.agent.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentControlRecoveryTest {
    private class Journal : AgentOperationJournal {
        val entries = mutableMapOf<String, AgentTodoIntent?>()
        val archived = mutableSetOf<String>()
        val closed = mutableSetOf<String>()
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
        override fun confirmWindowClosed(binding: String, operation: String) { closed += operation }
        override fun abandonTodo(binding: String, operation: String) { entries[operation] = null }
    }

    private fun repository(journal: Journal) = AgentRepository(object : AgentCredentials {
        override fun read(endpointId: String): AgentCredential? = null
        override fun write(endpointId: String, value: AgentCredential?) = Unit
    }, object : AgentCache {
        override fun read(key: String): String? = null
        override fun write(key: String, snapshot: String) = Unit
    }, journal)

    @Test fun administratorArchiveDoesNotProveTheOperationWindowClosed() {
        val journal = Journal()
        val operation = newOperationId(1_790_000_000_100)
        journal.reserve("binding", operation, "fingerprint", null)
        val receipt = JSONObject().put("operationId", operation).put("action", "interrupt")
            .put("state", "archived").put("reason", "operator_closed_unknown")
        repository(journal).use { repo ->
            repo.reconcileReceipt("binding", "host", receipt)
            assertTrue(operation in journal.archived)
            assertFalse(operation in journal.closed)
            repo.reconcileReceipt("binding", "host", receipt.put("reason", "operation_window_closed"))
            assertTrue(operation in journal.closed)
        }
    }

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
            repo.completeTodo = { host, task, intent ->
                links += Triple(host, task, intent)
                AgentTodoRecovery.SAVED
            }
            repeat(2) { repo.reconcileReceipt("binding", "host", receipt()) }
            assertEquals(setOf(Triple("host", "remote-task", todo)), links)
        }
        assertFalse(op in journal.entries)
    }

    @Test fun manualConflictAndFailedWritePreserveIntentAndDoNotPinCandidate() {
        val journal = Journal()
        val op = newOperationId(1_790_000_000_100)
        val todo = AgentTodoIntent("dataset", "owner", "original", 5)
        val different = todo.copy(task = "different")
        val links = mutableMapOf<String, AgentTodoIntent?>("occupied" to different, "unlinked" to null)
        journal.reserve("binding", op, "fingerprint", todo)
        repository(journal).use { repo ->
            repo.completeTodo = { _, task, intent ->
                when {
                    task == "disk-failure" -> AgentTodoRecovery.STORAGE_FAILED
                    task !in links -> {
                        links[task] = intent
                        AgentTodoRecovery.SAVED
                    }
                    links[task] == null -> AgentTodoRecovery.UNLINKED
                    links[task] == intent -> AgentTodoRecovery.ALREADY_LINKED
                    else -> AgentTodoRecovery.CONFLICT
                }
            }
            for ((task, outcome) in listOf("occupied" to AgentTodoRecovery.CONFLICT,
                "unlinked" to AgentTodoRecovery.UNLINKED, "disk-failure" to AgentTodoRecovery.STORAGE_FAILED)) {
                assertEquals(outcome, repo.recoverTodo(journal, "binding", "host", op, task, todo))
                assertEquals(todo, journal.todo("binding", op))
                assertNull(journal.target("binding", op))
            }
            assertEquals(AgentTodoRecovery.SAVED, repo.recoverTodo(journal, "binding", "host", op, "free", todo))
            assertEquals(todo, links["free"])
            assertEquals(different, links["occupied"])
            assertNull(journal.todo("binding", op))

            journal.reserve("binding", op, "fingerprint", todo)
            assertEquals(AgentTodoRecovery.ALREADY_LINKED, repo.recoverTodo(journal, "binding", "host", op, "free", todo))
            assertNull(journal.todo("binding", op))

            journal.reserve("binding", op, "fingerprint", todo)
            journal.rememberTarget("binding", op, "occupied")
            assertEquals(AgentTodoRecovery.CONFLICT, repo.recoverTodo(journal, "binding", "host", op, "free", todo))
            assertEquals("occupied", journal.target("binding", op))
            assertEquals(AgentTodoRecovery.ABANDONED, repo.recoverTodo(journal, "binding", "host", op, null, todo))
        }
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
