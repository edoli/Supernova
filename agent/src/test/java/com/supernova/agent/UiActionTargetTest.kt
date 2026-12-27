package com.supernova.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UiActionTargetTest {
    private val tap = DisplayStep("tap", 100, 150, 0, 0, "", Effect.NAVIGATE, "Apple", true)
    private val button = UiHit(40, 120, 600, 230, "Button", TargetInfo("Apple"),
        clickable = true, longClickable = true, focused = false, checked = false, selected = false)
    private val other = button.copy(top = 320, bottom = 430, info = TargetInfo("Pear"))
    private val row = button.copy(role = "ViewGroup", info = TargetInfo(""))
    private val text = button.copy(role = "TextView", left = 70, top = 140, right = 270, bottom = 210,
        clickable = false, longClickable = false)

    @Test fun unrelatedContentAndOrderCanChange() {
        for (step in listOf(tap, tap.copy(kind = "hold"))) {
            val before = UiHit.target(listOf(button, other), step)
            assertNotNull(before)
            assertEquals(before, UiHit.target(listOf(other.copy(info = TargetInfo("Mango")), button), step))
        }
    }

    @Test fun childrenIdentifyRowsAndMustStayTheSame() {
        val list = row.copy(left = 0, top = 0, right = 720, bottom = 1280, role = "RecyclerView",
            info = TargetInfo("", scrollable = true), clickable = false, longClickable = false)
        val before = UiHit.target(listOf(list, row, text, other), tap)
        assertNotNull(before)
        assertEquals(before, UiHit.target(listOf(list, row, text), tap))
        assertNotEquals(before, UiHit.target(listOf(list, row, text.copy(info = TargetInfo("Pear"))), tap))
        assertNotEquals(before, UiHit.target(listOf(list, row, text.copy(left = 71)), tap))
        assertNull(UiHit.target(listOf(list, row), tap))
    }

    @Test fun ambiguityAndOverlaysAreRejected() {
        for (conflict in listOf(other.copy(info = button.info), button.copy(left = 50),
            button.copy(left = 320), text.copy(left = 0, right = 90), text.copy(top = 0, bottom = 1280))) {
            assertNull(UiHit.target(listOf(button, conflict), tap))
        }
        assertNull(UiHit.target(listOf(row, text, other.copy(info = text.info)), tap))
    }

    @Test fun changedStateRoleOrBoundsCannotReuseAnAction() {
        val before = UiHit.target(listOf(button), tap)
        assertNotNull(before)
        for (different in listOf(button.copy(focused = true), button.copy(checked = true),
            button.copy(selected = true), button.copy(role = "TextView"), button.copy(left = 41),
            button.copy(longClickable = false), button.copy(info = TargetInfo("Pear")))) {
            assertNotEquals(before, UiHit.target(listOf(different), tap))
        }
        assertNull(UiHit.target(listOf(button.copy(left = tap.x + 1)), tap))
        assertNull(UiHit.target(listOf(button.copy(right = tap.x)), tap))
        assertNull(UiHit.target(listOf(button.copy(bottom = tap.y)), tap))
    }

    @Test fun inputScrollingAndIneligibleTargetsRequireAFullMatch() {
        for (kind in listOf("back", "swipe", "enter", "replace", "type", "none")) {
            assertNull(UiHit.target(listOf(button), tap.copy(kind = kind)))
        }
        assertNull(UiHit.target(listOf(button), tap.copy(inScope = false)))
        assertNull(UiHit.target(listOf(button.copy(longClickable = false)), tap.copy(kind = "hold")))
        assertNull(UiHit.target(listOf(button.copy(clickable = false)), tap))
        for (info in listOf(TargetInfo(""), TargetInfo("Input", editable = true), TargetInfo("Toggle", toggle = true),
            TargetInfo("List", scrollable = true), TargetInfo("Image", coordinateOnly = true))) {
            assertNull(UiHit.target(listOf(button.copy(info = info)), tap))
        }
    }
}
