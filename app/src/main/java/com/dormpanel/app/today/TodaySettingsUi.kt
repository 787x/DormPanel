package com.dormpanel.app.today

import android.content.Context
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.DashboardStateHolder
import com.dormpanel.app.dashboard.layout.LayoutMutationResult
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.schedule.dp
import com.dormpanel.app.schedule.scheduleButton
import com.dormpanel.app.schedule.scheduleColumn
import com.dormpanel.app.schedule.scheduleLabel
import org.json.JSONObject
import java.time.*

internal class TodaySettingsUi(
    private val context: Context,
    private val appearance: AppearanceController,
    private val state: DashboardStateHolder,
    private val today: TodayController,
    private val loadTodoSources: ((List<Pair<String, String>>) -> Unit) -> Unit = today::chooseSources,
    private val haScope: () -> String,
) {
    private var dialog: AlertDialog? = null
    private var deadlineEditor: AlertDialog? = null
    private val sourceRequests = TodoSourceRequests()
    private val children = linkedSetOf<AlertDialog>()
    private var generation = 0
    private val weekdays = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    fun close() {
        generation++
        sourceRequests.cancel()
        deadlineEditor = null
        val parent = dialog
        dialog = null
        children.toList().forEach { it.dismiss() }
        if (parent != null) today.preview(emptyList(), null)
        parent?.dismiss()
    }

    fun overview(card: PlacedCard) {
        close()
        val config = runCatching { TodayConfig.decode(JSONObject(card.configurationJson)) }.getOrDefault(TodayConfig())
        val selected = config.sections.toMutableSet()
        var source = config.todo
        val panel = content()
        TodaySection.entries.forEach { section ->
            panel.addView(CheckBox(context).apply {
                text = section.label
                textSize = 18f
                minHeight = context.dp(48)
                isChecked = section in selected
                setOnCheckedChangeListener { _, checked -> if (checked) selected += section else selected -= section }
            })
        }
        val choose = context.scheduleButton(when {
            source == null -> "选择待办来源"
            source.startsWith("local:") -> today.localChoices().firstOrNull { it.first == source }?.second ?: "所选本机待办不可用"
            else -> "共享待办 · 更改清单"
        }) {}
        choose.setOnClickListener { chooseTodo(true) { value, label -> source = value; choose.text = label } }
        panel.addView(choose)
        val error = context.scheduleLabel("", 16f).also(panel::addView)
        val editor = show("今日概览设置", panel)
        dialog = editor
        editor.setOnDismissListener { if (dialog === editor) close() }
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (selected.isEmpty()) { error.text = "至少选择一个分区"; return@setOnClickListener }
            save(editor, error) { done -> state.updateTodayConfig(card.id, card.configurationJson, TodayConfig(selected.toSet(), source), done) }
        }
    }

    fun rules(card: PlacedCard) {
        close()
        val current = card.visibilityRuleJson?.let { runCatching { VisibilityRule.decode(JSONObject(it)) } }
        val existing = current?.getOrNull()
        val draft = existing?.conditions.orEmpty().toMutableList()
        val panel = content()
        val summary = context.scheduleLabel("", 18f)
        panel.addView(summary)
        val mode = Switch(context).apply {
            text = "满足全部条件（关闭时满足任一）"
            minHeight = context.dp(48)
            textSize = 17f
            isChecked = existing?.all ?: true
        }
        panel.addView(mode)
        val list = context.scheduleColumn()
        panel.addView(list)
        val add = context.scheduleButton("添加显示条件") {}
        panel.addView(add)
        val reset = context.scheduleButton("清除条件 · 始终显示") {}
        panel.addView(reset)
        val error = context.scheduleLabel("", 16f).also(panel::addView)
        val editor = show("显示条件", panel)
        dialog = editor
        editor.setOnDismissListener { if (dialog === editor) close() }
        var reviewed = current?.isFailure != true
        val ticket = generation
        val results = mutableListOf<Pair<Button, TextView>>()
        fun updateResults() {
            val snapshot = today.snapshot
            val evaluations = draft.associateWith {
                snapshot?.explain(it) ?: ConditionEvaluation(Match.UNKNOWN, "条件数据正在读取")
            }
            draft.zip(results).forEach { (condition, views) ->
                val (button, label) = views
                button.text = describe(condition)
                val evaluation = evaluations.getValue(condition)
                label.text = if (evaluation.reason == null) evaluation.match.label
                    else "无法判断 · ${evaluation.reason}"
            }
            summary.text = when {
                !reviewed -> "已保存的规则无法识别 · 保持显示。可重新设置或清除条件。"
                draft.isEmpty() -> "组合结果 · 始终显示"
                else -> "组合结果 · ${VisibilityRule(mode.isChecked, draft.toList()).result { evaluations.getValue(it).match }.label}"
            }
        }
        fun previewDeadline(condition: Condition.Deadline?, changed: (() -> Unit)?) {
            if (ticket != generation || !editor.isShowing) return
            today.preview(draft + listOfNotNull(condition)) {
                updateResults()
                changed?.invoke()
            }
        }
        fun editDeadline(old: Condition.Deadline?, accepted: (Condition) -> Unit) =
            deadline(old, ::previewDeadline, accepted)

        fun redraw() {
            sourceRequests.cancel(editor)
            list.removeAllViews()
            results.clear()
            draft.forEachIndexed { index, condition ->
                val row = LinearLayout(context)
                val button = context.scheduleButton(describe(condition)) {
                    val replace: (Condition) -> Unit = { draft[index] = it; reviewed = true; redraw() }
                    if (condition is Condition.Deadline) deadline(condition, ::previewDeadline, replace) {
                        typePicker(condition, ::editDeadline, replace)
                    }
                    else typePicker(condition, ::editDeadline, replace)
                }
                row.addView(button, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(context.scheduleButton("移除") { draft.removeAt(index); reviewed = true; redraw() })
                list.addView(row)
                val label = context.scheduleLabel("", 16f).also(list::addView)
                results += button to label
            }
            add.isEnabled = draft.size < 3
            mode.isEnabled = draft.size > 1
            today.preview(draft, ::updateResults)
            updateResults()
            style(editor)
        }
        mode.setOnCheckedChangeListener { _, _ -> updateResults() }
        add.setOnClickListener { typePicker(null, ::editDeadline) { draft += it; reviewed = true; redraw() } }
        reset.setOnClickListener { draft.clear(); reviewed = true; redraw() }
        redraw()
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!reviewed) { error.text = "请选择新规则或清除无效条件"; return@setOnClickListener }
            val rule = if (draft.isEmpty()) null else VisibilityRule(mode.isChecked, draft.toList())
            save(editor, error) { done -> state.updateVisibilityRule(card.id, card.visibilityRuleJson, rule, done) }
        }
    }

    private fun describe(condition: Condition): String {
        return when (condition) {
            is Condition.Hours -> "${condition.window.days.sorted().joinToString(" ") { weekdays[it.value - 1] }}  ${condition.window.start}–${condition.window.end}"
            is Condition.Course -> if (condition.leadMinutes == 0) "正在上课" else "课前 ${condition.leadMinutes} 分钟或正在上课"
            is Condition.Work -> if (condition.academic) "今日有学业事项" else
                "今日有待办 · ${today.todoSourceLabel(condition.todo)}"
            is Condition.Deadline -> "${condition.range.labelFor(condition.kind)} · ${condition.kind.label}" +
                if (condition.kind == DeadlineKind.TODO) " · ${today.todoSourceLabel(condition.todo)}" else ""
            is Condition.Connection -> if (condition.connected) "HA 已连接" else "HA 未连接"
            is Condition.Entity -> "${condition.id} 已${if (condition.on) "开启" else "关闭"}"
        }
    }

    private fun typePicker(old: Condition?, editDeadline: (Condition.Deadline?, (Condition) -> Unit) -> Unit,
        accepted: (Condition) -> Unit) {
        dialog?.let { sourceRequests.cancel(it) }
        val options = arrayOf("指定星期和时间", "课前或正在上课", "今日有相关待办", "今日有学业事项", "HA 连接状态", "HA 实体开关", "事项截止临近")
        trackChild(AlertDialog.Builder(context).setTitle("选择条件").setItems(options) { _, index ->
            when (index) {
                0 -> hours(old as? Condition.Hours, accepted)
                1 -> choice("提前时间", arrayOf("仅上课中", "提前 5 分钟", "提前 15 分钟", "提前 30 分钟", "提前 60 分钟")) {
                    accepted(Condition.Course(listOf(0, 5, 15, 30, 60)[it]))
                }
                2 -> chooseTodo(false) { source, _ -> if (source != null) accepted(Condition.Work(false, source)) }
                3 -> accepted(Condition.Work(true))
                4 -> choice("连接状态", arrayOf("已连接", "未连接")) { accepted(Condition.Connection(it == 0)) }
                5 -> entity(old as? Condition.Entity, accepted)
                6 -> editDeadline(old as? Condition.Deadline, accepted)
            }
        }.setNegativeButton("取消", null).show().also(::style))
    }

    private fun deadline(
        old: Condition.Deadline?,
        preview: (Condition.Deadline?, (() -> Unit)?) -> Unit,
        accepted: (Condition) -> Unit,
        changeCategory: (() -> Unit)? = null,
    ) {
        sourceRequests.cancel()
        var kind = old?.kind ?: DeadlineKind.TODO
        var source = old?.todo
        var range = old?.range ?: DeadlineRange.TODAY
        fun condition() = if (kind == DeadlineKind.TODO && source == null) null else Condition.Deadline(kind, range, source)

        val panel = content()
        val kindButton = context.scheduleButton("") {}.also(panel::addView)
        val sourceButton = context.scheduleButton("") {}.also(panel::addView)
        val rangeButton = context.scheduleButton("") {}.also(panel::addView)
        val explanation = context.scheduleLabel("", 16f).also(panel::addView)
        val result = context.scheduleLabel("", 17f).also(panel::addView)
        fun finish(editor: AlertDialog) {
            if (deadlineEditor !== editor) return
            deadlineEditor = null
            sourceRequests.cancel(editor)
            preview(null, null)
        }
        lateinit var editor: AlertDialog
        editor = show(if (old == null) "添加截止临近条件" else "编辑截止临近条件", panel,
            changeCategory?.let { change -> { finish(editor); change() } })
        deadlineEditor = editor
        trackChild(editor) { finish(editor) }

        fun updateResult() {
            val draft = condition()
            val label = today.todoSourceName(source) ?: when {
                source == null -> "请选择清单"
                source?.startsWith("local:") == true -> "原本机待办"
                else -> "原共享清单"
            }
            sourceButton.text = "待办来源 · $label"
            val evaluation = draft?.let { today.snapshot?.explain(it) }
            result.text = when {
                draft == null -> "请选择待办来源"
                evaluation == null -> "无法判断 · 条件数据正在读取"
                evaluation.reason != null -> "无法判断 · ${evaluation.reason}"
                else -> "当前判断 · ${evaluation.match.label}"
            }
        }
        fun redraw() {
            kindButton.text = "事项类型 · ${kind.label}"
            sourceButton.visibility = if (kind == DeadlineKind.TODO) View.VISIBLE else View.GONE
            rangeButton.text = "截止范围 · ${range.labelFor(kind)}"
            explanation.text = range.explanation(kind)
            editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = condition() != null
            updateResult()
            preview(condition()) {
                if (deadlineEditor === editor && editor.isShowing) updateResult()
            }
        }
        kindButton.setOnClickListener {
            sourceRequests.cancel(editor)
            choice("选择事项类型", DeadlineKind.entries.map { it.label }.toTypedArray()) {
                kind = DeadlineKind.entries[it]
                if (kind != DeadlineKind.TODO) source = null
                redraw()
            }
        }
        sourceButton.setOnClickListener {
            chooseTodo(false, editor, { deadlineEditor === editor && kind == DeadlineKind.TODO }) { value, _ ->
                source = value
                redraw()
            }
        }
        rangeButton.setOnClickListener {
            sourceRequests.cancel(editor)
            choice("选择截止范围", DeadlineRange.entries.map { it.labelFor(kind) }.toTypedArray()) {
                range = DeadlineRange.entries[it]
                redraw()
            }
        }
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            condition()?.let { finish(editor); editor.dismiss(); accepted(it) }
        }
        redraw()
    }

    private fun hours(old: Condition.Hours?, accepted: (Condition) -> Unit) {
        val panel = content()
        val days = old?.window?.days?.toMutableSet() ?: DayOfWeek.entries.toMutableSet()
        val dayRow = LinearLayout(context)
        DayOfWeek.entries.forEach { day ->
            dayRow.addView(CheckBox(context).apply {
                text = weekdays[day.value - 1]
                isChecked = day in days
                minHeight = context.dp(48)
                setOnCheckedChangeListener { _, checked -> if (checked) days += day else days -= day }
            })
        }
        panel.addView(dayRow)
        val start = field(panel, "开始 HH:mm", old?.window?.start?.toString() ?: "07:00")
        val end = field(panel, "结束 HH:mm", old?.window?.end?.toString() ?: "22:00")
        panel.addView(context.scheduleLabel("结束时间早于开始时间时，延续至次日。", 16f))
        validated("星期与时段", panel, accepted) {
            Condition.Hours(TimeWindow(days.toSet(), parsePanelTime(start.text.toString()), parsePanelTime(end.text.toString())))
        }
    }

    private fun entity(old: Condition.Entity?, accepted: (Condition) -> Unit) {
        val panel = content()
        val id = field(panel, "实体 ID，例如 switch.desk", old?.id.orEmpty())
        var selectedOnCurrentServer: String? = null
        val entities = today.switchChoices()
        if (entities.isNotEmpty()) panel.addView(context.scheduleButton("选择当前 HA 实体") {
            choice("选择实体", entities.map { (key, name) -> if (key == name) key else "$name · $key" }.toTypedArray()) {
                val selected = entities[it].first
                selectedOnCurrentServer = selected
                id.setText(selected)
            }
        })
        val on = Switch(context).apply { text = "实体开启时成立"; isChecked = old?.on ?: true; minHeight = context.dp(48) }
        panel.addView(on)
        validated("HA 实体开关", panel, accepted) {
            val value = id.text.toString().trim()
            val scope = if (old != null && old.id == value && selectedOnCurrentServer != value) old.scope else haScope()
            Condition.Entity(scope, value, on.isChecked)
        }
    }

    private fun field(panel: LinearLayout, label: String, value: String) = EditText(context).apply {
        hint = label
        contentDescription = label
        setText(value)
        setSingleLine(true)
        minHeight = context.dp(48)
        panel.addView(this)
    }

    private fun chooseTodo(clear: Boolean, owner: AlertDialog? = dialog, eligible: () -> Boolean = { true },
        picked: (String?, String) -> Unit) {
        val parent = dialog ?: return
        if (owner == null) return
        val request = sourceRequests.start(owner) {
            dialog === parent && parent.isShowing && owner.isShowing && eligible()
        }
        loadTodoSources { available ->
            sourceRequests.present(request) {
                val options = (if (clear) listOf(null to "不选择待办来源") else emptyList()) + available
                val builder = AlertDialog.Builder(context)
                lateinit var picker: AlertDialog
                if (options.isEmpty()) {
                    builder.setTitle("待办来源").setMessage("没有可用清单。请添加本机待办卡片或连接共享课表。")
                        .setPositiveButton("关闭", null)
                } else {
                    builder.setTitle("选择待办来源").setItems(options.map { it.second }.toTypedArray()) { _, index ->
                        if (picker.isShowing) sourceRequests.select(request) { picked(options[index].first, options[index].second) }
                    }.setNegativeButton("取消", null)
                }
                picker = builder.show().also(::style)
                trackChild(picker) { sourceRequests.dismissed(request) }
                picker::dismiss
            }
        }
    }

    private fun choice(title: String, options: Array<String>, pick: (Int) -> Unit) {
        trackChild(AlertDialog.Builder(context).setTitle(title).setItems(options) { _, index -> pick(index) }
            .setNegativeButton("取消", null).show().also(::style))
    }

    private fun validated(title: String, panel: LinearLayout, accepted: (Condition) -> Unit, validate: () -> Condition) {
        val error = context.scheduleLabel("", 16f).also(panel::addView)
        val editor = show(title, panel)
        trackChild(editor)
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching(validate).onSuccess { editor.dismiss(); accepted(it) }
                .onFailure { error.text = it.message ?: "条件无效" }
        }
    }

    private fun save(editor: AlertDialog, error: TextView, submit: ((Boolean) -> Unit) -> LayoutMutationResult) {
        sourceRequests.cancel(editor)
        val button = editor.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = false
        editor.setCancelable(false)
        fun failed(message: String) { button.isEnabled = true; editor.setCancelable(true); error.text = message }
        if (submit { if (it) editor.dismiss() else failed("保存失败，原设置已保留") } is LayoutMutationResult.Failure)
            failed("桌面尚未保存或卡片已变化，请稍后重新打开")
    }

    private fun trackChild(editor: AlertDialog, dismissed: () -> Unit = {}) {
        children += editor
        editor.setOnDismissListener { children -= editor; dismissed() }
    }

    private fun content() = context.scheduleColumn().apply { setPadding(context.dp(24), 0, context.dp(24), 0) }
    private fun show(title: String, panel: View, changeCategory: (() -> Unit)? = null) = AlertDialog.Builder(context).setTitle(title)
        .setView(ScrollView(context).apply { addView(panel) }).setNegativeButton("取消", null)
        .setPositiveButton("保存", null).apply {
            if (changeCategory != null) setNeutralButton("更换条件类别") { _, _ -> changeCategory() }
        }.show().also(::style)

    private fun style(editor: AlertDialog) {
        editor.matchActivityBrightness()
        editor.window?.decorView?.let {
            it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
            applyAppearanceTree(it, appearance.state)
        }
    }
}
