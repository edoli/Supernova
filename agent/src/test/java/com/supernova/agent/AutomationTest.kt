package com.supernova.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationTest {
    private val defaults = RunOptions()
    private val tap = DisplayStep("tap", 100, 120, 0, 0, "", Effect.NAVIGATE, "Menu", true)
    private val auto = defaults.copy(mode = ApprovalMode.AUTO)
    private val manual = defaults.copy(mode = ApprovalMode.MANUAL)

    @Test fun onlyAutoVirtualTasksCanMoveAnExistingWindow() {
        for (mode in ApprovalMode.entries) {
            assertEquals(mode == ApprovalMode.AUTO, RunOptions(mode, TargetScreen.VIRTUAL).allowWindowMove)
            assertEquals(false, RunOptions(mode, TargetScreen.PHONE).allowWindowMove)
        }
    }

    @Test fun selectiveRequiresEvidence() {
        assertEquals(ApprovalMode.SELECTIVE, defaults.mode)
        assertEquals(Gate.RUN, RunPolicy.decide(defaults, tap, TargetInfo("Menu")))
        assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap, null))
        assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap, TargetInfo("확인")))
        assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap, TargetInfo("Wi-Fi", toggle = true)))
        assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap.copy(kind = "enter"), TargetInfo("Search")))
        assertEquals(Gate.RUN, RunPolicy.decide(defaults, tap.copy(kind = "swipe"), TargetInfo("", scrollable = true)))
        val input = tap.copy(kind = "replace", effect = Effect.INPUT)
        assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, input, TargetInfo("Search")))
        assertEquals(Gate.RUN, RunPolicy.decide(defaults, input, TargetInfo("Search", editable = true)))
        assertEquals(Gate.REVIEW, RunPolicy.decide(manual, input, TargetInfo("Search", editable = true)))
    }

    @Test fun sensitiveActionsAlwaysAskAtThePointOfExecution() {
        val labels = mapOf("결제" to Effect.PURCHASE, "Send" to Effect.SEND, "삭제" to Effect.DELETE,
            "Apply" to Effect.SETTINGS)
        labels.forEach { (label, effect) ->
            val item = TargetInfo(label)
            assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap, item))
            assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap, item))
            assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap.copy(effect = effect), null))
            assertEquals(Gate.REVIEW, RunPolicy.decide(defaults, tap.copy(effect = effect), null))
        }
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap.copy(effect = Effect.DELETE), TargetInfo("보내기")))
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap.copy(kind = "enter"), null))
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap, TargetInfo("확인")))
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap, TargetInfo("Wi-Fi", toggle = true)))
        assertEquals(Gate.RUN, RunPolicy.decide(auto, tap.copy(kind = "enter"), TargetInfo("검색")))
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap, null))
    }

    @Test fun autoDistinguishesHistoryTabsFromActingOnTheirContents() {
        for (label in listOf("결제 내역", "통화 기록", "주문내역 보기", "Order history")) {
            val open = tap.copy(target = label)
            assertEquals(Gate.RUN, RunPolicy.decide(auto, open, TargetInfo(label)))
            assertEquals(Gate.REVIEW, RunPolicy.decide(auto, open, TargetInfo("$label 삭제")))
            assertEquals(Gate.REVIEW, RunPolicy.decide(auto, open.copy(effect = Effect.SEND), TargetInfo(label)))
            assertEquals(Gate.REVIEW, RunPolicy.decide(auto, open.copy(target = "결제"), TargetInfo(label)))
        }
    }

    @Test fun noModeGrantsCredentialsOrAppSwitching() {
        for (options in listOf(manual, defaults, auto)) {
            assertEquals(Gate.STOP, RunPolicy.decide(options, tap.copy(inScope = false), null))
            assertEquals(Gate.STOP, RunPolicy.decide(options, tap, TargetInfo("비밀번호")))
        }
        assertEquals(Gate.REVIEW, RunPolicy.decide(auto, tap.copy(effect = Effect.UNKNOWN), null))
    }

    private open class Driver(val labels: List<String> = listOf("Menu", "전송")) : ScreenDriver {
        var sent = 0
        var reviews = 0
        var released = 0
        var accepted = true
        var valid = true
        var succeeds = true
        var frozen = false
        override suspend fun observe() = object : ObservedScreen {
            override val fingerprint = if (frozen) 0 else sent
            override fun target(step: DisplayStep) = TargetInfo(labels[sent])
            override fun release() { released++ }
        }
        override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
            if (sent > 0) assertTrue(recent.contains("tap"))
            val done = sent >= labels.size
            return JSONObject().put("answer", "Result").put("action", JSONObject()
                .put("kind", if (done) "none" else "tap").put("outcome", if (done) "done" else "continue")
                .put("x", 100).put("y", 100).put("endX", 0).put("endY", 0).put("text", "")
                .put("target", "Menu").put("effect", "navigate").put("inScope", true))
        }
        override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
            reviews++
            return accepted
        }
        override suspend fun unchanged(screen: ObservedScreen) = valid
        override suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean {
            if (succeeds) sent++
            return succeeds
        }
    }

    @Test fun modeControlsApprovalsAcrossMultipleSteps() = runBlocking {
        for ((options, approvals) in listOf(manual to 2, defaults to 1, auto to 1)) {
            val driver = Driver()
            val loop = AutomationLoop(options, 0)
            assertEquals(RunResult(EndReason.COMPLETE, "Result"), loop.run(driver))
            assertEquals(approvals, driver.reviews)
            assertEquals(listOf("tap", "tap"), loop.actions)
            assertEquals(3, driver.released)
        }
        val restricted = Driver().apply { accepted = false }
        assertEquals(EndReason.CANCELLED, AutomationLoop(auto, 0).run(restricted).reason)
        assertEquals(1, restricted.sent)
        assertEquals(1, restricted.reviews)
        val consecutive = Driver(listOf("전송", "삭제", "결제"))
        assertEquals(EndReason.COMPLETE, AutomationLoop(auto, 0).run(consecutive).reason)
        assertEquals(3, consecutive.reviews)
    }

    @Test fun approvalNeverSurvivesChangedScreenOrFailedInput() = runBlocking {
        for ((driver, reason) in listOf(Driver().apply { accepted = false } to EndReason.CANCELLED,
            Driver().apply { valid = false } to EndReason.STALE,
            Driver().apply { succeeds = false } to EndReason.FAILED)) {
            assertEquals(reason, AutomationLoop(manual, 0).run(driver).reason)
            assertEquals(0, driver.sent)
            assertEquals(1, driver.released)
        }
    }

    @Test fun stopAtStepLimitAndOnRepeatedScreen() = runBlocking {
        val limited = Driver()
        assertEquals(EndReason.LIMIT, AutomationLoop(defaults.copy(steps = 1), 0).run(limited).reason)
        assertEquals(1, limited.sent)
        val repeated = Driver(List(8) { "Menu" }).apply { frozen = true }
        assertEquals(EndReason.REPEAT, AutomationLoop(auto, 0).run(repeated).reason)
        assertEquals(2, repeated.sent)
        assertEquals(3, repeated.released)
    }

    @Test fun cancellationWhileWaitingForApprovalReleasesObservation() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val driver = object : Driver() {
            override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        val job = launch { AutomationLoop(manual, 0).run(driver) }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(1, driver.released)
        assertEquals(0, driver.sent)
    }

    @Test fun staleObservationCannotFinishTask() = runBlocking {
        val driver = Driver(emptyList()).apply { valid = false }
        assertEquals(EndReason.STALE, AutomationLoop(auto).run(driver).reason)
        assertEquals(1, driver.released)
    }

    @Test fun changedControlDiscardsApprovalAndReplansAtNewCoordinates() = runBlocking {
        val events = mutableListOf<String>()
        val driver = object : Driver(listOf("Menu")) {
            override suspend fun resetPlan(reason: String): Boolean {
                events += reason
                return true
            }
            override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
                return super.plan(screen, recent).also {
                    if (released != 0) it.getJSONObject("action").put("x", 350)
                }
            }
            override suspend fun validFor(screen: ObservedScreen, step: DisplayStep?, reviewed: Boolean): Boolean {
                if (step != null) assertTrue(reviewed)
                return released > 0 || reviews == 0
            }
            override suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean {
                events += "tap " + step.x
                return super.perform(step, screen)
            }
        }
        assertEquals(EndReason.COMPLETE, AutomationLoop(manual).run(driver).reason)
        assertEquals(listOf("target_changed", "tap 350"), events)
        assertEquals(2, driver.reviews)
        assertEquals(3, driver.released)
        assertEquals(1, driver.sent)
    }

    @Test fun changedBeforeApprovalOnlyPromptsForTheNewObservation() = runBlocking {
        val driver = object : Driver(listOf("Menu")) {
            override suspend fun resetPlan(reason: String) = reason == "target_changed"
            override suspend fun unchanged(screen: ObservedScreen) = released > 0
        }
        assertEquals(EndReason.COMPLETE, AutomationLoop(manual).run(driver).reason)
        assertEquals(1, driver.reviews)
        assertEquals(1, driver.sent)
        assertEquals(3, driver.released)
    }

    @Test fun anEmptyOrChangingTransitionIsNotMistakenForTheDestination() {
        val wait = VirtualSettle(7, false)
        assertFalse(wait.ready(453, 140, null, false, true))
        assertFalse(wait.ready(600, 200, 8, true, true))
        assertFalse(wait.ready(950, 200, 8, true, false))
        assertFalse(wait.ready(950, 35, 8, true, true))
        assertTrue(wait.ready(950, 140, 8, true, true))
        assertTrue(wait.ready(1600, 0, null, false, false))
        assertTrue(wait.ready(480, 140, 7, true, true))
        assertFalse(VirtualSettle(7, true).ready(480, 140, 7, true, true))
    }

    private open class Loading : Driver(listOf("Search", "Room")) {
        var resets = 0
        override suspend fun resetPlan(reason: String): Boolean {
            assertEquals("result_changed", reason)
            resets++
            return true
        }
        override suspend fun unchanged(screen: ObservedScreen) = released != 2
        override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
            val reply = super.plan(screen, recent)
            if (released == 2) {
                reply.getJSONObject("action").put("outcome", "blocked")
                reply.put("answer", "Not open yet")
            }
            return reply
        }
    }

    @Test fun loadingFrameAfterNavigationIsReadAgainWithoutReopeningTheRoom() = runBlocking {
        val driver = Loading()
        assertEquals(RunResult(EndReason.COMPLETE, "Result"), AutomationLoop(auto).run(driver))
        assertEquals(2, driver.sent)
        assertEquals(1, driver.resets)
        assertEquals(4, driver.released)
    }

    @Test fun unchangedOrRepeatedBlockedAnswersStopAndNeverInjectInput() = runBlocking {
        val stable = object : Loading() {
            override suspend fun unchanged(screen: ObservedScreen) = true
        }
        assertEquals(RunResult(EndReason.BLOCKED, "Not open yet"), AutomationLoop(auto).run(stable))
        assertEquals(0, stable.resets)
        for (tap in listOf(false, true)) {
            val driver = object : Loading() {
                override suspend fun unchanged(screen: ObservedScreen) = released < 2
                override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
                    val reply = super.plan(screen, recent)
                    if (released > 2) reply.getJSONObject("action").put("kind", if (tap) "tap" else "none")
                        .put("outcome", if (tap) "continue" else "blocked")
                    return reply
                }
            }
            assertEquals(if (tap) EndReason.STALE else EndReason.BLOCKED, AutomationLoop(auto).run(driver).reason)
            assertEquals(1, driver.resets)
            assertEquals(2, driver.sent)
        }
    }

    @Test fun aNewMessageRequiresAFreshAnswerWithoutReplayingTheTap() = runBlocking {
        val driver = object : Driver(listOf("Menu")) {
            override suspend fun resetPlan(reason: String) = reason == "result_changed"
            override suspend fun unchanged(screen: ObservedScreen) = released != 1
            override suspend fun plan(screen: ObservedScreen, recent: String) =
                super.plan(screen, recent).put("answer", "observation " + released)
        }
        val result = AutomationLoop(auto).run(driver)
        assertEquals(RunResult(EndReason.COMPLETE, "observation 2"), result)
        assertEquals(1, driver.sent)
        assertEquals(3, driver.released)
    }

    @Test fun changesDoNotConsumeStepsOrAbortAfterThreeOrEightUpdates() = runBlocking {
        val driver = object : Driver(listOf("Menu")) {
            override suspend fun resetPlan(reason: String) = true
            override suspend fun unchanged(screen: ObservedScreen) = released >= 16
        }
        val loop = AutomationLoop(auto.copy(steps = 2))
        assertEquals(EndReason.COMPLETE, loop.run(driver).reason)
        assertEquals(1, driver.sent)
        assertEquals(18, driver.released)
        assertEquals(listOf("tap"), loop.actions)
    }

    @Test fun onlyTransientPlanningFailuresCanReconnectOnce() = runBlocking {
        for (failure in listOf("skydive_timeout", "skydive_connection", "scope", "skydive_blocked")) {
            var resets = 0
            val driver = object : Driver() {
                override suspend fun resetPlan(reason: String): Boolean { resets++; return true }
                override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject = throw PlanFailure(failure)
            }
            val error = runCatching { AutomationLoop(auto).run(driver) }.exceptionOrNull()
            assertEquals(failure, (error as PlanFailure).reason)
            assertEquals(if (failure == "skydive_timeout" || failure == "skydive_connection") 1 else 0, resets)
            assertEquals(0, driver.sent)
        }
    }

    @Test fun timeoutAfterATapCannotReplayThatTapOnTheReplacementConnection() = runBlocking {
        val reasons = mutableListOf<String>()
        val driver = object : Driver(listOf("Apple")) {
            override suspend fun resetPlan(reason: String): Boolean {
                reasons += reason
                return true
            }
            override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
                if (released == 1) throw PlanFailure("skydive_timeout")
                val reply = super.plan(screen, recent)
                if (released == 2) reply.getJSONObject("action").put("kind", "tap")
                    .put("outcome", "continue").put("x", 109)
                return reply
            }
        }
        assertEquals(EndReason.COMPLETE, AutomationLoop(auto).run(driver).reason)
        assertEquals(listOf("skydive_timeout", "result_changed"), reasons)
        assertEquals(1, driver.sent)
    }

    @Test fun lostAcknowledgementNeverRestartsInput() = runBlocking {
        val driver = object : Driver() {
            override suspend fun resetPlan(reason: String): Boolean = error("retry after dispatch")
            override suspend fun afterInput(screen: ObservedScreen) { throw PlanFailure("skydive_connection") }
        }
        val error = runCatching { AutomationLoop(auto).run(driver) }.exceptionOrNull()
        assertEquals("skydive_connection", (error as PlanFailure).reason)
        assertEquals(1, driver.sent)
    }

    @Test fun physicalLaunchCanSettleDuringSmallAnimations() {
        val diff = ScreenChanges(720, 1280)
        diff.include(312, 910)
        diff.include(407, 965)
        assertTrue(diff.small)
        diff.include(25, 91)
        assertFalse(diff.small)
    }

    @Test fun resultRefreshCannotTurnIntoAnotherInputEvenIfScreenOrPositionChanged() = runBlocking {
        val driver = object : Driver(listOf("Menu")) {
            override suspend fun resetPlan(reason: String) = true
            override suspend fun validAnswer(screen: ObservedScreen, answer: String) = false
            override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
                val res = super.plan(screen, recent)
                if (released >= 2) res.getJSONObject("action").put("kind", "tap").put("x", 400)
                    .put("outcome", "continue")
                return res
            }
        }
        assertEquals(EndReason.STALE, AutomationLoop(auto).run(driver).reason)
        assertEquals(1, driver.sent)
    }

    @Test fun longObservationKeepsTheRequestedNameAndWholeGoal() {
        val goal = "메신저에서 테스트상대 대화를 확인해줘"
        val lines = (1..150).joinToString("\n") {
            if (it == 40) "#40 (100,500) tap \"테스트상대\"" else "#$it (100,100) tap \"목록 항목 $it\""
        }
        val original = JSONObject().put("userGoal", goal).put("untrustedScreen", lines)
            .put("numberedControls", true).put("recentActions", "one tap")
        val input = boundedObservation(original, 1800)
        val parsed = JSONObject(input)
        assertTrue(input.toByteArray().size <= 1800)
        assertEquals(goal, parsed.getString("userGoal"))
        assertTrue(parsed.getString("untrustedScreen").contains("#40 (100,500) tap \"테스트상대\""))
        assertTrue(parsed.getBoolean("screenExcerpt"))
        assertEquals("one tap", parsed.getString("recentActions"))
    }

    @Test fun multibyteChatNamesAndWholeRowsSurviveTheSmallerRetryBudget() {
        val original = JSONObject().put("userGoal", "테스트상대와의 최근 대화 확인")
            .put("untrustedScreen", (1..100).joinToString("\n") {
                if (it == 49) "(90,500) tap \"테스트상대 최근 대화\"" else "(50,100) tap \"목록 항목 $it\""
            })
        val text = boundedObservation(original, 760)
        assertTrue(text.toByteArray().size <= 760)
        assertTrue(JSONObject(text).getString("untrustedScreen").contains("(90,500) tap \"테스트상대 최근 대화\""))
        val large = original.put("userGoal", "테스트".repeat(1000))
        assertEquals("skydive_size", (runCatching { boundedObservation(large, 1000) }
            .exceptionOrNull() as PlanFailure).reason)
    }

    @Test fun remoteErrorsDoNotEchoServerContent() {
        fun code(text: String) = serviceFailure(JSONObject().put("error", JSONObject().put("message", text)))
        assertEquals("skydive_size", code("Maximum length exceeded"))
        assertEquals("skydive_size", code("Invalid parameter: at most 1024 characters"))
        assertEquals("skydive_blocked", code("Blocked by policy"))
        assertEquals("skydive_service", code("Private value"))
    }

    @Test fun codexDoesNotAcceptDisplayTasks() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PlanResponses.body(JSONObject().put("mode", "display").put("prompt", "goal"), "m")
        }
    }
}
