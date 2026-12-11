package com.dormpanel.phone

import com.dormpanel.app.schedule.AndroidProductivity
import com.dormpanel.app.schedule.ProductivityEdit
import com.dormpanel.app.schedule.ProductivityRecord
import com.dormpanel.app.schedule.ProductivityView
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Returns false when the persisted identity already exists, including after loss of the prior result. */
internal suspend fun savePhoneAgentResult(data: AndroidProductivity, dataset: String?, expectedDataset: String,
    host: String, task: String, list: String?, copy: String, title: String, text: String): Boolean {
    require(text.isNotBlank() && copy.length <= 80)
    require(dataset == null || dataset == expectedDataset)
    suspend fun load() = suspendCancellableCoroutine<Result<ProductivityView>> { continuation ->
        data.load(dataset) { continuation.resume(it) }
    }.getOrThrow()
    val latest = load()
    val version = checkNotNull(latest.version)
    require(version.datasetId == expectedDataset && latest.writeBlock == null)
    val suffix = if (copy.isEmpty()) "" else "|copy:$copy"
    val id = UUID.nameUUIDFromBytes(("agent-result|$host|$task|$expectedDataset|" + list.orEmpty() + suffix)
        .encodeToByteArray()).toString()
    fun exists(current: ProductivityView) = current.version?.datasetId == expectedDataset &&
        (current.content.tasks.any { it.id == id } || current.content.memos.any { it.id == id })
    if (exists(latest)) return false
    require(list == null || latest.content.lists.any { it.id == list })
    val record = if (list == null) ProductivityRecord.Memo(id, title, text)
    else ProductivityRecord.Task(id, list, text, false,
        (latest.content.tasks.filter { it.listId == list }.maxOfOrNull { it.position } ?: -1) + 1)
    val outcome = suspendCancellableCoroutine<Result<Unit>> { continuation ->
        data.save(version, listOf(ProductivityEdit.Create(record)), { continuation.resume(it) })
    }
    check(outcome.isSuccess || exists(load())) { "保存结果待核对，请保留原保存位置及用途后重试。" }
    return true
}
