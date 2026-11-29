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

    class Operation(
        val title: String,
        val impact: String,
        val execute: ((Boolean, String) -> Unit) -> (() -> Unit)?,
    )

    fun status(): JSONObject = slot.current.let {
        JSONObject().put("revision", it.revision).put("state", it.state).put("message", it.message)
    }

    fun submit(revision: String?, prepare: () -> Operation) {
        slot.validate(revision)
        val operation = prepare()
        val ticket = slot.begin()
        fun finish(expected: String, state: String, message: String) {
            if (!active() || !slot.finish(ticket, expected, state, message)) return
            stop?.invoke()
            stop = null
        }
        val review = AlertDialog.Builder(context).setTitle(operation.title).setMessage(operation.impact)
            .setNegativeButton("取消") { _, _ -> finish("pending", "cancelled", "已在 X08E 取消") }
            .setOnCancelListener { finish("pending", "cancelled", "已在 X08E 取消") }
            .setPositiveButton("确认") { _, _ ->
                if (active() && slot.run(ticket)) {
                    try {
                        val cleanup = operation.execute { success, message ->
                            finish("running", if (success) "success" else "failed", message)
                        }
                        if (slot.current.revision == ticket && slot.current.busy) stop = cleanup
                        else cleanup?.invoke()
                    } catch (error: SettingsEntryError) {
                        finish("running", "failed", error.message.orEmpty())
                    } catch (_: Exception) {
                        finish("running", "failed", "设备无法完成此操作，请读取设备状态后重试")
                    }
                }
            }.create()
        dialog = review
        review.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        review.setOnDismissListener { if (dialog === review) dialog = null }
        try {
            review.show()
        } catch (_: RuntimeException) {
            dialog = null
            finish("pending", "failed", "无法打开设备确认窗口，请重试")
        }
    }

    fun close() {
        slot.close()
        dialog?.dismiss()
        dialog = null
        stop?.invoke()
        stop = null
    }
}

internal class PortalOperationSlot {
    data class Status(val revision: Int, val state: String, val message: String) {
        val busy get() = state == "pending" || state == "running"
    }

    @Volatile var current = Status(0, "ready", "")
        private set

    fun validate(revision: String?) {
        if (current.busy) throw SettingsEntryError("", "请先完成 X08E 上正在处理的请求")
        if (current.state == "closed" || current.revision.toString() != revision) {
            throw SettingsEntryError("", "操作状态已变化，请读取设备状态")
        }
    }

    fun begin(): Int {
        current = Status(current.revision + 1, "pending", "请在 X08E 上核对并确认")
        return current.revision
    }

    fun run(ticket: Int) = transition(ticket, "pending", "running", "X08E 正在处理")
    fun finish(ticket: Int, expected: String, state: String, message: String) =
        transition(ticket, expected, state, message)

    private fun transition(ticket: Int, expected: String, state: String, message: String): Boolean {
        if (current.revision != ticket || current.state != expected) return false
        current = Status(ticket, state, message)
        return true
    }

    fun close() { current = Status(current.revision, "closed", "") }
}
