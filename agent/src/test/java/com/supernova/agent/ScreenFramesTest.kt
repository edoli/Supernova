package com.supernova.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenFramesTest {
    @Test fun videoAndInputCoordinatesUseTheSameScale() {
        assertEquals(0 to 0, ScreenFrames.point(0, 0, true))
        assertEquals(360 to 640, ScreenFrames.point(180, 320, true))
        assertEquals(718 to 1278, ScreenFrames.point(359, 639, true))
        assertEquals(719 to 1279, ScreenFrames.point(719, 1279, false))
    }

    @Test fun rejectOffScreenCommandsBeforeScaling() {
        for (compact in listOf(true, false)) {
            val width = if (compact) 360 else 720
            val height = if (compact) 640 else 1280
            for ((x, y) in listOf(-1 to 0, 0 to -1, width to 0, 0 to height, Int.MAX_VALUE to 0)) {
                assertTrue(runCatching { ScreenFrames.point(x, y, compact) }.exceptionOrNull() is IllegalArgumentException)
            }
        }
    }

    @Test fun projectedCenterDoesNotMoveIntoAnotherTarget() {
        for (compact in listOf(true, false)) {
            for (left in 0..719) for (right in left + 1..minOf(720, left + 8)) {
                val pixel = ScreenFrames.center(left, right, compact)
                if (pixel == null) {
                    assertTrue(compact && right == left + 1 && left % 2 == 1)
                } else {
                    assertTrue(ScreenFrames.point(pixel, 0, compact).first in left until right)
                }
            }
        }
        assertNull(ScreenFrames.center(10, 10, false))
        assertNull(ScreenFrames.center(50, 40, true))
    }

    @Test fun emptyAccessibilitySnapshotsRequireImagePermission() {
        assertTrue(ScreenFrames.needsCapture(null))
        assertTrue(ScreenFrames.needsCapture(UiSnapshot(1, "", emptyList())))
        val error = runCatching { ScreenFrames.render(null, null) }.exceptionOrNull()
        assertEquals("scope", (error as? PlanFailure)?.reason)
    }
}
