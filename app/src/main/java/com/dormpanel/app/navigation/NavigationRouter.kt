package com.dormpanel.app.navigation

data class NavigationRoute(
    val from: PanelPage,
    val direction: SwipeDirection,
    val destination: PanelPage,
)

/**
 * Resolves page-to-page navigation without coupling gesture handling to page rendering.
 * The configured slots define the adjacency of the home page.
 */
class NavigationRouter(
    val initialPage: PanelPage,
    routes: Collection<NavigationRoute>,
) {
    private val routesByGesture = routes.associateBy { it.from to it.direction }

    fun destination(from: PanelPage, direction: SwipeDirection): PanelPage? =
        routesByGesture[from to direction]?.destination

    fun direction(from: PanelPage, destination: PanelPage): SwipeDirection? =
        routesByGesture.values.firstOrNull {
            it.from == from && it.destination == destination
        }?.direction

    companion object {
        fun default(layout: HorizontalPageLayout = HorizontalPageLayout()): NavigationRouter = NavigationRouter(
            initialPage = PanelPage.HOME,
            routes = listOf(
                NavigationRoute(PanelPage.HOME, SwipeDirection.UP, PanelPage.APPS),
                NavigationRoute(PanelPage.HOME, SwipeDirection.DOWN, PanelPage.CONTROL_CENTER),
                NavigationRoute(PanelPage.APPS, SwipeDirection.DOWN, PanelPage.HOME),
                NavigationRoute(PanelPage.CONTROL_CENTER, SwipeDirection.UP, PanelPage.HOME),
            ) + HorizontalPagePosition.entries.flatMap { position ->
                val page = layout[position] ?: return@flatMap emptyList()
                listOf(
                    NavigationRoute(PanelPage.HOME, position.enterGesture, page),
                    NavigationRoute(page, position.enterGesture.opposite(), PanelPage.HOME),
                )
            },
        )
    }
}
