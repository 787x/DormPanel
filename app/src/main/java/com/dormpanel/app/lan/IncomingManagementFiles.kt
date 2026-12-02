package com.dormpanel.app.lan

import android.os.SystemClock
import com.dormpanel.app.apps.ApkInstallController
import com.dormpanel.app.apps.ApkMetadata
import com.dormpanel.app.apps.ApkStaging
import com.dormpanel.app.schedule.*
import org.json.JSONObject
import java.io.InputStream

internal class IncomingManagementFiles(
    private val schedule: ScheduleSource,
    private val profiles: TermScheduleProfileStore,
    private val apk: ApkInstallController,
) : SettingsEntryStreams, AutoCloseable {
    private data class Staged<T>(val id: String, val expiresAt: Long, val data: T)
    private data class Course(val preview: ImportPreview?, val term: String?, val fingerprint: String?)
    private var course: Staged<Course>? = null
    private var packageFile: Staged<ApkMetadata>? = null
    private var androidInstallId: String? = null
    private var closed = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val expiry = Runnable { expire() }

    @Synchronized private fun expire() {
        val now = SystemClock.elapsedRealtime()
        course?.takeIf { it.expiresAt <= now }?.let { course = null }
        packageFile?.takeIf { it.expiresAt <= now }?.let { discard("apk", it.id) }
        scheduleExpiry()
    }

    private fun scheduleExpiry() {
        main.removeCallbacks(expiry)
        if (!closed) listOfNotNull(course?.expiresAt, packageFile?.expiresAt).minOrNull()?.let {
            main.postDelayed(expiry, (it - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        }
    }

    override fun limit(kind: String): Long? = when (kind) {
        "course" -> ImportLimits.BYTES.toLong()
        "apk" -> ApkStaging.LIMIT
        else -> null
    }

    override fun upload(kind: String, id: String, input: InputStream, length: Long): Boolean {
        if (synchronized(this) { closed || course?.id == id || packageFile?.id == id }) return false
        val expires = SystemClock.elapsedRealtime() + 300_000L
        return when (kind) {
            "course" -> {
                val parsed = runCatching {
                    val artifact = ScheduleArtifact.read("手机课表", input, kind = "lan_upload")
                    when (val outcome = TimetableImporter(profiles = profiles).parseOutcome(artifact)) {
                        is TimetableImporter.ParseOutcome.Ready -> {
                            val preview = outcome.preview
                            Course(preview, preview.termKey, preview.termKey?.let {
                                profiles.get(it)?.let(TimetableImporter::profileFingerprint)
                            })
                        }
                        is TimetableImporter.ParseOutcome.NeedsProfile -> Course(null, outcome.structure.termKey, null)
                    }
                }.getOrNull() ?: return false
                synchronized(this) {
                    if (closed) false else { course = Staged(id, expires, parsed); scheduleExpiry(); true }
                }
            }
            "apk" -> {
                val parsed = runCatching { apk.stageIncoming(input, "upload.apk", "LAN management portal", length) }
                    .getOrNull() ?: return false
                synchronized(this) {
                    if (closed) { parsed.staged.file.delete(); false }
                    else {
                        packageFile?.data?.staged?.file?.delete()
                        packageFile = Staged(id, expires, parsed)
                        scheduleExpiry()
                        true
                    }
                }
            }
            else -> false
        }
    }

    @Synchronized fun preview(kind: String, id: String): JSONObject {
        fun <T> staged(input: Staged<T>?): T {
            portalRequire(input?.id == id && input.expiresAt > SystemClock.elapsedRealtime(), "上传文件已失效")
            return checkNotNull(input).data
        }
        return when (kind) {
            "course" -> {
                val selected = staged(course)
                val preview = selected.preview
                if (preview == null) JSONObject().put("detail", "学期 ${selected.term} 缺少有效配置，请先在课程页面设定。")
                    .put("ready", false)
                else JSONObject().put("detail", courseSummary(preview)).put("ready", true)
            }
            "apk" -> {
                val selected = staged(packageFile)
                val allowed = apk.allowed()
                JSONObject().put("detail", apkSummary(selected) + if (allowed) "" else "\n请先在 X08E 系统设置中允许 DormPanel 安装未知应用。")
                    .put("ready", allowed && selected.signatureMatches != false)
            }
            else -> throw SettingsEntryError("", "文件操作无效")
        }
    }

    @Synchronized fun prepare(kind: String, id: String): ReviewedPortalOperations.Operation {
        preview(kind, id)
        return when (kind) {
            "course" -> prepareCourse(checkNotNull(course).data).also { course = null }
            "apk" -> prepareApk(id, checkNotNull(packageFile).data).also { packageFile = null }
            else -> throw SettingsEntryError("", "文件操作无效")
        }
    }

    private fun prepareCourse(course: Course): ReviewedPortalOperations.Operation {
        val preview = course.preview ?: throw SettingsEntryError("", "请先在设备上设置对应学期，然后重新上传")
        val expected = schedule.state
        return ReviewedPortalOperations.Operation("导入新课表", courseSummary(preview), unknownOnNull = true) { done ->
            portalRequire(schedule.editable && !schedule.error && schedule.state === expected &&
                (course.term == null || profiles.get(course.term)?.let(TimetableImporter::profileFingerprint) == course.fingerprint),
                "课程或学期配置已变化，请重新预览")
            schedule.import(preview, preview.calendarName?.takeIf(String::isNotBlank) ?: "手机导入课表", null) { outcome ->
                when (outcome.exceptionOrNull()) {
                    null -> done(true, "课程来源已保存")
                    is ScheduleCommitUnconfirmed -> done(null, "保存结果待核对，请重新读取课程来源")
                    else -> done(false, "课表导入失败，请在设备上核对课程来源")
                }
            }
            null
        }
    }

    fun enteredAndroid(id: String) = androidInstallId == id

    private fun prepareApk(id: String, metadata: ApkMetadata): ReviewedPortalOperations.Operation =
        ReviewedPortalOperations.Operation("安装应用", apkSummary(metadata) +
            "\n接下来请在 X08E 完成 Android 安装确认，扫码会话可能结束。最终安装结果请以设备显示为准。",
            { metadata.staged.file.delete() }, unknownOnNull = true, resultState = { result, message ->
                if (result == false && message == "Android 安装已取消") "cancelled" else null
            }) { done ->
            apk.acceptReviewedPortalApk(metadata, { if (!closed) androidInstallId = id }) { outcome ->
                when (outcome) {
                    "installed" -> done(true, "Android 安装已完成")
                    "cancelled" -> done(false, "Android 安装已取消")
                    "unknown" -> done(null, "Android 安装最终结果尚未核对，请在 X08E 检查")
                    "dismissed" -> done(null, "安装已取消或结果待核对，请在 X08E 检查")
                    "changed" -> done(false, "APK、已安装版本或签名状态已变化，请重新上传核对")
                    "unavailable" -> done(false, "安装器正忙或尚未授权，请在 X08E 核对")
                    else -> done(false, "Android 安装未完成，请在 X08E 检查")
                }
            }
            null
        }

    @Synchronized fun discard(kind: String, id: String) {
        when (kind) {
            "course" -> if (course?.id == id) course = null
            "apk" -> if (packageFile?.id == id) {
                packageFile?.data?.staged?.file?.delete()
                packageFile = null
            }
            else -> throw SettingsEntryError("", "文件类型无效")
        }
    }

    @Synchronized override fun close() {
        closed = true
        main.removeCallbacks(expiry)
        course = null
        packageFile?.data?.staged?.file?.delete()
        packageFile = null
    }

    private fun courseSummary(preview: ImportPreview) = buildString {
        append("新课程来源 · ${preview.calendarName.orEmpty()}\n")
        append("${preview.seriesCount} 门课程 · ${preview.occurrences.size} 个课次")
        preview.termKey?.let { append("\n学期 $it · ${preview.week1Monday} · ${preview.timezone}") }
        append("\n" + preview.occurrences.take(4).joinToString("、") { it.title })
    }

    private fun apkSummary(metadata: ApkMetadata) = buildString {
        append("${metadata.label}\n${metadata.packageName}\n版本 ${metadata.versionName}（${metadata.versionCode}）")
        append("\n签名 SHA-256 ${metadata.signingSha256}")
        when (metadata.signatureMatches) {
            false -> append("\n与已安装应用的签名不匹配")
            true -> append("\n已安装版本 ${metadata.installedVersion} · 签名匹配")
            null -> Unit
        }
    }
}
