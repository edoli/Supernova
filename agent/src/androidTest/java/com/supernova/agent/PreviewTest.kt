package com.supernova.agent

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Color
import android.view.MotionEvent
import android.view.KeyEvent
import android.app.NotificationManager
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import androidx.core.view.descendants
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import com.supernova.agent.fixture.ColorActivity
import com.supernova.agent.fixture.RoutingIntro
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal object PreviewTest {
    // Test the Agent UI with an actual background task. No account, accessibility or model calls.
    fun verifyAutoPreview(test: Instrumentation): String {
        check(BuildConfig.DEBUG && PreviewAccessibility.connected == null)
        val app = test.targetContext
        val goal = "앱 화면에서 직접 확인해 줘"
        val directory = AppDirectory(app.launchableApps(), goal)
        val results = directory.lookup(ToolCall(DeviceTool.APP_SEARCH, query = "Supernova Routing Probe"))
        val item = results.getJSONArray("items").getJSONObject(0).getString("item")
        val target = runBlocking {
            checkNotNull(directory.resolve(item, Gate.RUN) { error("Unexpected target picker") })
        }
        check(target.app == ComponentName(test.context, RoutingIntro::class.java))
        val host = test.startActivitySync(Intent(app, AgentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AgentActivity
        val task = ScreenTask(target.app, target.name, goal, image = true, PlanAccount("", "Test", "", ""),
            RunOptions(ApprovalMode.AUTO, notify = false, history = false))
        val manager = app.getSystemService(NotificationManager::class.java)
        val chat = java.util.UUID.randomUUID().toString()
        val hidden = CompletableDeferred<Unit>()
        val afterView = CompletableDeferred<Unit>()
        val error = CompletableDeferred<Throwable>()
        val monitor = test.addMonitor(AgentViewer::class.java.name, null, false)
        fun runningNotification() = manager.activeNotifications.firstOrNull { it.isOngoing }?.notification
        test.runOnMainSync {
            check(AgentWork.start(host, chat, goal, false) {
                try {
                    AgentDisplay.use(this, task) { display ->
                        val run = RunSession(task, context, this)
                        val driver = ScreenRunner(context, run, display, ::screenProgress)
                        suspend fun expect(color: Int) {
                            withTimeout(4000) {
                                while (true) {
                                    val frame = checkNotNull(display.capture())
                                    val top = frame.getPixel(frame.width / 2, frame.height / 4)
                                    val bottom = frame.getPixel(frame.width / 2, frame.height * 3 / 4)
                                    frame.recycle()
                                    if (top == color && bottom == Color.BLUE) break
                                    delay(120)
                                }
                            }
                        }
                        suspend fun input(kind: String) {
                            check(AgentWork.resumed.value == null) { "Agent activity is still visible" }
                            val before = driver.observe()
                            try {
                                val step = DisplayStep(kind, 260, 300, 0, 0, "", Effect.NAVIGATE, "Next", true)
                                check(driver.unchanged(before) && driver.perform(step, before))
                            } finally { before.release() }
                        }
                        run.execute {
                            expect(Color.WHITE)
                            hidden.await()
                            input("tap")
                            expect(Color.GREEN)
                            // A gated UI request must suspend until the user returns.
                            ask { check(AgentWork.resumed.value != null) }
                            afterView.await()
                            input("hold")
                            expect(Color.YELLOW)
                            RunResult(EndReason.COMPLETE)
                        }
                    }
                    answer("Test completed")
                } catch (e: Throwable) { error.complete(e); throw e }
            })
            check(!AgentWork.start(host, chat, goal, false) { error("Duplicate turn") })
        }
        return runBlocking {
            withTimeout(35000) {
                suspend fun until(label: String, ready: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 10000
                    while (!withContext(Dispatchers.Main) { ready() }) {
                        if (error.isCompleted) throw error.await()
                        check(SystemClock.elapsedRealtime() < deadline) { label }
                        delay(100)
                    }
                }
                try {
                    until("Hidden virtual screen did not start") { AgentWork.state.value?.preview == true }
                    check(monitor.hits == 0 && host.hasWindowFocus()) { "Preview opened automatically" }
                    until("Missing view/stop actions") { runningNotification()?.actions?.size == 2 }
                    test.runOnMainSync { host.finish() }
                    until("Source activity alive") { host.isDestroyed && AgentWork.resumed.value == null }
                    hidden.complete(Unit)
                    until("Did not wait for interaction") { AgentWork.state.value?.waiting == true }
                    delay(350)
                    check(AgentWork.state.value?.waiting == true)
                    val returning = test.startActivitySync(Intent(app, AgentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AgentActivity
                    until("Resume failed") { AgentWork.state.value?.waiting == false && returning.canStop() }
                    test.runOnMainSync { returning.viewDisplay() }
                    val viewer = checkNotNull(test.waitForMonitorWithTimeout(monitor, 5000)) as AgentViewer
                    until("Viewer has no live image") {
                        (viewer.window.decorView as android.view.ViewGroup).descendants.filterIsInstance<ImageView>().any {
                            val bitmap = (it.drawable as? BitmapDrawable)?.bitmap
                            bitmap != null && bitmap.getPixel(bitmap.width / 2, bitmap.height / 4) == Color.GREEN
                        }
                    }
                    test.runOnMainSync { viewer.finish() }
                    until("Viewer closed the turn") { returning.hasWindowFocus() && returning.canStop() }
                    test.runOnMainSync { returning.finish() }
                    until("Still attached") { returning.isDestroyed && AgentWork.resumed.value == null }
                    afterView.complete(Unit)
                    until("Did not finish") { AgentWork.active == null }
                    if (error.isCompleted) throw error.await()
                    check(Tasks(app).messages(chat, 2).single().state == "done")
                    val last = test.startActivitySync(Intent(app, AgentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AgentActivity
                    val background = CompletableDeferred<Unit>()
                    test.runOnMainSync {
                        check(AgentWork.start(last, chat, goal, false) {
                            background.await()
                            AgentDisplay.use(this, task) { awaitCancellation() }
                        })
                        last.finish()
                    }
                    until("Not in background") { last.isDestroyed && AgentWork.resumed.value == null }
                    background.complete(Unit)
                    until("No cancellation target") { AgentWork.state.value?.preview == true && runningNotification()?.actions?.size == 2 }
                    check(AgentWork.resumed.value == null && monitor.hits == 1) { "Background launch stole focus" }
                    runningNotification()!!.actions.last().actionIntent.send()
                    until("Stop failed") { AgentWork.active == null && runningNotification() == null }
                    check(AgentWork.state.value?.turn?.state == "error")
                    check(Tasks(app).messages(chat, 2).size == 1)
                    "OK. AUTO reuse, hidden tap, review wait, reconnect, opt-in green preview, hidden hold, saved result, background launch and notification cancellation."
                } finally {
                    test.removeMonitor(monitor)
                    test.runOnMainSync { AgentWork.active?.stop() }
                }
            }
        }
    }

    fun verify(test: Context, server: IPorterSession, routing: Boolean, reuse: Boolean) {
        val activity = ComponentName(test, if (routing) RoutingIntro::class.java else ColorActivity::class.java)
        ImageReader.newInstance(
            IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT, PixelFormat.RGBA_8888, 3
        ).use { reader ->
            val output = reader.surface
            try {
                server.openPreview(ComponentName(test.packageName, "InvalidActivity"), output, false)
                error("Accepted a non-launcher component")
            } catch (_: IllegalArgumentException) {
                // No display should have been created.
            }

            // The protected attempt must not consume the Surface or create a display.
            if (routing) {
                check(server.openPreview(activity, output, false) == IPorterSession.PREVIEW_IN_USE) {
                    "Expected an existing test window. Start PhoneProbe or ColorActivity first."
                }
            }
            val allowExisting = if (reuse) RunOptions(ApprovalMode.AUTO).allowWindowMove else routing
            val id = server.openPreview(activity, output, allowExisting)
            check(id > 0) { "Expected a secondary display" }
            try {
                server.closePreview(id + 1) // A stale close must not end another preview.
                awaitColor(reader, if (reuse) Color.WHITE else Color.RED)
                // Window transition surfaces can still own touches during the launch animation.
                SystemClock.sleep(900)
                check(server.isPreviewTarget(id) && !server.isPreviewTarget(0) && !server.isPreviewTarget(id+1)) {
                    "Wrong foreground app on the private display"
                }
                check(!server.previewTouch(0, MotionEvent.ACTION_DOWN, 5f, 5f))
                check(!server.previewTouch(id, MotionEvent.ACTION_DOWN, Float.NaN, 5f))
                check(!server.previewKey(id, KeyEvent.KEYCODE_HOME))
                check(!server.previewKey(id + 1, KeyEvent.KEYCODE_BACK))
                fun touch(action: Int, y: Float = 300f) {
                    check(server.previewTouch(id, action, 260f, y)) { "Touch rejected: $action" }
                }
                runBlocking { verifyLoop(server, id, reader, activity.packageName) }
                touch(MotionEvent.ACTION_DOWN)
                touch(MotionEvent.ACTION_MOVE, 540f)
                touch(MotionEvent.ACTION_UP, 620f)
                awaitColor(reader, Color.CYAN)
                ImageReader.newInstance(reader.width, reader.height, PixelFormat.RGBA_8888, 3).use { replacement ->
                    check(server.replaceSurface(id, replacement.surface))
                    awaitColor(replacement, Color.CYAN)
                    check(server.previewKey(id, KeyEvent.KEYCODE_ENTER)) { "Enter rejected" }
                    awaitColor(replacement, Color.MAGENTA)
                    check(server.previewText(id, "a")) { "Text rejected" }
                    awaitColor(replacement, Color.WHITE)
                }
            } finally {
                server.closePreview(id)
            }
            check(!server.previewTouch(id, MotionEvent.ACTION_DOWN, 5f, 5f))
        }
    }

    // Only the model is scripted. Each step waits for new pixels on the physical test device.
    private suspend fun verifyLoop(server: IPorterSession, id: Int, reader: ImageReader, pkg: String) {
        var sent = 0
        var reviews = 0
        val driver = object : ScreenDriver {
            override suspend fun observe() = object : ObservedScreen {
                override val fingerprint = sent
                override fun target(step: DisplayStep) = TargetInfo("Next page")
            }
            override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
                val action = JSONObject().put("kind", listOf("tap", "hold", "none")[sent])
                    .put("x", 260).put("y", 300).put("endX", 0).put("endY", 0).put("text", "")
                    .put("effect", "navigate").put("inScope", true)
                    .put("outcome", if (sent < 2) "continue" else "done")
                return JSONObject().put("action", action).put("answer", "Test")
            }
            override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
                check(step.kind == "hold")
                reviews++
                return true
            }
            override suspend fun unchanged(screen: ObservedScreen) = server.isPreviewTarget(id)
            override suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean {
                if (!step.perform(server, id, pkg)) return false
                awaitColor(reader, if (sent++ == 0) Color.GREEN else Color.YELLOW)
                return true
            }
        }
        val result = AutomationLoop(RunOptions()).run(driver)
        check(result.reason == EndReason.COMPLETE && sent == 2 && reviews == 1)
    }

    private fun awaitColor(reader: ImageReader, expected: Int) {
        val deadline = SystemClock.elapsedRealtime() + 8000
        while (SystemClock.elapsedRealtime() < deadline) {
            reader.acquireLatestImage()?.use { frame ->
                if (hasTestColors(frame, expected)) return
            }
            SystemClock.sleep(50)
        }
        error("Expected preview color $expected")
    }

    private fun hasTestColors(frame: Image, expected: Int): Boolean {
        val plane = frame.planes[0]
        val data = plane.buffer
        val x = frame.width / 2 * plane.pixelStride
        val top = x + frame.height / 4 * plane.rowStride
        val bottom = x + 3 * frame.height / 4 * plane.rowStride
        fun channel(offset: Int) = data[offset].toInt() and 0xff
        return (channel(top) > 180) == (Color.red(expected) > 0) &&
            (channel(top + 1) > 180) == (Color.green(expected) > 0) &&
            (channel(top + 2) > 180) == (Color.blue(expected) > 0) &&
            channel(bottom) < 75 && channel(bottom + 2) > 180
    }
}
