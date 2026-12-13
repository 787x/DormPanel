package com.dormpanel.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.R
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.navigation.HorizontalPageLayout
import com.dormpanel.app.navigation.HorizontalPagePosition
import com.dormpanel.app.navigation.PanelPage
import kotlin.math.roundToInt

internal fun PanelPage.pageName() = when (this) {
    PanelPage.HOME -> R.string.page_home
    PanelPage.APPS -> R.string.apps_title
    PanelPage.CONTROL_CENTER -> R.string.control_center_title
    PanelPage.HOME_CONTROL -> R.string.home_control_title
    PanelPage.CALENDAR -> R.string.calendar_title
    PanelPage.WEATHER -> R.string.page_weather
    PanelPage.F1_CENTER -> R.string.page_f1_center
    PanelPage.AI_CENTER -> R.string.page_ai
}

private fun PanelPage?.layoutName() = when (this) {
    null -> R.string.page_layout_disabled
    PanelPage.CALENDAR -> R.string.page_layout_calendar
    else -> pageName()
}

internal class PageLayoutDialog(
    private val context: Context,
    private val palette: PanelPalette,
    layout: HorizontalPageLayout,
    private val save: (HorizontalPageLayout) -> Boolean,
) {
    private var draft = layout
    private val theme = if (palette.background == android.graphics.Color.BLACK)
        com.google.android.material.R.style.Theme_Material3_Dark_Dialog_Alert
    else com.google.android.material.R.style.Theme_Material3_Light_Dialog_Alert

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private fun surface(color: Int, stroke: Int? = null, radius: Int = 14) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun label(value: Int, size: Float, color: Int = palette.text) = TextView(context).apply {
        setText(value)
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private fun fixed(page: PanelPage) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = surface(palette.surface)
        addView(label(page.pageName(), 18f))
        addView(label(R.string.page_layout_fixed, 14f, palette.secondary))
    }

    private fun preview() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(12))
        background = surface(palette.background, palette.secondary)
        addView(label(R.string.page_home, 16f).apply { setTypeface(typeface, Typeface.BOLD) })
        addView(LinearLayout(context).apply {
            repeat(3) { index ->
                addView(TextView(context).apply { background = surface(palette.surface, radius = 6) },
                    LinearLayout.LayoutParams(0, -1, if (index == 0) 1.6f else 1f).apply {
                        if (index > 0) leftMargin = dp(6)
                    })
            }
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
    }

    fun show(): AlertDialog {
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutDirection = android.view.View.LAYOUT_DIRECTION_LTR
            setPadding(dp(24), dp(10), dp(24), dp(6))
        }
        val error = label(R.string.page_layout_save_error, 16f).apply {
            id = R.id.page_layout_error
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = android.view.View.GONE
        }
        val left = slot(R.id.page_layout_left)
        val right = slot(R.id.page_layout_right)
        fun render() {
            left.text = "${context.getString(R.string.page_layout_left)}\n${context.getString(draft.leftPage.layoutName())}"
            right.text = "${context.getString(R.string.page_layout_right)}\n${context.getString(draft.rightPage.layoutName())}"
            error.visibility = android.view.View.GONE
        }
        body.addView(fixed(PanelPage.CONTROL_CENTER), LinearLayout.LayoutParams(dp(176), dp(60)))
        body.addView(LinearLayout(context).apply {
            addView(left, LinearLayout.LayoutParams(0, -1, 1f))
            addView(preview(), LinearLayout.LayoutParams(dp(176), -1).apply { leftMargin = dp(12); rightMargin = dp(12) })
            addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        }, LinearLayout.LayoutParams(-1, dp(100)).apply { topMargin = dp(10); bottomMargin = dp(10) })
        body.addView(fixed(PanelPage.APPS), LinearLayout.LayoutParams(dp(176), dp(60)))
        body.addView(Button(context, null, 0, android.R.style.Widget_Material_Button_Borderless).apply {
            id = R.id.page_layout_swap
            setText(R.string.page_layout_swap)
            isAllCaps = false
            minHeight = dp(48)
            setTextColor(palette.accent)
            setOnClickListener { draft = draft.swapped(); render() }
        })
        body.addView(error)
        render()
        val dialog = AlertDialog.Builder(context, theme)
            .setTitle(R.string.page_layout)
            .setView(ScrollView(context).apply { addView(body) })
            .setNeutralButton(R.string.page_layout_reset, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.page_layout_save, null)
            .create()
        left.setOnClickListener { choose(dialog, HorizontalPagePosition.LEFT, ::render) }
        right.setOnClickListener { choose(dialog, HorizontalPagePosition.RIGHT, ::render) }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(surface(palette.background, palette.surface, radius = 22))
            val width = minOf(dp(680), context.resources.displayMetrics.widthPixels - dp(48))
            dialog.window?.setLayout(width, LinearLayout.LayoutParams.WRAP_CONTENT)
            for (action in listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
                dialog.getButton(action).apply {
                    isAllCaps = false
                    textSize = 16f
                    minHeight = dp(48)
                    minWidth = dp(76)
                    setTextColor(if (action == AlertDialog.BUTTON_NEGATIVE) palette.secondary else palette.accent)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                id = R.id.page_layout_reset
                setOnClickListener { draft = HorizontalPageLayout(); render() }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (save(draft)) dialog.dismiss() else error.visibility = android.view.View.VISIBLE
            }
        }
        dialog.showImmersive()
        return dialog
    }

    private fun slot(viewId: Int) = Button(context).apply {
        id = viewId
        isAllCaps = false
        textSize = 18f
        setTextColor(palette.accent)
        val outline = surface(palette.surface, palette.accent)
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(palette.accent and 0x33ffffff), outline, null)
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }

    private fun choose(parent: AlertDialog, position: HorizontalPagePosition, changed: () -> Unit) {
        val choices = HorizontalPageLayout.choices + listOf(null)
        val chooser = AlertDialog.Builder(context, theme)
            .setTitle(if (position == HorizontalPagePosition.LEFT) R.string.page_layout_left else R.string.page_layout_right)
            .setSingleChoiceItems(choices.map { context.getString(it.layoutName()) }.toTypedArray(), choices.indexOf(draft[position])) { dialog, index ->
                draft = draft.select(position, choices[index])
                changed()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        chooser.setOnDismissListener {
            if (parent.isShowing) parent.window?.hidePanelSystemBars()
        }
        chooser.showImmersive()
    }

    private fun AlertDialog.showImmersive() {
        val dialogWindow = window
        // Set up the floating window before it takes focus from its immersive parent.
        dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        try {
            dialogWindow?.hidePanelSystemBars()
            show()
            dialogWindow?.hidePanelSystemBars()
        } finally {
            dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        matchActivityBrightness()
    }
}
