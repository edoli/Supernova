package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkydiveCommandsTest {
    private val phone = "tap, hold, vertical swipe, replace, enter, none"
    private val virtual = "tap, hold, swipe, type, replace, back, enter, none"

    private fun parser(actions: String = phone) = SkydiveCommands(360, 640, actions) { x, y -> x * 2 to y * 2 }
    private fun command(verb: String) = JSONObject().put("type", "computer.$verb")
    private fun step(commands: SkydiveCommands, cmd: JSONObject): DisplayStep =
        DisplayStep.parse(requireNotNull(commands.decode(cmd)).getJSONObject("action"))
    private fun rejected(commands: SkydiveCommands, cmd: JSONObject) {
        assertThrows(PlanFailure::class.java) { commands.decode(cmd) }
    }

    @Test fun absoluteAndRelativeMovesRequireFreshCoordinatesAndMapOnlyOnce() {
        val p = parser()
        rejected(p, command("click"))
        assertNull(p.decode(command("move").put("x", JSONObject().put("absolute", 175)).put("y", 50)))
        assertNull(p.decode(command("move").put("x", JSONObject().put("relative", 4))))
        val click = step(p, command("click"))
        assertEquals("tap", click.kind)
        assertEquals(358, click.x)
        assertEquals(100, click.y)
        assertTrue(click.inScope)
        assertEquals(Effect.NAVIGATE, click.effect)
        rejected(parser(), command("click").put("x", 360).put("y", 10))
        rejected(parser(), command("click").put("x", -1).put("y", 20))
        rejected(parser(), command("click").put("x", 10).put("y", 640))
    }

    @Test fun noDesktopShortcutsOrDuplicateClicksOrModifiers() {
        rejected(parser(), command("press").put("key", "home"))
        rejected(parser(), command("hotkey").put("name", "show_desktop"))
        rejected(parser(), command("press").put("key", "escape"))
        assertEquals("back", step(parser(virtual), command("press").put("key", "esc")).kind)
        assertEquals(Effect.UNKNOWN, step(parser(), command("press").put("key", "return")).effect)
        val click = command("click").put("x", 10).put("y", 100)
        rejected(parser(), JSONObject(click.toString()).put("count", 2))
        rejected(parser(), JSONObject(click.toString()).put("modifiers", JSONArray().put("control")))
        assertEquals("hold", step(parser(), click.put("button", "right")).kind)
    }

    @Test fun onlyVerticalScrollingOnPhone() {
        val scroll = step(parser(), command("scroll").put("delta_y", -120))
        assertEquals("swipe", scroll.kind)
        assertTrue(scroll.endY < scroll.y)
        rejected(parser(), command("scroll").put("dx", 50))
        val drag = command("drag")
            .put("from", JSONObject().put("x", 120).put("y", 130))
            .put("to", JSONObject().put("x", 180).put("y", 130))
        rejected(parser(), drag)
        assertEquals(360, step(parser(virtual), drag).endX)
    }

    @Test fun textUsesSupportedMethodAndRejectsImplicitSubmission() {
        val typing = command("text")
        assertEquals("replace", step(parser(), typing.put("text", "abc")).kind)
        assertEquals("type", step(parser(virtual), typing.put("text", "abc")).kind)
        assertEquals("replace", step(parser(virtual), typing.put("text", "한국어")).kind)
        rejected(parser(), typing.put("text", "abc\n"))
        rejected(parser(), typing.put("text", "z".repeat(257)))
    }

    @Test fun individualKeysNeverReplaceTheField() {
        val key = command("press").put("character", "a")
        rejected(parser(), key)
        assertEquals("type", step(parser(virtual), key).kind)
        rejected(parser(virtual), key.put("character", "한"))
        rejected(parser(virtual), key.put("character", "abc"))
    }

    @Test fun completionRequiresExplicitAnswerNeverAKeyboardAction() {
        val p = parser()
        val ink = command("ink").put("tool", "text1")
        val done = p.decode(ink.put("text", "DONE: 단위는 m²입니다."))!!
        assertEquals("단위는 m²입니다.", done.getString("answer"))
        assertEquals("none", done.getJSONObject("action").getString("kind"))
        assertEquals("done", done.getJSONObject("action").getString("outcome"))
        val blocked = p.decode(ink.put("text", "BLOCKED: No permission."))!!
        assertEquals("blocked", blocked.getJSONObject("action").getString("outcome"))
        rejected(p, ink.put("text", "DONE:  "))
        rejected(p, ink.put("text", "Checking…"))
        rejected(p, command("hangup"))
        rejected(p, command("stop"))
        rejected(p, command("confirm"))
        rejected(p, command("text").put("text", "DONE: confidential reply"))
    }
}
