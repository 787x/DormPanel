package com.dormpanel.app.dashboard.ui

import android.app.Dialog
import com.dormpanel.app.ui.hidePanelSystemBars
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.dormpanel.app.R
import com.dormpanel.app.appearance.*
import com.dormpanel.app.dashboard.catalog.*
import androidx.core.graphics.drawable.toDrawable

/** Landscape instance picker. It consumes catalog metadata, never device protocols or provider defaults. */
class CardPickerDialog(context: Context, private val catalog: CardCatalog,
    private val appearance: AppearanceController, private val onAdd: (CardAddCandidate) -> Boolean,
) : Dialog(context) {
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(24.dp, 20.dp, 24.dp, 20.dp) }
    private val navigation = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val candidates = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply { isFillViewport = true; addView(candidates) }
    private var page = 0
    private val homeFilters = HomeCardFilters(context) { page = 0; render() }
    private val pager = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val tiles = mutableListOf<View>()
    private val categoryButtons = mutableMapOf<CardCategory, Button>()
    private var selected = CardCategory.INFORMATION
    private var current = emptyList<CardAddCandidate>()
    private val catalogListener: (List<CardAddCandidate>) -> Unit = { next ->
        current = next
        homeFilters.updateCatalog(next.filter { it.category == CardCategory.HOME })
        if (next.none { it.category == selected }) selected = next.firstOrNull()?.category ?: CardCategory.INFORMATION
        render()
    }
    private val appearanceListener: (AppearanceState) -> Unit = { style(it) }
    init {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(context).apply { setText(R.string.dashboard_add_card); textSize = 32f }, LinearLayout.LayoutParams(0, 64.dp, 1f))
        header.addView(homeFilters.search, LinearLayout.LayoutParams(520.dp, 56.dp))
        header.addView(Button(context).apply { setText(android.R.string.cancel); setOnClickListener { dismiss() } }, LinearLayout.LayoutParams(120.dp, 56.dp))
        root.addView(header)
        val body = LinearLayout(context)
        body.addView(navigation, LinearLayout.LayoutParams(220.dp, ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = 24.dp })
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(homeFilters.bar, LinearLayout.LayoutParams(-1, 60.dp))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(pager, LinearLayout.LayoutParams(-1, 52.dp))
        }
        body.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        setOnDismissListener { homeFilters.dismiss(); catalog.removeListener(catalogListener); appearance.removeListener(appearanceListener) }
    }
    override fun show() {
        super.show()
        window?.hidePanelSystemBars()
        window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        val metrics = context.resources.displayMetrics
        window?.setLayout(minOf(1120.dp, metrics.widthPixels - 64.dp), minOf(600.dp, metrics.heightPixels - 64.dp))
        matchActivityBrightness()
        catalog.addListener(catalogListener)
        appearance.addListener(appearanceListener)
    }
    private fun render() {
        navigation.removeAllViews(); categoryButtons.clear(); candidates.removeAllViews(); tiles.clear()
        current.map { it.category }.distinct().forEach { category ->
            val button = Button(context).apply {
                text = context.getString(when (category) {
                    CardCategory.INFORMATION -> R.string.category_information
                    CardCategory.HOME -> R.string.category_home
                    CardCategory.PRODUCTIVITY -> R.string.category_productivity
                    CardCategory.SYSTEM -> R.string.category_system
                    CardCategory.APPS -> R.string.category_apps
                })
                textSize = 22f; isAllCaps = false; isSelected = category == selected
                setOnClickListener { selected = category; page = 0; render() }
            }
            categoryButtons[category] = button
            navigation.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64.dp).apply { bottomMargin = 12.dp })
        }
        val home = selected == CardCategory.HOME
        homeFilters.search.visibility = if (home) View.VISIBLE else View.GONE
        homeFilters.bar.visibility = homeFilters.search.visibility
        val entries = current.filter { it.category == selected }
        val matches = if (home) homeFilters.filter(entries) else entries
        val pageSize = 32
        val last = if (home) matches.lastIndex.coerceAtLeast(0) / pageSize else 0
        page = page.coerceIn(0, last)
        pager.removeAllViews()
        pager.visibility = if (last > 0) View.VISIBLE else View.GONE
        if (last > 0) {
            fun move(label: Int, offset: Int) = Button(context).apply {
                setText(label)
                isEnabled = page + offset in 0..last
                setOnClickListener { page += offset; render() }
            }
            pager.addView(move(R.string.picker_previous, -1))
            pager.addView(TextView(context).apply {
                setPadding(16.dp, 0, 16.dp, 0)
                text = context.getString(R.string.picker_page, page + 1, last + 1)
            })
            pager.addView(move(R.string.picker_next, 1))
        }
        scroll.scrollTo(0, 0)
        val visible = if (home) matches.subList(page * pageSize, minOf(matches.size, (page + 1) * pageSize)) else matches
        visible.chunked(2).forEach { pair ->
            val row = LinearLayout(context)
            pair.forEach { candidate ->
                val tile = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(16.dp, 8.dp, 16.dp, 8.dp)
                    isClickable = true; isFocusable = true
                    contentDescription = context.getString(R.string.picker_add_description, candidate.displayName)
                    addView(TextView(context).apply {
                        text = candidate.displayName
                        textSize = 24f
                        if (home) { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                    })
                    addView(TextView(context).apply {
                        text = if (home) context.getString(R.string.name_with_status,
                            homeFilters.roomName(candidate), homeFilters.typeName(candidate))
                            else candidate.descriptionResource?.let(context::getString) ?: candidate.description
                        textSize = 20f
                        if (home) { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                    })
                    if (home && candidate.descriptionResource != null) addView(TextView(context).apply {
                        setText(candidate.descriptionResource)
                        textSize = 16f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    if (home && candidate.entityIds.isNotEmpty()) addView(TextView(context).apply {
                        text = candidate.entityIds.joinToString()
                        textSize = 15f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    })
                    setOnClickListener { if (onAdd(candidate)) dismiss() }
                }
                tiles += tile
                row.addView(tile, LinearLayout.LayoutParams(0, 120.dp, 1f).apply { marginEnd = 12.dp })
            }
            if (pair.size == 1) row.addView(View(context), LinearLayout.LayoutParams(0, 120.dp, 1f))
            candidates.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 12.dp })
        }
        if (home && matches.isEmpty()) candidates.addView(TextView(context).apply {
            setText(R.string.picker_no_results)
            gravity = Gravity.CENTER
            textSize = 20f
        })
        if (current.isEmpty()) candidates.addView(TextView(context).apply { setText(R.string.picker_empty); textSize = 24f })
        style(appearance.state)
    }
    private fun style(state: AppearanceState) {
        val palette = PanelPalette.forMode(state.themeMode)
        root.setBackgroundColor(palette.background)
        applyAppearanceTree(root, state)
        homeFilters.search.setHintTextColor(palette.secondary)
        tiles.forEach { tile ->
            tile.background = GradientDrawable().apply { cornerRadius = 16.dp.toFloat(); setColor(palette.surface) }
            tile as ViewGroup
            (tile.getChildAt(1) as TextView).setTextColor(if (selected == CardCategory.HOME) palette.accent else palette.secondary)
            for (i in 2 until tile.childCount) (tile.getChildAt(i) as TextView).setTextColor(palette.secondary)
        }
        categoryButtons.forEach { (category, button) ->
            button.setTextColor(if (category == selected) palette.accent else palette.secondary)
            button.isSelected = category == selected
        }
    }
    private val Int.dp get() = (this * context.resources.displayMetrics.density).toInt()
}
