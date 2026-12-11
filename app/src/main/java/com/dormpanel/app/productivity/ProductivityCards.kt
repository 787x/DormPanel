package com.dormpanel.app.productivity

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.*
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.schedule.*
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

class ProductivityCatalog(context: Context) : CardCatalog {
    override val candidates = listOf("todo" to R.string.productivity_todo, "memo" to R.string.productivity_memo,
        "timer" to R.string.productivity_timer).map { (key, label) ->
        CardAddCandidate(key, CardCategory.PRODUCTIVITY, key, context.getString(label), context.getString(R.string.productivity_local), "{}")
    }
    override fun addListener(listener: (List<CardAddCandidate>) -> Unit) = listener(candidates)
    override fun removeListener(listener: (List<CardAddCandidate>) -> Unit) = Unit
}
class ProductivityCardProvider(override val typeKey: String, private val source: ProductivitySource,
    private val appearance: AppearanceController, private val data: AndroidProductivity,
    private val bindings: ProductivityBindings) : DashboardCardProvider {
    override val displayMetadata = CardDisplayMetadata(typeKey, "", when (typeKey) {
        "todo" -> R.string.productivity_todo; "memo" -> R.string.productivity_memo; else -> R.string.productivity_timer
    }, R.string.productivity_local)
    override val sizePolicy = if (typeKey == "todo") {
        RangeCardSizePolicy(CardSize(2, 1), CardSize(DashboardGridPolicy.definition.columns, DashboardGridPolicy.definition.rows))
    } else {
        ExplicitCardSizePolicy(listOf(CardSize(2, 1), CardSize(2, 2), CardSize(3, 2)))
    }
    override val defaultSize = CardSize(2, 2)
    override fun createView(context: Context): View = ProductivityCardView(context, appearance, source, typeKey, data, bindings)
    override fun bind(view: View, card: PlacedCard, interactions: CardInteractionScope) = (view as ProductivityCardView).bind(card, interactions)
}

@SuppressLint("ViewConstructor")
class ProductivityCardView(context: Context, appearance: AppearanceController, private val source: ProductivitySource,
    private val kind: String, private val data: AndroidProductivity,
    private val bindings: ProductivityBindings) : DashboardCardView(context, appearance) {
    private val heading = label(20f)
    private val body = label(22f)
    private val detail = label(16f, true)
    private val controls = row()
    private data class TodoPreview(val tasks: List<Pair<String, TodoPlan>>, val empty: String,
        val now: Instant, val zone: ZoneId, val compact: Boolean)
    private var preview: TodoPreview? = null
    private var previewWidth = 0
    private var previewTheme = appearance.state.themeMode
    private val start = Button(context).apply { textSize = 16f }
    private val reset = Button(context).apply { textSize = 16f }
    private var subscribedOwner: String? = null
    private var visible = false
    private val productivityKind get() = if (kind == "todo") ProductivityKind.TODO else ProductivityKind.MEMO
    private var binding: Result<String?> = Result.success(null)
    private var changingSource = false
    private var sharedTarget: ProductivityTarget? = null
    private var shared: Result<ProductivityView>? = null
    private var sharedSubscription: AutoCloseable? = null
    private var syncSubscription: AutoCloseable? = null
    private var facts: SharedSchedulePresentation? = null
    private val sharedDialogs = linkedSetOf<android.app.AlertDialog>()

    override fun onBound(previous: PlacedCard?) {
        val sourceChanged = previous?.id != card.id || previous.configurationJson != card.configurationJson ||
            kind != "timer" && runCatching { ProductivityLayoutSource.binding(card).read(bindings) }.getOrNull() != binding.getOrNull()
        if (sourceChanged) {
            changingSource = false
            readBinding()
            dialogs.toList().forEach { it.dismiss() }
        }
        if (!interactions.enabled || sourceChanged) sharedDialogs.toList().forEach { it.dismiss() }
    }

    private fun readBinding() {
        if (kind == "timer") return
        binding = runCatching { ProductivityLayoutSource.binding(card).read(bindings) }
        resetShared()
    }

    private fun resetShared() {
        sharedSubscription?.close()
        sharedSubscription = null
        syncSubscription?.close()
        syncSubscription = null
        sharedTarget = null
        shared = null
        facts = null
    }

    private fun bindShared(target: ProductivityTarget) {
        if (sharedTarget == target) return
        resetShared()
        sharedTarget = target
        fun readFacts() {
            data.syncFacts { result ->
                if (sharedTarget == target && isAttachedToWindow) {
                    facts = result.getOrNull()?.takeIf { it.bindingId == target.datasetId }
                    refresh()
                }
            }
        }
        sharedSubscription = data.observe(target.datasetId) {
            shared = it
            refresh()
            readFacts()
        }
        syncSubscription = data.observeSync { readFacts() }
    }

    private fun track(dialog: android.app.AlertDialog) {
        decorateShared(dialog)
        sharedDialogs.add(dialog)
        dialog.setOnDismissListener { sharedDialogs.remove(dialog) }
    }

    private fun decorateShared(dialog: android.app.AlertDialog) {
        dialog.matchActivityBrightness()
        dialog.window?.decorView?.let {
            it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface)
            applyAppearanceTree(it, appearance.state)
        }
    }

    override fun secondaryAction() {
        if (kind == "timer" || !interactions.enabled || changingSource) return
        dialogs.toList().forEach { it.dismiss() }
        val reviewed = card
        val owner = reviewed.id
        val expected = binding.getOrElse {
            track(context.productivityMessage("读取失败", it.message.orEmpty()))
            return
        }
        val reference = ProductivityLayoutSource.binding(reviewed)
        fun sameSource() = card.id == owner && card.configurationJson == reviewed.configurationJson
        ProductivityCardBinding(context, data, { reference.setIf(bindings, expected, it) }, owner, productivityKind, expected,
            { isAttachedToWindow && sameSource() && interactions.enabled }, ::track,
            { pending ->
                if (sameSource()) {
                    changingSource = pending
                    if (pending) {
                        dialogs.toList().forEach { it.dismiss() }
                        sharedDialogs.toList().forEach { it.dismiss() }
                    } else if (isAttachedToWindow) {
                        readBinding()
                        refresh()
                    }
                }
            }) {
            val mode = if (binding.getOrNull() == null) "已切回本机" else "已切换到共享"
            Toast.makeText(context, mode, Toast.LENGTH_SHORT).show()
        }.open()
    }
    private val dialogs = mutableListOf<AlertDialog>()
    private var updateDialog: (() -> Unit)? = null
    private val listener: () -> Unit = { refresh(); updateDialog?.invoke() }
    private val ticker = CountdownDisplayTicker({ task, delay -> postDelayed(task, delay) }, { removeCallbacks(it) }) { refresh(); updateDialog?.invoke() }
    private var todoTiming: ClockTiming = DeviceClockTiming
    private var todoZone: () -> ZoneId = ZoneId::systemDefault
    private val todoRefresh = TodoDisplayRefresh(
        { task, delay -> todoTiming.schedule(this, task, delay) },
        { todoTiming.cancel(this, it) }, listener)
    private var watchingTodoClock = false
    private val todoClockChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (watchingTodoClock) listener()
        }
    }
    init {
        addView(heading); addView(body); addView(detail); addView(controls)
        controls.addView(start, LayoutParams(0, 48.dp, 1f)); controls.addView(reset, LayoutParams(0, 48.dp, 1f))
        start.setOnClickListener { if (interactions.enabled) {
            interactions.claimGesture()
            if (source.state(card.id).timer.status == TimerStatus.RUNNING) source.pauseTimer(card.id) else source.startTimer(card.id)
        } }
        reset.setText(R.string.productivity_reset)
        reset.setOnClickListener { if (interactions.enabled) { interactions.claimGesture(); source.resetTimer(card.id) } }
    }
    private fun subscribe() {
        if (!isBound || !isAttachedToWindow) return
        if (binding.isFailure || binding.getOrNull() != null) {
            subscribedOwner?.let { source.unsubscribe(it, listener) }
            subscribedOwner = null
            return
        }
        if (subscribedOwner == card.id) return
        subscribedOwner?.let { source.unsubscribe(it, listener) }
        subscribedOwner = card.id; source.subscribe(card.id, listener)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (isBound) readBinding(); subscribe(); refresh() }
    override fun onDetachedFromWindow() {
        resetShared(); sharedDialogs.toList().forEach { it.dismiss() }
        ticker.stop(); stopTodoRefresh(); subscribedOwner?.let { source.unsubscribe(it, listener) }; subscribedOwner = null
        dialogs.toList().forEach { it.dismiss() }; updateDialog = null
        super.onDetachedFromWindow()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); visible = isVisible; if (isBound) refresh() }
    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); if (isBound) refresh() }

    internal fun replaceTodoTimingForTest(timing: ClockTiming, zone: () -> ZoneId) {
        todoRefresh.stop()
        todoTiming = timing
        todoZone = zone
        refresh()
    }

    private fun stopTodoRefresh() {
        todoRefresh.stop()
        watchTodoClock(false)
    }

    private fun watchTodoClock(watch: Boolean) {
        if (watchingTodoClock == watch) return
        watchingTodoClock = watch
        if (watch) ContextCompat.registerReceiver(context, todoClockChanges, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        else context.unregisterReceiver(todoClockChanges)
    }

    private fun todoPreview(tasks: List<Pair<String, TodoPlan>>, empty: String): CharSequence {
        val now = Instant.ofEpochMilli(todoTiming.nowMillis())
        val zone = todoZone()
        val dates = tasks.mapNotNull { (_, plan) -> plan.due() }
        val shown = visible && isAttachedToWindow && windowVisibility == VISIBLE
        watchTodoClock(shown && dates.isNotEmpty())
        todoRefresh.update(shown, dates, now, zone)
        val model = TodoPreview(tasks.take(36), empty, now, zone, compact = card.size.rowSpan <= 2)
        preview = model
        previewTheme = appearance.state.themeMode
        return renderTodoPreview(model, previewTheme)
    }

    private fun renderTodoPreview(model: TodoPreview, theme: ThemeMode): CharSequence {
        if (model.tasks.isEmpty()) return model.empty
        return android.text.SpannableStringBuilder().apply {
            val fitted = model.compact && previewWidth > 0
            var remainingLines = if (fitted) body.maxLines else Int.MAX_VALUE
            for ((title, plan) in model.tasks) {
                val task = if (fitted) {
                    compactTodo("• $title", plan, theme, model.now, model.zone, body.paint, previewWidth.toFloat())
                } else styledTodo("• $title", plan, false, theme, model.now, model.zone, stacked = true)
                val lines = 1 + task.count { it == '\n' }
                if (lines > remainingLines) {
                    if (isEmpty()) append(task.subSequence(0, task.indexOf('\n')))
                    break
                }
                if (isNotEmpty()) append("\n")
                append(task)
                remainingLines -= lines
            }
        }
    }
    private fun styleTodoCard() {
        val compact = card.size.rowSpan <= 2
        heading.textSize = if (compact) 17f else 20f
        detail.textSize = if (compact) 13f else 16f
        body.textSize = when {
            compact -> if (card.size.columnSpan == 2) 17f else 19f
            card.size.columnSpan >= 3 -> 24f
            else -> 22f
        }
        body.setLineSpacing(if (compact) 2.dp.toFloat() else 3.dp.toFloat(), 1f)
        val horizontal = if (compact) 12.dp else 20.dp
        val vertical = if (compact) 7.dp else 12.dp
        setPadding(horizontal, vertical, horizontal, vertical)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (kind == "todo" && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            measureChild(heading, widthMeasureSpec, heightMeasureSpec)
            measureChild(detail, widthMeasureSpec, heightMeasureSpec)
            // Use the actual height so taller cards and larger system fonts both fit,
            // while keeping the heading and remaining-task count visible.
            val available = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom -
                heading.measuredHeight - detail.measuredHeight
            val lines = (available + body.lineSpacingExtra.toInt()) /
                body.lineHeight.coerceAtLeast(1)
            val previousLines = body.maxLines
            body.maxLines = lines.coerceAtLeast(1)
            if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight - 1).coerceAtLeast(0)
                if (width != previewWidth || previousLines != body.maxLines) {
                    previewWidth = width
                    preview?.takeIf { it.compact }?.let {
                        body.text = renderTodoPreview(it, previewTheme)
                        describe(heading.text, body.text, detail.text)
                    }
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    override fun render() {
        subscribe(); ticker.stop()
        preview = null
        if (binding.isFailure || binding.getOrNull() != null) {
            renderShared()
            return
        }
        val state = source.state(card.id)
        val large = card.size.rowSpan > 1
        heading.maxLines = if (kind == "todo") 1 else 2
        detail.maxLines = if (kind == "todo") 1 else 2
        heading.setText(when (kind) { "todo" -> R.string.productivity_todo; "memo" -> R.string.productivity_memo; else -> R.string.productivity_timer })
        body.textSize = if (kind == "timer") 32f else 20f
        if (kind != "todo") body.maxLines = if (!large) 1 else if (card.size.columnSpan >= 3) 5 else 3
        detail.show(kind != "memo")
        when (kind) {
            "todo" -> {
                val incomplete = state.todos.filterNot { it.completed || it.plan.ended }
                styleTodoCard()
                body.text = todoPreview(incomplete.map { it.text to it.plan }, context.getString(R.string.productivity_todo_empty))
                detail.text = resources.getQuantityString(R.plurals.productivity_remaining, incomplete.size, incomplete.size) + " · 仅本机"
            }
            "memo" -> body.text = state.memo.ifEmpty { context.getString(R.string.productivity_memo_empty) }
            else -> {
                body.text = formatTime(state.timer.remaining)
                detail.text = if (large) context.getString(R.string.productivity_timer_detail, context.getString(statusLabel(state.timer.status)), formatTime(state.timer.duration)) else context.getString(statusLabel(state.timer.status))
                ticker.update(visible && isAttachedToWindow && windowVisibility == VISIBLE, state.timer.status, state.timer.remaining)
            }
        }
        if (!source.ready || source.writeFailed(card.id)) {
            detail.show(true)
            detail.setText(when {
                source.ready && !source.writable(card.id) -> R.string.productivity_readback_retry
                source.error || source.writeFailed(card.id) -> R.string.productivity_error
                else -> R.string.productivity_loading
            })
        }
        controls.show(kind == "timer" && large)
        start.setText(if (state.timer.status == TimerStatus.RUNNING) R.string.productivity_pause else if (state.timer.status == TimerStatus.PAUSED) R.string.productivity_resume else R.string.productivity_start)
        listOf(start, reset).forEach { it.isEnabled = interactions.enabled && source.writable(card.id); interactions.claimFromDown(it) }
        if (!interactions.enabled || kind == "timer" && source.ready && !source.writable(card.id))
            dialogs.toList().forEach { it.dismiss() }
        applyAppearanceTree(controls, appearance.state)
        describe(heading.text, body.text, detail.text)
    }
    private fun renderShared() {
        val target = ProductivityTarget.decode(binding.getOrNull())
        if (target != null && visible && isAttachedToWindow && windowVisibility == VISIBLE) bindShared(target)
        else resetShared()
        val view = shared?.getOrNull()
        val record = view?.let { productivityKind.records(it.content).firstOrNull { entry -> entry.id == target?.recordId } }
        val tasks = if (record is ProductivityRecord.TodoList) view.content.tasks(record.id).filterNot { it.completed || view.content.plan(it.id).ended } else emptyList()
        heading.text = record?.title ?: productivityKind.label
        heading.maxLines = 1
        if (kind == "todo") styleTodoCard() else body.textSize = 20f
        if (kind == "memo") body.maxLines = if (card.size.rowSpan == 1) 1 else 3
        if (kind == "todo" && record !is ProductivityRecord.TodoList) stopTodoRefresh()
        body.text = when (record) {
            is ProductivityRecord.TodoList -> todoPreview(tasks.take(24).map { it.text to view.content.plan(it.id) }, "没有待办任务")
            is ProductivityRecord.Memo -> record.body.ifEmpty { "空备忘" }
            else -> ""
        }
        detail.show(true)
        detail.maxLines = if (kind == "todo" && card.size.rowSpan <= 2 || card.size.rowSpan == 1) 1 else 2
        detail.text = when {
            binding.getOrNull() == ProductivityLayoutSource.REBIND -> "来源未知 · 需要重新绑定"
            target == null -> "读取数据来源失败"
            shared?.isFailure == true -> "共享数据集不可用 · 需要重新绑定"
            view == null -> "正在读取共享内容…"
            record == null -> "共享目标不可用 · 需要重新绑定"
            else -> (if (kind == "todo") "剩余 ${tasks.size} 项 · " else "") + view.status(false, facts)
        }
        controls.show(false)
        describe(heading.text, body.text, detail.text)
    }

    internal fun openLocalTodo(): Boolean {
        if (kind != "todo" || !isBound || !isAttachedToWindow || !source.writable(card.id) || binding.isFailure || binding.getOrNull() != null) return false
        todoDialog()
        return true
    }

    override fun primaryAction() {
        if (!interactions.enabled || changingSource) return
        if (binding.isFailure) { secondaryAction(); return }
        val target = ProductivityTarget.decode(binding.getOrNull())
        if (target != null) {
            val reference = ProductivityLayoutSource.binding(card)
            val panel = ProductivityPanel(context, data, productivityKind, target.datasetId, target.recordId,
                fixed = true, dateEditor = ::PanelDateEditor, dateLabel = { it.panelDeadlineLabel() },
                todoText = { title, plan, completed ->
                    styledTodo(title, plan, completed, appearance.state.themeMode, Instant.now(), ZoneId.systemDefault(), stacked = true)
                }, sourceAction = ::secondaryAction, decorate = ::decorateShared,
                todoAction = { version, task, plan ->
                    (context as? com.dormpanel.app.agent.AgentNavigation)?.openTodoAgent(
                        com.dormpanel.app.agent.AgentTodoLink(version.datasetId, task.listId, task.id,
                            plan.occurrence.takeIf { plan.repeat != TodoRepeat.NONE }), task.text)
                },
                decorateContent = { applyAppearanceTree(it, appearance.state) },
                validate = { check(reference.read(bindings) == target.encode()) { "卡片数据来源已变化" } })
            val dialog = android.app.AlertDialog.Builder(context).setTitle(productivityKind.label)
                .setView(panel.view).setNegativeButton("关闭", null).show()
            decorateShared(dialog)
            sharedDialogs.add(dialog)
            dialog.setOnDismissListener { panel.close(); sharedDialogs.remove(dialog) }
            panel.start()
            return
        }
        if (binding.getOrNull() != null) { secondaryAction(); return }
        if (!source.writable(card.id)) {
            if (source.ready) source.reloadOwner(card.id)
            return
        }
        when (kind) { "todo" -> todoDialog(); "memo" -> memoDialog(); else -> timerDialog() }
    }
    override fun applyAppearance(state: AppearanceState) {
        super.applyAppearance(state)
        applyAppearanceTree(controls, state)
        if (previewTheme != state.themeMode) {
            previewTheme = state.themeMode
            preview?.let { body.text = renderTodoPreview(it, previewTheme) }
        }
    }
    private fun input(text: String = "", multiline: Boolean = false) = EditText(context).apply {
        textSize = 22f; minHeight = 48.dp; setText(text)
        inputType = InputType.TYPE_CLASS_TEXT or if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
        if (multiline) { minLines = 5; maxLines = 8; gravity = android.view.Gravity.TOP }
    }
    private fun button(label: Int, action: () -> Unit) = Button(context).apply {
        setText(label); textSize = 18f; minHeight = 48.dp; setOnClickListener { if (interactions.enabled) action() }
    }
    private fun show(title: Int, content: View, save: (() -> Unit)? = null): AlertDialog {
        val wrapper = column().apply { setPadding(24.dp, 12.dp, 24.dp, 12.dp); addView(content) }
        val builder = AlertDialog.Builder(context).setTitle(title).setView(wrapper).setNegativeButton(android.R.string.cancel, null)
        if (save != null) builder.setPositiveButton(R.string.productivity_save) { _, _ -> if (interactions.enabled) save() }
        val dialog = builder.create()
        dialogs += dialog
        dialog.setOnDismissListener { dialogs.remove(dialog) }
        dialog.show()
        listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE).forEach { which ->
            dialog.getButton(which)?.apply { textSize = 18f; minHeight = 48.dp }
        }
        dialog.window?.setLayout(minOf(760.dp, resources.displayMetrics.widthPixels - 48.dp), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.matchActivityBrightness()
        dialog.window?.decorView?.let { it.setBackgroundColor(PanelPalette.forMode(appearance.state.themeMode).surface); applyAppearanceTree(it, appearance.state) }
        return dialog
    }
    private fun sourceButton() = Button(context).apply {
        text = "数据来源 · 仅本机"
        minHeight = 48.dp
        setOnClickListener { secondaryAction() }
    }

    private fun memoDialog() {
        val owner = card.id
        val before = source.state(owner).memo
        val edit = input(before, true)
        val clear = button(R.string.productivity_clear) { edit.setText("") }
        val status = localSaveStatus("productivity-memo-save-status")
        val content = column().apply { addView(status); addView(edit); addView(clear); addView(sourceButton()) }
        val dialog = show(R.string.productivity_memo, content, save = {})
        bindLocalSave(dialog, dialog.getButton(AlertDialog.BUTTON_POSITIVE), status, listOf(edit, clear),
            { MemoSaveRequest(owner, before, edit.text.toString()) }, source::saveMemo, source::checkMemo, dialog::dismiss)
    }
    private fun todoDialog() {
        val content = column()
        val tasks = column()
        val quick = input().apply { setHint(R.string.productivity_task_hint) }
        val add = button(R.string.productivity_add) {}
        val status = localSaveStatus("productivity-todo-save-status")
        content.addView(sourceButton())
        content.addView(quick)
        content.addView(row().apply {
            addView(add)
            addView(Button(context).apply {
                text = "添加带日期或优先级的任务"
                minHeight = 48.dp
                setOnClickListener { if (interactions.enabled) todoEditor(null) }
            })
        })
        content.addView(status)
        content.addView(ScrollView(context).apply { addView(tasks) }, LayoutParams(LayoutParams.MATCH_PARENT, 260.dp))
        val update: () -> Unit = {
            tasks.removeAllViews()
            if (source.writeFailed(card.id)) tasks.addView(TextView(context).apply { setText(R.string.productivity_error) })
            val now = Instant.ofEpochMilli(todoTiming.nowMillis())
            val zone = todoZone()
            source.state(card.id).todos.sortedBy { it.completed || it.plan.ended }.forEach { task ->
                val line = row()
                line.addView(CheckBox(context).apply {
                    text = styledTodo(task.text, task.plan, task.completed, appearance.state.themeMode, now, zone, stacked = true)
                    textSize = 22f
                    setLineSpacing(3.dp.toFloat(), 1f)
                    minHeight = 56.dp
                    isChecked = task.completed
                    isEnabled = !task.plan.ended && !source.completingTodo(card.id, task.id)
                    if (task.plan.activeRepeat) contentDescription = "完成本期 · $text"
                    setOnCheckedChangeListener { _, _ ->
                        if (interactions.enabled) runCatching { source.toggleTodo(card.id, task.id, task) }.onFailure {
                            updateDialog?.invoke()
                            track(context.productivityMessage("无法完成任务", it.message.orEmpty()))
                        }
                    }
                }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                line.addView(button(R.string.productivity_edit) {
                    todoEditor(task)
                })
                line.addView(Button(context).apply {
                    text = "AI 任务"
                    minHeight = 48.dp
                    setOnClickListener {
                        if (interactions.enabled) (context as? com.dormpanel.app.agent.AgentNavigation)?.openTodoAgent(
                            com.dormpanel.app.agent.AgentTodoLink(null, card.id, task.id,
                                task.plan.occurrence.takeIf { task.plan.repeat != TodoRepeat.NONE }), task.text)
                    }
                })
                line.addView(button(R.string.productivity_delete) { source.deleteTodo(card.id, task.id) })
                tasks.addView(line)
                if (task.plan.repeat != TodoRepeat.NONE) tasks.addView(row().apply {
                    if (task.plan.activeRepeat) addView(Button(context).apply {
                        text = "跳过本期"
                        isEnabled = !source.completingTodo(card.id, task.id)
                        setOnClickListener { if (interactions.enabled) source.toggleTodo(card.id, task.id, task, skip = true) }
                    })
                    addView(Button(context).apply {
                        text = "停止重复"
                        isEnabled = !source.completingTodo(card.id, task.id)
                        setOnClickListener {
                            if (interactions.enabled) track(android.app.AlertDialog.Builder(context).setTitle("停止重复")
                                .setMessage("保留当前截止日期与任务正文，取消后续重复。")
                                .setNegativeButton("取消", null).setPositiveButton("停止重复") { _, _ ->
                                    if (interactions.enabled) source.toggleTodo(card.id, task.id, task, stop = true)
                                }.show())
                        }
                    })
                })
            }
            applyAppearanceTree(tasks, appearance.state)
        }
        updateDialog = update; update()
        val dialog = show(R.string.productivity_todo, content)
        dialog.setOnDismissListener { dismissed -> dialogs.remove(dismissed); updateDialog = null }
        val owner = card.id
        bindLocalSave(dialog, add, status, listOf(quick), { source.prepareTodo(owner, quick.text.toString()) },
            source::saveTodo, source::checkTodo) {
            quick.setText("")
        }
    }

    private fun todoEditor(task: TodoItem?) {
        val fields = column()
        val input = input(task?.text.orEmpty()).apply {
            setHint(R.string.productivity_task_hint)
            tag = "productivity-todo-text"
        }
        fields.addView(input)
        val plan = TodoPlanFields(fields, task?.plan ?: TodoPlan(), ::PanelDateEditor)
        val inputs = (0 until fields.childCount).map(fields::getChildAt).filter { it is EditText || it is Spinner || it is Button || it is CheckBox }
        val status = localSaveStatus("productivity-todo-save-status")
        val content = column().apply {
            addView(status)
            addView(ScrollView(context).apply { addView(fields) })
        }
        val dialog = show(if (task == null) R.string.productivity_add else R.string.productivity_edit,
            content, save = {})
        val owner = card.id
        bindLocalSave(dialog, dialog.getButton(AlertDialog.BUTTON_POSITIVE), status, inputs,
            { source.prepareTodo(owner, input.text.toString(), plan.value(), task) },
            source::saveTodo, source::checkTodo, dialog::dismiss)
    }

    private fun localSaveStatus(statusTag: String) = TextView(context).apply {
        tag = statusTag
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }

    private fun <Request : Any> bindLocalSave(dialog: AlertDialog, button: Button, status: TextView, inputs: List<View>,
        prepare: () -> Request, save: (Request, (LocalSaveResult) -> Unit) -> Boolean,
        check: (Request, (LocalSaveResult) -> Unit) -> Boolean, saved: () -> Unit) {
        val reviewed = card
        val idle = button.text
        var pending = false
        var uncertain: Request? = null
        fun active() = dialog.isShowing && dialog in dialogs && isAttachedToWindow && interactions.enabled &&
            !changingSource && card.id == reviewed.id && card.configurationJson == reviewed.configurationJson &&
            binding.isSuccess && binding.getOrNull() == null
        fun render(message: String = "") {
            button.isEnabled = !pending
            button.text = when {
                pending -> if (uncertain == null) "正在保存…" else "正在核对…"
                uncertain != null -> "核对保存结果"
                else -> idle
            }
            inputs.forEach { it.isEnabled = !pending && uncertain == null }
            status.text = message
            status.show(message.isNotEmpty())
        }
        button.setOnClickListener {
            if (pending || !active()) return@setOnClickListener
            val checking = uncertain
            val request = checking ?: runCatching(prepare).getOrElse {
                render(it.message ?: "任务内容无效。")
                return@setOnClickListener
            }
            pending = true
            render()
            val received: (LocalSaveResult) -> Unit = receive@{ result ->
                if (!active()) return@receive
                pending = false
                uncertain = if (result == LocalSaveResult.Uncertain) request else null
                when (result) {
                    LocalSaveResult.Saved -> { render(); saved() }
                    is LocalSaveResult.Failed -> render(result.message)
                    LocalSaveResult.Uncertain -> render("保存结果尚未确认。请先核对，草稿已保留。")
                }
            }
            val accepted = if (checking == null) save(request, received) else check(request, received)
            if (!accepted && active()) {
                pending = false
                render("本机数据暂不可用，请稍后重试。草稿已保留。")
                if (checking == null) source.reloadOwner(reviewed.id)
            }
        }
    }
    private fun timerDialog() {
        val content = column()
        content.addView(TextView(context).apply { textSize = 18f; setText(R.string.productivity_timer_hint) })
        val summary = TextView(context).apply { textSize = 24f; minHeight = 48.dp }
        content.addView(summary)
        val presets = row()
        listOf(60L, 300L, 1500L).forEach { seconds ->
            presets.addView(Button(context).apply { text = formatTime(seconds * 1000); textSize = 18f; minHeight = 48.dp
                setOnClickListener { if (interactions.enabled) source.configureTimer(card.id, seconds * 1000) }
            }, LayoutParams(0, 48.dp, 1f))
        }
        content.addView(presets)
        val seconds = input().apply { inputType = InputType.TYPE_CLASS_NUMBER; setHint(R.string.productivity_seconds) }
        content.addView(seconds)
        content.addView(button(R.string.productivity_set_duration) {
            val value = seconds.text.toString().toLongOrNull()
            if (value != null && value in 1..86400) source.configureTimer(card.id, value * 1000)
            else seconds.error = context.getString(R.string.productivity_seconds)
        })
        val toggle = button(R.string.productivity_start) {
            if (source.state(card.id).timer.status == TimerStatus.RUNNING) source.pauseTimer(card.id) else source.startTimer(card.id)
        }
        val update: () -> Unit = { summary.text = context.getString(R.string.productivity_timer_detail, formatTime(source.state(card.id).timer.remaining), context.getString(statusLabel(source.state(card.id).timer.status))); toggle.setText(if (source.state(card.id).timer.status == TimerStatus.RUNNING) R.string.productivity_pause else if (source.state(card.id).timer.status == TimerStatus.PAUSED) R.string.productivity_resume else R.string.productivity_start) }
        updateDialog = update; update()
        content.addView(toggle); content.addView(button(R.string.productivity_reset) { source.resetTimer(card.id) })
        show(R.string.productivity_timer, content).setOnDismissListener { dialog -> dialogs.remove(dialog); updateDialog = null }
    }
    private fun statusLabel(status: TimerStatus) = when (status) {
        TimerStatus.READY -> R.string.productivity_ready; TimerStatus.RUNNING -> R.string.productivity_running
        TimerStatus.PAUSED -> R.string.productivity_paused; TimerStatus.FINISHED -> R.string.productivity_finished
    }
    private fun formatTime(millis: Long): String {
        val seconds = (millis + 999) / 1000
        return if (seconds >= 3600) String.format(Locale.getDefault(), "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        else String.format(Locale.getDefault(), "%02d:%02d", seconds / 60, seconds % 60)
    }
}
