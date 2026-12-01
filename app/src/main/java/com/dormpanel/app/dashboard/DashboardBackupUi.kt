package com.dormpanel.app.dashboard

import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.dormpanel.app.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DashboardBackupUi(private val activity: MainActivity, private val backup: DashboardBackupService,
    private val pick: () -> Unit, private val create: (String) -> Unit) {

    fun show() {
        AlertDialog.Builder(activity).setTitle("桌面布局备份与恢复")
            .setMessage("备份保存首页卡片的类型、位置、尺寸、显示绑定与显示条件。恢复会替换当前桌面布局。课程、日程、待办、备忘正文和账号凭据均在布局备份范围之外。")
            .setNeutralButton("关闭", null)
            .setNegativeButton("选择备份文件") { _, _ -> pick() }
            .setPositiveButton("导出备份") { _, _ ->
                runCatching { backup.export() }.onSuccess {
                    backup.pendingExport = it
                    create(DashboardBackup.FILENAME)
                }.onFailure { toast(it.message ?: "无法导出桌面布局") }
            }.show()
    }

    fun selected(uri: Uri?) {
        if (uri == null) { backup.cancelRestore(); return }
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = checkNotNull(activity.contentResolver.openInputStream(uri)) { "无法读取布局文件" }
                        .use(DashboardBackup::read)
                    backup.decode(bytes)
                }
            }
            result.fold({ layout -> backup.preview(layout, ::review) }, { review(Result.failure(it)) })
        }
    }

    private fun review(result: Result<DashboardStateHolder.RestorePreview>) {
        if (activity.isFinishing || activity.isDestroyed) return
        result.onSuccess { preview ->
            AlertDialog.Builder(activity).setTitle("确认替换桌面布局").setMessage(preview.summary)
                .setNegativeButton("取消") { _, _ -> backup.cancelRestore() }
                .setOnCancelListener { backup.cancelRestore() }
                .setPositiveButton("确认恢复") { _, _ ->
                    backup.restore(preview) {
                        toast(if (it.isSuccess) "桌面布局已恢复" else "恢复失败，原布局已保留。请重新预览后重试。")
                    }
                }.show()
        }.onFailure {
            backup.markNotStarted()
            val message = if (it is IllegalArgumentException || it is IllegalStateException) it.message else null
            toast(message ?: "无法读取或解析布局文件")
        }
    }

    fun save(uri: Uri?) {
        val bytes = backup.pendingExport
        backup.pendingExport = null
        if (uri == null) return
        if (bytes == null) { toast("导出已失效，请重新导出"); return }
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(activity.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) } }
            }
            toast(if (result.isSuccess) "桌面备份已保存" else "无法写入备份文件，请重新选择保存位置")
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
