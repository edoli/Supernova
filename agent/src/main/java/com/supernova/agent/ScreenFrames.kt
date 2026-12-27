package com.supernova.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import org.json.JSONObject
import java.io.Closeable

/** The observation keeps its original capture for the pre-action freshness check. */
internal class ScreenFrame(
    val bitmap: Bitmap, val text: String, val compact: Boolean, private val owned: Boolean
) : Closeable {
    fun point(x: Int, y: Int) = ScreenFrames.point(x, y, compact)

    override fun close() {
        if (owned) bitmap.recycle()
    }
}

/** Both phone accessibility and Porter observations use DisplayStep's 720 x 1280 coordinates. */
internal object ScreenFrames {
    private const val WIDTH = IPorterSession.PREVIEW_WIDTH
    private const val HEIGHT = IPorterSession.PREVIEW_HEIGHT

    fun point(x: Int, y: Int, compact: Boolean): Pair<Int, Int> {
        val scale = if (compact) 2 else 1
        // Clamping an invalid command could trigger an unrelated control.
        require(x in 0 until WIDTH / scale && y in 0 until HEIGHT / scale)
        return x * scale to y * scale
    }

    /** Pick a center whose inverse projection is inside the original half-open bounds. */
    fun center(start: Int, end: Int, compact: Boolean): Int? {
        if (start >= end) return null
        val middle = (start + end) / 2
        if (!compact) return middle
        return maxOf(middle / 2, (start + 1) / 2).takeIf { it * 2 < end }
    }

    fun needsCapture(tree: UiSnapshot?, forceImage: Boolean = false): Boolean {
        if (forceImage || tree == null || tree.incomplete || tree.elements.none { it.info.label.isNotBlank() })
            return true
        // A compact marker frame alone cannot show content omitted by the text budget.
        if (tree.description.toByteArray().size > 1100) return true
        // In list rows the text often belongs to a child of the clickable container.
        return tree.elements.any { item ->
            (item.clickable || item.longClickable || item.info.editable) && item.info.label.isBlank() &&
                tree.elements.none { it.info.label.isNotBlank() && item.bounds.contains(it.bounds) }
        }
    }

    fun render(tree: UiSnapshot?, capture: Bitmap?, forceImage: Boolean = false): ScreenFrame {
        // Only the caller can supply an approved capture. The phone also supports explicitly approved Porter captures.
        val compact = capture == null || !needsCapture(tree, forceImage)
        if (compact && (tree == null || tree.elements.isEmpty())) throw PlanFailure("scope")
        val image = if (compact) createBitmap(WIDTH / 2, HEIGHT / 2) else pixels(checkNotNull(capture))
        val owned = image !== capture
        try {
            val markers = if (compact) Markers(Canvas(image)) else null
            val text = buildString {
                val controls = mutableListOf<Rect>()
                // UiSnapshot already filters the window, passwords and editable values.
                // Never fetch text from live AccessibilityNodeInfo objects here.
                for (item in tree?.elements.orEmpty()) {
                    val r = item.bounds
                    if (r.left < 0 || r.top < 0 || r.right > WIDTH || r.bottom > HEIGHT) continue
                    val x = center(r.left, r.right, compact) ?: continue
                    val y = center(r.top, r.bottom, compact) ?: continue
                    if (markers != null && (item.clickable || item.longClickable || item.info.editable)) {
                        controls.add(r)
                        markers.draw(controls.size, x, y, item.focused && item.info.editable)
                        append('#').append(controls.size).append(' ')
                    } else if (markers != null && item.info.label.isNotBlank()) {
                        // The snapshot is breadth-first, so enclosing rows precede their text.
                        val row = controls.indexOfLast { it.contains(r) }
                        if (row >= 0) append("inside #").append(row + 1).append(' ')
                    }
                    append('(').append(x).append(',').append(y).append(')')
                    if (item.clickable) append(" tap")
                    if (item.longClickable) append(" hold")
                    if (item.info.scrollable) append(" scroll")
                    if (item.info.editable) append(if (item.focused) " input focused" else " input")
                    if (item.info.toggle) append(if (item.checked) " checked" else " unchecked")
                    if (item.info.label.isNotBlank()) append(' ').append(JSONObject.quote(item.info.label))
                    appendLine()
                }
            }
            if (compact && text.isBlank()) throw PlanFailure("scope")
            return ScreenFrame(image, text, compact, owned)
        } catch (error: Throwable) {
            if (owned) image.recycle()
            throw error
        }
    }

    fun pixels(source: Bitmap): Bitmap {
        if (source.width == WIDTH && source.height == HEIGHT &&
            source.config == Bitmap.Config.ARGB_8888 && source.rowBytes == WIDTH * 4) return source
        return createBitmap(WIDTH, HEIGHT).also {
            Canvas(it).drawBitmap(source, null, Rect(0, 0, WIDTH, HEIGHT), Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    // The video only needs stable numbered control positions. Labels travel once as text.
    private class Markers(private val canvas: Canvas) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 13f
            isFakeBoldText = true
        }

        init { canvas.drawColor(Color.WHITE) }

        fun draw(number: Int, x: Int, y: Int, focused: Boolean) {
            val label = number.toString()
            val half = paint.measureText(label) / 2 + 4f
            paint.color = if (focused) Color.rgb(255, 215, 145) else Color.rgb(215, 232, 255)
            canvas.drawRoundRect(x - half, y - 9f, x + half, y + 9f, 4f, 4f, paint)
            paint.color = Color.BLACK
            canvas.drawText(label, x.toFloat(), y + 5f, paint)
        }
    }
}
