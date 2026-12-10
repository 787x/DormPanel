package com.dormpanel.app.agent

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.widget.Button
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

internal class AgentIsland(
    private val layer: FrameLayout, private val controller: AgentController,
    private val open: (AgentTaskRef?) -> Unit, private val editing: () -> Boolean,
    private val timeReminderAt: (Float, Float) -> Boolean,
    private val openRequest: (AgentTaskRef, String) -> Unit,
) {
    private val context = layer.context
    private val compact = context.agentButton("AI") { expanded = !expanded; render() }
    private val banner = context.agentButton("AI 提醒") { delivery?.let(::openDelivery) }
    private val panel = context.agentColumn()
    private val scroll = ScrollView(context).apply { addView(panel); visibility = View.GONE }
    private val edge = View(context).apply { visibility = View.GONE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private var state = AgentUiState(AgentSettings(), emptyMap())
    private var delivery: AgentDelivery? = null
    private var priorityRef: AgentTaskRef? = null
    private var priorityEndpoint: String? = null
    private var expanded = false
    var wasExpanded: Boolean
        get() = expanded
        set(value) { expanded = value }
    private var enabled = false
    private var persistentIsland = false
    private var drawn: AgentDelivery? = null
    private var visible = false
    private var edgeActive = false
    private var collection: Job? = null
    private var pulse: Job? = null
    private var lastEmphasis: AgentDelivery? = null
    private var panelBody = ""
    private var palette = PanelPalette.forMode(ThemeMode.DARK)
    private val bounds = Rect()
    private val top get() = context.resources.getDimensionPixelSize(R.dimen.system_top_edge_gesture_zone) + context.agentDp(8)

    init {
        val width = context.agentDp(438)
        compact.textSize = 17f
        compact.maxLines = 2
        compact.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        compact.setPadding(context.agentDp(18), context.agentDp(5), context.agentDp(18), context.agentDp(5))
        compact.minimumHeight = context.agentDp(62)
        panel.setPadding(context.agentDp(14), context.agentDp(12), context.agentDp(14), context.agentDp(10))
        banner.textSize = 17f
        banner.maxLines = 2
        banner.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        banner.setPadding(context.agentDp(18), context.agentDp(5), context.agentDp(18), context.agentDp(5))
        compact.ellipsize = android.text.TextUtils.TruncateAt.END
        layer.addView(edge, FrameLayout.LayoutParams(-1, -1))
        layer.addView(banner, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.addView(compact, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.addView(scroll, FrameLayout.LayoutParams(width, context.agentDp(318), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.visibility = View.GONE
    }

    fun active(value: Boolean, persistent: Boolean) {
        enabled = value
        persistentIsland = persistent
        if (value && collection == null) {
            collection = CoroutineScope(Dispatchers.Main.immediate).launch {
                combine(controller.ui, controller.delivery, ::Pair).collect { (state, item) ->
                    this@AgentIsland.state = state
                    if (item != delivery) {
                        drawn = null
                        pulse?.cancel()
                        edgeActive = false
                        edge.visibility = View.GONE
                        if (item == null) lastEmphasis = null
                    }
                    delivery = item
                    render()
                    if (item != null && item != lastEmphasis && enabled && state.settings.edge) {
                        lastEmphasis = item
                        pulse?.cancel()
                        pulse = launch {
                            edge.background = GradientDrawable().apply {
                                setColor(Color.TRANSPARENT)
                                setStroke(context.agentDp(4), palette.accent)
                            }
                            edgeActive = true
                            edge.visibility = View.VISIBLE
                            render()
                            confirmFrame(edge, item)
                            delay(650)
                            edgeActive = false
                            edge.visibility = View.GONE
                            render()
                        }
                    }
                }
            }
        }
        if (!value) {
            collection?.cancel()
            collection = null
            pulse?.cancel()
            lastEmphasis = null
            drawn = null
            edgeActive = false
            edge.visibility = View.GONE
        }
        render()
    }

    fun appearance(appearance: AppearanceState) {
        palette = PanelPalette.forMode(appearance.themeMode)
        compact.setTextColor(palette.text)
        banner.setTextColor(palette.text)
        compact.tag = null
        banner.tag = null
        scroll.background = surface()
        panelBody = ""
        render()
    }

    private fun surface() = GradientDrawable().apply {
        cornerRadius = context.agentDp(16).toFloat()
        setColor(palette.surface)
        setStroke(context.agentDp(1), mixAgentColor(palette.surface, palette.accent, 0.48f))
    }

    fun contains(x: Float, y: Float): Boolean = visible && !timeReminderAt(x, y) &&
        listOf(compact, banner, scroll).any { it.visibility == View.VISIBLE && it.getGlobalVisibleRect(bounds) && bounds.contains(x.toInt(), y.toInt()) }

    fun render() {
        val settings = state.settings
        val all = if (settings.enabled) state.tasks + state.results.filter { it.priority <= 2 } else emptyList()
        val item = delivery?.takeIf(controller::canDraw)
        val nowTasks = all.filter { it.priority <= 4 }
        val candidates = if (settings.island == IslandMode.IMPORTANT) nowTasks.filter { it.priority <= 2 } else nowTasks
        val prior = candidates.find { it.ref == priorityRef && it.host?.endpointId == priorityEndpoint }
        if (enabled && priorityRef != null && prior == null) {
            expanded = false
            panelBody = ""
        }
        val first = candidates.firstOrNull()
        val chosen = if (prior != null && first?.priority == prior.priority) prior else first
        priorityRef = chosen?.ref
        priorityEndpoint = chosen?.host?.endpointId
        val popup = item != null && settings.popup
        val hasIslandSession = settings.island != IslandMode.OFF && (chosen != null || item != null)
        if (!hasIslandSession && settings.ready && (enabled || !settings.enabled || settings.island == IslandMode.OFF)) {
            expanded = false
            panelBody = ""
            priorityRef = null
        }
        val island = persistentIsland && hasIslandSession
        visible = enabled && settings.enabled && !editing() && (popup || island || edgeActive)
        layer.visibility = if (visible || enabled && settings.enabled && !editing() && edgeActive) View.VISIBLE else View.GONE
        compact.visibility = if (visible && island) View.VISIBLE else View.GONE
        banner.visibility = if (visible && popup) View.VISIBLE else View.GONE
        if (!visible) scroll.visibility = View.GONE
        if (!visible) return
        val hint = item?.let { if (it.group.isEmpty()) alertTitle(it.kind) else "${it.group.size} 项任务已结束" }
        val tone = if (chosen != null) chosen.tone else item?.let { alertTone(it.kind) } ?: AgentTone.NEUTRAL
        val status = chosen?.status ?: hint ?: "AI 智能体"
        val liveCount = candidates.count { it.priority <= 3 }
        val shownCount = if (liveCount > 0) liveCount else candidates.size
        val rest = if (shownCount > 1) "  ·  另有 ${shownCount - 1} 项" else ""
        val heading = if (chosen == null) status else "${providerLabel(chosen.task.provider)}${if (chosen.task.managed) " 托管" else ""}  ·  $status"
        val action = chosen?.task?.actionLabel ?: chosen?.name ?: item?.hostName.orEmpty()
        styleCapsule(compact, heading + rest, action, tone)
        compact.contentDescription = "$heading$rest，$action，${if (expanded) "收起" else "展开"}"
        val gravity = Gravity.TOP or if (settings.leftIsland) Gravity.LEFT else Gravity.CENTER_HORIZONTAL
        place(compact, gravity, top)
        val below = top + maxOf(compact.height, context.agentDp(62)) + context.agentDp(6)
        if (item != null) {
            val origin = if (item.group.isEmpty()) item.hostName else "${item.group.map { it.host }.distinct().size} 台主机"
            styleCapsule(banner, hint.orEmpty(), "$origin  ·  查看任务  ›", alertTone(item.kind))
            if (popup) confirmFrame(banner, item)
        }
        place(banner, gravity, if (island) below else top)
        place(scroll, gravity, below + if (popup) maxOf(banner.height, context.agentDp(55)) + context.agentDp(6) else 0)
        scroll.visibility = if (expanded && island) View.VISIBLE else View.GONE
        if (!expanded || !island) return
        val key = "${chosen?.task?.details()}|$item|${candidates.map { it.ref to it.status }}"
        if (panelBody == key) return
        panelBody = key
        panel.removeAllViews()
        if (chosen != null) {
            panel.agentDetailHeader(chosen.name, "${chosen.hostName}  ·  ${chosen.project}", palette)
            panel.agentGap(7)
            panel.addView(context.agentRow().apply {
                addView(context.agentButton("查看当前任务") { open(chosen.ref) }.apply { agentButtonStyle(palette, selected = true) },
                    LinearLayout.LayoutParams(0, -2, 1f))
                agentGap(7)
                addView(context.agentButton("智能体中心") { open(null) }.apply { agentButtonStyle(palette) },
                    LinearLayout.LayoutParams(0, -2, 1f))
            })
            panel.agentGap(9)
            val steps = chosen.task.plan
            if (!steps.isNullOrEmpty()) {
                panel.agentSection("计划 · ${steps.count { it.status == "completed" }} / ${steps.size}", palette) {
                    steps.take(3).forEach {
                        addView(context.agentText("${it.title ?: "步骤 ${it.id}"} · ${planState(it.status)}", 15f, palette.secondary, false, 2))
                    }
                }
            }
            if (chosen.task.requests.isNotEmpty() || chosen.task.requestsOverflow) {
                panel.agentGap(6)
                val ink = AgentTone.ATTENTION.color(palette)
                panel.addView(context.agentText(if (chosen.waiting) "等待处理" else "最后已知请求", 16f, ink, true))
                chosen.task.requests.forEach {
                    if (chosen.task.managed && chosen.waiting) {
                        panelButton("${alertTitle(it.kind)} · ${it.id.take(8)}") { openRequest(chosen.ref, it.id) }
                    } else panel.addView(context.agentText("${alertTitle(it.kind)} · ${it.id}", 14f, palette.text, false, 2))
                }
                if (chosen.task.requestsOverflow) panel.addView(context.agentText("等待请求覆盖不完整", 14f, ink))
            }
        }
        if (item != null) {
            if (item.task != chosen?.ref || item.group.isNotEmpty()) panelButton(hint.orEmpty()) { openDelivery(item) }
            panelButton("在本机消除提示") {
                CoroutineScope(Dispatchers.Main.immediate).agentAction(context, "消除失败") { controller.dismiss(item) }
            }
        }
        val others = candidates.filter { it.ref != chosen?.ref }.take(5)
        if (others.isNotEmpty()) {
            panel.agentGap(9)
            panel.agentSection("其他任务", palette) {
                others.forEach { row ->
                    panelButton("${providerLabel(row.task.provider)} · ${row.status}") { open(row.ref) }
                }
            }
        }
        if (chosen == null) panelButton("打开 AI 智能体中心") { open(null) }
    }

    private fun openDelivery(item: AgentDelivery) {
        if (item.group.isEmpty()) {
            val ref = item.task
            val request = state.hosts[item.endpoint]?.snapshot?.alerts?.get(item.id)?.requestId
            if (ref != null && request != null) openRequest(ref, request) else open(ref)
        }
        else android.app.AlertDialog.Builder(context).setTitle("${item.members.size} 项任务已结束")
            .setItems(item.members.map { member ->
                val name = state.results.find { it.ref == member.task }?.name ?: member.task?.task?.take(8).orEmpty()
                "${member.hostName} · ${member.provider?.let(::providerLabel) ?: "Agent"} · $name"
            }.toTypedArray()) { _, index -> open(item.members[index].task) }.show()
    }

    private fun confirmFrame(view: View, item: AgentDelivery) {
        if (drawn == item) return
        drawn = item
        val observer = view.viewTreeObserver
        if (!observer.isAlive) return
        observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                if (!view.isShown || !view.getGlobalVisibleRect(Rect()) || !controller.canDraw(item)) {
                    if (drawn == item) drawn = null
                    if (!controller.canDraw(item)) view.visibility = View.GONE
                    return true
                }
                view.post { if (view.isShown) controller.framePresented(item) }
                return true
            }
        })
    }

    private fun panelButton(label: String, click: () -> Unit) {
        panel.agentGap(5)
        panel.addView(context.agentButton(label, click).apply { agentButtonStyle(palette) })
    }

    private fun styleCapsule(view: Button, title: String, secondary: String, tone: AgentTone) {
        val key = Triple(title, secondary, tone)
        if (view.tag == key) return
        view.tag = key
        val ink = tone.color(palette)
        val fill = mixAgentColor(palette.surface, ink, 0.12f)
        view.background = RippleDrawable(ColorStateList.valueOf(mixAgentColor(fill, ink, 0.24f)),
            context.agentSurface(fill, 19, mixAgentColor(fill, ink, 0.55f)), null)
        view.setTextColor(palette.text)
        view.text = SpannableString(if (secondary.isEmpty()) title else "$title\n$secondary").apply {
            val flag = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            setSpan(ForegroundColorSpan(ink), 0, title.length, flag)
            setSpan(StyleSpan(Typeface.BOLD), 0, title.length, flag)
            if (secondary.isNotEmpty()) {
                setSpan(ForegroundColorSpan(palette.text), title.length + 1, length, flag)
                setSpan(RelativeSizeSpan(0.88f), title.length + 1, length, flag)
            }
        }
    }

    private fun place(view: View, gravity: Int, y: Int) {
        val layout = view.layoutParams as FrameLayout.LayoutParams
        if (layout.gravity != gravity || layout.topMargin != y) {
            layout.gravity = gravity
            layout.topMargin = y
            layout.leftMargin = context.agentDp(16)
            layout.rightMargin = context.agentDp(16)
            view.layoutParams = layout
        }
    }
}
