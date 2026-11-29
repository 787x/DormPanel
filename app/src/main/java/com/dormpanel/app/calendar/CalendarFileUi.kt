package com.dormpanel.app.calendar

import android.app.DatePickerDialog
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.view.ContextThemeWrapper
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
        val options = listOf(null) + calendars.sources
        val labels = options.map { if (it == null) "新建来源" else "替换「${it.name}」· ${it.filename}" }
        val body = dialogContext.scheduleColumn()
        body.addView(dialogContext.scheduleLabel("$filename\n${file.calendar.name ?: "未命名日历"}\n${summary.label()}", 18f))
        val duplicate = calendars.sources.firstOrNull { it.fingerprint == file.fingerprint }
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
        val entries = calendars.sources
        val errors = calendars.loadError
        if (errors != null) {
            show(alert("ICS 来源").setMessage(errors).setPositiveButton("重试") { _, _ -> calendars.reload() }
                .setNegativeButton("关闭", null))
        } else if (calendars.loading || entries.isEmpty()) {
            message("ICS 来源", if (calendars.loading) "正在读取来源…" else "尚无导入来源。")
        } else {
            show(alert("ICS 来源").setItems(entries.map {
                "${it.name} · ${if (it.visible) "显示" else "隐藏"}\n${it.filename}"
            }.toTypedArray()) { _, index -> configure(entries[index], date) }.setNegativeButton("关闭", null))
        }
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
                    .setNegativeButton("返回") { _, _ -> configure(entry, date) }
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
        val options = (if (localReady) listOf("local" to "本机日程") else emptyList()) +
            calendars.sources.filter { it.summary != null }.map { it.id to it.name }
        if (options.isEmpty()) {
            message("导出 ICS", "目前没有可导出的来源。")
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
            calendars.export(first, last, zone, selected, source.state.events) { result ->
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
        picker?.dismiss()
        picker = null
        dialog?.dismiss()
        dialog = null
    }
}

private fun CalendarFileSummary.label(): String =
    "$uniqueEvents 个事件 · $series 个重复系列 · ${components - uniqueEvents} 个例外 · $allDay 个全天组件\n" +
        (dates?.let { "显式日期 ${it.first} 至 ${it.second}（重复规则可能延伸到此范围外）" } ?: "没有显式日期") +
        warnings.joinToString("") { "\n$it" }

internal fun importedDetails(
    context: Context, appearance: AppearanceController, event: CalendarAgendaItem.Imported,
    date: LocalDate, zone: ZoneId, back: (() -> Unit)? = null,
) {
    AlertDialog.Builder(calendarDialogContext(context, appearance.state.themeMode)).setTitle(event.title)
        .setMessage(listOf(event.label(context, date, zone), "ICS · ${event.source} · 只读", event.location, event.description)
            .filter(String::isNotBlank).joinToString("\n\n"))
        .setPositiveButton(if (back != null) "返回" else "关闭") { _, _ -> back?.invoke() }
        .show().applyCalendarAppearance(appearance)
}

private fun calendarDialogContext(context: Context, mode: ThemeMode): Context =
    ContextThemeWrapper(context, if (mode == ThemeMode.LIGHT) androidx.appcompat.R.style.Theme_AppCompat_Light
        else androidx.appcompat.R.style.Theme_AppCompat)

private fun AlertDialog.applyCalendarAppearance(appearance: AppearanceController) {
    matchActivityBrightness()
    window?.decorView?.let { view ->
        view.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
        applyAppearanceTree(view, appearance.state)
    }
}
