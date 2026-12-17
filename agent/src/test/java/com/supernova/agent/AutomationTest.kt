package com.supernova.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
        assertEquals(Gate.RUN, RunPolicy.decide(auto, tap, null))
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

    @Test fun displaySchemaOnlyAppliesToScreenRequests() {
        fun required(mode: String) = PlanResponses.body(JSONObject().put("mode", mode).put("prompt", "goal"), "m")
            .getJSONObject("text").getJSONObject("format").getJSONObject("schema")
            .getJSONObject("properties").getJSONObject("action").getJSONArray("required").toString()
        for (field in listOf("inScope", "effect", "outcome", "target")) {
            assertTrue(field in required("display"))
            assertTrue(field !in required("chat"))
        }
    }
}
