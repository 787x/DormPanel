package com.dormpanel.app.dashboard.card

import com.dormpanel.app.R
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.data.HistoryRange
import org.json.JSONObject

internal enum class HaCardIcon(val glyph: String) { DEFAULT(""), STAR("★"), MOON("☾"), SUN("☀"), PLAY("▶") }

internal data class HaCardConfiguration(
    val scope: String,
    val entityId: String,
    val name: String = "",
    val icon: HaCardIcon = HaCardIcon.DEFAULT,
    val confirm: Boolean = true,
    val range: HistoryRange = HistoryRange.DAY,
) {
    fun encode(kind: HaCardKind): String = JSONObject().put("source", scope).put("entity", entityId).apply {
        if (kind == HaCardKind.HISTORY) put("range", range.name)
        else {
            put("name", name)
            put("icon", icon.name)
            if (kind == HaCardKind.SCRIPT) put("confirm", confirm)
        }
    }.toString()

    companion object {
        private val source = Regex("demo|[0-9a-f]{64}")
        fun decode(kind: HaCardKind, json: String): HaCardConfiguration? = runCatching {
            val value = JSONObject(json)
            val allowed = setOf("source", "entity") + when (kind) {
                HaCardKind.HISTORY -> setOf("range")
                HaCardKind.SCENE -> setOf("name", "icon")
                HaCardKind.SCRIPT -> setOf("name", "icon", "confirm")
            }
            require(value.keys().asSequence().all { it in allowed })
            fun text(key: String, default: String) = if (value.has(key)) value.get(key) as String else default
            val scope = text("source", "")
            val id = text("entity", "")
            val name = text("name", "")
            require(source.matches(scope) && id.matches(Regex("${kind.domain}\\.[a-z0-9_]{1,200}")))
            require(name.length <= 80 && name.none(Char::isISOControl))
            HaCardConfiguration(scope, id, name, HaCardIcon.valueOf(text("icon", "DEFAULT")),
                if (value.has("confirm")) value.get("confirm") as Boolean else true,
                HistoryRange.valueOf(text("range", "DAY")))
        }.getOrNull()
    }
}

internal fun HaCardKind.title() = when (this) {
    HaCardKind.SCENE -> R.string.ha_scene_card
    HaCardKind.SCRIPT -> R.string.ha_script_card
    HaCardKind.HISTORY -> R.string.ha_history_card
}

internal fun HaCardKind.description() = when (this) {
    HaCardKind.SCENE -> R.string.ha_scene_description
    HaCardKind.SCRIPT -> R.string.ha_script_description
    HaCardKind.HISTORY -> R.string.ha_history_description
}
