package com.supernova.agent

import org.junit.Assert.*
import org.junit.Test

class PhoneDisplayTest {
    @Test fun mapsIntoTheSelectedAppWithoutTouchingSystemBars() {
        for ((extent, start, end) in listOf(Triple(720, 53, 1027), Triple(1280, 94, 2181),
                Triple(720, 120, 460), Triple(1280, 12, 13))) {
            val projected = (0 until extent).map { PhoneDisplay.project(it, extent, start, end) }
            assertTrue(projected.all { it in start until end })
            assertTrue(projected.zipWithNext().all { (a, b) -> a <= b })
            assertEquals((start + end) / 2.0, projected[extent / 2].toDouble(), 1.0)
        }
    }

    @Test fun rejectsInvalidSourceOrTargetInsteadOfClamping() {
        for (x in listOf(-1, 720, Int.MAX_VALUE)) assertThrows(IllegalArgumentException::class.java) {
            PhoneDisplay.project(x, 720, 30, 1080)
        }
        assertThrows(IllegalArgumentException::class.java) { PhoneDisplay.project(0, 720, 30, 30) }
        assertThrows(IllegalArgumentException::class.java) { PhoneDisplay.project(0, 720, -1, 30) }
    }

    @Test fun physicalCoordinateActionsAlwaysRequireReview() {
        for (mode in ApprovalMode.entries) {
            val opts = RunOptions(mode, TargetScreen.PHONE)
            val step = DisplayStep("tap", 360, 640, 0, 0, "", Effect.NAVIGATE, "Menu", true)
            assertEquals(Gate.REVIEW, RunPolicy.decide(opts, step, TargetInfo("Menu", coordinateOnly = true)))
            assertEquals(Gate.STOP, RunPolicy.decide(opts, step, TargetInfo("Password", coordinateOnly = true)))
            assertEquals(Gate.REVIEW, RunPolicy.decide(opts, step.copy(kind="swipe"),
                TargetInfo("List", scrollable=true, coordinateOnly=true)))
        }
    }
}
