package com.dormpanel.app.dashboard.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.dormpanel.app.R
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.dashboard.card.HaCardIcon
import com.dormpanel.app.data.HaCardData
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.data.HistoryRange
import com.dormpanel.app.ui.hidePanelSystemBars

internal fun showHaCardConfiguration(
    context: Context, appearance: AppearanceState, kind: HaCardKind, source: HaCardData,
    binding: HaCardConfiguration, onSave: (String) -> Boolean,
): AlertDialog {
    val scope = source.scope
    val candidates = source.discover(kind)
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding / 2, padding, 0)
    }
    fun choice(label: Int, names: List<String>, index: Int): Spinner {
        content.addView(TextView(context).apply { setText(label) })
        return Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, names)
            setSelection(index.coerceAtLeast(0))
            content.addView(this)
        }
    }
    val selected = candidates.indexOfFirst { binding.scope == scope && it.id == binding.entityId }
    val entity = choice(R.string.ha_entity_label, listOf(context.getString(R.string.ha_missing)) +
        candidates.map { "${it.name} · ${it.id}" }, selected + 1)
    val name = EditText(context).apply {
        setHint(R.string.ha_custom_name)
        setSingleLine()
        filters = arrayOf(InputFilter.LengthFilter(80))
        setText(binding.name)
    }
    val confirm = CheckBox(context).apply { setText(R.string.ha_confirm_first); isChecked = binding.confirm }
    val option = if (kind == HaCardKind.HISTORY) {
        choice(R.string.ha_range_label, HistoryRange.entries.map { it.label }, binding.range.ordinal)
    } else {
        content.addView(name)
        choice(R.string.ha_icon_label, HaCardIcon.entries.map { it.glyph.ifEmpty { context.getString(R.string.ha_default_icon) } },
            binding.icon.ordinal).also { if (kind == HaCardKind.SCRIPT) content.addView(confirm) }
    }
    val info = TextView(context).apply {
        if (candidates.isEmpty()) setText(R.string.ha_no_candidates)
    }
    content.addView(info)
    content.setBackgroundColor(PanelPalette.forMode(appearance.themeMode).background)
    applyAppearanceTree(content, appearance)
    val dialog = AlertDialog.Builder(context)
        .setTitle(R.string.ha_card_configure).setView(content)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(android.R.string.ok, null).create()
    dialog.show()
    dialog.window?.hidePanelSystemBars()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = candidates.isNotEmpty()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val id = candidates.getOrNull(entity.selectedItemPosition - 1)?.id
        if (id == null || !source.connected || source.scope != scope || source.entity(id) == null) {
            info.setText(R.string.ha_missing)
            return@setOnClickListener
        }
        val next = if (kind == HaCardKind.HISTORY) HaCardConfiguration(scope, id, range = HistoryRange.entries[option.selectedItemPosition])
        else HaCardConfiguration(scope, id, name.text.toString().trim(), HaCardIcon.entries[option.selectedItemPosition], confirm.isChecked)
        if (onSave(next.encode(kind))) dialog.dismiss()
        else info.setText(R.string.dashboard_operation_rejected)
    }
    return dialog
}
