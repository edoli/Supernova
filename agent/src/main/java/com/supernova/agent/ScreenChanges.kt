package com.supernova.agent

import android.graphics.Bitmap

/** Pixel differences are evaluated locally, only for observations that already included an image. */
internal class ScreenChanges(private val width: Int, private val height: Int) {
    private var left = width
    private var right = -1
    private var top = height
    private var bottom = -1

    fun include(x: Int, y: Int) {
        left = minOf(left, x)
        right = maxOf(right, x)
        top = minOf(top, y)
        bottom = maxOf(bottom, y)
    }

    val empty get() = right < 0
    // Bound the entire changed rectangle. Two tiny changes far apart are not a single badge.
    val small get() = empty || ((right - left + 1) <= width / 4 && (bottom - top + 1) <= height / 8 &&
        (right - left + 1).toLong() * (bottom - top + 1) * 64 <= width.toLong() * height)

    companion object {
        fun samePointer(a: Bitmap, b: Bitmap, x: Int, y: Int): Boolean {
            if (a.width != b.width || a.height != b.height || x !in 0 until a.width || y !in 0 until a.height)
                return false
            val left = maxOf(0, x - 36)
            val top = maxOf(0, y - 36)
            val w = minOf(a.width, x + 37) - left
            val h = minOf(a.height, y + 37) - top
            fun pixels(bitmap: Bitmap) = IntArray(w * h).also { bitmap.getPixels(it, 0, w, left, top, w, h) }
            return pixels(a).contentEquals(pixels(b))
        }

        /** Scan strips to bound temporary memory. Never retain any pixels or write them to logs. */
        fun between(a: Bitmap, b: Bitmap): ScreenChanges {
            val w = a.width
            val h = a.height
            val diff = ScreenChanges(w, h)
            if (a.width != b.width || a.height != b.height) {
                diff.include(0, 0)
                diff.include(w - 1, h - 1)
                return diff
            }
            if (a.sameAs(b)) return diff
            val before = IntArray(w * 16)
            val after = IntArray(w * 16)
            for (y in 0 until h step 16) {
                val rows = minOf(16, h - y)
                a.getPixels(before, 0, w, 0, y, w, rows)
                b.getPixels(after, 0, w, 0, y, w, rows)
                for (i in 0 until rows * w) {
                    if (before[i] != after[i]) diff.include(i % w, y + i / w)
                }
            }
            return diff
        }
    }
}

/** Require consecutive reads after input. A new activity needs longer than a local redraw. */
internal class VirtualSettle(private val previousWindow: Int?, private val textInput: Boolean) {
    fun ready(elapsedMs: Long, quietMs: Long, window: Int?, populated: Boolean, same: Boolean): Boolean {
        if (elapsedMs >= 1600) return true // Animated and canvas-only apps must still make progress.
        if (!same || quietMs < 110) return false
        val minimum = when {
            !populated || window == null -> 1200
            window != previousWindow -> 850
            textInput -> 600
            else -> 450
        }
        return elapsedMs >= minimum
    }
}
