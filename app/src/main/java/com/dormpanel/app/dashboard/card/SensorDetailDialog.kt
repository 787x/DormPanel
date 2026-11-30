package com.dormpanel.app.dashboard.card

import android.app.Dialog
import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import com.dormpanel.app.data.*
import com.dormpanel.app.ui.hidePanelSystemBars

/** Read-only live detail; its owner dismisses it on detach or entry into edit mode. */
class SensorDetailDialog(context: Context, private val appearance: AppearanceController,
    private val source: DashboardDataSource, private val sensorId: String, onDismissed: () -> Unit,
) : Dialog(context) {
    private var historyBinding: HaCardConfiguration? = null
    private var range = HistoryRange.DAY
    internal constructor(context: Context, appearance: AppearanceController, source: DashboardDataSource,
        sensorId: String, historyBinding: HaCardConfiguration, onDismissed: () -> Unit,
    ) : this(context, appearance, source, sensorId, onDismissed) {
        this.historyBinding = historyBinding
        range = historyBinding.range
    }
    private val density = context.resources.displayMetrics.density
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
    }
    private val title = TextView(context).apply { textSize = 28f }
    private val status = TextView(context).apply { textSize = 22f }
    private val values = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val historyRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val noHistory = TextView(context).apply { setText(R.string.ha_history_no_binding) }
    private val panels = linkedMapOf<String, SensorHistoryPanel>()
    private var stopHistory: (() -> Unit)? = null
    private var lastEntity: HaCardEntity? = null
    private val ranges = HistoryRange.entries.associateWith { option ->
        Button(context).apply {
            text = option.label
            setOnClickListener {
                range = option
                bindHistory()
            }
        }
    }
    private val listener: (DashboardData) -> Unit = { if (historyBinding == null) bind() }
    private val theme: (AppearanceState) -> Unit = {
        val palette = PanelPalette.forMode(it.themeMode)
        content.setBackgroundColor(palette.background)
        applyAppearanceTree(content, it)
        ranges.getValue(range).setTextColor(palette.accent)
    }
    init {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        content.addView(title); content.addView(status); content.addView(values)
        ranges.values.forEach(controls::addView)
        controls.addView(Button(context).apply {
            setText(R.string.ha_history_refresh)
            setOnClickListener { panels.values.forEach(SensorHistoryPanel::refreshHistory) }
        })
        content.addView(controls)
        content.addView(noHistory)
        content.addView(historyRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (205 * density).toInt()))
        content.addView(Button(context).apply { setText(R.string.dashboard_done); setOnClickListener { dismiss() } })
        setContentView(content)
        setOnDismissListener {
            source.removeListener(listener)
            appearance.removeListener(theme)
            stopHistory?.invoke()
            stopHistory = null
            panels.values.forEach { it.bind(null, null) }
            onDismissed()
        }
    }
    override fun show() {
        super.show()
        window?.hidePanelSystemBars()
        val metrics = context.resources.displayMetrics
        window?.setLayout(minOf((960 * metrics.density).toInt(), metrics.widthPixels - (48 * metrics.density).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
        matchActivityBrightness()
        source.addListener(listener); appearance.addListener(theme)
        stopHistory = source.haCards?.observe(::bindHistory)
        bindHistory()
    }
    private fun bind() {
        val sensor = source.state.sensors[sensorId]
        val historical = historyBinding?.takeIf { it.scope == source.haCards?.scope }?.let { source.haCards?.entity(it.entityId) }
        title.text = historical?.name ?: sensor?.name ?: context.getString(R.string.card_sensor)
        val availability = sensor?.availability ?: Availability.UNAVAILABLE
        status.text = if (historyBinding != null) context.getString(when (historical?.action) {
            HaActionState.OFFLINE -> R.string.ha_offline
            HaActionState.READY -> R.string.state_available
            null -> R.string.ha_missing
            else -> R.string.state_unavailable
        }) else availability.label(context)
        values.removeAllViews()
        fun measurement(value: String, label: Int) {
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            column.addView(TextView(context).apply {
                text = value; textSize = 64f; maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(24, 64, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (92 * density).toInt()))
            if (label != 0) column.addView(TextView(context).apply { setText(label); textSize = 19f })
            values.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        if (availability != Availability.UNAVAILABLE) {
            sensor?.temperature?.let { measurement(context.getString(R.string.degrees_decimal, it, sensor.temperatureUnit), R.string.temperature) }
            sensor?.humidity?.let { measurement(context.getString(R.string.value_with_unit, it, sensor.humidityUnit), R.string.humidity) }
        }
        if (historical != null) measurement(historical.value?.let { "${historyNumber(it)} ${historical.unit}".trimEnd() }
            ?: context.getString(R.string.value_unknown), 0)
        theme(appearance.state)
    }

    private fun bindHistory() {
        val data = source.haCards
        val binding = historyBinding
        if (binding != null) {
            val entity = binding.takeIf { it.scope == data?.scope }?.let { data?.entity(it.entityId) }
            if (entity != lastEntity || title.text.isNullOrEmpty()) {
                lastEntity = entity
                bind()
            }
        }
        val ids = if (binding != null) listOfNotNull(binding.entityId.takeIf {
            binding.scope == data?.scope && data.entity(it) != null
        }) else data?.measurements(sensorId).orEmpty()
        ranges.forEach { (option, button) ->
            button.isSelected = option == range
            if (option == range) button.setTextColor(PanelPalette.forMode(appearance.state.themeMode).accent)
            else button.setTextColor(PanelPalette.forMode(appearance.state.themeMode).text)
        }
        controls.visibility = if (ids.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        historyRow.visibility = controls.visibility
        noHistory.visibility = if (data != null && ids.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        (panels.keys - ids.toSet()).forEach {
            val panel = panels.remove(it) ?: return@forEach
            panel.bind(null, null)
            historyRow.removeView(panel)
        }
        ids.forEach { id ->
            val panel = panels.getOrPut(id) {
                SensorHistoryPanel(context, compact = false).also {
                    it.setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
                    historyRow.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                    it.applyAppearance(appearance.state)
                }
            }
            panel.bind(data, id, range)
        }
    }
}
