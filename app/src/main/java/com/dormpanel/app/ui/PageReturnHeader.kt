package com.dormpanel.app.ui

import android.content.Context
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.dormpanel.app.R
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.navigation.SwipeDirection

/** Passive title area. Route ownership is decided at DOWN and latched by the Activity. */
internal class PageReturnHeader(context: Context, title: TextView) : LinearLayout(context) {
    private val hitRect = Rect()
    private val hint = TextView(context).apply { textSize = 14f }

    init {
        id = R.id.page_return_header
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (56 * resources.displayMetrics.density).toInt()
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        setDirection(null)
    }

    fun setDirection(direction: SwipeDirection?) {
        hint.visibility = if (direction == null) GONE else VISIBLE
        when (direction) {
            SwipeDirection.LEFT -> hint.setText(R.string.page_return_swipe_left)
            SwipeDirection.RIGHT -> hint.setText(R.string.page_return_swipe_right)
            SwipeDirection.DOWN -> hint.setText(R.string.page_return_swipe_down)
            else -> Unit
        }
    }

    fun style(palette: PanelPalette) = hint.setTextColor(palette.secondary)

    fun accepts(event: MotionEvent) = hint.visibility == VISIBLE &&
        (event.actionMasked != MotionEvent.ACTION_DOWN ||
            getGlobalVisibleRect(hitRect) && hitRect.contains(event.rawX.toInt(), event.rawY.toInt()))
}
