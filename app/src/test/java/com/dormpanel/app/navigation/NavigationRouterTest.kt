package com.dormpanel.app.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationRouterTest {
    private val router = NavigationRouter.default()

    @Test
    fun `home routes in all four directions`() {
        assertEquals(PanelPage.APPS, router.destination(PanelPage.HOME, SwipeDirection.UP))
        assertEquals(PanelPage.CONTROL_CENTER, router.destination(PanelPage.HOME, SwipeDirection.DOWN))
        assertEquals(PanelPage.CALENDAR, router.destination(PanelPage.HOME, SwipeDirection.LEFT))
        assertEquals(PanelPage.HOME_CONTROL, router.destination(PanelPage.HOME, SwipeDirection.RIGHT))
    }

    @Test
    fun `each destination has its inverse route home`() {
        assertEquals(PanelPage.HOME, router.destination(PanelPage.APPS, SwipeDirection.DOWN))
        assertEquals(PanelPage.HOME, router.destination(PanelPage.CONTROL_CENTER, SwipeDirection.UP))
        assertEquals(PanelPage.HOME, router.destination(PanelPage.CALENDAR, SwipeDirection.RIGHT))
        assertEquals(PanelPage.HOME, router.destination(PanelPage.HOME_CONTROL, SwipeDirection.LEFT))
    }

    @Test
    fun `unsupported swipe has no destination`() {
        assertNull(router.destination(PanelPage.APPS, SwipeDirection.LEFT))
    }

    @Test fun `each supported page can occupy either side without changing the fixed slots`() {
        for (position in HorizontalPagePosition.entries) {
            for (page in HorizontalPageLayout.choices) {
                val layout = HorizontalPageLayout(null, null).select(position, page)
                val router = NavigationRouter.default(layout)
                val enter = position.enterGesture
                assertEquals(page, router.destination(PanelPage.HOME, enter))
                assertEquals(PanelPage.HOME, router.destination(page, enter.opposite()))
                assertNull(router.destination(PanelPage.HOME, enter.opposite()))
                assertEquals(PanelPage.CONTROL_CENTER, router.destination(PanelPage.HOME, SwipeDirection.DOWN))
                assertEquals(PanelPage.APPS, router.destination(PanelPage.HOME, SwipeDirection.UP))
            }
        }
    }

    @Test fun `stable ids round trip and malformed pairs fall back together`() {
        val layout = HorizontalPageLayout(PanelPage.WEATHER, null)
        assertEquals("weather,disabled", layout.encode())
        assertEquals(layout, HorizontalPageLayout.decode(layout.encode()))
        assertEquals(HorizontalPageLayout(null, null), HorizontalPageLayout.decode("disabled,disabled"))
        for (invalid in listOf("", "unknown,calendar", "weather,weather", "home,ai_center", "0,1", "ai_center")) {
            assertEquals(HorizontalPageLayout(), HorizontalPageLayout.decode(invalid))
        }
    }

    @Test fun `selecting the opposite page swaps in one edit and disabled can occupy both sides`() {
        val layout = HorizontalPageLayout()
        assertEquals(layout.swapped(), layout.select(HorizontalPagePosition.LEFT, PanelPage.CALENDAR))
        assertEquals(layout.swapped(), layout.select(HorizontalPagePosition.RIGHT, PanelPage.HOME_CONTROL))
        assertEquals(HorizontalPageLayout(null, PanelPage.WEATHER),
            HorizontalPageLayout(PanelPage.WEATHER, null).select(HorizontalPagePosition.RIGHT, PanelPage.WEATHER))
        assertEquals(HorizontalPageLayout(null, null), HorizontalPageLayout(null, null).select(HorizontalPagePosition.RIGHT, null))
    }

    @Test
    fun `custom routes can replace the default mapping`() {
        val custom = NavigationRouter(
            initialPage = PanelPage.HOME,
            routes = listOf(
                NavigationRoute(PanelPage.HOME, SwipeDirection.UP, PanelPage.CALENDAR),
            ),
        )

        assertEquals(PanelPage.CALENDAR, custom.destination(PanelPage.HOME, SwipeDirection.UP))
        assertNull(custom.destination(PanelPage.HOME, SwipeDirection.LEFT))
    }
}
