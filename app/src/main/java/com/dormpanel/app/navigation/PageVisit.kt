package com.dormpanel.app.navigation

import android.os.Bundle

/** The return context of an individual visit, including a page suspended by another entry point. */
internal data class PageVisit(
    val page: PanelPage,
    val horizontalPosition: HorizontalPagePosition? = null,
    val returnTo: PageVisit? = null,
) {
    val horizontalReturn get() = horizontalPosition?.enterGesture?.opposite()

    fun includes(page: PanelPage): Boolean = this.page == page || returnTo?.includes(page) == true

    fun save(): Bundle = Bundle().apply {
        putString("page", page.name)
        putString("position", horizontalPosition?.name)
        putBundle("return_to", returnTo?.save())
    }

    companion object {
        fun restore(state: Bundle?): PageVisit? {
            val page = PanelPage.entries.find { it.name == state?.getString("page") } ?: return null
            val position = HorizontalPagePosition.entries.find { it.name == state?.getString("position") }
                ?.takeIf { page in HorizontalPageLayout.choices }
            return PageVisit(page, position, restore(state?.getBundle("return_to")))
        }
    }
}
