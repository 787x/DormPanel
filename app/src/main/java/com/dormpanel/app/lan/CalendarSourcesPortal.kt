package com.dormpanel.app.lan

import android.content.Context
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.calendar.CalendarSourceInfo
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.calendar.WebcalFailure
import com.dormpanel.app.calendar.cacheIsStale
import com.dormpanel.app.calendar.label
import com.dormpanel.app.calendar.redactWebcalLink
import com.dormpanel.app.calendar.webcalIntervals
import com.dormpanel.app.calendar.webcalMessage
import com.dormpanel.app.calendar.webcalUrl
import com.dormpanel.app.icloud.CalDavProblem
import com.dormpanel.app.icloud.CalendarAccess
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.refreshChoices
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal class CalendarSourcesPortal(
    private val context: Context,
    private val cloud: CloudCalendarService?,
    private val imported: ImportedCalendars?,
    private val active: () -> Boolean,
) {
    private val subscriptions get() = imported?.subscriptions
    private fun sources() = imported?.sources.orEmpty().filter { it.webcal != null }
    var previewState: JSONObject? = null
        private set

    private fun cloudConfig(service: CloudCalendarService) = JSONObject()
        .put("connected", service.connected)
        .put("settingsRevision", service.settingsRevision)
        .put("pending", service.hasPendingWrites)
        .put("retained", service.hasRetainedWrites)
        .put("minutes", service.refreshMinutes)
        .put("selected", JSONArray(service.selected.sorted()))
        .put("calendars", JSONArray(service.calendars.sortedBy { it.id }.map {
            JSONObject().put("id", it.id).put("name", visibleName(it.name)).put("color", it.color ?: JSONObject.NULL)
                .put("access", when (it.access) {
                    CalendarAccess.READ_ONLY -> "只读"
                    CalendarAccess.WRITABLE -> "可写"
                    CalendarAccess.UNKNOWN -> "权限未知"
                })
                .put("create", it.privileges.bind).put("edit", it.privileges.content).put("delete", it.privileges.unbind)
        })).stamped()

    fun icloudState(): Any = cloud?.let { service ->
        cloudConfig(service).put("intervals", JSONArray(refreshChoices))
            .put("busy", service.isBusy).put("syncing", service.isSyncing).put("status", service.connectionLabel())
            .put("account", service.maskedAccount ?: JSONObject.NULL)
            .put("cachedWindows", service.cachedWindows).put("lastCheck", service.lastCacheCheck)
    } ?: JSONObject.NULL

    private fun webcalConfig(source: CalendarSourceInfo): JSONObject {
        val info = checkNotNull(source.webcal)
        return JSONObject().put("id", source.id).put("revision", info.revision)
            .put("name", source.name).put("color", source.color).put("visible", source.visible)
            .put("automatic", info.automatic).put("minutes", info.minutes).put("https", info.https).stamped()
    }

    private fun webcalCatalog() = JSONObject().put("ids", JSONArray(sources().map { it.id }.sorted())).stamped()

    fun webcalState(): Any {
        val service = subscriptions ?: return JSONObject.NULL
        return webcalCatalog().put("intervals", JSONArray(webcalIntervals))
            .put("colors", JSONArray(webcalColors.toList())).put("busy", imported?.loading == true).put("loadError", imported?.webcalLoadError == true)
            .put("sources", JSONArray(sources().map { source ->
                val info = checkNotNull(source.webcal)
                webcalConfig(source).put("name", info.publicName ?: source.name.redactWebcalLink())
                    .put("summary", source.summary?.label().orEmpty())
                    .put("checkedAt", info.checkedAt).put("successAt", info.successAt).put("updatedAt", info.updatedAt)
                    .put("failures", info.failures).put("error", info.error.orEmpty())
                    .put("stale", info.cacheIsStale(System.currentTimeMillis()))
                    .put("remaining", service.cooldownRemaining(info.cooldown))
                    .put("refreshing", service.refreshing(source.id))
            }))
    }

    fun prepare(form: CalendarPortalForm, kind: String): ReviewedPortalOperations.Operation = when (kind) {
        "icloud_connect", "icloud_selection", "icloud_interval", "icloud_refresh", "icloud_clear", "icloud_disconnect" ->
            prepareCloud(form, kind)
        "webcal_link", "webcal_configure", "webcal_refresh", "webcal_delete" -> prepareWebcal(form, kind)
        else -> throw SettingsEntryError("", "日历操作无效")
    }

    private fun prepareCloud(form: CalendarPortalForm, kind: String): ReviewedPortalOperations.Operation {
        val service = cloud ?: throw SettingsEntryError("", "设备暂不支持 iCloud")
        fun validate() {
            requireField(!service.isBusy, "", "iCloud 正在处理其他操作，请稍候")
            requireField(kind == "icloud_connect" || service.connected, "", "请先连接 iCloud")
            form.version(cloudConfig(service))
        }
        validate()
        val keepPending = service.hasPendingWrites
        val warning = if (keepPending)
            "\n当前账户有待写记录或队列不可读。更换或断开后，原账户待写记录保留在本机，无法继续提交。" else ""
        fun review(title: String, impact: String, success: String, execute: ((CalDavProblem?) -> Unit) -> (() -> Unit)?) =
            ReviewedPortalOperations.Operation(title, impact) { done ->
                validate()
                execute { problem ->
                    val applied = when (problem) {
                        null -> true
                        CalDavProblem.CANCELLED -> null
                        else -> false
                    }
                    done(applied, problem?.label ?: success)
                }
            }
        return when (kind) {
            "icloud_connect" -> {
                form.fields("icloud_email", "icloud_password")
                val email = form.text("icloud_email", 254).trim()
                val password = form.text("icloud_password", 128).trim()
                requireField(email.length >= 3 && email.count { it == '@' } == 1 &&
                    email.none { it.isWhitespace() || it.isISOControl() || it == ':' },
                    "icloud_email", "请输入有效的 Apple Account 邮箱")
                requireField(password.isNotEmpty() && password.none { it.isWhitespace() || it.isISOControl() },
                    "icloud_password", "请输入专用 App 密码")
                review("验证 iCloud 账户", "Apple Account · $email\n验证凭据并发现日历。更换账户时会清理原账户缓存。$warning",
                    "iCloud 账户已验证，日历列表已保存") { service.connect(email, password, keepPending, it) }
            }
            "icloud_selection" -> {
                form.fields("icloud_selected")
                val available = service.calendars.map { it.id }.toSet()
                val selected = form.set("icloud_selected", available + service.selected)
                val names = service.calendars.filter { it.id in selected }.joinToString("\n") { visibleName(it.name) }
                val missing = (selected - available).size
                review("保存 iCloud 全局显示选择",
                    names.ifEmpty { "没有选中已发现的日历" } + if (missing > 0) "\n另保留 $missing 个暂不可用日历" else "",
                    "已保存 iCloud 全局显示选择") { service.setSelection(selected, it); null }
            }
            "icloud_interval" -> {
                form.fields("icloud_minutes")
                val minutes = form.one("icloud_minutes", refreshChoices.map(Int::toString).toSet()).toInt()
                review("保存 iCloud 刷新周期", "每 $minutes 分钟自动刷新。", "已保存 iCloud 刷新周期") {
                    service.setRefresh(minutes, it)
                    null
                }
            }
            "icloud_refresh" -> {
                form.fields()
                review("刷新 iCloud 日历", "重新发现日历并刷新当前使用的缓存范围。", "iCloud 日历已刷新", service::refreshReviewed)
            }
            "icloud_clear" -> {
                form.fields()
                review("清除本机 iCloud 缓存", "保留连接和显示选择，联网后会重新读取日历。", "已清除 iCloud 缓存") {
                    service.clearCache(it)
                    null
                }
            }
            else -> {
                form.fields()
                review("断开 iCloud", "清除此设备上的 iCloud 凭据、显示选择和事件缓存。$warning", "已断开 iCloud") {
                    service.disconnect(keepPending, it)
                    null
                }
            }
        }
    }

    private fun prepareWebcal(form: CalendarPortalForm, kind: String): ReviewedPortalOperations.Operation {
        val service = subscriptions ?: throw SettingsEntryError("", "设备暂不支持网络订阅")
        val id = form.text("webcal_id", 64)
        fun validate(): CalendarSourceInfo? {
            requireField(imported?.loading == false && !imported.webcalLoadError, "", "网络订阅尚未就绪，请读取设备状态")
            if (kind == "webcal_link" && id.isEmpty()) {
                form.version(webcalCatalog())
                return null
            }
            val source = sources().find { it.id == id } ?: throw SettingsEntryError("", "订阅已移除，请读取设备状态")
            form.version(webcalConfig(source))
            return source
        }
        val target = validate()
        val name = target?.let { it.webcal?.publicName ?: it.name.redactWebcalLink() }.orEmpty()
        fun review(title: String, impact: String, success: String,
            execute: (CalendarSourceInfo, (Result<Unit>) -> Unit) -> (() -> Unit)?,
        ) = ReviewedPortalOperations.Operation(title, impact) { done ->
            execute(checkNotNull(validate())) { result -> done(result.isSuccess, result.fold({ success }, Throwable::webcalMessage)) }
        }
        return when (kind) {
            "webcal_configure" -> {
                form.fields("webcal_id", "webcal_name", "webcal_color", "webcal_visible", "webcal_automatic", "webcal_minutes")
                val entered = form.text("webcal_name", 120).trim()
                requireField(entered.isNotBlank(), "webcal_name", "请输入订阅名称")
                val newName = if (entered == name) checkNotNull(target).name else entered
                val color = form.one("webcal_color", (webcalColors + checkNotNull(target).color).map(Int::toString).toSet()).toInt()
                val visible = form.flag("webcal_visible")
                val automatic = form.flag("webcal_automatic")
                val minutes = form.one("webcal_minutes", webcalIntervals.map(Int::toString).toSet()).toInt()
                review("保存网络订阅设置", "「$name」 → 「${visibleName(newName)}」\n${if (visible) "显示" else "隐藏"} · " +
                    if (automatic) "每 $minutes 分钟自动刷新" else "关闭自动刷新", "已保存网络订阅设置") { source, done ->
                    service.configure(source, newName, color, visible, automatic, minutes, checkSettings = true, done = done)
                    null
                }
            }
            "webcal_refresh" -> {
                form.fields("webcal_id")
                review("刷新网络订阅", "刷新「$name」。如果请求失败，保留有效缓存。", "网络订阅已刷新") { source, done ->
                    service.refresh(source, checkSettings = true, done = done)
                }
            }
            "webcal_delete" -> {
                form.fields("webcal_id")
                review("删除网络订阅", "删除「$name」及本机缓存。", "网络订阅及缓存已删除") { source, done ->
                    service.delete(source, checkSettings = true, done = done)
                    null
                }
            }
            else -> {
                form.fields("webcal_id", "webcal_url")
                val url = try {
                    webcalUrl(form.text("webcal_url", 4096))
                } catch (failure: WebcalFailure) {
                    throw SettingsEntryError("webcal_url", failure.label)
                }
                val title = if (target == null) "添加网络订阅" else "替换「$name」的订阅链接"
                val transport = if (url.isHttps) "HTTPS" else "HTTP 明文连接"
                val warning = if (url.isHttps) "" else "\n同一网络中的其他人可能看到链接中的令牌和日历内容。"
                ReviewedPortalOperations.Operation("检查网络订阅链接", "$title\n访问 ${url.host} · $transport$warning\n检查完成后请核对预览，再确认保存。") { done ->
                    val checked = validate()
                    var confirmation: AlertDialog? = null
                    val request = service.preview(url, checked, ZoneId.systemDefault(), checkSettings = true) { result ->
                        if (!active()) return@preview
                        result.onSuccess { preview ->
                            val previewName = preview.publicName ?: "未命名日历"
                            val summary = preview.summary.label()
                            previewState = JSONObject().put("name", previewName).put("summary", summary).put("transport", transport)
                            fun cancel() = done(null, "已在 X08E 取消保存订阅")
                            try {
                                confirmation = AlertDialog.Builder(context).setTitle(title)
                                    .setMessage("$transport\n$previewName\n$summary")
                                    .setNegativeButton("取消") { _, _ -> cancel() }
                                    .setOnCancelListener { cancel() }
                                    .setPositiveButton("确认保存") { _, _ ->
                                        if (active()) try {
                                            validate()
                                            previewState = null
                                            service.save(preview, checked, checkSettings = true) { saved ->
                                                done(saved.isSuccess, saved.fold({ "网络订阅已保存" }, Throwable::webcalMessage))
                                            }
                                        } catch (error: SettingsEntryError) {
                                            done(false, error.message.orEmpty())
                                        } catch (_: RuntimeException) {
                                            done(false, "无法保存网络订阅，请读取设备状态")
                                        }
                                    }.create().apply {
                                        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                                        show()
                                    }
                            } catch (_: RuntimeException) {
                                done(false, "无法打开订阅预览确认窗口")
                            }
                        }.onFailure { done(false, it.webcalMessage()) }
                    }
                    val cleanup = {
                        previewState = null
                        confirmation?.dismiss()
                        request.cancel()
                    }
                    cleanup
                }
            }
        }
    }

    companion object {
        private val urlText = Regex("(?i)(?:https?|webcals?)://\\S+")
        private fun visibleName(name: String) = urlText.replace(name, "〔链接已隐藏〕")
        private val webcalColors = setOf(0xff397d4b.toInt(), 0xffaa4652.toInt(), 0xff7959af.toInt(), 0xffa15c1f.toInt(),
            com.dormpanel.app.calendar.DEFAULT_ICS_COLOR)
    }
}
