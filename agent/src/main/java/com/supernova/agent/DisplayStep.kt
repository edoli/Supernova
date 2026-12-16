package com.supernova.agent

import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import org.json.JSONObject

internal data class DisplayStep(
    val kind: String, val x: Int, val y: Int, val endX: Int, val endY: Int, val text: String,
    val effect: Effect = Effect.UNKNOWN, val target: String = "", val inScope: Boolean = false
) {
    val label get() = when (kind) {
        "type", "replace" -> "$kind  «$text»"
        "tap", "hold" -> "$kind  ($x, $y)"
        "swipe" -> "$kind  ($x, $y) → ($endX, $endY)"
        else -> kind
    }

    suspend fun perform(server: IPorterSession, id: Int, pkg: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (id <= 0) return false
        when (kind) {
            "back" -> return server.previewKey(id, KeyEvent.KEYCODE_BACK)
            "enter" -> return server.previewKey(id, KeyEvent.KEYCODE_ENTER)
            "type" -> return server.previewText(id, text)
            "replace" -> return PreviewAccessibility.connected?.replaceText(id, pkg, text) == true
        }
        fun touch(action: Int, progress: Float = 0f) =
            server.previewTouch(id, action, x + (endX - x) * progress, y + (endY - y) * progress)
        if (!touch(MotionEvent.ACTION_DOWN)) return false
        var completed = false
        try {
            when (kind) {
                "hold" -> delay(650)
                "swipe" -> for (i in 1..16) {
                    delay(18)
                    if (!touch(MotionEvent.ACTION_MOVE, i / 16f)) return false
                }
                else -> delay(65)
            }
            currentCoroutineContext().ensureActive()
            completed = touch(MotionEvent.ACTION_UP, if (kind == "swipe") 1f else 0f)
            return completed
        } finally {
            if (!completed) touch(MotionEvent.ACTION_CANCEL)
        }
    }

    companion object {
        fun parse(action: JSONObject): DisplayStep {
            val kind = action.getString("kind")
            require(kind in setOf("tap", "hold", "swipe", "type", "replace", "back", "enter"))
            fun coordinate(name: String, max: Int) = action.getInt(name).also { require(it in 0 until max) }
            val text = action.getString("text")
            require(text.length <= 256 && text.none(Char::isISOControl))
            return DisplayStep(kind, coordinate("x", 720), coordinate("y", 1280),
                coordinate("endX", 720), coordinate("endY", 1280), text,
                Effect.entries.firstOrNull { it.name.equals(action.optString("effect"), true) } ?: Effect.UNKNOWN,
                action.optString("target").take(120), action.opt("inScope") == true)
        }
    }
}
