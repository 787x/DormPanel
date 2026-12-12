package com.dormpanel.agent.core

import org.json.JSONArray
import org.json.JSONObject

private fun JSONObject.optional(key: String): String? = if (isNull(key)) null else getString(key)
internal fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)
private fun JSONArray.strings(): List<String> = List(length(), ::getString)

data class AgentControlProject(
    val id: String, val scopes: Set<String>, val workspaces: List<String>, val providers: List<String>,
    val worktree: Boolean, val base: String, val diff: Boolean,
) {
    internal constructor(row: JSONObject) : this(
        row.getString("id"), row.getJSONArray("scopes").strings().toSet(), row.getJSONArray("workspaces").strings(),
        row.getJSONArray("providers").strings(), row.getBoolean("worktree"), row.getString("base"), row.getBoolean("diff"),
    )
}

data class AgentControlModel(val id: String, val efforts: List<String>)

data class AgentControlProvider(
    val version: String, val mode: String, val steer: Boolean, val interrupt: Boolean,
    val models: List<AgentControlModel>, val defaultModel: String?,
) {
    internal constructor(row: JSONObject) : this(
        row.optString("version"), row.optString("mode"), row.optBoolean("steer"), row.optBoolean("interrupt"),
        row.optJSONArray("models")?.objects()?.map { AgentControlModel(it.getString("id"), it.getJSONArray("efforts").strings()) }.orEmpty(),
        row.optional("defaultModel"),
    )
}

data class AgentManagedTask(
    val id: String, val session: String, val project: String, val workspace: String, val provider: String,
    val state: String, val priority: Int, val observation: String?, val reason: String?, val verified: Boolean,
    val dependencies: List<String>, val title: String?, val tokens: Long?,
    val dependencyMode: String, val tokensPartial: Boolean = false,
) {
    internal constructor(row: JSONObject) : this(
        row.getString("id"), row.getString("session"), row.getString("project"), row.getString("workspace"),
        row.getString("provider"), row.getString("state"), row.getInt("priority"), row.optional("observation"),
        row.optional("reason"), row.getInt("verified") == 1, row.getJSONArray("dependencies").strings(),
        row.optional("title"), row.takeUnless { it.isNull("tokens") }?.getLong("tokens"),
        row.optString("dependencyMode", "success"), row.optBoolean("tokensPartial"),
    )
}

data class AgentControlSnapshot(
    val hostId: String, val projects: List<AgentControlProject>, val tasks: List<AgentManagedTask>,
    val providers: Map<String, AgentControlProvider>, val paused: Boolean, val parallel: Int,
) {
    internal constructor(value: JSONObject) : this(
        value.getString("hostId"), value.getJSONArray("projects").objects().map(::AgentControlProject),
        value.getJSONArray("tasks").objects().map(::AgentManagedTask),
        value.getJSONObject("providers").let { rows -> rows.keys().asSequence().associateWith { AgentControlProvider(rows.getJSONObject(it)) } },
        value.getBoolean("paused"), value.getInt("parallel"),
    )
}

data class AgentControlQuestion(val id: String, val text: String, val options: List<String>, val multiple: Boolean,
    val custom: Boolean, val descriptions: Map<String, String> = emptyMap())
data class AgentControlRequest(
    val id: String, val kind: String, val fingerprint: String, val expires: Long,
    val canApprove: Boolean, val description: String, val questions: List<AgentControlQuestion>,
) {
    internal constructor(row: JSONObject, context: JSONObject = row.getJSONObject("context")) : this(
        row.getString("id"), row.getString("kind"), row.getString("fingerprint"), row.getLong("expires"),
        context.optBoolean("canApprove"), if (row.getString("kind") == "permission") context.toString(2) else "",
        context.optJSONArray("questions")?.objects()?.map {
            AgentControlQuestion(it.getString("id"), it.getString("text"), it.getJSONArray("options").strings(),
                it.optBoolean("multiple"), it.optBoolean("custom"),
                it.optJSONArray("details")?.objects()?.associate { option ->
                    option.getString("label") to option.optString("description")
                }.orEmpty())
        }.orEmpty(),
    )
}

data class AgentControlMessage(val role: String, val text: String)
data class AgentControlDetail(val task: AgentManagedTask, val messages: List<AgentControlMessage>,
    val requests: List<AgentControlRequest>, val historicalGit: Map<String, String>) {
    internal constructor(row: JSONObject) : this(AgentManagedTask(row),
        row.getJSONArray("messages").objects().map { AgentControlMessage(it.getString("role"), it.getString("text")) },
        row.getJSONArray("requests").objects().map { AgentControlRequest(it) },
        row.optJSONObject("historicalGit")?.let { rows ->
            rows.keys().asSequence().associateWith { rows.getJSONObject(it).toString(2) }
        }.orEmpty())
}

data class AgentControlReceipt(val operationId: String, val action: String, val target: String?, val state: String,
    val reason: String?, val associationPending: Boolean = false, val associationOutcome: AgentTodoRecovery? = null) {
    internal constructor(row: JSONObject) : this(row.getString("operationId"), row.getString("action"),
        row.optional("target"), row.getString("state"), row.optional("reason"), row.optBoolean("associationPending"),
        row.optional("associationOutcome")?.let(AgentTodoRecovery::valueOf))
}

data class AgentControlPage(val items: List<AgentManagedTask>, val total: Int, val next: String?) {
    internal constructor(row: JSONObject) : this(row.getJSONArray("items").objects().map(::AgentManagedTask),
        row.getInt("total"), row.optional("next"))
}

data class AgentTodoIntent(val dataset: String?, val owner: String, val task: String, val occurrence: Int?) {
    internal fun json() = JSONObject().put("dataset", dataset).put("owner", owner)
        .put("task", task).put("occurrence", occurrence)
    internal constructor(row: JSONObject) : this(row.optional("dataset"), row.getString("owner"), row.getString("task"),
        row.takeUnless { it.isNull("occurrence") }?.getInt("occurrence"))
}

data class AgentSharedTodo(val revision: Long, val link: AgentTodoIntent?, val conflict: Boolean) {
    internal constructor(row: JSONObject) : this(row.optLong("revision"), row.optJSONObject("link")?.let(::AgentTodoIntent),
        row.optBoolean("conflict"))
}

data class AgentBusinessEvent(val id: String, val operation: String, val state: String, val time: Long)

data class AgentBusinessEvents(val source: String, val items: List<AgentBusinessEvent>) {
    internal constructor(row: JSONObject) : this(AgentProtocol.identity(row.getString("source")),
        row.getJSONArray("items").objects().also { require(it.size <= 96) }.map {
            AgentBusinessEvent(AgentProtocol.identity(it.getString("id")), AgentProtocol.identity(it.getString("operation")),
                AgentProtocol.identity(it.getString("state")), it.getLong("time"))
        })
}

class AgentOperationPending(val operationId: String, cause: Exception) : java.io.IOException("Control receipt pending", cause)
class AgentOperationCapacity(val critical: Boolean) : java.io.IOException("Local control journal is full")
data class AgentReceiptPage(val items: List<AgentControlReceipt>, val next: String?)
data class AgentOperationDisposition(val retryNotAccepted: Boolean = false, val stopped: Boolean = false,
    val windowClosed: Boolean = false)
data class AgentLocalOperation(val id: String, val archived: Boolean, val todo: AgentTodoIntent?, val target: String?,
    val disposition: AgentOperationDisposition = AgentOperationDisposition(), val recoveryError: Boolean = false,
    val windowRemainingMillis: Long? = null)
enum class AgentTodoRecovery { SAVED, ALREADY_LINKED, CONFLICT, UNLINKED, INVALID, STORAGE_FAILED, ABANDONED }
data class AgentTodoProtection(val unresolvedTarget: Boolean, val targets: Set<String>)

internal fun newOperationId(now: Long): String {
    val random = java.util.UUID.randomUUID()
    return java.util.UUID((now shl 16) or 0x7000 or (random.mostSignificantBits and 0xfff), random.leastSignificantBits).toString()
}

sealed interface AgentControlCommand {
    fun payload(): JSONObject

    data class Create(
        val workspace: String, val provider: String, val title: String, val prompt: String,
        val priority: Int = 0, val session: String? = null, val dependencies: List<String> = emptyList(),
        val model: String? = null, val effort: String? = null,
        val dependencyMode: String = "success", val startMode: String = "queue",
    ) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", "create").put("workspace", workspace)
            .put("provider", provider).put("title", title).put("prompt", prompt).put("priority", priority)
            .put("session", session).put("dependencies", JSONArray(dependencies)).put("model", model).put("effort", effort)
            .put("dependencyMode", dependencyMode).put("startMode", startMode)
    }

    enum class TaskAction(val wire: String) {
        CANCEL("cancel"), INTERRUPT("interrupt"), VERIFY("verify"), RETRY("retry")
    }

    data class Task(val task: String, val action: TaskAction) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", action.wire).put("task", task)
    }

    data class Priority(val task: String, val priority: Int) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", "priority").put("task", task).put("priority", priority)
    }

    data class Steer(val task: String, val prompt: String) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", "steer").put("task", task).put("prompt", prompt)
    }

    data class Decide(val task: String, val request: AgentControlRequest, val approve: Boolean) : AgentControlCommand {
        override fun payload(): JSONObject = boundRequest(task, request, "decide").put("approve", approve)
    }

    data class Answer(val task: String, val request: AgentControlRequest, val answers: Map<String, List<String>>?) : AgentControlCommand {
        override fun payload(): JSONObject = boundRequest(task, request, "answer").put("answers",
            answers?.let { values -> JSONObject().apply { values.forEach { (key, value) -> put(key, JSONArray(value)) } } }
                ?: JSONObject.NULL)
    }

    data class WorktreeCreate(val project: String, val base: String) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", "worktreeCreate")
            .put("project", project).put("base", base).put("confirm", true)
    }

    data class WorktreeRemove(val workspace: String) : AgentControlCommand {
        override fun payload(): JSONObject = JSONObject().put("action", "worktreeRemove")
            .put("workspace", workspace).put("confirm", true)
    }
}

private fun boundRequest(task: String, request: AgentControlRequest, action: String) =
    JSONObject().put("action", action).put("task", task).put("request", request.id).put("fingerprint", request.fingerprint)

interface AgentOperationJournal {
    fun reserve(binding: String, operation: String, fingerprint: String, todo: AgentTodoIntent? = null): String
    fun entries(binding: String): Set<String>
    fun remove(binding: String, operation: String)
    fun todo(binding: String, operation: String): AgentTodoIntent? = null
    fun target(binding: String, operation: String): String? = null
    fun rememberTarget(binding: String, operation: String, task: String) = Unit
    fun archive(binding: String, operation: String) = Unit
    fun archived(binding: String): Set<String> = emptySet()
    fun detachRetry(binding: String, operation: String) = Unit
    fun reserve(binding: String, operation: String, fingerprint: String, todo: AgentTodoIntent?, critical: Boolean): String =
        reserve(binding, operation, fingerprint, todo)
    /** Durably marks the first possible transmission; legacy entries are already attempted. */
    fun beginSend(binding: String, operation: String): Boolean = false
    fun abandonTodo(binding: String, operation: String) = Unit
    fun disposition(binding: String, operation: String): AgentOperationDisposition = AgentOperationDisposition()
    fun noteRetryNotAccepted(binding: String, operation: String) = Unit
    fun stopRetry(binding: String, operation: String) = Unit
    fun confirmWindowClosed(binding: String, operation: String) = Unit
}

internal fun commandWindowRemaining(operation: String, bridgeNow: Long): Long? {
    val id = java.util.UUID.fromString(operation)
    return if (id.version() == 7) ((id.mostSignificantBits ushr 16) + 3 * 86_400_000L - bridgeNow).coerceAtLeast(0) else null
}
