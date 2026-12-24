package com.supernova.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TabSwipeDragTest {
    @Test
    fun aSlowDragNeedsMoreThanFortyPercentInEitherDirection() {
        assertEquals(0, TabSwipeDrag.target(0.4f, 0f, true))
        assertEquals(0, TabSwipeDrag.target(-0.39f, -40f, true))
        assertEquals(1, TabSwipeDrag.target(-0.41f, 0f, true))
        assertEquals(-1, TabSwipeDrag.target(0.41f, 0f, true))
    }

    @Test
    fun aFlickNeedsBothSpeedAndEnoughMovementToRuleOutJitter() {
        assertEquals(0, TabSwipeDrag.target(-0.12f, -500f, true))
        assertEquals(0, TabSwipeDrag.target(-0.12f, -800f, false))
        assertEquals(1, TabSwipeDrag.target(-0.12f, -800f, true))
        assertEquals(-1, TabSwipeDrag.target(0.12f, 800f, true))
    }

    @Test
    fun flingingBackAfterALongDragReturnsToTheStartingPage() {
        assertEquals(0, TabSwipeDrag.target(-0.7f, 700f, true))
        assertEquals(0, TabSwipeDrag.target(0.7f, -700f, true))
        assertEquals(1, TabSwipeDrag.target(-0.7f, -700f, true))
    }
}
