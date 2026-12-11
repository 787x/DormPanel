package com.dormpanel.app.agent

import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.MainActivity
import com.dormpanel.app.dashboard.DashboardViewModel
import com.dormpanel.agent.core.AgentManagedTask
import com.dormpanel.agent.core.AgentControlCommand
import com.dormpanel.agent.core.AgentOperationPending
import com.dormpanel.agent.core.AgentOperationCapacity
import com.dormpanel.agent.core.AgentTodoIntent
import com.dormpanel.agent.core.AgentTodoRecovery
import com.dormpanel.agent.core.AndroidAgentOperations
import com.dormpanel.agent.core.AndroidAgentCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.startsWith
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matcher
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AgentManagedAndroidTest {
    private fun isolatedPackage(name: String) =
        name in setOf("com.dormpanel.app.agentpr3.testbed", "com.dormpanel.app.agentpr124r3.testbed")
    private val lostResponseTodo = AgentTodoIntent(null, "isolated-owner", "isolated-todo", 2)
    private val lostResponseTitle = "Codex 响应丢失验收"
    @Test
    fun pendingTodoOperationRestoresActualIdentityFromDisk() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(isolatedPackage(context.packageName))
        val endpoint = UUID.randomUUID().toString()
        val binding = "$endpoint|fixture-host|fixture-device"
        val operation = UUID.randomUUID().toString()
        val intent = AgentTodoIntent("fixture-dataset", "fixture-list", "fixture-task", 7)
        val fingerprint = "a".repeat(64)
        val first = AndroidAgentOperations(context)
        try {
            assertEquals(operation, first.reserve(binding, operation, fingerprint, intent))
            first.rememberTarget(binding, operation, "fixture-remote-task")
            val reopened = AndroidAgentOperations(context)
            assertEquals(operation, reopened.reserve(binding, UUID.randomUUID().toString(), fingerprint, intent))
            assertEquals(intent, reopened.todo(binding, operation))
            assertEquals("fixture-remote-task", reopened.target(binding, operation))
            assertTrue(reopened.entries("$endpoint|other-host|fixture-device").isEmpty())
            reopened.remove(binding, operation)
            assertTrue(reopened.entries(binding).isEmpty())
        } finally {
            first.removeEndpoint(endpoint)
        }
    }

    @Test
    fun realJournalKeepsCriticalSlotsAndReopensAllArchivedIdentities() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(isolatedPackage(context.packageName))
        val endpoint = UUID.randomUUID().toString()
        val binding = "$endpoint|fixture-host|fixture-device"
        val journal = AndroidAgentOperations(context)
        fun reserve(index: Int, critical: Boolean = false): String =
            journal.reserve(binding, UUID.randomUUID().toString(), index.toString(16).padStart(64, '0'), null, critical)
        try {
            val ordinary = (1..48).map { reserve(it) }
            assertTrue(runCatching { reserve(49) }.exceptionOrNull() is AgentOperationCapacity)
            val critical = (50..65).map { reserve(it, true) }
            assertTrue((runCatching { reserve(66, true) }.exceptionOrNull() as AgentOperationCapacity).critical)
            assertTrue(journal.beginSend(binding, ordinary[0]))
            assertFalse(AndroidAgentOperations(context).beginSend(binding, ordinary[0]))
            (ordinary + critical).forEach { journal.archive(binding, it) }
            repeat(8) { journal.archive(binding, reserve(100 + it)) }
            val reopened = AndroidAgentOperations(context)
            assertEquals(72, reopened.archived(binding).size)
            assertEquals(ordinary[0], reserve(1))
            assertTrue(runCatching { reopened.detachRetry(binding, ordinary[0]) }.isFailure)
            reopened.confirmWindowClosed(binding, ordinary[0])
            reopened.detachRetry(binding, ordinary[0])
            assertNotEquals(ordinary[0], reserve(1))
            assertTrue(reopened.entries(binding).isNotEmpty())
        } finally {
            journal.removeEndpoint(endpoint)
        }
    }

    @Test
    fun todoTombstonesFollowPendingDiskIntentsAndLaterUserDecisions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(isolatedPackage(context.packageName))
        val endpoint = UUID.randomUUID().toString()
        val binding = "$endpoint|fixture-host|fixture-device"
        val prefs = "fixture-todo-$endpoint"
        val isolated = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = context.getSharedPreferences(prefs, mode)
        }
        val journal = AndroidAgentOperations(context)
        val old = AgentTodoLink("dataset", "owner", "todo-original", 1)
        val replacement = old.copy(task = "todo-replacement", occurrence = 2)
        val operation = journal.reserve(binding, UUID.randomUUID().toString(), "f".repeat(64),
            AgentTodoIntent(old.dataset, old.owner, old.task, old.occurrence))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[DashboardViewModel::class.java]
                    val original = AgentTodoActions(isolated, model.productivity, model.productivityData, journal, capacity = 2)
                    original.link("fixture-host", "task-old", old)
                    original.link("fixture-host", "task-old", null)
                    journal.rememberTarget(binding, operation, "task-old")
                    journal.archive(binding, operation)
                    val base = journalFile(context, operation)
                    assertTrue(base.renameTo(java.io.File(base.path + ".bak")))
                    val reopened = AgentTodoActions(isolated, model.productivity, model.productivityData,
                        AndroidAgentOperations(context), capacity = 2)
                    assertEquals(AgentTodoRecovery.UNLINKED, reopened.restoreLink("fixture-host", "task-old", old))
                    assertTrue(reopened.tasks(old).isEmpty())
                    reopened.link("fixture-host", "task-old", replacement)
                    assertEquals(AgentTodoRecovery.CONFLICT, reopened.restoreLink("fixture-host", "task-old", old))
                    assertEquals(listOf("fixture-host" to "task-old"), reopened.tasks(replacement))
                    reopened.link("fixture-host", "task-old", null)
                    reopened.link("fixture-host", "task-other", replacement)
                    assertTrue(runCatching { reopened.link("fixture-host", "task-new", replacement) }.isFailure)
                    journal.abandonTodo(binding, operation)
                    reopened.link("fixture-host", "task-new", replacement)
                    assertEquals(setOf("task-other", "task-new"), reopened.tasks(replacement).map { it.second }.toSet())
                }
            }
        } finally {
            journal.removeEndpoint(endpoint)
            context.deleteSharedPreferences(prefs)
        }
    }

    private fun journalFile(context: android.content.Context, operation: String): java.io.File =
        context.noBackupFilesDir.resolve("agent-operations-v1").listFiles().orEmpty().single { it.name.endsWith(operation) }

    @Test
    fun atomicJournalRecoversInterruptedWritesAndMovesWithoutResurrecting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(isolatedPackage(context.packageName))
        val endpoint = UUID.randomUUID().toString()
        val binding = "$endpoint|fixture-host|fixture-device"
        val journal = AndroidAgentOperations(context)
        val intent = AgentTodoIntent("dataset", "owner", "todo", 3)
        val valid = (0..2).map { UUID.randomUUID().toString() }
        try {
            valid.forEachIndexed { index, op ->
                val fingerprint = index.toString().repeat(64)
                journal.reserve(binding, op, fingerprint, intent, critical = true)
                assertTrue(journal.beginSend(binding, op))
                journal.rememberTarget(binding, op, "task-$index")
                val base = journalFile(context, op)
                assertTrue(base.renameTo(java.io.File(base.path + ".bak")))
                when (index) {
                    1 -> base.writeBytes(byteArrayOf())
                    2 -> base.writeText("{\"attempted\":")
                }
                java.io.File(base.path + ".new").writeText("{\"target\":\"uncommitted\"}")
                val reopened = AndroidAgentOperations(context)
                assertEquals(setOf(op), reopened.entries(binding))
                assertTrue("task-$index" in reopened.todoProtection("fixture-host").targets)
                assertEquals(op, reopened.reserve(binding, UUID.randomUUID().toString(), fingerprint, intent))
                assertEquals(intent, reopened.todo(binding, op))
                assertFalse(reopened.beginSend(binding, op))
                reopened.archive(binding, op)
                val archived = journalFile(context, op)
                assertTrue(archived.renameTo(java.io.File(archived.path + ".bak")))
                assertTrue(op in reopened.archived(binding))
                assertFalse(op in reopened.entries(binding))
                assertTrue(runCatching { reopened.beginSend(binding, op) }.isFailure)
                reopened.confirmWindowClosed(binding, op)
                reopened.abandonTodo(binding, op)
                reopened.detachRetry(binding, op)
                assertFalse(op in reopened.archived(binding))
            }
            val legacy = UUID.randomUUID().toString()
            journal.reserve(binding, legacy, "a".repeat(64), null)
            journalFile(context, legacy).writeBytes(byteArrayOf())
            assertTrue(legacy in journal.entries(binding))
            assertFalse(journal.beginSend(binding, legacy))
            journal.remove(binding, legacy)
            val damaged = UUID.randomUUID().toString()
            journal.reserve(binding, damaged, "b".repeat(64), intent)
            val damagedFile = journalFile(context, damaged)
            damagedFile.writeText("{\"todo\":")
            assertTrue(runCatching {
                journal.reserve(binding, UUID.randomUUID().toString(), "b".repeat(64), intent)
            }.isFailure)
            assertEquals(setOf(damaged), journal.entries(binding))
            assertTrue(runCatching { journal.todoProtection("fixture-host") }.isFailure)
            assertTrue(damagedFile.renameTo(java.io.File(damagedFile.path + ".bak")))
            journal.remove(binding, damaged)
            assertTrue(journal.entries(binding).isEmpty())
            val temporary = UUID.randomUUID().toString()
            journal.reserve(binding, temporary, "c".repeat(64), intent)
            val unpublished = journalFile(context, temporary)
            assertTrue(unpublished.renameTo(java.io.File(unpublished.path + ".new")))
            assertTrue(temporary in journal.entries(binding))
            assertTrue(runCatching { journal.beginSend(binding, temporary) }.isFailure)
            journal.remove(binding, temporary)
        } finally {
            journal.removeEndpoint(endpoint)
        }
        assertTrue(journal.entries(binding).isEmpty())
        assertTrue(journal.archived(binding).isEmpty())
        assertFalse(context.noBackupFilesDir.resolve("agent-operations-v1").listFiles().orEmpty()
            .any { file -> valid.any { it in file.name } })
    }

    @Test
    fun firstRejectedCommandsDoNotFillTheRealJournal() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reviewRejections") == "true")
        withManagedHost { model, endpoint ->
            runBlocking {
                val source = model.agent.source
                repeat(65) { index ->
                    val command = AgentControlCommand.Create("fixture", "codex", "invalid $index", "fixture", 400)
                    val result = source.sendControl(endpoint, "", command)
                    assertEquals("rejected", result.state)
                }
                assertTrue(source.localControlOperations(endpoint).isEmpty())
                assertTrue(source.control(endpoint).tasks.isEmpty())
            }
        }
    }

    @Test
    fun expiredTodoOperationCanLinkExistingTaskOrBeAbandoned() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reviewArchivedTodo") == "true")
        withManagedHost { model, endpoint ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = "fixture-todo-" + UUID.randomUUID().toString()
            await { model.productivity.ready }
            val saved = kotlinx.coroutines.CompletableDeferred<com.dormpanel.app.productivity.TodoItem>()
            runBlocking(Dispatchers.Main) {
                val request = model.productivity.prepareTodo(owner, "隔离 Todo 验收")
                assertTrue(model.productivity.saveTodo(request) { result ->
                    if (result == com.dormpanel.app.productivity.LocalSaveResult.Saved) saved.complete(request.after)
                    else saved.completeExceptionally(AssertionError("fixture Todo was not persisted"))
                })
                saved.await()
            }
            val item = runBlocking { saved.await() }
            val intent = AgentTodoIntent(null, owner, item.id, null)
            val link = AgentTodoLink(null, owner, item.id, null)
            val credential = checkNotNull(AndroidAgentCredentials(context).read(endpoint))
            val binding = "$endpoint|${credential.hostId}|${credential.clientId}"
            val op = UUID.randomUUID().toString()
            val abandoned = UUID.randomUUID().toString()
            try {
                runBlocking {
                    val source = model.agent.source
                    val baseline = source.control(endpoint)
                    val before = baseline.tasks.size
                    val existing = source.sendControl(endpoint, "", AgentControlCommand.Create("fixture", "codex",
                        "已有任务关联验收", "Reply DORMPANEL_EXISTING without tools."))
                    val target = checkNotNull(existing.target)
                    model.agent.operations.reserve(binding, op, "7".repeat(64), intent)
                    model.agent.operations.reserve(binding, abandoned, "8".repeat(64), intent)
                    assertEquals("archived", source.controlReceipt(endpoint, op).state)
                    assertEquals("archived", source.controlReceipt(endpoint, abandoned).state)
                    baseline.tasks.firstOrNull { it.title == lostResponseTitle }?.let { occupied ->
                        val original = AgentTodoLink(null, lostResponseTodo.owner, lostResponseTodo.task,
                            lostResponseTodo.occurrence)
                        if ((credential.hostId to occupied.id) in model.agent.todoActions?.tasks(original).orEmpty()) {
                            assertEquals(AgentTodoRecovery.CONFLICT, source.recoverControlTodo(endpoint, op, occupied.id))
                            assertEquals(intent, model.agent.operations.todo(binding, op))
                            assertNull(model.agent.operations.target(binding, op))
                            assertTrue((credential.hostId to occupied.id) in model.agent.todoActions?.tasks(original).orEmpty())
                        }
                    }
                    assertEquals(AgentTodoRecovery.SAVED, source.recoverControlTodo(endpoint, op, target))
                    assertEquals(AgentTodoRecovery.ABANDONED, source.recoverControlTodo(endpoint, abandoned))
                    assertEquals(listOf(credential.hostId to target), model.agent.todoActions?.tasks(link))
                    assertTrue(source.localControlOperations(endpoint).filter { it.id in setOf(op, abandoned) }.all { it.todo == null })
                    assertEquals(before + 1, source.control(endpoint).tasks.size)
                }
                runBlocking(Dispatchers.Main) { assertFalse(model.productivity.state(owner).todos.single().completed) }
            } finally {
                model.agent.operations.remove(binding, op)
                model.agent.operations.remove(binding, abandoned)
            }
        }
    }

    @Test
    fun persistsIntentBeforeFixtureConcealsAcceptedResponse() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedDropFirst") == "true")
        withManagedHost { model, endpoint ->
            val command = AgentControlCommand.Create("fixture", "codex", lostResponseTitle,
                "Reply DORMPANEL_RECOVERY and use no tools.")
            val failure = runBlocking { runCatching {
                model.agent.source.sendControl(endpoint, "", command, lostResponseTodo)
            }.exceptionOrNull() }
            assertTrue(failure is AgentOperationPending)
            val operation = (failure as AgentOperationPending).operationId
            assertTrue(runBlocking { operation in model.agent.source.pendingControl(endpoint) })
            if (InstrumentationRegistry.getArguments().getString("managedCrashBackup") == "true") {
                assertEquals(1, runBlocking { model.agent.source.control(endpoint).tasks.count { it.title == lostResponseTitle } })
                val base = journalFile(InstrumentationRegistry.getInstrumentation().targetContext, operation)
                assertTrue(base.renameTo(java.io.File(base.path + ".bak")))
                assertFalse(base.exists())
            }
        }
    }

    @Test
    fun restoresTaskAndTodoFromBatchAfterNewAppProcess() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedRecover") == "true")
        withManagedHost { model, endpoint ->
            val link = AgentTodoLink(null, lostResponseTodo.owner, lostResponseTodo.task, lostResponseTodo.occurrence)
            runBlocking {
                val source = model.agent.source
                val pending = source.pendingControl(endpoint).single()
                val received = if (InstrumentationRegistry.getArguments().getString("managedCrashBackup") == "true") {
                    source.sendControl(endpoint, "", AgentControlCommand.Create("fixture", "codex", lostResponseTitle,
                        "Reply DORMPANEL_RECOVERY and use no tools."), lostResponseTodo)
                        .also { assertEquals(pending, it.operationId) }
                } else source.controlReceipts(endpoint).single { it.operationId == pending }
                assertEquals("received", received.state)
                assertFalse(received.associationPending)
                assertTrue(source.pendingControl(endpoint).isEmpty())
                val remote = source.control(endpoint)
                val expected = remote.tasks.single { it.title == lostResponseTitle }.id
                assertEquals(expected, received.target)
                assertEquals(listOf(remote.hostId to expected), model.agent.todoActions?.tasks(link))
            }
        }
    }

    @Test
    fun matchingRetryRejectionCanBeStoppedWithoutReleasingIdentity() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedRetryEvidence") == "true")
        withManagedHost { model, endpoint ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val credential = checkNotNull(AndroidAgentCredentials(context).read(endpoint))
            val binding = "$endpoint|${credential.hostId}|${credential.clientId}"
            val journal = model.agent.operations
            val command = AgentControlCommand.Create("fixture", "codex", "invalid retry fixture", "fixture", 400)
            fun identifier(stamp: Long) = UUID((stamp shl 16) or 0x7000, UUID.randomUUID().leastSignificantBits).toString()
            fun fingerprint(value: AgentControlCommand) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.payload().toString().encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            val op = identifier(System.currentTimeMillis() - 10_000)
            val expired = identifier(System.currentTimeMillis() - 4 * 86_400_000)
            try {
                journal.reserve(binding, op, fingerprint(command), null)
                assertTrue(journal.beginSend(binding, op)) // Transport never received this attempt.
                val before = runBlocking {
                    val source = model.agent.source
                    val before = source.control(endpoint).tasks.size
                    val retry = source.sendControl(endpoint, "", command)
                    assertEquals(op, retry.operationId)
                    assertEquals("retryNotAccepted", retry.state)
                    assertEquals("notFound", source.controlReceipt(endpoint, op).state)
                    assertTrue(AndroidAgentOperations(context).disposition(binding, op).retryNotAccepted)
                    before
                }
                fun press(label: String) {
                    val matcher = withText(label)
                    await { runCatching { onView(matcher).check(matches(isDisplayed())) }.isSuccess }
                    onView(matcher).perform(click())
                }
                press("托管任务")
                press("托管真机验证")
                press("核对命令回执")
                press("$op · 重试未接收")
                await { runCatching { onView(withText(containsString("重试时主机确认当时未接收"))).check(matches(isDisplayed())) }.isSuccess }
                press("停止主动重试")
                press("确认")
                await { journal.disposition(binding, op).stopped }
                runBlocking {
                    val source = model.agent.source
                    val reopened = AndroidAgentOperations(context)
                    assertTrue(op in reopened.archived(binding))
                    assertTrue(reopened.disposition(binding, op).stopped)
                    assertTrue(runCatching { source.detachControlRetry(endpoint, op) }.isFailure)
                    val lookup = source.sendControl(endpoint, "", command)
                    assertEquals(op, lookup.operationId)
                    assertEquals("notFound", lookup.state)
                    journal.reserve(binding, expired, "9".repeat(64), null)
                    assertEquals("archived", source.controlReceipt(endpoint, expired).state)
                    assertTrue(reopened.disposition(binding, expired).windowClosed)
                    source.detachControlRetry(endpoint, expired)
                    assertEquals(before, source.control(endpoint).tasks.size)
                }
            } finally {
                journal.remove(binding, op)
                journal.remove(binding, expired)
            }
        }
    }
    @Test
    fun createsOfficialCodexTurnFromMainActivity() = withManagedHost { model, endpoint ->
        val title = "Codex 真机验收 " + UUID.randomUUID().toString().take(8)
        createTask(title, "Reply exactly DORMPANEL_X08E_MANAGED without using tools.")
        val task = awaitTask(80_000) {
            runBlocking {
                model.agent.source.control(endpoint).tasks.firstOrNull {
                    it.title == title && it.state in setOf("succeeded", "failed", "unknown")
                }
            }
        }
        assertEquals("succeeded", task.state)
        val detail = runBlocking { model.agent.source.controlTask(endpoint, task.id) }
        assertTrue(detail.messages.any { it.role == "assistant" && it.text.contains("DORMPANEL_X08E_MANAGED") })
        assertNotNull(detail.task.observation)
        await { model.agent.source.hosts.value[endpoint]?.snapshot?.recentResults?.containsKey(task.observation) == true }
        assertEquals(1, runBlocking { model.agent.source.control(endpoint).tasks.count { it.title == title } })
    }

    @Test
    fun deniesRealCodexPermissionFromTaskDetail() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedApproval") == "true")
        permission(false)
    }

    @Test
    fun approvesRealCodexPermissionFromTaskDetail() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("managedApprove") == "true")
        permission(true)
    }

    private fun permission(approve: Boolean) {
        withManagedHost { model, endpoint ->
            val marker = (if (approve) "approval-ok-" else "approval-denied-") + UUID.randomUUID().toString().take(8) + ".txt"
            val title = "Codex 审批 " + marker
            createTask(title, "Use the official shell tool exactly once with PowerShell: Set-Content -LiteralPath '$marker' " +
                "-Value 'DORMPANEL_FIXTURE'. Wait if the host asks for confirmation. If denied, stop and report the denial. " +
                "Do not retry or try another tool.")
            val task = awaitTask(75_000) {
                runBlocking { model.agent.source.control(endpoint).tasks.firstOrNull { it.title == title && it.state == "waiting" } }
            }
            val request = runBlocking { model.agent.source.controlTask(endpoint, task.id).requests.single() }
            assertTrue(request.description.contains(marker))
            onView(withText("关闭")).perform(click())
            SystemClock.sleep(500)
            onView(withText("核对具体操作")).perform(scrollTo(), click())
            onView(withText(containsString(marker))).check(matches(isDisplayed()))
            val decision = if (approve) "批准本次" else "拒绝本次"
            if (approve) screenshot(withText(decision), "approval")
            onView(withText(decision)).perform(click())
            await(45_000) {
                runBlocking { model.agent.source.controlReceipts(endpoint).any {
                    it.target == request.id && it.action == "decide" && it.state == "accepted"
                } }
            }
            assertTrue(runBlocking { model.agent.source.controlTask(endpoint, task.id).requests.isEmpty() })
        }
    }

    private fun withManagedHost(test: (DashboardViewModel, String) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val encoded = InstrumentationRegistry.getArguments().getString("managedBridge")
        assumeTrue(isolatedPackage(instrumentation.targetContext.packageName) && encoded != null)
        val pair = JSONObject(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT).decodeToString())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: DashboardViewModel
            scenario.onActivity {
                model = ViewModelProvider(it)[DashboardViewModel::class.java]
                it.openAgent()
            }
            await { model.agent.settings.value.ready }
            runBlocking(Dispatchers.Main) {
                model.agent.configure { it.copy(enabled = true, quietStart = 0, quietEnd = 0) }
                if (model.agent.settings.value.hosts.none { it.endpoint.hostId == pair.getString("hostId") }) {
                    model.agent.saveHost(null, "托管真机验证", pair.getString("url"), pair.getString("sha256"),
                        pair.getString("hostId"), pair.getString("code"))
                }
            }
            await { model.agent.source.hosts.value.values.any { it.current && it.hostId == pair.getString("hostId") } }
            val endpoint = model.agent.settings.value.hosts.single { it.endpoint.hostId == pair.getString("hostId") }.endpoint.endpointId
            await { runBlocking { runCatching { model.agent.source.control(endpoint).projects.any { it.id == "fixture" } }.getOrDefault(false) } }
            test(model, endpoint)
        }
    }

    private fun createTask(title: String, prompt: String) {
        onView(withText("托管任务")).perform(click())
        onView(withText("托管真机验证")).perform(scrollTo(), click())
        screenshot(withText(startsWith("筛选列表")), "queue")
        onView(withText(startsWith("新建任务 · fixture"))).perform(scrollTo(), click())
        onView(withHint("任务标题")).perform(replaceText(title))
        onView(withHint("任务指令")).perform(replaceText(prompt), closeSoftKeyboard())
        onView(withText("确认提交")).perform(click())
    }

    private fun screenshot(anchor: Matcher<View>, name: String) {
        if (InstrumentationRegistry.getArguments().getString("managedScreens") != "true") return
        await(12_000) { runCatching { onView(anchor).check(matches(isDisplayed())) }.isSuccess }
        onView(anchor).perform(object : ViewAction {
            override fun getConstraints() = isDisplayed()
            override fun getDescription() = "draw isolated fixture dialog"
            override fun perform(uiController: UiController, view: View) {
                val root = view.rootView
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                val directory = checkNotNull(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null))
                directory.resolve("pr124-$name.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                bitmap.recycle()
            }
        })
    }

    private fun await(limit: Long = 25_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + limit
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(220)
        }
        error("X08E managed condition timed out")
    }

    private fun awaitTask(limit: Long, lookup: () -> AgentManagedTask?): AgentManagedTask {
        var result: AgentManagedTask? = null
        await(limit) { lookup().also { result = it } != null }
        return checkNotNull(result)
    }
}
