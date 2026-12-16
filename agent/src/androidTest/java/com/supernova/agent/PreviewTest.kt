package com.supernova.agent

import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Color
import android.view.MotionEvent
import android.view.KeyEvent
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import com.supernova.agent.fixture.ColorActivity
import com.supernova.agent.fixture.RoutingIntro
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal object PreviewTest {
    fun verify(test: Context, server: IPorterSession, routing: Boolean) {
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

            // In routing mode PhoneProbe is already running on the phone. The protected
            // attempt must not consume the Surface or create a display before consent.
            if (routing) {
                check(server.openPreview(activity, output, false) == IPorterSession.PREVIEW_IN_USE) {
                    "Expected an existing test window. Start PhoneProbe first."
                }
            }
            val id = server.openPreview(activity, output, routing)
            check(id > 0) { "Expected a secondary display" }
            try {
                server.closePreview(id + 1) // A stale close must not end another preview.
                awaitColor(reader, Color.RED)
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
