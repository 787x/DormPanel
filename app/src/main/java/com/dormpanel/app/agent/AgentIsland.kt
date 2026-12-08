package com.dormpanel.app.agent

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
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
) {
    private val context = layer.context
    private val compact = context.agentButton("AI") { expanded = !expanded; render() }
    private val banner = context.agentButton("AI 提醒") { delivery?.let { open(it.task) } }
    private val panel = context.agentColumn()
    private val scroll = ScrollView(context).apply { addView(panel); visibility = View.GONE }
    private val edge = View(context).apply { visibility = View.GONE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private var state = AgentUiState(AgentSettings(), emptyMap())
    private var delivery: AgentDelivery? = null
    private var priorityRef: AgentTaskRef? = null
    private var expanded = false
    var wasExpanded: Boolean
        get() = expanded
        set(value) { expanded = value }
    private var enabled = false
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
        val width = context.agentDp(396)
        compact.textSize = 17f
        compact.maxLines = 2
        banner.textSize = 17f
        banner.maxLines = 2
        compact.ellipsize = android.text.TextUtils.TruncateAt.END
        layer.addView(edge, FrameLayout.LayoutParams(-1, -1))
        layer.addView(banner, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.addView(compact, FrameLayout.LayoutParams(width, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.addView(scroll, FrameLayout.LayoutParams(width, context.agentDp(262), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        layer.visibility = View.GONE
    }

    fun active(value: Boolean) {
        enabled = value
        if (value && collection == null) {
            collection = CoroutineScope(Dispatchers.Main.immediate).launch {
                combine(controller.ui, controller.delivery, ::Pair).collect { (state, item) ->
                    this@AgentIsland.state = state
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
            edgeActive = false
            edge.visibility = View.GONE
        }
        render()
    }

    fun appearance(appearance: AppearanceState) {
        palette = PanelPalette.forMode(appearance.themeMode)
        compact.setTextColor(palette.text)
        banner.setTextColor(palette.text)
        banner.background = surface()
        compact.background = surface()
        scroll.background = surface()
        panelBody = ""
        render()
    }

    private fun surface() = GradientDrawable().apply {
        cornerRadius = context.agentDp(16).toFloat()
        setColor(palette.surface)
        setStroke(context.agentDp(1), palette.accent)
    }

    fun contains(x: Float, y: Float): Boolean = visible && !timeReminderAt(x, y) &&
        listOf(compact, banner, scroll).any { it.visibility == View.VISIBLE && it.getGlobalVisibleRect(bounds) && bounds.contains(x.toInt(), y.toInt()) }

    fun render() {
        val settings = state.settings
        val all = if (enabled && settings.enabled) state.tasks else emptyList()
        val item = delivery
        val nowTasks = all.filter { it.priority <= 4 }
        val candidates = if (settings.island == IslandMode.IMPORTANT) nowTasks.filter { it.priority <= 2 } else nowTasks
        val prior = candidates.find { it.ref == priorityRef }
        val first = candidates.firstOrNull()
        val chosen = if (prior != null && first?.priority == prior.priority) prior else first
        priorityRef = chosen?.ref
        val popup = item != null && settings.popup
        val island = settings.island != IslandMode.OFF && (chosen != null || item != null)
        visible = enabled && settings.enabled && !editing() && (popup || island)
        layer.visibility = if (visible || enabled && settings.enabled && !editing() && edgeActive) View.VISIBLE else View.GONE
        compact.visibility = if (visible && island) View.VISIBLE else View.GONE
        banner.visibility = if (visible && popup && (!expanded || !island)) View.VISIBLE else View.GONE
        if (!visible) scroll.visibility = View.GONE
        if (!visible) return
        val hint = item?.let { "${alertTitle(it.kind)} · ${it.hostName}" }
        val urgent = chosen != null && chosen.priority < 2
        val display = when {
            hint != null && !urgent && !popup -> hint
            chosen != null -> "${chosen.task.provider} · ${chosen.status}\n${chosen.task.actionLabel ?: chosen.name}"
            else -> if (popup) "AI 智能体" else hint.orEmpty()
        }
        val title = display + if (candidates.size > 1) "  +${candidates.size - 1}" else ""
        if (compact.text.toString() != title) compact.text = title
        compact.contentDescription = "$title，${if (expanded) "收起" else "展开"}"
        val gravity = Gravity.TOP or if (settings.leftIsland) Gravity.LEFT else Gravity.CENTER_HORIZONTAL
        place(compact, gravity, top)
        banner.text = hint.orEmpty()
        place(banner, gravity, if (island) top + maxOf(compact.height, context.agentDp(60)) + context.agentDp(6) else top)
        place(scroll, gravity, top + maxOf(compact.height, context.agentDp(60)))
        scroll.visibility = if (expanded && island) View.VISIBLE else View.GONE
        if (!expanded || !island) return
        val project = chosen?.let { "${it.hostName} · ${it.project}\n${it.name}" }.orEmpty()
        val steps = chosen?.task?.plan.orEmpty().take(6).joinToString("\n") { "${it.title ?: "步骤 ${it.id}"} · ${it.status}" }
        val waits = chosen?.task?.requests.orEmpty().joinToString("\n") { "${alertTitle(it.kind)} · ${it.id}" }
        val body = listOf(project, chosen?.task?.phase.orEmpty(), steps, waits,
            "等待覆盖不完整".takeIf { chosen?.task?.requestsOverflow == true }.orEmpty()).filter(String::isNotBlank).joinToString("\n")
        val key = "$body|$item|${candidates.map { it.ref to it.status }}"
        if (panelBody == key) return
        panelBody = key
        panel.removeAllViews()
        if (body.isNotBlank()) panel.addView(context.agentLabel(body).apply { setTextColor(palette.text) })
        if (item != null) {
            panel.addView(context.agentButton(hint.orEmpty()) { open(item.task) })
            panel.addView(context.agentButton("在本机消除提示") {
                CoroutineScope(Dispatchers.Main.immediate).agentAction(context, "消除失败") { controller.dismiss(item) }
            })
        }
        candidates.take(6).forEach { row ->
            panel.addView(context.agentButton("${row.status} · ${row.name}") { open(row.ref) })
        }
        panel.addView(context.agentButton("打开 AI 智能体中心") { open(null) })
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
