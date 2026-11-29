package com.dormpanel.app.calendar

import android.app.DatePickerDialog
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.ThemeMode
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.lan.PhoneEntryUi
import com.dormpanel.app.lan.SettingsEntryReply
import com.dormpanel.app.schedule.CalendarAgendaItem
import com.dormpanel.app.schedule.ScheduleSource
import com.dormpanel.app.schedule.dp
import com.dormpanel.app.schedule.label
import com.dormpanel.app.schedule.scheduleButton
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import okhttp3.HttpUrl

class CalendarFileUi(
    private val context: Context,
    private val source: ScheduleSource,
    private val calendars: ImportedCalendars,
    private val appearance: AppearanceController,
    private val pick: () -> Unit,
    private val create: (String) -> Unit,
) {
    private var dialog: AlertDialog? = null
    private var picker: DatePickerDialog? = null
    private var closed = false
    private val phone = PhoneEntryUi(context)

    private val resolver get() = context.contentResolver
    private val dialogContext get() = calendarDialogContext(context, appearance.state.themeMode)
    private fun toast(message: String) {
        if (!closed) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun show(builder: AlertDialog.Builder): AlertDialog {
        dialog?.dismiss()
        return builder.show().also {
            dialog = it
            it.applyCalendarAppearance(appearance)
        }
    }

    private fun alert(title: String) = AlertDialog.Builder(dialogContext).setTitle(title)
    private fun message(title: String, text: String) {
        if (!closed) show(alert(title).setMessage(text).setPositiveButton("关闭", null))
    }

    internal fun choose(target: CalendarSourceInfo? = null) {
        calendars.pendingImportTarget = target
        pick()
    }

    fun selected(uri: Uri, requiresReplacement: Boolean) {
        val target = calendars.pendingImportTarget
        calendars.pendingImportTarget = null
        if (requiresReplacement && target == null) {
            toast("替换预览已失效，请重新选择来源。")
            return
        }
        val zone = source.clock.zone()
        calendars.run({
            val filename = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }?.take(180) ?: "日历.ics"
            val file = requireNotNull(resolver.openInputStream(uri)) { "无法打开文件。" }.use {
                CalendarFile.read(it, zone)
            }
            Triple(filename, file, file.summary(zone))
        }) { result ->
            if (!closed) result.onSuccess { (filename, file, summary) -> preview(filename, file, summary, target) }
                .onFailure { message("无法导入 ICS", it.calendarMessage()) }
        }
    }

    private fun preview(filename: String, file: CalendarFile, summary: CalendarFileSummary, target: CalendarSourceInfo?) {
        if (target != null && calendars.sources.none { it.id == target.id && it.fingerprint == target.fingerprint }) {
            message("无法替换 ICS 来源", "来源已变化，请重新选择。")
            return
        }
        val options = listOf(null) + calendars.sources.filter { it.webcal == null }
        val labels = options.map { if (it == null) "新建来源" else "替换「${it.name}」· ${it.filename}" }
        val body = dialogContext.scheduleColumn()
        body.addView(dialogContext.scheduleLabel("$filename\n${file.calendar.name ?: "未命名日历"}\n${summary.label()}", 18f))
        val duplicate = calendars.sources.firstOrNull { it.webcal == null && it.fingerprint == file.fingerprint }
        if (duplicate != null) body.addView(dialogContext.scheduleLabel("相同文件已保存在「${duplicate.name}」。", 16f))
        body.addView(dialogContext.scheduleLabel("保存方式", 17f))
        val selection = spinner(labels)
        body.addView(selection)
        selection.setSelection(options.indexOfFirst { it?.id == target?.id }.coerceAtLeast(0))
        val preview = show(alert("导入 ICS 预览").setView(ScrollView(dialogContext).apply { addView(body) })
            .setNegativeButton("取消", null).setPositiveButton("确认导入", null))
        preview.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val replacement = options[selection.selectedItemPosition]
            button.isEnabled = false
            calendars.save(file, filename, replacement) { result ->
                if (!closed) result.onSuccess { saved ->
                    preview.dismiss()
                    toast(if (saved) "ICS 来源已保存。" else "相同文件已保存。")
                }.onFailure {
                    button.isEnabled = true
                    toast(it.calendarMessage())
                }
            }
        }
    }

    fun sources(date: LocalDate) {
        val entries = calendars.sources.filter { it.webcal == null }
        val builder = alert("ICS 来源").setNegativeButton("关闭", null)
        if (calendars.subscriptions != null) {
            builder.setNeutralButton("网络订阅") { _, _ -> webcalSources(date) }
        }
        val errors = calendars.loadError
        if (errors != null) {
            builder.setMessage(errors).setPositiveButton("重试") { _, _ -> calendars.reload() }
        } else if (calendars.loading || entries.isEmpty()) {
            builder.setMessage(if (calendars.loading) "正在读取来源…" else "尚无导入来源。")
        } else {
            builder.setItems(entries.map {
                "${it.name} · ${if (it.visible) "显示" else "隐藏"}\n${it.filename}"
            }.toTypedArray()) { _, index -> configure(entries[index], date) }
        }
        show(builder)
    }

    private fun configure(entry: CalendarSourceInfo, date: LocalDate) {
        val body = dialogContext.scheduleColumn()
        val name = EditText(dialogContext).apply { setSingleLine(); setText(entry.name); hint = "来源名称"; contentDescription = "来源名称" }
        body.addView(name)
        val show = CheckBox(dialogContext).apply {
            text = "在月历和首页卡片显示"
            isChecked = entry.visible
            minimumHeight = context.dp(48)
        }
        body.addView(show)
        val colors = listOf(entry.color, DEFAULT_ICS_COLOR, 0xff397d4b.toInt(), 0xffaa4652.toInt(),
            0xff7959af.toInt(), 0xffa15c1f.toInt())
        body.addView(dialogContext.scheduleLabel("展示颜色", 17f))
        val color = spinner(listOf("当前颜色", "蓝色", "绿色", "红色", "紫色", "橙色"))
        body.addView(color)
        body.addView(dialogContext.scheduleLabel(
            "${entry.filename}\n导入于 ${Instant.ofEpochMilli(entry.importedAt).atZone(source.clock.zone()).toLocalDate()}\n" +
                (entry.summary?.label() ?: "文件暂时无法解析，可重新导入。"), 16f))
        body.addView(dialogContext.scheduleButton("查看来源日程") { browse(entry, date) })
        body.addView(dialogContext.scheduleButton("重新导入并替换") { dialog?.dismiss(); choose(entry) })
        body.addView(dialogContext.scheduleButton("删除此来源") {
            show(alert("删除 ICS 来源").setMessage("从本机移除「${entry.name}」及其所有日程？")
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                    calendars.delete(entry) { it.onSuccess { toast("来源已删除。") }.onFailure { error -> toast(error.calendarMessage()) } }
                })
        })
        val edit = show(alert("管理 ICS 来源").setView(ScrollView(dialogContext).apply { addView(body) })
            .setNegativeButton("返回") { _, _ -> sources(date) }.setPositiveButton("保存设置", null))
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val text = name.text.toString().trim()
            if (text.isEmpty() || text.length > 120) {
                name.error = "请输入 1–120 个字符"
                return@setOnClickListener
            }
            button.isEnabled = false
            calendars.configure(entry, text, colors[color.selectedItemPosition], show.isChecked) { result ->
                if (!closed) result.onSuccess { edit.dismiss(); sources(date) }.onFailure {
                    button.isEnabled = true
                    toast(it.calendarMessage())
                }
            }
        }
    }

    private fun browse(entry: CalendarSourceInfo, date: LocalDate) {
        val month = YearMonth.from(date)
        val zone = source.clock.zone()
        calendars.inspect(entry, month.atDay(1), month.atEndOfMonth(), zone) { result ->
            if (!closed) result.onSuccess { items ->
                val sorted = items.sortedBy { it.start }
                val builder = alert("${entry.name} · $month")
                    .setNegativeButton("返回") { _, _ -> if (entry.webcal == null) configure(entry, date) else webcalConfigure(entry.id, date) }
                    .setNeutralButton("选择月份") { _, _ -> datePicker(date) { browse(entry, it) } }
                if (sorted.isEmpty()) builder.setMessage("所选月份没有日程。")
                else builder.setItems(sorted.map { "${it.label(context, date, zone)} · ${it.title}" }.toTypedArray()) { _, index ->
                    importedDetails(context, appearance, sorted[index], date, zone) { browse(entry, date) }
                }
                show(builder)
            }.onFailure { message("无法查看来源日程", it.calendarMessage()) }
        }
    }

    fun export(date: LocalDate) {
        val zone = source.clock.zone()
        val localReady = source.ready && !source.error
        val birthdays = BirthdayStore(context)
        val birthdayLoad = birthdays.load()
        val options = (if (localReady) listOf("local" to "本机日程") else emptyList()) +
            (if (birthdayLoad.records.isNotEmpty()) listOf(BIRTHDAY_SOURCE_ID to "本机生日") else emptyList()) +
            calendars.sources.filter { it.summary != null }.map { it.id to if (it.webcal == null) it.name else "${it.name} · 网络订阅" }
        if (options.isEmpty()) {
            message("导出 ICS", listOfNotNull("目前没有可导出的来源。", birthdayLoad.warning).joinToString("\n"))
            return
        }
        var start = YearMonth.from(date).atDay(1)
        var end = YearMonth.from(date).atEndOfMonth()
        val body = dialogContext.scheduleColumn()
        fun dateButton(label: String, value: () -> LocalDate, update: (LocalDate) -> Unit): Button =
            dialogContext.scheduleButton("$label  ${value()}") {}.apply {
                setOnClickListener {
                    datePicker(value()) { picked -> update(picked); text = "$label  $picked" }
                }
            }
        body.addView(dateButton("开始日期", { start }) { start = it })
        body.addView(dateButton("结束日期（含）", { end }) { end = it })
        options.forEach { (id, name) -> body.addView(CheckBox(dialogContext).apply {
            tag = id
            text = name
            isChecked = id == "local"
            minimumHeight = context.dp(48)
        }) }
        body.addView(dialogContext.scheduleLabel("导出相交日期内的完整实例。重复日程按实例导出，取消项不导出。", 16f))
        birthdayLoad.warning?.let { body.addView(dialogContext.scheduleLabel(it, 16f)) }
        val rangeDialog = show(alert("导出 ICS").setView(ScrollView(dialogContext).apply { addView(body) })
            .setNegativeButton("取消", null).setPositiveButton("预览", null))
        rangeDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val selected = (0 until body.childCount).mapNotNull { body.getChildAt(it) as? CheckBox }
                .filter { it.isChecked }.map { it.tag as String }.toSet()
            if (selected.isEmpty()) {
                toast("请至少选择一个来源。")
                return@setOnClickListener
            }
            if ("local" in selected && (!source.ready || source.error)) {
                toast("本机日程暂不可用。")
                return@setOnClickListener
            }
            button.isEnabled = false
            val first = start
            val last = end
            calendars.export(first, last, zone, selected, source.state.events, birthdays.load().records) { result ->
                if (!closed && rangeDialog.isShowing) result.onSuccess { prepared ->
                    show(alert("导出 ICS 预览").setMessage(
                        "$first 至 $last（含）\n${prepared.count} 个日程 · ${prepared.bytes.size} 字节\n" +
                            "定时实例以 UTC 保存，全天实例保留日期。导出文件用于数据交换。")
                        .setNegativeButton("取消", null).setPositiveButton("选择保存位置") { _, _ ->
                            calendars.pendingExport = prepared
                            create("DormPanel-$first-$last.ics")
                        })
                }.onFailure {
                    button.isEnabled = true
                    toast(it.calendarMessage())
                }
            }
        }
    }

    fun saveExport(uri: Uri?) {
        val file = calendars.pendingExport
        calendars.pendingExport = null
        if (uri == null) return
        if (file == null) {
            toast("导出预览已失效，请重新导出。")
            return
        }
        calendars.run({
            requireNotNull(resolver.openOutputStream(uri, "wt")) { "无法打开目标文件。" }.use {
                it.write(file.bytes)
            }
        }) { result -> result.onSuccess { toast("已导出 ICS · ${file.count} 个日程。") }
            .onFailure { message("导出失败", "未能写完 ICS，文件提供方可能保留了不完整的文件。") } }
    }

    private fun webcalSources(date: LocalDate) {
        val entries = calendars.sources.filter { it.webcal != null }
        val builder = alert("网络日历订阅")
            .setNegativeButton("返回") { _, _ -> sources(date) }
            .setPositiveButton("添加订阅") { _, _ -> webcalLink(date, null) }
        if (calendars.loading) {
            val progress = show(builder.setMessage("正在重新读取网络日历订阅…").setPositiveButton(null, null))
            val listener: () -> Unit = {
                if (dialog === progress && progress.isShowing && !closed && !calendars.loading) webcalSources(date)
            }
            calendars.addListener(listener)
            progress.setOnDismissListener { calendars.removeListener(listener) }
            return
        }
        if (calendars.webcalLoadError || calendars.loadError != null) {
            builder.setMessage("无法读取网络日历订阅。").setPositiveButton("重试") { _, _ ->
                calendars.reload()
                webcalSources(date)
            }
        } else if (entries.isEmpty()) builder.setMessage("尚无网络订阅。")
        else builder.setItems(entries.map {
            val display = if (it.visible) "显示" else "隐藏"
            val automatic = if (it.webcal?.automatic == true) "自动刷新" else "仅手动刷新"
            "${it.name} · $display · $automatic"
        }.toTypedArray()) { _, index -> webcalConfigure(entries[index].id, date) }
        show(builder)
    }

    private fun webcalConfigure(id: String, date: LocalDate) {
        val service = calendars.subscriptions ?: return
        val entry = calendars.sources.find { it.id == id } ?: return webcalSources(date)
        val info = checkNotNull(entry.webcal)
        val body = dialogContext.scheduleColumn()
        val name = EditText(dialogContext).apply {
            setSingleLine()
            setText(entry.name)
            hint = "来源名称"
            contentDescription = hint
        }
        val visible = CheckBox(dialogContext).apply { text = "显示在月历、当天日程和首页卡片"; isChecked = entry.visible }
        val automatic = CheckBox(dialogContext).apply { text = "启用自动刷新"; isChecked = info.automatic }
        val colors = listOf(entry.color, DEFAULT_ICS_COLOR, 0xff397d4b.toInt(), 0xffaa4652.toInt(),
            0xff7959af.toInt(), 0xffa15c1f.toInt())
        val color = spinner(listOf("当前颜色", "蓝色", "绿色", "红色", "紫色", "橙色"))
        val interval = spinner(listOf("30 分钟", "1 小时", "3 小时", "6 小时", "12 小时", "24 小时")).apply {
            setSelection(webcalIntervals.indexOf(info.minutes))
        }
        val status = dialogContext.scheduleLabel("", 16f)
        fun updateStatus() {
            val latest = calendars.sources.find { it.id == id } ?: return
            status.text = webcalStatus(latest)
        }
        updateStatus()
        body.apply {
            addView(status)
            addView(name)
            addView(visible)
            addView(automatic)
            addView(dialogContext.scheduleLabel("自动刷新周期", 17f))
            addView(interval)
            addView(dialogContext.scheduleLabel("展示颜色", 17f))
            addView(color)
            addView(dialogContext.scheduleButton("查看来源日程") { browse(entry, date) })
            addView(dialogContext.scheduleButton("修改订阅链接") { webcalLink(date, entry) })
            addView(dialogContext.scheduleButton("删除订阅") {
                show(alert("删除订阅").setMessage("从本机移除「${entry.name}」及离线缓存？")
                    .setNegativeButton("取消") { _, _ -> webcalConfigure(id, date) }
                    .setPositiveButton("删除") { _, _ ->
                        service.delete(entry) { result ->
                            if (!closed) {
                                result.onFailure { toast(it.webcalMessage()) }
                                webcalSources(date)
                            }
                        }
                    })
            })
        }
        val edit = show(alert("管理网络日历").setView(ScrollView(dialogContext).apply { addView(body) })
            .setNegativeButton("返回") { _, _ -> webcalSources(date) }
            .setNeutralButton("立即刷新", null).setPositiveButton("保存设置", null))
        val listener: () -> Unit = ::updateStatus
        calendars.addListener(listener)
        edit.setOnDismissListener { calendars.removeListener(listener) }
        edit.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { button ->
            if (service.refreshing(id)) {
                toast("此来源正在刷新。")
                return@setOnClickListener
            }
            button.isEnabled = false
            status.text = "正在检查订阅…"
            service.refresh(entry) { result ->
                if (edit.isShowing) {
                    updateStatus()
                    button.isEnabled = true
                    toast(result.fold({ "刷新完成。" }, Throwable::webcalMessage))
                }
            }
        }
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val value = name.text.toString().trim()
            if (value.isEmpty() || value.length > 120) {
                name.error = "请输入 1–120 个字符"
                return@setOnClickListener
            }
            button.isEnabled = false
            service.configure(entry, value, colors[color.selectedItemPosition], visible.isChecked,
                automatic.isChecked, webcalIntervals[interval.selectedItemPosition]) { result ->
                if (edit.isShowing) result.onSuccess { webcalSources(date) }.onFailure {
                    button.isEnabled = true
                    toast(it.webcalMessage())
                }
            }
        }
    }

    private fun webcalStatus(entry: CalendarSourceInfo): String {
        val info = checkNotNull(entry.webcal)
        val now = System.currentTimeMillis()
        fun time(at: Long) = if (at == 0L) "无" else Instant.ofEpochMilli(at).atZone(source.clock.zone())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        val intervalEnded = info.cacheIsStale(now)
        val cooldown = calendars.subscriptions?.cooldownRemaining(info.cooldown) ?: 0
        val cache = when {
            entry.summary == null -> "无可用缓存"
            info.error != null -> "刷新失败 · 保留上次有效缓存"
            intervalEnded -> "缓存已过刷新周期"
            else -> "已有离线缓存"
        }
        return listOfNotNull(
            if (info.https) "HTTPS · 加密" else "HTTP · 允许明文传输",
            if (info.automatic) "自动刷新已启用" else "自动刷新已停用（仍保留日程）",
            cache, "最后检查 ${time(info.checkedAt)} · 最近成功 ${time(info.successAt)}",
            "缓存更新 ${time(info.updatedAt)}", info.error,
            if (cooldown > 0) "服务器冷却至 ${time(now + cooldown)}" else null,
        ).joinToString("\n")
    }

    private fun webcalLink(date: LocalDate, target: CalendarSourceInfo?, link: String? = null, fromPhone: Boolean = false) {
        val input = EditText(dialogContext).apply {
            hint = "https://… 或 webcal://…"
            contentDescription = "订阅链接"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            setText(link)
        }
        val body = dialogContext.scheduleColumn().apply {
            isFocusableInTouchMode = true
            addView(dialogContext.scheduleLabel(
                if (fromPhone) "已收到手机提交的链接。请在本机核对并检查。"
                else "建议使用 HTTPS。也可以用手机粘贴完整链接。", 17f))
            addView(input)
            addView(CheckBox(dialogContext).apply {
                text = "显示输入的链接"
                setOnCheckedChangeListener { _, checked ->
                    input.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                    input.setSelection(input.length())
                }
            })
            requestFocus()
        }
        val edit = show(alert(if (target == null) "添加网络日历" else "修改订阅链接")
            .setView(ScrollView(dialogContext).apply { addView(body) })
            .setNegativeButton("返回") { _, _ -> webcalBack(date, target) }
            .setNeutralButton("手机扫码输入") { _, _ -> webcalPhone(date, target) }
            .setPositiveButton("检查链接", null))
        edit.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        input.setOnClickListener {
            input.requestFocus()
            context.getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching { webcalUrl(input.text.toString()) }
                .onSuccess { webcalCheckTransport(date, target, it) }
                .onFailure { input.error = it.webcalMessage() }
        }
    }

    private fun webcalPhone(date: LocalDate, target: CalendarSourceInfo?) {
        phone.start({ nonce, _ ->
            """<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
               <title>输入网络日历链接</title><h1>输入网络日历链接</h1>
               <p>请在可信局域网使用。提交后回到 X08E 检查并确认。</p>
               <form><label>Webcal 或 ICS 链接 <input name="link" required maxlength="4096" autocomplete="off" autocapitalize="none" spellcheck="false"></label>
               <button>提交给 X08E</button></form><p role="status"></p>
               <script nonce="$nonce">
               const form = document.querySelector('form');
               form.onsubmit = async event => {
                 event.preventDefault();
                 const status = document.querySelector('[role=status]');
                 const button = form.querySelector('button');
                 button.disabled = true;
                 try {
                   const reply = await fetch(location.pathname, {method:'POST', body:new URLSearchParams(new FormData(form))});
                   status.textContent = await reply.text();
                   if (reply.ok) form.remove(); else button.disabled = false;
                 } catch { status.textContent = '提交失败，请检查会话。'; button.disabled = false; }
               };
               </script></html>""".trimIndent()
        }, { values ->
            val parsed = runCatching { webcalUrl(values["link"].orEmpty()) }
            if (parsed.isSuccess) SettingsEntryReply(200, "链接已提交，请在 X08E 上继续。", terminal = true)
            else SettingsEntryReply(400, checkNotNull(parsed.exceptionOrNull()).webcalMessage())
        }) { values ->
            if (!closed) webcalLink(date, target, values.getValue("link"), fromPhone = true)
        }
    }

    private fun webcalCheckTransport(date: LocalDate, target: CalendarSourceInfo?, url: HttpUrl) {
        if (url.isHttps) webcalPreview(date, target, url)
        else show(alert("允许 HTTP 明文连接？")
            .setMessage("此链接使用 HTTP。同一网络中的其他人可能看到链接中的令牌和日历内容。")
            .setNegativeButton("返回") { _, _ -> webcalLink(date, target, url.toString()) }
            .setPositiveButton("允许并检查") { _, _ -> webcalPreview(date, target, url) })
    }

    private fun webcalPreview(date: LocalDate, target: CalendarSourceInfo?, url: HttpUrl) {
        val service = calendars.subscriptions ?: return
        val zone = source.clock.zone()
        val progress = show(alert("正在检查订阅")
            .setMessage("正在下载和验证 ICS…").setNegativeButton("取消") { _, _ -> webcalBack(date, target) })
        val request = service.preview(url, target, zone) { result ->
            if (!closed && progress.isShowing) result.onSuccess { preview ->
                val transport = if (url.isHttps) "HTTPS · 加密连接" else "HTTP · 已允许明文连接"
                val title = if (target == null) "确认添加订阅" else "确认替换订阅链接"
                val summary = preview.summary.label()
                val save = show(alert(title)
                    .setMessage("$transport\n${preview.file.calendar.name?.take(120) ?: "未命名日历"}\n$summary")
                    .setNegativeButton("取消") { _, _ -> webcalBack(date, target) }
                    .setPositiveButton("确认保存", null))
                save.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
                    button.isEnabled = false
                    service.save(preview, target) { saved ->
                        if (save.isShowing) saved.onSuccess { webcalBack(date, target) }.onFailure {
                            button.isEnabled = true
                            toast(it.webcalMessage())
                        }
                    }
                }
            }.onFailure {
                show(alert("无法检查订阅").setMessage(it.webcalMessage())
                    .setNegativeButton("返回") { _, _ -> webcalBack(date, target) }
                    .setPositiveButton("重新输入") { _, _ -> webcalLink(date, target, url.toString()) })
            }
        }
        progress.setOnDismissListener { request.cancel() }
    }

    private fun webcalBack(date: LocalDate, target: CalendarSourceInfo?) {
        if (target == null) webcalSources(date) else webcalConfigure(target.id, date)
    }

    private fun spinner(labels: List<String>) = Spinner(dialogContext).apply {
        minimumHeight = context.dp(48)
        adapter = ArrayAdapter(dialogContext, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun datePicker(date: LocalDate, selected: (LocalDate) -> Unit) {
        picker?.dismiss()
        val theme = if (appearance.state.themeMode == ThemeMode.LIGHT) android.R.style.Theme_Material_Light_Dialog_Alert
            else android.R.style.Theme_Material_Dialog_Alert
        picker = DatePickerDialog(context, theme, { _, year, month, day ->
            selected(LocalDate.of(year, month + 1, day))
        }, date.year, date.monthValue - 1, date.dayOfMonth).also {
            it.show()
            it.matchActivityBrightness()
        }
    }

    fun close() {
        closed = true
        phone.close()
        picker?.dismiss()
        picker = null
        dialog?.dismiss()
        dialog = null
    }
}

internal fun CalendarFileSummary.label(): String =
    "$uniqueEvents 个事件 · $series 个重复系列 · ${components - uniqueEvents} 个例外 · $allDay 个全天组件\n" +
        (dates?.let { "显式日期 ${it.first} 至 ${it.second}（重复规则可能延伸到此范围外）" } ?: "没有显式日期") +
        warnings.joinToString("") { "\n$it" }

internal fun importedDetails(
    context: Context, appearance: AppearanceController, event: CalendarAgendaItem.Imported,
    date: LocalDate, zone: ZoneId, back: (() -> Unit)? = null,
) {
    AlertDialog.Builder(calendarDialogContext(context, appearance.state.themeMode)).setTitle(event.title)
        .setMessage(listOf(event.label(context, date, zone), "${if (event.calendar.webcal == null) "ICS" else "网络订阅"} · ${event.source} · 只读", event.location, event.description)
            .filter(String::isNotBlank).joinToString("\n\n"))
        .setPositiveButton(if (back != null) "返回" else "关闭") { _, _ -> back?.invoke() }
        .show().applyCalendarAppearance(appearance)
}

internal fun calendarDialogContext(context: Context, mode: ThemeMode): Context =
    ContextThemeWrapper(context, if (mode == ThemeMode.LIGHT) androidx.appcompat.R.style.Theme_AppCompat_Light
        else androidx.appcompat.R.style.Theme_AppCompat)

internal fun AlertDialog.applyCalendarAppearance(appearance: AppearanceController) {
    matchActivityBrightness()
    window?.decorView?.let { view ->
        view.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
        applyAppearanceTree(view, appearance.state)
    }
}
