package com.dormpanel.phone

import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.schedule.AndroidProductivity
import com.dormpanel.app.schedule.LocalProductivity
import com.dormpanel.app.schedule.ProductivityEdit
import com.dormpanel.app.schedule.ProductivityRecord
import com.dormpanel.app.schedule.ProductivityView
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAgentResultTest {
    @Test
    fun retryAfterReopeningStorageKeepsSavedAndEditedTodoAndMemo(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "agent-result-test-" + UUID.randomUUID()
        fun reopen() = AndroidProductivity(context, null, LocalProductivity(context, name))
        var storage = reopen()
        suspend fun load() = suspendCancellableCoroutine<Result<ProductivityView>> { continuation ->
            storage.load(null) { continuation.resume(it) }
        }.getOrThrow()
        suspend fun edit(change: ProductivityEdit) {
            val version = checkNotNull(load().version)
            suspendCancellableCoroutine<Result<Unit>> { continuation ->
                storage.save(version, listOf(change), { continuation.resume(it) })
            }.getOrThrow()
        }
        val list = UUID.randomUUID().toString()
        try {
            edit(ProductivityEdit.Create(ProductivityRecord.TodoList(list, "Fixture")))
            savePhoneAgentResult(storage, null, "local", "host", "task", list, "", "Fixture", "Initial Todo")
            savePhoneAgentResult(storage, null, "local", "host", "task", null, "", "Fixture", "Initial memo")
            val before = load().content
            edit(ProductivityEdit.EditTask(before.tasks.single().id, "Edited by user"))
            storage = reopen()
            assertFalse(savePhoneAgentResult(storage, null, "local", "host", "task", list, "", "Fixture", "Duplicate"))
            assertFalse(savePhoneAgentResult(storage, null, "local", "host", "task", null, "", "Fixture", "Duplicate"))
            assertTrue(runCatching {
                savePhoneAgentResult(storage, null, UUID.randomUUID().toString(), "host", "task", list, "", "Fixture", "Other data")
            }.isFailure)
            val after = load().content
            assertEquals(listOf("Edited by user"), after.tasks.map { it.text })
            assertEquals(listOf("Initial memo"), after.memos.map { it.body })
            assertTrue(savePhoneAgentResult(storage, null, "local", "host", "task", list, "second", "Fixture", "New copy"))
            assertEquals(setOf("Edited by user", "New copy"), load().content.tasks.map { it.text }.toSet())
        } finally {
            context.deleteFile(name)
        }
    }
}
