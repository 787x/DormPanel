package com.dormpanel.app.ui

import android.view.MotionEvent
import com.dormpanel.app.navigation.SwipeDirection

/** Boundary between page content gestures and MainActivity's global swipe observer. */
interface PageInteraction {
    fun shouldObservePageSwipe(event: MotionEvent): Boolean = true
    fun setHorizontalReturn(direction: SwipeDirection?) = Unit
    fun handleBack(): Boolean = false
}
