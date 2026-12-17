package com.supernova.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// Pause AI screen control on both displays. Manual Porter previews and non-UI tools stay available.
// See docs/agent-screen-automation.ko.md before re-enabling.
internal const val SCREEN_AUTOMATION_ENABLED = false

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
    val toggle: Boolean = false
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
        if (options.mode == ApprovalMode.MANUAL || target?.toggle == true ||
            step.effect in restricted || step.effect == Effect.UNKNOWN) return Gate.REVIEW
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
    suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean
    fun progress(count: Int) {}
}

/** Each observation is single use. An approval is valid only for that frame and action. */
internal class AutomationLoop(private val options: RunOptions, private val settleMs: Long = 650) {
    val actions = mutableListOf<String>()
    private val recent = ArrayDeque<String>()
    private val visited = mutableMapOf<Pair<Int, String>, Int>()

    suspend fun run(driver: ScreenDriver): RunResult =
        withTimeoutOrNull(options.minutes * 60_000L) { execute(driver) } ?: RunResult(EndReason.TIMEOUT)

    private suspend fun execute(driver: ScreenDriver): RunResult {
        while (actions.size < options.steps) {
            currentCoroutineContext().ensureActive()
            driver.progress(actions.size)
            val snapshot = driver.observe()
            try {
                val reply = driver.plan(snapshot, recent.joinToString("\n"))
                currentCoroutineContext().ensureActive()
                val action = reply.getJSONObject("action")
                val answer = reply.getString("answer")
                if (action.getString("kind") == "none") {
                    val reason = if (action.optString("outcome") == "done") EndReason.COMPLETE else EndReason.BLOCKED
                    return RunResult(reason, answer)
                }
                val step = DisplayStep.parse(action)
                if (action.optString("outcome") != "continue") return RunResult(EndReason.BLOCKED)
                val signature = snapshot.fingerprint to when (step.kind) {
                    "hold", "tap", "swipe" -> "${step.kind}:${step.x / 32}:${step.y / 32}"
                    else -> step.kind
                }
                val count = (visited[signature] ?: 0) + 1
                visited[signature] = count
                if (count >= 3) return RunResult(EndReason.REPEAT)
                val target = snapshot.target(step)
                when (RunPolicy.decide(options, step, target)) {
                    Gate.STOP -> return RunResult(EndReason.SCOPE)
                    Gate.REVIEW -> {
                        val why = listOfNotNull(target?.label?.take(250), answer.take(1000),
                            action.optString("reason").take(500)).joinToString("\n")
                        if (!driver.approve(step, why)) return RunResult(EndReason.CANCELLED)
                    }
                    Gate.RUN -> Unit
                }
                currentCoroutineContext().ensureActive()
                if (!driver.unchanged(snapshot)) return RunResult(EndReason.STALE)
                currentCoroutineContext().ensureActive()
                if (!driver.perform(step, snapshot)) return RunResult(EndReason.FAILED)
                actions.add(step.kind)
                recent.addLast("${actions.size}. ${step.kind} ${step.target.take(70)} (${step.x},${step.y})")
                if (recent.size > 8) recent.removeFirst()
            } finally {
                snapshot.release()
            }
            if (actions.size < options.steps) delay(settleMs)
        }
        return RunResult(EndReason.LIMIT)
    }
}
