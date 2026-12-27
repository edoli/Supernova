package com.supernova.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// ScreenTask is the only production entry to the Skydive screen planner.
internal const val SCREEN_AUTOMATION_ENABLED = true

internal enum class ApprovalMode { MANUAL, SELECTIVE, AUTO }
internal enum class TargetScreen { VIRTUAL, PHONE }
internal enum class Effect { NAVIGATE, INPUT, SEND, PURCHASE, DELETE, SETTINGS, UNKNOWN }
internal enum class Gate { RUN, REVIEW, STOP }

internal data class RunOptions(
    val mode: ApprovalMode = ApprovalMode.SELECTIVE,
    val screen: TargetScreen = TargetScreen.VIRTUAL,
    val minutes: Int = 10,
    val steps: Int = 100,
    val notify: Boolean = true,
    val history: Boolean = true
) {
    init {
        require(minutes in 1..30 && steps in 1..200)
    }

    val allowWindowMove get() = mode == ApprovalMode.AUTO && screen == TargetScreen.VIRTUAL
}

internal data class TargetInfo(
    val label: String, val editable: Boolean = false, val scrollable: Boolean = false,
    val toggle: Boolean = false, val coordinateOnly: Boolean = false
)

/** The model can request stricter review but cannot grant permission, extend the budget or change the app. */
internal object RunPolicy {
    private val restricted = setOf(Effect.SEND, Effect.PURCHASE, Effect.DELETE, Effect.SETTINGS)
    private val protected = Regex(
        "비밀번호|인증번호|보안 코드|일회용 코드|잠금 해제|생체 인증|권한 허용|password|passcode|verification code|one.time code|biometric|unlock|grant permission",
        RegexOption.IGNORE_CASE
    )
    private val sensitive = Regex(
        "결제|구매|주문|송금|이체|구독|장바구니|pay|buy|order|checkout|transfer|purchase|subscribe|" +
            "삭제|제거|휴지통|초기화|비우기|지우기|delete|remove|trash|erase|reset|clear all|uninstall|" +
            "전송|보내|발송|공유|게시|제출|전화 걸기|통화|업로드|답장|등록|send|share|post|submit|publish|upload|reply|call|" +
            "변경|적용|활성화|비활성화|사용 중지|설치|설정 저장|접근 허용|승인|동의|save|apply|enable|disable|install|allow|agree|accept",
        RegexOption.IGNORE_CASE
    )
    // An exact history tab is navigation. "통화 기록 삭제" must still be reviewed.
    private val historyTab = Regex(
        "(결제|구매|주문|송금|이체|통화|발송|전송) *(내역|기록|목록)( *보기)?|(payment|purchase|order|transfer|call) history",
        RegexOption.IGNORE_CASE
    )
    private val ambiguous = Regex("^(확인|완료|예|계속|진행|저장|ok|yes|confirm|continue|done|proceed|next)$", RegexOption.IGNORE_CASE)
    private val search = Regex("검색|찾기|\\b(search|find)\\b", RegexOption.IGNORE_CASE)

    fun decide(options: RunOptions, step: DisplayStep, target: TargetInfo?): Gate {
        if (!step.inScope) return Gate.STOP
        val labels = listOfNotNull(target?.label, step.target).map { it.trim() }
        if (labels.any(protected::containsMatchIn)) return Gate.STOP
        if (options.mode == ApprovalMode.MANUAL || target?.toggle == true || target?.coordinateOnly == true ||
            step.effect in restricted || step.effect == Effect.UNKNOWN) return Gate.REVIEW
        // Raw pointer events have no trustworthy information about side effects.
        if (step.kind in setOf("tap", "hold") && target?.label.isNullOrBlank() && target?.editable != true)
            return Gate.REVIEW
        if (step.kind in setOf("type", "replace") && target?.editable != true) return Gate.REVIEW
        if (step.kind == "swipe" && (target?.scrollable != true ||
                kotlin.math.abs(step.endY - step.y) <= kotlin.math.abs(step.endX - step.x))) return Gate.REVIEW
        val navigation = options.mode == ApprovalMode.AUTO && step.kind == "tap" && step.effect == Effect.NAVIGATE
        if (labels.any { sensitive.containsMatchIn(it) && !(navigation && historyTab.matches(it)) }) return Gate.REVIEW
        if (options.mode == ApprovalMode.AUTO) {
            // Enter can submit a message. A generic confirmation can commit a prior action.
            if (step.kind == "enter" && !search.containsMatchIn(target?.label.orEmpty())) return Gate.REVIEW
            if ((step.kind == "tap" || step.kind == "hold") && labels.any(ambiguous::matches)) return Gate.REVIEW
            return Gate.RUN
        }
        return when (step.kind) {
            "back" -> Gate.RUN
            "swipe" -> if (target?.scrollable == true && step.effect == Effect.NAVIGATE &&
                kotlin.math.abs(step.endY - step.y) > kotlin.math.abs(step.endX - step.x)) Gate.RUN else Gate.REVIEW
            "type", "replace" -> if (target?.editable == true && step.effect == Effect.INPUT) Gate.RUN else Gate.REVIEW
            "tap" -> if (target != null && (target.editable ||
                (target.label.isNotBlank() && !ambiguous.matches(target.label.trim()))) &&
                step.effect in setOf(Effect.NAVIGATE, Effect.INPUT)) Gate.RUN else Gate.REVIEW
            else -> Gate.REVIEW
        }
    }
}

internal enum class EndReason { COMPLETE, BLOCKED, REPEAT, LIMIT, TIMEOUT, CANCELLED, SCOPE, STALE, FAILED }

internal data class RunResult(val reason: EndReason, val answer: String = "")

internal interface ObservedScreen {
    val fingerprint: Int
    fun target(step: DisplayStep): TargetInfo?
    fun release() {}
}

internal interface ScreenDriver {
    suspend fun observe(): ObservedScreen
    suspend fun plan(screen: ObservedScreen, recent: String): JSONObject
    suspend fun approve(step: DisplayStep, explanation: String): Boolean
    suspend fun unchanged(screen: ObservedScreen): Boolean
    suspend fun validFor(screen: ObservedScreen, step: DisplayStep?, reviewed: Boolean): Boolean =
        unchanged(screen)
    suspend fun validAnswer(screen: ObservedScreen, answer: String) = validFor(screen, null, false)
    // Opt in only if the driver can discard the outstanding command and obtain a fresh plan.
    suspend fun resetPlan(reason: String): Boolean = false
    suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean
    suspend fun afterInput(screen: ObservedScreen) {}
    fun progress(count: Int) {}
}

/** Each observation is single use. An approval is valid only for that frame and action. */
internal class AutomationLoop(private val options: RunOptions, private val settleMs: Long = 0) {
    val actions = mutableListOf<String>()
    private val recent = ArrayDeque<String>()
    private val visited = mutableMapOf<Pair<Int, String>, Int>()

    suspend fun run(driver: ScreenDriver): RunResult =
        withTimeoutOrNull(options.minutes * 60_000L) { execute(driver) } ?: RunResult(EndReason.TIMEOUT)

    private suspend fun execute(driver: ScreenDriver): RunResult {
        var recoveredSession = false
        var afterReconnect = false
        var lastInput: DisplayStep? = null
        var verifyingAnswer = false
        suspend fun refresh(reason: String): Boolean {
            currentCoroutineContext().ensureActive()
            // Changes are new observations of this task. Only actual input counts
            // towards the step budget. The outer task deadline still applies.
            if (!driver.resetPlan(reason)) return false
            if (settleMs > 0) delay(settleMs)
            return true
        }
        while (actions.size < options.steps) {
            currentCoroutineContext().ensureActive()
            driver.progress(actions.size)
            val snapshot = driver.observe()
            try {
                val reply = try {
                    driver.plan(snapshot, recent.joinToString("\n"))
                } catch (e: PlanFailure) {
                    // Only planning can be retried. Never retry dispatch, approval, safety
                    // checks or acknowledgement of an input that may already have happened.
                    if (e.reason !in setOf("skydive_timeout", "skydive_connection", "skydive_stale", "skydive_size") ||
                        recoveredSession || !refresh(e.reason)) throw e
                    recoveredSession = true
                    afterReconnect = true
                    continue
                }
                currentCoroutineContext().ensureActive()
                val action = reply.getJSONObject("action")
                val answer = reply.getString("answer")
                if (action.getString("kind") == "none") {
                    val outcome = action.optString("outcome")
                    if (outcome != "done") {
                        // An ordinary BLOCKED answer can describe a loading frame. Only
                        // re-read after a navigation whose observation has since changed.
                        // Safety refusals are PlanFailures, never handled by this branch.
                        if (outcome == "blocked" && !verifyingAnswer && lastInput?.effect == Effect.NAVIGATE &&
                            !driver.validFor(snapshot, null, false) && refresh("result_changed")) {
                            verifyingAnswer = true
                            continue
                        }
                        return RunResult(EndReason.BLOCKED, answer)
                    }
                    if (!driver.validAnswer(snapshot, answer)) {
                        verifyingAnswer = true
                        if (refresh("result_changed")) continue
                        return RunResult(EndReason.STALE)
                    }
                    return RunResult(EndReason.COMPLETE, answer)
                }
                // Once the model has declared completion, a refresh is read-only. A new
                // session must not restart the user's task even if a counter is changing.
                if (verifyingAnswer) return RunResult(EndReason.STALE)
                val step = DisplayStep.parse(action)
                if (action.optString("outcome") != "continue") return RunResult(EndReason.BLOCKED)
                // The previous input was acknowledged before this new session.
                // A lost answer must not make it repeat the same interaction.
                val prior = lastInput
                if (afterReconnect && prior != null && step.kind == prior.kind &&
                    (step.kind !in setOf("tap", "hold", "swipe") ||
                        (kotlin.math.abs(prior.x - step.x) < 32 && kotlin.math.abs(prior.y - step.y) < 32))) {
                    verifyingAnswer = true
                    if (refresh("result_changed")) continue
                    return RunResult(EndReason.REPEAT)
                }
                val signature = snapshot.fingerprint to when (step.kind) {
                    "hold", "tap", "swipe" -> "${step.kind}:${step.x / 32}:${step.y / 32}"
                    else -> step.kind
                }
                val count = (visited[signature] ?: 0) + 1
                if (count >= 3) return RunResult(EndReason.REPEAT)
                val target = snapshot.target(step)
                val gate = RunPolicy.decide(options, step, target)
                when (gate) {
                    Gate.STOP -> return RunResult(EndReason.SCOPE)
                    Gate.REVIEW -> {
                        // A delayed answer may already point at an obsolete search result.
                        // Verify before interrupting the user, then again after their decision.
                        if (!driver.validFor(snapshot, step, true)) {
                            if (refresh("target_changed")) continue
                            return RunResult(EndReason.STALE)
                        }
                        val why = listOfNotNull(target?.label?.take(250), answer.take(1000),
                            action.optString("reason").take(500)).joinToString("\n")
                        if (!driver.approve(step, why)) return RunResult(EndReason.CANCELLED)
                    }
                    Gate.RUN -> Unit
                }
                currentCoroutineContext().ensureActive()
                if (!driver.validFor(snapshot, step, gate == Gate.REVIEW)) {
                    if (refresh("target_changed")) continue
                    return RunResult(EndReason.STALE)
                }
                currentCoroutineContext().ensureActive()
                if (!driver.perform(step, snapshot)) return RunResult(EndReason.FAILED)
                visited[signature] = count
                lastInput = step
                afterReconnect = false
                actions.add(step.kind)
                recent.addLast("${actions.size}. ${step.kind} ${step.target.take(70)} (${step.x},${step.y})")
                if (recent.size > 8) recent.removeFirst()
                driver.afterInput(snapshot)
            } finally {
                snapshot.release()
            }
            if (actions.size < options.steps) delay(settleMs)
        }
        return RunResult(EndReason.LIMIT)
    }
}
