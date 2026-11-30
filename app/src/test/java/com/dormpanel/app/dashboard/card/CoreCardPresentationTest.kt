package com.dormpanel.app.dashboard.card

import com.dormpanel.app.appearance.*
import com.dormpanel.app.data.FakeDashboardDataSource
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.dashboard.model.CardSize
import org.junit.Assert.*
import org.junit.Test

class CoreCardPresentationTest {
    @Test fun `production providers have valid defaults and reachable densities`() {
        val appearance = AppearanceController(object : AppearanceStore {
            override fun read() = AppearanceState()
            override fun write(state: AppearanceState) = Unit
        })
        val registry = coreCardRegistry(FakeDashboardDataSource(), appearance)
        val original = listOf("clock", WEATHER_CARD, COMPACT_WEATHER_CARD, CLASSIC_WEATHER_CARD, "sensor", "light", SWITCH_CARD, SWITCH_GROUP_CARD)
        assertEquals(original + HaCardKind.entries.map { it.type },
            registry.providers.map { it.typeKey })
        val compact = registry.provider(COMPACT_WEATHER_CARD)!!
        assertEquals(CardSize(2, 3), compact.defaultSize)
        val grid = CardSize(8, 6)
        val ordinary = registry.provider(WEATHER_CARD)!!
        val expected = (2..4).flatMap { columns -> (1..3).map { rows -> CardSize(columns, rows) } }.toSet()
        assertEquals(expected, compact.sizePolicy.legalSizes(grid).toSet())
        assertEquals(ordinary.sizePolicy.legalSizes(grid), compact.sizePolicy.legalSizes(grid))
        assertTrue(compact.sizePolicy.hasAlternative(compact.defaultSize, grid))
        val classic = registry.provider("weather_classic")!!
        assertEquals(CardSize(4, 3), classic.defaultSize)
        for (rows in 1..3) for (columns in 2..4) assertTrue(classic.sizePolicy.allows(CardSize(columns, rows)))
        registry.providers.filter { it.typeKey in original }.forEach {
            assertTrue(it.sizePolicy.allows(it.defaultSize))
            assertTrue(it.sizePolicy.allows(CardSize(2, 1)))
            assertTrue(it.sizePolicy.allows(CardSize(2, 2)))
            assertTrue(it.sizePolicy.allows(CardSize(3, 3)))
            assertEquals(it.typeKey == SWITCH_CARD, it.sizePolicy.allows(CardSize(1, 1)))
        }
        assertTrue(registry.provider("light")!!.sizePolicy.allows(CardSize(4, 3)))
        assertEquals(CardSize(1, 1), registry.provider(SWITCH_CARD)!!.defaultSize)
        val grouped = registry.provider(SWITCH_GROUP_CARD)!!
        assertEquals(CardSize(2, 1), grouped.defaultSize)
        assertTrue(grouped.sizePolicy.allows(CardSize(1, 2)))
        assertEquals(CardSize(1, 2), grouped.sizePolicy.snap(CardSize(1, 1), CardSize(1, 3)))
        for (kind in HaCardKind.entries) {
            val provider = registry.provider(kind.type)!!
            val history = kind == HaCardKind.HISTORY
            assertEquals(if (history) CardSize(3, 2) else CardSize(2, 1), provider.defaultSize)
            val sizes = if (history) setOf(CardSize(2, 2), CardSize(3, 2), CardSize(4, 2), CardSize(4, 3))
                else setOf(CardSize(1, 1), CardSize(2, 1), CardSize(2, 2))
            assertEquals(sizes, provider.sizePolicy.legalSizes(grid).toSet())
        }
    }
    @Test fun `clock layout uses both width and height`() {
        assertFalse(clockPresentation(CardSize(2, 1)).date)
        assertTrue(clockPresentation(CardSize(2, 2)).date)
        assertFalse(clockPresentation(CardSize(2, 3)).calendarDetail)
        assertTrue(clockPresentation(CardSize(4, 3)).calendarDetail)
        assertTrue(clockPresentation(CardSize(4, 3)).timeSp >= 100)
        assertEquals(clockPresentation(CardSize(4, 3)).timeSp, clockPresentation(CardSize(3, 3)).timeSp)
        assertTrue(clockPresentation(CardSize(4, 3)).timeSp > clockPresentation(CardSize(4, 1)).timeSp)
    }
    @Test fun `weather and climate change structure independently`() {
        assertEquals(0, weatherPresentation(CardSize(4, 1)).forecastColumns)
        assertEquals(1, weatherPresentation(CardSize(2, 2)).forecastColumns)
        assertTrue(weatherPresentation(CardSize(2, 3)).stackedCurrent)
        assertEquals(2, weatherPresentation(CardSize(2, 3)).forecastColumns)
        assertEquals(0, classicWeatherPresentation(CardSize(2, 3)).forecastColumns)
        assertEquals(3, weatherPresentation(CardSize(4, 3)).forecastColumns)
        assertEquals(3, weatherPresentation(CardSize(3, 3)).forecastColumns)
        assertFalse(sensorPresentation(CardSize(2, 2)).sideBySide)
        assertTrue(sensorPresentation(CardSize(3, 2)).sideBySide)
        assertTrue(sensorPresentation(CardSize(3, 3)).status)
        assertTrue(sensorPresentation(CardSize(3, 3)).valueSp >= 60)
    }
    @Test fun `only compact weather at two by three uses compact forecast layout`() {
        for (rows in 1..3) for (columns in 2..4) {
            val size = CardSize(columns, rows)
            val ordinary = weatherPresentation(size)
            val compact = weatherPresentation(size, compactForecast = true)
            assertFalse(ordinary.compactForecastLayout)
            if (size == CardSize(2, 3)) {
                assertEquals(2, ordinary.forecastColumns)
                assertEquals(ordinary.copy(forecastColumns = 3, compactForecastLayout = true), compact)
            } else {
                assertEquals("Presentation at $size", ordinary, compact)
            }
        }
    }
    @Test fun `light controls require both sufficient area and device capability`() {
        val full = com.dormpanel.app.data.LightCapabilities(true, 2700..6500)
        assertFalse(lightPresentation(CardSize(2, 1), full).inlineBrightness)
        assertTrue(lightPresentation(CardSize(2, 3), full).inlineTemperature)
        assertTrue(lightPresentation(CardSize(2, 2), full).inlineBrightness)
        assertTrue(lightPresentation(CardSize(3, 2), full).inlineBrightness)
        assertFalse(lightPresentation(CardSize(3, 2), full).inlineTemperature)
        assertTrue(lightPresentation(CardSize(3, 3), full).inlineTemperature)
        assertTrue(lightPresentation(CardSize(4, 3), full).inlineTemperature)
        assertFalse(lightPresentation(CardSize(4, 3), com.dormpanel.app.data.LightCapabilities()).inlineBrightness)
        assertFalse(lightPresentation(CardSize(4, 3), full.copy(colorTemperature = null)).inlineTemperature)
    }
    @Test fun `clock schedules next minute boundary rather than each second`() {
        assertEquals(60000L, millisUntilNextMinute(120000L))
        assertEquals(1L, millisUntilNextMinute(179999L))
        assertEquals(30000L, millisUntilNextMinute(150000L))
    }
}
