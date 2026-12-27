// Command names and scroll direction follow Freefall (MIT, see SkydiveConnection.kt).
package com.supernova.agent

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Translate the small Android input subset. Every command still goes through AutomationLoop,
 * RunPolicy, actual target lookup, and a fresh screen check before any input is dispatched.
 * In particular a reply is never injected as text into an application.
 */
internal class SkydiveCommands(
    private val width: Int,
    private val height: Int,
    private val available: String,
    private val point: (Int, Int) -> Pair<Int, Int>
) {
    private val allowed = available.split(',').map { it.trim() }
    private var cursor: Pair<Int, Int>? = null
    private var dragging: Pair<Int, Int>? = null

    /** null acknowledges a cursor-only operation that cannot touch the phone. */
    fun decode(cmd: JSONObject): JSONObject? {
        if (cmd.has("modifiers") && cmd.optJSONArray("modifiers")?.length() != 0) reject()
        return when (cmd.getString("type")) {
            "computer.move" -> {
                cursor = position(cmd, cursor)
                null
            }
            "computer.click" -> {
                if (dragging != null || cmd.optInt("count", 1) != 1 || cmd.optInt("clicks", 1) != 1) reject()
                val where = position(cmd, cursor)
                val kind = when (cmd.optString("button", "left")) {
                    "left" -> "tap"
                    "right" -> "hold"
                    else -> reject()
                }
                action(kind, where)
            }
            "computer.hold" -> {
                if (cmd.optString("key", cmd.optString("button")) != "left" || dragging != null) reject()
                dragging = position(cmd, cursor)
                null
            }
            "computer.release" -> {
                if (cmd.optString("key", cmd.optString("button", "left")) != "left") reject()
                val start = dragging ?: reject()
                dragging = null
                val end = position(cmd, cursor)
                action(if (start == end) "hold" else "swipe", start, end)
            }
            "computer.drag" -> {
                if (cmd.optString("button", "left") != "left" || dragging != null) reject()
                val start = if (cmd.has("from")) position(cmd.getJSONObject("from"), cursor) else cursor ?: reject()
                if (!cmd.has("to") && !cmd.has("x") && !cmd.has("y")) {
                    dragging = start
                    cursor = start
                    null
                } else {
                    val end = position(if (cmd.has("to")) cmd.getJSONObject("to") else cmd, start)
                    action("swipe", start, end)
                }
            }
            "computer.scroll" -> {
                val dx = cmd.optDouble("dx", cmd.optDouble("delta_x", 0.0))
                val dy = cmd.optDouble("dy", cmd.optDouble("delta_y", cmd.optDouble("y", 0.0)))
                if (dx == 0.0 && dy == 0.0 || !dx.isFinite() || !dy.isFinite()) reject()
                val center = cursor ?: (width / 2 to height / 2)
                val (x, toX) = scroll(center.first, dx, width)
                val (y, toY) = scroll(center.second, dy, height)
                action("swipe", x to y, toX to toY)
            }
            "computer.text" -> typing(cmd.opt("text") as? String ?: reject())
            "computer.press" -> when {
                // A key press must never replace the entire field via ACTION_SET_TEXT.
                cmd.has("character") -> {
                    val key = cmd.opt("character") as? String ?: reject()
                    if ("type" !in allowed || key.length != 1 || key[0].code >= 128) reject()
                    typing(key)
                }
                else -> when (cmd.getString("key").lowercase()) {
                    "escape", "esc", "back" -> action("back")
                    "enter", "return" -> action("enter")
                    else -> reject()
                }
            }
            "computer.inspect", "annotations.clear", "computer.annotations.clear" -> null
            "computer.ink", "computer.text1", "computer.label", "annotation.text", "annotations.text",
            "annotation.text1", "annotations.text1", "drawing.text", "drawing.text1" -> answer(cmd)
            "computer.confirm", "computer.confirm.cancel" -> throw PlanFailure("skydive_blocked")
            else -> reject()
        }
    }

    private fun position(cmd: JSONObject, base: Pair<Int, Int>?): Pair<Int, Int> {
        fun axis(name: String, previous: Int?, size: Int): Int {
            val value = cmd.opt(name) ?: return previous ?: reject()
            val number = when (value) {
                is Number -> value.toDouble()
                is JSONObject -> {
                    if (value.has("absolute") == value.has("relative")) reject()
                    if (value.has("absolute")) value.getDouble("absolute")
                    else (previous ?: reject()) + value.getDouble("relative")
                }
                else -> reject()
            }
            if (!number.isFinite() || number < 0 || number >= size) reject()
            return number.roundToInt().coerceAtMost(size - 1)
        }
        return axis("x", base?.first, width) to axis("y", base?.second, height)
    }

    private fun scroll(center: Int, delta: Double, size: Int): Pair<Int, Int> {
        if (delta == 0.0) return center to center
        val distance = abs(delta).coerceIn(size * 0.1, size * 0.65).roundToInt()
        val low = (center - distance / 2).coerceIn(size / 10, size - size / 10 - distance)
        return if (delta < 0) low + distance to low else low to low + distance
    }

    private fun typing(text: String): JSONObject {
        if (text.isEmpty() || text.length > 256 || text.any(Char::isISOControl)) reject()
        // A reply sent on the wrong channel must never become app input.
        if (text.substringBefore(':').trim().uppercase() in setOf("DONE", "BLOCKED") && ':' in text) reject()
        return action(if ("type" in allowed && text.all { it.code < 128 }) "type" else "replace", text = text)
    }

    private fun action(kind: String, start: Pair<Int, Int> = 0 to 0, end: Pair<Int, Int> = start,
                       text: String = ""): JSONObject {
        if (dragging != null) reject()
        val (x, y) = point(start.first, start.second)
        val (endX, endY) = point(end.first, end.second)
        if (kind !in allowed && !(kind == "swipe" && "vertical swipe" in allowed &&
                abs(endY - y) > abs(endX - x))) reject()
        val effect = when (kind) {
            "tap", "swipe", "back" -> Effect.NAVIGATE
            "type", "replace" -> Effect.INPUT
            else -> Effect.UNKNOWN
        }
        val step = JSONObject().put("kind", kind).put("x", x).put("y", y)
            .put("endX", endX).put("endY", endY).put("text", text)
            .put("effect", effect.name).put("inScope", true).put("outcome", "continue")
        return JSONObject().put("action", step).put("answer", "")
    }

    private fun answer(command: JSONObject): JSONObject {
        val raw = listOf("text", "label", "title", "label_text")
            .firstNotNullOfOrNull { command.opt(it) as? String }?.trim() ?: reject()
        val outcome = when (raw.substringBefore(':').trim().uppercase()) {
            "DONE" -> "done"
            "BLOCKED" -> "blocked"
            else -> reject()
        }
        val text = raw.substringAfter(':', "").trim()
        if (text.isBlank() || text.length > 4000) reject()
        return JSONObject().put("answer", text)
            .put("action", JSONObject().put("kind", "none").put("outcome", outcome))
    }

    private fun reject(): Nothing = throw PlanFailure("skydive_unsupported")
}
