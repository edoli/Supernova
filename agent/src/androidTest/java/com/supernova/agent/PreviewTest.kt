package com.supernova.agent

import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import com.supernova.agent.fixture.ColorActivity

internal object PreviewTest {
    fun verify(test: Context, server: IPorterSession) {
        val activity = ComponentName(test, ColorActivity::class.java)
        ImageReader.newInstance(
            IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT, PixelFormat.RGBA_8888, 3
        ).use { reader ->
            val output = reader.surface
            try {
                server.openPreview(ComponentName(test.packageName, "InvalidActivity"), output)
                error("Accepted a non-launcher component")
            } catch (_: IllegalArgumentException) {
                // No display should have been created.
            }

            val id = server.openPreview(activity, output)
            check(id > 0) { "Expected a secondary display" }
            try {
                server.closePreview(id + 1) // A stale close must not end another preview.
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    reader.acquireLatestImage()?.use { frame ->
                        if (hasTestColors(frame)) return
                    }
                    SystemClock.sleep(50)
                }
                error("No red/blue test pattern received on display $id")
            } finally {
                server.closePreview(id)
            }
        }
    }

    private fun hasTestColors(frame: Image): Boolean {
        val plane = frame.planes[0]
        val data = plane.buffer
        val x = frame.width / 2 * plane.pixelStride
        val top = x + frame.height / 4 * plane.rowStride
        val bottom = x + 3 * frame.height / 4 * plane.rowStride
        fun channel(offset: Int) = data[offset].toInt() and 0xff
        return channel(top) > 180 && channel(top + 2) < 75 &&
            channel(bottom) < 75 && channel(bottom + 2) > 180
    }
}
