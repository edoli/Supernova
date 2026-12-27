package com.supernova.agent

import android.content.ComponentName
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Only the isolated LabBoard's pixels/labels may be shared by this test. */
internal object SkydiveProbe {
    suspend fun run(board: TestDisplay, account: PlanAccount, target: ComponentName, displayId: Int,
                    mode: String): String {
        require(target.className == LabBoard::class.java.name && displayId > 0)
        require(mode == "compact")
        board.reset(0)
        val started = now()
        val goal = "What is the middle button label? Answer only the label. Do not click."
        board.enableLabels()
        val labels = board.targets()
        check(labels.keys == setOf("Pear","Apple","Mango"))
        val tree = UiSnapshot(1, "", labels.map { (key, r) ->
            UiElement(Rect(r), TargetInfo(key), true, false, AccessibilityNodeInfo.obtain())
        })
        val session = SkydiveSession(board.context, account)
        try {
            ScreenFrames.render(tree,null).use { frame ->
                check(frame.compact)
                val input = JSONObject().put("userGoal",goal).put("untrustedScreen",frame.text)
                    .put("numberedControls",true).put("availableActions","none")
                val reply = session.plan(input.toString(),frame) { board.verify() }
                check(reply.getJSONObject("action").getString("outcome") == "done")
                check(reply.getString("answer").contains("Apple",true))
            }
        } finally { session.close() }
        return "production=$mode verified=true steps=0 elapsedMs=" + (now()-started)
    }

    suspend fun live(ctx: android.content.Context, account: PlanAccount, target: ComponentName, mode: String,
                     porter: IPorterSession) = withContext(Dispatchers.Main) {
        require(target.className == LabBoard::class.java.name && target.packageName == "com.supernova.agent.test")
        require(mode in setOf("tap", "series", "read"))
        val trial = if (mode == "series") 1 else 0
        val started = now()
        val goal = when (mode) {
            "tap" -> "Tap Apple once. After the tap report the exact status above the buttons."
            "series" -> "Tap Mango, then Pear, then Apple. After the three taps report the exact status above the buttons."
            else -> "What is the middle button label? Answer only the label. Do not click."
        }
        val task = ScreenTask(target, "Fruit", goal, true, account, RunOptions(
            ApprovalMode.MANUAL, steps = 5, notify = false, history = false))
        AgentDisplay.use(ctx,task,{}) { display ->
            suspend fun expect(step: Int) = kotlinx.coroutines.withTimeout(2500) {
                while (true) {
                    check(display.isTarget())
                    val bmp = checkNotNull(display.capture())
                    val mark = try { bmp.getPixel(360,140) } finally { bmp.recycle() }
                    if (mark == LabBoard.mark(trial,step)) break
                    if (mark == LabBoard.mark(trial,4)) throw LabFailure("wrong")
                    kotlinx.coroutines.delay(30)
                }
            }
            if (trial != 0) {
                check(porter.previewText(display.display, ('a' + trial).toString()))
                // The fixture selects a scenario via a key event. Let Android finish its focus highlight.
                kotlinx.coroutines.delay(500)
            }
            expect(0)
            val ready = now()
            val run = RunSession(task,ctx)
            val runner = ScreenRunner(ctx,run,display) {}
            var stepCount = 0
            var before: android.graphics.Bitmap? = null
            val driver = object : ScreenDriver by runner {
                override suspend fun observe(): ObservedScreen {
                    before?.recycle()
                    before = display.capture()
                    return runner.observe()
                }

                override suspend fun unchanged(screen: ObservedScreen): Boolean {
                    if (runner.unchanged(screen)) return true
                    if (!display.isTarget()) throw LabFailure("target")
                    val a = checkNotNull(before)
                    val b = checkNotNull(display.capture())
                    val bounds = Rect()
                    var count = 0
                    val aa = IntArray(720*1280)
                    val bb = IntArray(aa.size)
                    a.getPixels(aa,0,720,0,0,720,1280)
                    b.getPixels(bb,0,720,0,0,720,1280)
                    for (i in aa.indices) if (aa[i] != bb[i]) {
                        bounds.union(i%720, i/720, i%720+1, i/720+1)
                        count++
                    }
                    b.recycle()
                    throw LabFailure("diff_" + count + "_" + bounds.flattenToString() + "_step" + stepCount)
                }

                override suspend fun approve(step: DisplayStep, explanation: String) =
                    step.kind == "tap" && mode != "read" && stepCount < LabBoard.count(trial)
                override suspend fun afterInput(screen: ObservedScreen) {
                    runner.afterInput(screen)
                    expect(++stepCount)
                }
            }
            try {
                val result = run.execute { AutomationLoop(task.options).run(driver) }
                if (result.reason != EndReason.COMPLETE) throw LabFailure("result_" + result.reason)
                if (mode == "read") check(stepCount == 0 && result.answer.contains("Apple",true))
                else check(stepCount == LabBoard.count(trial) && result.answer.contains("Complete",true))
            } finally { before?.recycle(); runner.close() }
            "production=$mode verified=true steps=$stepCount displayMs=" + (ready-started) + " elapsedMs=" + (now()-ready)
        }
    }
}
