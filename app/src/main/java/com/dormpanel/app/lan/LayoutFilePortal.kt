package com.dormpanel.app.lan

import android.os.SystemClock
import com.dormpanel.app.dashboard.DashboardBackup
import com.dormpanel.app.dashboard.DashboardBackupService

/** Session-owned transfers. Only the reviewed operation can publish a download or start a restore. */
internal class LayoutFilePortal(private val backup: DashboardBackupService) : SettingsEntryFiles {
    private data class Upload(val id: String, val bytes: ByteArray, val expires: Long)

    private var staged: Upload? = null
    private var approved: SettingsEntryDownload? = null
    private var closed = false
    // Preview, review and session closure run on the main thread.
    private var checkingRestore = false

    @Synchronized override fun upload(id: String, bytes: ByteArray): Boolean {
        if (closed || bytes.size !in 1..DashboardBackup.MAX_BYTES) return false
        val previous = staged
        if (previous?.id == id && !previous.bytes.contentEquals(bytes)) return false
        staged = Upload(id, bytes, SystemClock.elapsedRealtime() + 60_000L)
        return true
    }

    @Synchronized override fun download(id: String): SettingsEntryDownload? {
        if (closed) return null
        return approved?.takeIf { it.id == id }?.also { approved = null }
    }

    @Synchronized fun close() {
        closed = true
        staged = null
        approved = null
        if (checkingRestore) {
            checkingRestore = false
            backup.cancelRestore()
        }
    }

    @Synchronized private fun take(id: String): ByteArray {
        val current = staged
        if (current?.id != id || current.expires <= SystemClock.elapsedRealtime()) {
            throw SettingsEntryError("", "上传文件已失效，请重新选择文件")
        }
        staged = null
        return current.bytes
    }

    fun prepareExport(id: String) = ReviewedPortalOperations.Operation("向手机下载桌面备份",
        "允许当前扫码会话下载此刻已保存的桌面布局和卡片绑定。请核对操作手机。") { done ->
        val bytes = try { backup.export() } catch (error: IllegalArgumentException) {
            throw SettingsEntryError("", error.message.orEmpty())
        } catch (_: IllegalStateException) {
            throw SettingsEntryError("", "桌面尚未保存，请稍后重试")
        }
        synchronized(this) {
            if (!closed) approved = SettingsEntryDownload(id, DashboardBackup.FILENAME, bytes)
        }
        done(true, "桌面备份已授权，可以下载")
        null
    }

    fun prepareRestore(id: String): ((Result<ReviewedPortalOperations.Operation>) -> Unit) -> Unit {
        val layout = try {
            backup.decode(take(id))
        } catch (error: Exception) {
            backup.markNotStarted()
            throw SettingsEntryError("", restorePreviewMessage(error))
        }
        return { checked ->
            checkingRestore = true
            backup.preview(layout) { result ->
                if (checkingRestore) {
                    checkingRestore = false
                    checked(result.map { preview ->
                        ReviewedPortalOperations.Operation("恢复桌面布局", preview.summary, backup::cancelRestore) { done ->
                            backup.restore(preview) {
                                done(it.isSuccess, if (it.isSuccess) "桌面已恢复" else "恢复失败，原布局已保留。请重新预览后重试。")
                            }
                            null
                        }
                    }.recoverCatching { error ->
                        backup.markNotStarted()
                        throw SettingsEntryError("", restorePreviewMessage(error))
                    })
                }
            }
        }
    }

    private fun restorePreviewMessage(error: Throwable) =
        (error as? IllegalArgumentException)?.message ?: (error as? IllegalStateException)?.message
            ?: "布局文件格式或内容无效"
}
