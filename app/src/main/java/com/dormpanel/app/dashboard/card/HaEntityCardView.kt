package com.dormpanel.app.dashboard.card

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import com.dormpanel.app.R
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.dashboard.model.*
import com.dormpanel.app.data.*
import com.dormpanel.app.ui.hidePanelSystemBars

internal class HaEntityCardProvider(
    private val kind: HaCardKind,
    private val source: DashboardDataSource,
    private val appearance: AppearanceController,
) : ProductionCardProvider(kind.type, kind.title(), kind.description(),
    if (kind == HaCardKind.HISTORY) CardSize(3, 2) else CardSize(2, 1)) {
    override val sizePolicy = ExplicitCardSizePolicy(if (kind == HaCardKind.HISTORY)
        listOf(CardSize(2, 2), CardSize(3, 2), CardSize(4, 2), CardSize(4, 3))
    else listOf(CardSize(1, 1), CardSize(2, 1), CardSize(2, 2)))

    override fun createView(context: Context): View = HaEntityCardView(context, appearance, source, kind)
}

internal fun HaActionState.label(kind: HaCardKind) = when (this) {
    HaActionState.READY -> if (kind == HaCardKind.SCRIPT) R.string.ha_script_ready else R.string.ha_action_ready
    HaActionState.RUNNING -> R.string.home_running
    HaActionState.OFFLINE -> R.string.ha_offline
    HaActionState.UNAVAILABLE -> R.string.home_unavailable
    HaActionState.MISSING -> R.string.ha_missing
    HaActionState.NEEDS_INPUT -> R.string.ha_needs_input
    HaActionState.INPUT_UNKNOWN -> R.string.ha_input_unknown
    HaActionState.SENDING -> R.string.ha_sending
    HaActionState.ACCEPTED -> R.string.ha_accepted
    HaActionState.FAILED -> R.string.ha_action_failed
    HaActionState.TIMED_OUT -> R.string.ha_timed_out
}

private class HaEntityCardView(
    context: Context,
    appearance: AppearanceController,
    private val source: DashboardDataSource,
    private val kind: HaCardKind,
) : DashboardCardView(context, appearance) {
    private val data get() = source.haCards
    private var config: HaCardConfiguration? = null
    private val title = label(19f)
    private val subtitle = label(15f, true)
    private val trend = if (kind == HaCardKind.HISTORY) SensorHistoryPanel(context, compact = true) else null
    private var confirmation: AlertDialog? = null
    private var detail: SensorDetailDialog? = null
    private var stopObserving: (() -> Unit)? = null
    private var rendered: Pair<HaCardEntity?, HaActionState>? = null

    init {
        title.maxLines = 1
        subtitle.maxLines = 2
        addView(title)
        addView(subtitle)
        trend?.let { addView(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)) }
    }

    override fun onBound(previous: PlacedCard?) {
        val compact = card.size.columnSpan == 1
        val inset = if (compact) 12.dp else 20.dp
        setPadding(inset, 12.dp, inset, 12.dp)
        title.textSize = if (compact) 17f else 19f
        if (previous?.configurationJson != card.configurationJson) {
            config = HaCardConfiguration.decode(kind, card.configurationJson)
            confirmation?.dismiss()
            detail?.dismiss()
        }
        if (!interactions.enabled) {
            confirmation?.dismiss()
            detail?.dismiss()
        }
        rendered = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        stopObserving = data?.observe { refresh() }
        refresh()
    }

    override fun onDetachedFromWindow() {
        stopObserving?.invoke()
        stopObserving = null
        trend?.bind(null, null)
        confirmation?.dismiss()
        detail?.dismiss()
        rendered = null
        super.onDetachedFromWindow()
    }

    private fun current(): Pair<HaCardEntity?, HaActionState> {
        val binding = config ?: return null to HaActionState.MISSING
        val source = data ?: return null to HaActionState.OFFLINE
        if (binding.scope != source.scope) return null to HaActionState.MISSING
        val entity = source.entity(binding.entityId)
        return entity to (entity?.action ?: if (source.connected) HaActionState.MISSING else HaActionState.OFFLINE)
    }

    override fun render() {
        val (entity, state) = current()
        val bound = config
        if (state == HaActionState.MISSING) detail?.dismiss()
        if (!state.canRun) confirmation?.dismiss()
        if (kind == HaCardKind.HISTORY) {
            trend?.bind(data.takeIf { isAttachedToWindow && !interactions.isResizePreview },
                bound?.takeIf { entity != null && it.scope == data?.scope }?.entityId, bound?.range ?: HistoryRange.DAY)
            trend?.show(entity != null)
        }
        isClickable = interactions.enabled && if (kind == HaCardKind.HISTORY) entity != null else state.canRun
        if (rendered == (entity to state)) return
        rendered = entity to state
        val name = bound?.name?.ifBlank { null } ?: entity?.name ?: bound?.entityId ?: context.getString(kind.title())
        val icon = bound?.icon?.glyph.orEmpty().ifEmpty { if (kind == HaCardKind.SCENE) "◆" else "▶" }
        title.text = if (kind == HaCardKind.HISTORY) name else "$icon  $name"
        subtitle.text = if (kind == HaCardKind.HISTORY && entity?.value != null) {
            val value = "${historyNumber(entity.value)} ${entity.unit}".trimEnd()
            if (state == HaActionState.OFFLINE) "$value · ${context.getString(R.string.ha_offline)}" else value
        } else if (kind == HaCardKind.HISTORY && state == HaActionState.READY) context.getString(R.string.value_unknown)
        else context.getString(state.label(kind)).let {
            if (entity?.running == true && state != HaActionState.RUNNING)
                "$it · ${context.getString(R.string.home_running)}" else it
        }
        describe(title.text, subtitle.text)
    }

    override fun primaryAction() {
        val binding = config ?: return
        val data = data ?: return
        if (!interactions.enabled || binding.scope != data.scope) return
        val (entity, state) = current()
        if (entity == null) return
        if (kind == HaCardKind.HISTORY) {
            if (detail == null) {
                detail = SensorDetailDialog(context, appearance, source, binding.entityId,
                    historyBinding = binding, onDismissed = { detail = null }).also { it.show() }
            }
        } else if (state.canRun && confirmation == null) {
            if (kind == HaCardKind.SCRIPT && binding.confirm) {
                confirmation = AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.ha_confirm_script, binding.name.ifBlank { entity.name }))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        if (interactions.enabled && isAttachedToWindow && config == binding && data.scope == binding.scope)
                            data.execute(binding.entityId)
                    }.create().also { dialog ->
                        dialog.setOnDismissListener { confirmation = null }
                        dialog.show()
                        dialog.window?.hidePanelSystemBars()
                    }
            } else data.execute(binding.entityId)
        }
    }

    override fun applyAppearance(state: AppearanceState) {
        super.applyAppearance(state)
        trend?.applyAppearance(state)
    }
}
