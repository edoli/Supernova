package com.supernova.launcher.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class AppActivityAppearanceTest {
    private val defaultPadding = AppActivityPadding()

    @Test
    fun `styles have independent defaults and store a transparent background`() {
        val defaults = AppActivityAppearance()
        assertEquals(defaults, AppActivityAppearance.decode(null))
        val custom = defaults.copy(
            showTitle = false, background = 0, iconDp = 54, labelSp = 16, padding = AppActivityPadding(0, 24)
        )
        assertEquals(custom, AppActivityAppearance.decode(custom.encode()))
    }

    @Test
    fun `an existing appearance without padding uses the previous spacing`() {
        val stored = AppActivityAppearance.decode("""{"showTitle":false,"iconDp":42}""")
        assertEquals(AppActivityAppearance(showTitle = false, iconDp = 42, padding = defaultPadding), stored)
    }

    @Test
    fun `existing padding is averaged on each axis with omitted edges using their defaults`() {
        val stored = AppActivityAppearance.decode(
            """{"showTitle":false,"padding":{"left":3,"right":18,"top":22}}"""
        )
        assertEquals(AppActivityAppearance(showTitle = false, padding = AppActivityPadding(11, 16)), stored)
    }

    @Test
    fun `hiding the title gives its space to app rows`() {
        val defaults = AppActivityAppearance()
        assertEquals(AppActivityGrid(4, 1, 60, 36, defaultPadding), AppActivityGrid.fit(244f, 144f, defaults, 11f))
        val hidden = defaults.copy(showTitle = false)
        assertEquals(AppActivityGrid(4, 2, 60, 36, defaultPadding), AppActivityGrid.fit(244f, 144f, hidden, 11f))
    }

    @Test
    fun `larger icons and labels get taller rows with fewer columns`() {
        val style = AppActivityAppearance(iconDp = 64, labelSp = 20)
        assertEquals(AppActivityGrid(2, 1, 99, 64, defaultPadding), AppActivityGrid.fit(244f, 164f, style, 20f))
    }

    @Test
    fun `a small widget fits a single tile within its usable width`() {
        val style = AppActivityAppearance(showTitle = false, iconDp = 64)
        assertEquals(AppActivityGrid(1, 1, 48, 22, defaultPadding), AppActivityGrid.fit(50f, 68f, style, 11f))
    }

    @Test
    fun `the grid accounts for both edges of each axis`() {
        val padding = AppActivityPadding(horizontal = 18, vertical = 16)
        val style = AppActivityAppearance(padding = padding)
        assertEquals(AppActivityGrid(3, 1, 60, 36, padding), AppActivityGrid.fit(210f, 164f, style, 11f))
    }

    @Test
    fun `a small widget keeps the same padding on opposing edges even with an odd budget`() {
        val style = AppActivityAppearance(showTitle = false, padding = AppActivityPadding(24, 24))
        val fitted = AppActivityPadding(13, 12)
        assertEquals(AppActivityGrid(1, 1, 45, 21, fitted), AppActivityGrid.fit(51f, 69f, style, 11f))
    }
}
