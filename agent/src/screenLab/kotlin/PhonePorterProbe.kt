package com.supernova.agent

import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Test APK only. No external data is ever selected by the caller. */
internal object PhonePorterProbe {
    suspend fun run(ctx: Context, testContext: Context, account: PlanAccount, server: IPorterSession,
                    live: Boolean): String = withContext(Dispatchers.Main) {
        val target = ComponentName(testContext, PhoneBoard::class.java)
        val pkg = target.packageName
        require(pkg == "com.supernova.agent.test")
        val task = ScreenTask(target, "Fruit", "Tap Apple once. Then report the exact status above the buttons.",
            true, account, RunOptions(mode = ApprovalMode.MANUAL, screen = TargetScreen.PHONE, steps = 3,
                notify = false, history = false))
        val run = RunSession(task, ctx)
        val phone = PhoneDisplay(ctx, run)
        val runner = ScreenRunner(ctx, run, null) {}
        var summary = ""
        run.execute {
            val t = now()
            val area = phone.area() ?: throw LabFailure("area")
            val areaMs = now() - t
            suspend fun state(): Int {
                val bitmap = try { phone.capture(area) } catch (_: ToolStopped) { throw LabFailure("capture") }
                return try { PhoneBoard.state(bitmap) } finally { bitmap.recycle() }
            }
            val tick = now()
            if (state() != PhoneBoard.READY) throw LabFailure("board")
            val captureMs = now() - tick
            summary = "areaMs=$areaMs captureMs=$captureMs"
            try {
                if (live) {
                    // Only a single tap on the middle button of the isolated test app may execute.
                    var taps = 0
                    val driver = object : ScreenDriver by runner {
                        override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
                            check(step.kind == "tap" && step.x in 100..620 && step.y in 565..715 && taps == 0)
                            taps++
                            return true
                        }
                    }
                    val start = now()
                    val result = AutomationLoop(task.options).run(driver)
                    if (result.reason != EndReason.COMPLETE) throw LabFailure("result_" + result.reason)
                    check(taps == 1 && result.answer.contains("Complete", true))
                    val elapsed = now() - start
                    check(state() == PhoneBoard.TAPPED)
                    summary += " skydiveMs=$elapsed"
                } else {
                    withContext(Dispatchers.IO) {
                        check(server.phoneArea(ctx.packageName) == null)
                        check(server.capturePhone(ctx.packageName, area) == null)
                        val invalid = Rect(area).apply { offset(40, 40) }
                        check(server.capturePhone(pkg, invalid) == null)
                        val no = object : IFileCheck.Stub() { override fun active() = false }
                        check(!server.phoneGesture(pkg, area, "tap", area.centerX(), area.centerY(), 0, 0, no))
                    }
                    for ((kind, expected) in listOf("tap" to PhoneBoard.TAPPED, "hold" to PhoneBoard.HELD,
                            "swipe" to PhoneBoard.SWIPED)) {
                        val before = runner.observe()
                        try {
                            val step = DisplayStep(kind, 360, 640, 360, 300, "", Effect.NAVIGATE, "", true)
                            check(RunPolicy.decide(task.options.copy(mode = ApprovalMode.AUTO), step,
                                before.target(step)) == Gate.REVIEW)
                            check(runner.unchanged(before))
                            val start = now()
                            if (!runner.perform(step, before)) throw LabFailure("input_" + kind)
                            val elapsed = now() - start
                            delay(140)
                            if (state() != expected) throw LabFailure("state_" + kind)
                            if (runner.unchanged(before)) throw LabFailure("stale_" + kind)
                            summary += " " + kind + "Ms=" + elapsed
                        } finally { before.release() }
                    }
                }
            } finally { runner.close() }
            RunResult(EndReason.COMPLETE)
        }
        "phonePorter=true verified=true " + summary
    }
}
