package com.supernova.agent

import android.view.Display
import org.junit.Assert.*
import org.junit.Test

class ScreenLeaseTest {
    @Test fun aSleepTokenCanOutlastTheOffToDozeTransition() {
        assertTrue(needsTaskPower(Display.STATE_OFF, visible = false))
        for (ambient in listOf(Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND)) {
            assertTrue(needsTaskPower(ambient, visible = false))
            assertFalse(needsTaskPower(ambient, visible = true))
        }
        assertFalse(needsTaskPower(Display.STATE_ON, visible = false))
        assertFalse(needsTaskPower(Display.STATE_UNKNOWN, visible = false))
    }

    @Test fun onlyIndependentTasksCanReceiveFramesInAmbientMode() {
        assertTrue(taskDisplayAvailable(Display.STATE_ON, independent = false))
        for (state in listOf(Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND)) {
            assertTrue(taskDisplayAvailable(state, independent = true))
            assertFalse(taskDisplayAvailable(state, independent = false))
        }
        assertFalse(taskDisplayAvailable(Display.STATE_OFF, independent = true))
        assertFalse(taskDisplayAvailable(Display.STATE_UNKNOWN, independent = true))
    }

    @Test fun approvedPrivateDisplaySurvivesSleepButNeedsItsOwner() {
        val lease = ScreenLease(phone = false)
        lease.screenOff()
        assertTrue(lease.permits(unlocked = false, privateDisplay = true))
        assertFalse(lease.permits(unlocked = false, privateDisplay = false))
        assertTrue(lease.permits(unlocked = true, privateDisplay = false))
    }

    @Test fun physicalInputCannotResumeOnAStaleApprovalAfterQuickUnlock() {
        val lease = ScreenLease(phone = true)
        assertTrue(lease.permits(unlocked = true, privateDisplay = false))
        lease.screenOff()
        assertFalse(lease.permits(unlocked = true, privateDisplay = false))
        val race = ScreenLease(phone = true)
        assertFalse(race.permits(unlocked = false, privateDisplay = true))
        assertFalse(race.permits(unlocked = true, privateDisplay = false))
    }

    @Test fun aPendingAnswerCanFinishWithoutSendingAnotherPhysicalFrame() {
        val turn = SkydiveTurn(0, "request")
        turn.accepted("request", 5)
        assertEquals("scope", assertThrows(PlanFailure::class.java) {
            turn.wakeAt(6, false, answerOnly = true)
        }.reason)
        turn.submitted(10)
        assertEquals(1810L, turn.wakeAt(20, false))
        assertEquals(12005L, turn.wakeAt(20, false, answerOnly = true))
        assertTrue(turn.current("computer.ink", 0, 0))
        assertEquals("skydive_timeout", assertThrows(PlanFailure::class.java) {
            turn.wakeAt(12005, false, answerOnly = true)
        }.reason)
    }
}
