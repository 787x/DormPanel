package com.dormpanel.app.navigation

enum class HorizontalPagePosition(val enterGesture: SwipeDirection) {
    LEFT(SwipeDirection.RIGHT),
    RIGHT(SwipeDirection.LEFT),
}

data class HorizontalPageLayout(
    val leftPage: PanelPage? = PanelPage.HOME_CONTROL,
    val rightPage: PanelPage? = PanelPage.CALENDAR,
) {
    init {
        require(leftPage == null || leftPage in choices)
        require(rightPage == null || rightPage in choices)
        require(leftPage == null || leftPage != rightPage)
    }

    operator fun get(position: HorizontalPagePosition) = when (position) {
        HorizontalPagePosition.LEFT -> leftPage
        HorizontalPagePosition.RIGHT -> rightPage
    }

    // Selecting the opposite slot's page moves the displaced page into that slot.
    fun select(position: HorizontalPagePosition, page: PanelPage?): HorizontalPageLayout = when (position) {
        HorizontalPagePosition.LEFT -> if (page != null && page == rightPage) swapped() else copy(leftPage = page)
        HorizontalPagePosition.RIGHT -> if (page != null && page == leftPage) swapped() else copy(rightPage = page)
    }

    fun swapped() = HorizontalPageLayout(rightPage, leftPage)

    internal fun encode() = "${ids[leftPage]},${ids[rightPage]}"

    companion object {
        private val ids = linkedMapOf(
            PanelPage.HOME_CONTROL to "home_control",
            PanelPage.CALENDAR to "calendar",
            PanelPage.WEATHER to "weather",
            PanelPage.AI_CENTER to "ai_center",
            PanelPage.F1_CENTER to "f1_center",
            null to "disabled",
        )
        private val pagesById = ids.entries.associate { (page, id) -> id to page }
        val choices = ids.keys.filterNotNull()

        internal fun decode(value: String): HorizontalPageLayout {
            val ids = value.split(',')
            if (ids.size != 2 || ids.any { it !in pagesById }) return HorizontalPageLayout()
            val left = pagesById[ids[0]]
            val right = pagesById[ids[1]]
            return if (left != null && left == right) HorizontalPageLayout() else HorizontalPageLayout(left, right)
        }
    }
}
