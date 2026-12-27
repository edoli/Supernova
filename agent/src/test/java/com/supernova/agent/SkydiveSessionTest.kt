package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkydiveSessionTest {
    private fun fails(reason: String, block: () -> Unit) {
        assertEquals(reason, assertThrows(PlanFailure::class.java) { block() }.reason)
    }

    @Test fun visualBurstsWaitForQuietButContinuousMotionCannotBlockPlanning() {
        val burst = VisualBurst(100)
        assertEquals(120L, burst.waitMs(100))
        assertEquals(10L, burst.waitMs(450))
        burst.changed(455)
        assertEquals(1L, burst.waitMs(814))
        assertEquals(0L, burst.waitMs(815))
        val continuous = VisualBurst(100)
        for (time in 200L..1090L step 10) continuous.changed(time)
        assertEquals(10L, continuous.waitMs(1090))
        assertEquals(0L, continuous.waitMs(1100))
    }

    @Test fun animatedViewsBackOffWithoutDroppingTheNextStableOrTextChange() {
        val live = LiveCadence(false)
        assertEquals(300L, live.firstMs)
        assertTrue(live.coalesce(visualGoal = true, sameText = true))
        assertFalse(live.coalesce(visualGoal = false, sameText = true))
        assertFalse(live.coalesce(visualGoal = true, sameText = false))
        assertEquals(1000L, live.nextMs(false, true))
        assertFalse(live.coalesce(visualGoal = true, sameText = true))
        repeat(32) { assertEquals(1800L, live.nextMs(false, true)) }
        assertEquals(900L, live.nextMs(true, true))
        assertEquals(400L, live.nextMs(false, false))
        assertEquals(1000L, live.nextMs(false, true))
        val confirmation = LiveCadence(true)
        assertFalse(confirmation.coalesce(visualGoal = true, sameText = true))
        assertEquals(1200L, confirmation.firstMs)
        assertEquals(1800L, confirmation.nextMs(false, true))
    }

    @Test fun changedPixelsWaitForMatchingAcknowledgmentAndOneStallRefresh() {
        val turn = SkydiveTurn(100, "expected")
        assertEquals(8100L, turn.wakeAt(101, false))
        turn.accepted("other", 300)
        assertFalse(turn.current("computer.click", 300, 200))
        turn.accepted("expected", 350)
        assertFalse(turn.current("computer.click", 300, 200))
        assertEquals(350L, turn.wakeAt(350, false))
        turn.submitted(351)
        assertTrue(turn.current("computer.click", 300, 200))
        turn.accepted("expected", 400)
        assertEquals(2151L, turn.wakeAt(400, false))
        turn.submitted(2151, changed = false)
        assertEquals(12350L, turn.wakeAt(2152, false))
    }

    @Test fun updatesReuseVideoAndNeverRunCommandsWhileTextIsPending() {
        val turn = SkydiveTurn(0, null)
        turn.submitted(10)
        repeat(14) {
            val now = 40L + 100 * it
            turn.awaiting("text$it", now, false)
            assertFalse(turn.current("computer.click", 0, 0))
            turn.accepted("text$it", now + 20)
            assertTrue(turn.current("computer.click", 0, 0))
            assertEquals(1810L, turn.wakeAt(now + 30, false))
            assertFalse(turn.frameNeeded())
        }
        assertTrue(turn.summary(13000).contains("frames=1 updates=14 fallback=0"))
    }

    @Test fun continuousTextCannotStarveTheOnlyPostActionRefresh() {
        val turn = SkydiveTurn(0, "action")
        turn.awaiting("action", 0, false)
        turn.accepted("action", 20)
        assertEquals(200L, turn.wakeAt(20, false))
        turn.awaiting("live", 160, false)
        turn.accepted("live", 185)
        assertEquals(200L, turn.wakeAt(185, false))
        turn.submitted(200, changed = false)
        turn.awaiting("tick", 1100, false)
        turn.accepted("tick", 1130)
        assertEquals(2930L, turn.wakeAt(1130, false))
        assertTrue(turn.summary(1150).contains("fallback=1"))
        turn.awaiting("tick2", 1450, false)
        turn.accepted("tick2", 1480)
        assertEquals(2930L, turn.wakeAt(1480, false))
        turn.submitted(2930, changed = false)
        assertEquals(12020L, turn.wakeAt(2931, false))
        fails("skydive_timeout") { turn.wakeAt(12020, false) }
    }

    @Test fun aReplyCanRaceTheLatestUpdateEvenWhenTextIsAlreadyAccepted() {
        val turn = SkydiveTurn(0, null)
        assertFalse(turn.predatesUpdate(0))
        turn.updated(150)
        assertTrue(turn.predatesUpdate(0))
        assertTrue(turn.predatesUpdate(147))
        assertFalse(turn.predatesUpdate(150))
    }

    @Test fun localAnimationOnlyPreservesPositiveAnswersWithUnchangedText() {
        val turn = SkydiveTurn(0, null)
        turn.updated(150, minorImage = true)
        assertFalse(turn.predatesUpdate(0, done = true))
        assertTrue(turn.predatesUpdate(0, done = false))
        turn.updated(200)
        turn.updated(300, minorImage = true)
        assertTrue(turn.predatesUpdate(170, done = true))
        assertFalse(turn.predatesUpdate(210, done = true))
        assertTrue(turn.predatesUpdate(210, done = false))
    }

    @Test fun changedVerificationImagePrecedesTextAndRejectsRepliesFromOlderFrames() {
        assertFalse(SkydiveTurn(0, null).primeVerification(true, true, 100))
        val turn = SkydiveTurn(0, "check")
        assertFalse(turn.primeVerification(false, true, 100))
        assertFalse(turn.primeVerification(true, false, 100))
        assertTrue(turn.primeVerification(true, true, 100))
        turn.submitted(10)
        turn.awaiting("check", 160, false)
        assertFalse(turn.current("computer.ink", 110, 0))
        turn.accepted("check", 190)
        assertFalse(turn.frameNeeded())
        assertEquals(1810L, turn.wakeAt(200, false))
        assertFalse(turn.current("computer.ink", 99, 0))
        assertTrue(turn.current("computer.ink", 110, 0))
        assertTrue(turn.summary(210).contains("frames=1 updates=0 fallback=0"))
    }

    @Test fun pendingAppendsHaveAcceptanceAndResponseDeadlines() {
        val fresh = SkydiveTurn(0, null)
        fresh.wakeAt(34_999, false)
        val pending = SkydiveTurn(0, "id")
        assertEquals(8_000L, pending.wakeAt(7_999, false))
        fails("skydive_timeout") { pending.wakeAt(8_000, false) }
        val accepted = SkydiveTurn(0, "id")
        accepted.accepted("id", 250)
        accepted.wakeAt(12_249, false)
        fails("skydive_timeout") { accepted.wakeAt(12_250, false) }
    }

    @Test fun pendingSafetyChecksAndExplicitBlocksNeverTriggerRetry() {
        val turn = SkydiveTurn(0, "id")
        turn.wakeAt(8_001, true)
        assertEquals("skydive_blocked", turn.failureCode("skydive_connection", true, false))
        assertEquals("skydive_blocked", turn.failureCode("skydive_stale", false, true))
        turn.checking = true
        turn.wakeAt(12_501, false)
        assertEquals("skydive_blocked", turn.failureCode("skydive_timeout", false, false))
        val updates = JSONArray().put(JSONObject().put("op", "ready")
            .put("command", JSONObject().put("type", "computer.click")))
        val event = JSONObject().put("updates", updates)
        assertFalse(hasSkydiveConfirmation(event))
        updates.put(JSONObject().put("op", "ready")
            .put("command", JSONObject().put("type", "computer.confirm")))
        assertTrue(hasSkydiveConfirmation(event))
    }

    @Test fun staleBatchesAreRejectedWithoutCountingScreenChangesAsFailures() {
        val turn = SkydiveTurn(0, "id")
        turn.accepted("id", 200)
        turn.submitted(201)
        repeat(12) { assertFalse(turn.current("computer.click", 199, 200)) }
        assertTrue(turn.current("computer.click", 205, 200))
    }

    @Test fun diagnosticsContainNoServerProvidedIdentifiersOrFreeText() {
        val turn = SkydiveTurn(0, "secret id")
        turn.current("computer.secret data", 0, 0)
        assertFalse(turn.summary(1).contains("secret"))
        assertEquals("skydive_connection", turn.failureCode("network", false, false))
        assertEquals("skydive_protocol", turn.failureCode("response", false, false))
    }

    @Test fun timeoutAndControlErrorsAreDistinctFromLoginExpiry() {
        val codes = listOf("skydive_timeout", "skydive_connection", "skydive_blocked",
            "skydive_unsupported", "skydive_service", "skydive_protocol", "timeout")
        assertEquals(codes.size, codes.map(::planMessage).toSet().size)
        assertEquals(R.string.skydive_timeout, planMessage("skydive_timeout"))
        assertEquals(R.string.plan_timeout, planMessage("timeout"))
    }

    @Test fun koreanTextRequiresReplaceAndAnAnswerIsNeverTyped() {
        val commands = SkydiveCommands(360, 640, "tap, type, none") { x, y -> x to y }
        val input = JSONObject().put("type", "computer.text").put("text", "검색어")
        fails("skydive_unsupported") { commands.decode(input) }
        val search = SkydiveCommands(360, 640, "tap, replace, none") { x, y -> x to y }
        val action = search.decode(input)!!.getJSONObject("action")
        assertEquals("replace", action.getString("kind"))
        assertEquals("검색어", action.getString("text"))
        input.put("text", "DONE: 확인 결과입니다.")
        fails("skydive_unsupported") { search.decode(input) }
        input.put("type", "computer.ink").put("tool", "text1")
        val result = search.decode(input)!!
        assertEquals("none", result.getJSONObject("action").getString("kind"))
        assertEquals("확인 결과입니다.", result.getString("answer"))
    }
}
