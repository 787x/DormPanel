package com.dormpanel.app.dashboard.ui

import android.app.AlertDialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.dormpanel.app.R
import com.dormpanel.app.dashboard.card.*
import com.dormpanel.app.dashboard.catalog.CardAddCandidate
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.ui.hidePanelSystemBars

internal class HomeCardFilters(private val context: Context, private val changed: () -> Unit) {
    private var roomId: String? = null
    private var type: String? = null
    private var choices: AlertDialog? = null
    private val all = context.getString(R.string.home_all)
    private val unassigned = context.getString(R.string.home_unassigned)
    private val room = button()
    private val kind = button()
    private val count = TextView(context).apply { gravity = Gravity.CENTER }
    val search = EditText(context).apply {
        setSingleLine()
        setHint(R.string.picker_search)
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        doAfterTextChanged { changed() }
    }
    val bar = LinearLayout(context).apply {
        addView(room, weight(3f))
        addView(kind, weight(3f))
        addView(count, weight(1.6f))
        addView(button().apply {
            setText(R.string.picker_reset)
            setOnClickListener {
                roomId = null
                type = null
                search.text.clear()
            }
        }, weight(1.4f))
    }

    private fun button() = Button(context).apply {
        isAllCaps = false
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        textSize = 18f
    }

    private fun weight(value: Float) = LinearLayout.LayoutParams(0, -1, value)

    fun dismiss() {
        choices?.dismiss()
        choices = null
    }

    private fun choose(title: Int, options: Map<String, String>, selected: String?, set: (String?) -> Unit) {
        val keys = listOf(null) + options.keys
        val labels = (listOf(all) + options.values).toTypedArray()
        choices = AlertDialog.Builder(context).setTitle(title)
            .setSingleChoiceItems(labels, keys.indexOf(selected)) { dialog, index ->
                if (dialog !== choices) return@setSingleChoiceItems
                dismiss()
                set(keys[index])
                changed()
            }.setNegativeButton(android.R.string.cancel, null).show().also {
                it.window?.hidePanelSystemBars()
            }
    }

    fun typeName(card: CardAddCandidate): String {
        val label = when (card.providerType) {
            "light" -> R.string.card_light
            "sensor" -> R.string.card_sensor
            SWITCH_CARD -> R.string.card_switch
            SWITCH_GROUP_CARD -> R.string.card_switch_group
            "climate" -> R.string.card_climate
            "fan" -> R.string.card_fan
            else -> HaCardKind.entries.find { it.type == card.providerType }?.title() ?: return card.providerType
        }
        return context.getString(label)
    }

    fun roomName(card: CardAddCandidate) = card.rooms.joinToString { it.name }.ifEmpty { unassigned }

    private var rooms: Map<String, String> = emptyMap()
    private var types: Map<String, String> = emptyMap()
    private val whitespace = Regex("""\s+""")

    fun updateCatalog(cards: List<CardAddCandidate>) {
        val options = cards.flatMap { it.rooms }.distinctBy { it.id }.sortedBy { it.name }
            .associateTo(linkedMapOf()) { it.id to it.name }
        if (cards.any { it.rooms.isEmpty() }) options[""] = unassigned
        val newTypes = cards.distinctBy { it.providerType }.associate { it.providerType to typeName(it) }
        if (rooms != options || types != newTypes) dismiss()
        rooms = options
        types = newTypes
        roomId = roomId?.takeIf { it in rooms }
        type = type?.takeIf { it in types }
    }

    fun filter(cards: List<CardAddCandidate>): List<CardAddCandidate> {
        room.text = context.getString(R.string.name_with_status, context.getString(R.string.picker_room), rooms[roomId] ?: all)
        kind.text = context.getString(R.string.name_with_status, context.getString(R.string.picker_type), types[type] ?: all)
        room.setOnClickListener { choose(R.string.picker_room, rooms, roomId) { roomId = it } }
        kind.setOnClickListener { choose(R.string.picker_type, types, type) { type = it } }
        val words = search.text.trim().split(whitespace).filter { it.isNotEmpty() }
        val result = cards.filter { card ->
            (type == null || type == card.providerType) &&
                (roomId == null || roomId == "" && card.rooms.isEmpty() || card.rooms.any { it.id == roomId }) &&
                words.all { word ->
                    card.displayName.contains(word, true) || card.deviceName.contains(word, true) ||
                        card.entityIds.any { it.contains(word, true) } || roomName(card).contains(word, true) ||
                        types.getValue(card.providerType).contains(word, true)
                }
        }
        count.text = context.getString(R.string.picker_count, result.size)
        return result
    }
}
