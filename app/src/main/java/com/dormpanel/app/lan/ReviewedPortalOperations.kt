package com.dormpanel.app.lan

import android.content.Context
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject

/** One reviewed operation at a time. The owner closes this with the capability session. */
internal class ReviewedPortalOperations(
    private val context: Context,
    private val active: () -> Boolean,
) {
    private val slot = PortalOperationSlot()
    val busy get() = slot.current.busy
    private var dialog: AlertDialog? = null
    private var stop: (() -> Unit)? = null
    private var cancelReview: (() -> Unit)? = null

    class Operation(
        val title: String,
        val impact: String,
        val onCancelled: (() -> Unit)? = null,
        val unknownOnNull: Boolean = false,
        val pendingOnSuccess: Boolean = false,
        val confirmLabel: String = "确认",
        val alternativeLabel: String? = null,
        val executeAlternative: (((Boolean?, String) -> Unit) -> (() -> Unit)?)? = null,
        val resultState: ((Boolean?, String) -> String?)? = null,
        val execute: ((Boolean?, String) -> Unit) -> (() -> Unit)?,
    )

    fun status() = slot.current.json()

    fun receipt(id: String) = slot.resolve(id)?.json()
        ?: JSONObject().put("id", id).put("state", "missing")

    private fun PortalOperationSlot.Status.json() =
        JSONObject().put("revision", revision).put("state", state).put("message", message).put("id", id)

    fun submit(id: String, fingerprint: String, revision: String?, prepare: () -> Operation) {
        val ticket = accept(id, fingerprint, revision, false, prepare) ?: return
        review(ticket.revision, ticket.payload)
    }

    fun submitChecked(id: String, fingerprint: String, revision: String?,
        prepare: () -> (((Result<Operation>) -> Unit) -> Unit),
    ) {
        val ticket = accept(id, fingerprint, revision, true, prepare) ?: return
        fun checked(result: Result<Operation>) {
            if (!active()) return
            result.onSuccess {
                if (slot.readyForReview(ticket.revision)) review(ticket.revision, it)
            }.onFailure {
                slot.finish(ticket.revision, "checking", "failed",
                    (it as? SettingsEntryError)?.message ?: "设备无法检查文件，请读取设备状态后重试")
            }
        }
        try { ticket.payload(::checked) } catch (error: Exception) { checked(Result.failure(error)) }
    }

    private fun <T> accept(id: String, fingerprint: String, revision: String?, checking: Boolean, prepare: () -> T) =
        slot.accept(id, fingerprint, revision, checking) {
            prepare().also {
                if (!active()) throw SettingsEntryError("", "扫码会话已结束")
            }
        }

    private fun review(revision: Int, operation: Operation) {
        fun finish(expected: String, state: String, message: String) {
            if (!active() || !slot.finish(revision, expected, state, message)) return
            stop?.invoke()
            stop = null
        }
        fun cancel() {
            cancelReview?.invoke()
            cancelReview = null
            finish("pending", "cancelled", "已在 X08E 取消")
        }
        fun confirmed(execute: ((Boolean?, String) -> Unit) -> (() -> Unit)?) {
            if (!active() || !slot.run(revision)) return
            cancelReview = null
            try {
                val cleanup = execute { success, message ->
                    val state = operation.resultState?.invoke(success, message) ?: when (success) {
                        true -> if (operation.pendingOnSuccess) "saved_pending" else "success"
                        false -> "failed"
                        null -> if (operation.unknownOnNull) "unknown" else "cancelled"
                    }
                    finish("running", state, message)
                }
                if (slot.current.revision == revision && slot.current.busy) stop = cleanup
                else cleanup?.invoke()
            } catch (error: SettingsEntryError) {
                finish("running", "failed", error.message.orEmpty())
            } catch (_: Exception) {
                finish("running", "failed", "设备无法完成此操作，请读取设备状态后重试")
            }
        }
        try {
            cancelReview = operation.onCancelled
            val review = AlertDialog.Builder(context).setTitle(operation.title).setMessage(operation.impact)
                .setNegativeButton("取消") { _, _ -> cancel() }
                .setOnCancelListener { cancel() }
                .setPositiveButton(operation.confirmLabel) { _, _ -> confirmed(operation.execute) }
                .apply {
                    operation.executeAlternative?.let { alternative ->
                        setNeutralButton(operation.alternativeLabel) { _, _ -> confirmed(alternative) }
                    }
                }.create()
            dialog = review
            review.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            review.setOnDismissListener { if (dialog === review) dialog = null }
            review.show()
        } catch (_: RuntimeException) {
            dialog?.dismiss()
            dialog = null
            cancelReview?.invoke()
            cancelReview = null
            finish("pending", "failed", "无法打开设备确认窗口，请重试")
        }
    }

    fun close() {
        slot.close()
        cancelReview?.invoke()
        cancelReview = null
        dialog?.dismiss()
        dialog = null
        stop?.invoke()
        stop = null
    }
}

internal class PortalOperationSlot {
    data class Status(val revision: Int, val state: String, val message: String, val id: String = "") {
        val busy get() = state in setOf("checking", "pending", "running")
    }
    data class Ticket<T>(val revision: Int, val payload: T)
    private data class Receipt(val fingerprint: String, val status: Status)

    // Keep accepted receipts for the entire capability session, including after later operations.
    private val receipts = mutableMapOf<String, Receipt>()
    private val retired = mutableSetOf<String>()
    @Volatile var current = Status(0, "ready", "")
        private set

    fun resolve(id: String): Status? {
        receipts[id]?.let { return it.status }
        // Fence an unaccepted ID before telling the browser it can start a new operation.
        // A delayed HTTP request for this ID may still arrive on another connection.
        if (receipts.size + retired.size < 256) retired.add(id)
        return null
    }

    private fun requireCapacity() {
        if (receipts.size + retired.size >= 256) {
            throw SettingsEntryError("", "本次会话的操作次数已用完，请重新扫码")
        }
    }

    fun <T> accept(id: String, fingerprint: String, revision: String?, checking: Boolean = false, prepare: () -> T): Ticket<T>? {
        if (current.state == "closed") throw SettingsEntryError("", "扫码会话已结束")
        receipts[id]?.let {
            if (it.fingerprint != fingerprint) throw SettingsEntryError("", "操作标识已用于其他请求")
            return null
        }
        if (id in retired) throw SettingsEntryError("", "此请求已结束，请重新提交")
        if (current.busy) throw SettingsEntryError("", "请先完成 X08E 上正在处理的请求")
        if (current.revision.toString() != revision) throw SettingsEntryError("", "操作状态已变化，请读取设备状态")
        requireCapacity()
        val payload = prepare()
        val next = if (checking) Status(current.revision + 1, "checking", "X08E 正在检查文件", id)
            else Status(current.revision + 1, "pending", "请在 X08E 上核对并确认", id)
        receipts[id] = Receipt(fingerprint, next)
        current = next
        return Ticket(next.revision, payload)
    }

    fun run(ticket: Int) = transition(ticket, "pending", "running", "X08E 正在处理")
    fun readyForReview(ticket: Int) = transition(ticket, "checking", "pending", "请在 X08E 上核对并确认")
    fun finish(ticket: Int, expected: String, state: String, message: String) =
        transition(ticket, expected, state, message)

    private fun transition(ticket: Int, expected: String, state: String, message: String): Boolean {
        if (current.revision != ticket || current.state != expected) return false
        val next = current.copy(state = state, message = message)
        receipts[next.id] = receipts.getValue(next.id).copy(status = next)
        current = next
        return true
    }

    fun close() {
        if (current.state == "checking") transition(current.revision, "checking", "cancelled", "扫码会话已结束")
        if (current.state == "pending") transition(current.revision, "pending", "cancelled", "扫码会话已结束")
        current = Status(current.revision, "closed", "")
    }
}
