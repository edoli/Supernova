package com.supernova.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal data class UiElement(
    val bounds: Rect, val info: TargetInfo, val clickable: Boolean, val focused: Boolean,
    val node: AccessibilityNodeInfo
)

internal class UiSnapshot(val windowId: Int, val description: String, private val elements: List<UiElement>) {
    fun find(step: DisplayStep): UiElement? {
        val input = step.kind in listOf("type", "replace", "enter")
        return elements.asSequence().filter {
            when {
                input -> it.focused && it.info.editable
                !it.bounds.contains(step.x, step.y) -> false
                step.kind == "swipe" -> it.info.scrollable
                else -> it.clickable || it.info.editable
            }
        }.minByOrNull { it.bounds.width() * it.bounds.height() }
    }

    fun target(step: DisplayStep): TargetInfo? {
        val target = find(step) ?: return null
        if (step.kind == "swipe") return target.info
        val labels = elements.asSequence().filter { target.bounds.contains(it.bounds) }
            .map { it.info.label }.filter { it.isNotBlank() }.distinct().take(6).joinToString(" ")
        return target.info.copy(label = labels)
    }
}

/** On-demand only. No event recording and no global coordinate injection on the phone. */
class PreviewAccessibility : AccessibilityService() {
    override fun onServiceConnected() { connected = this }
    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun root(displayId: Int, pkg: String): AccessibilityNodeInfo? {
        if (displayId < 0 || !unlocked()) return null
        if (displayId == 0 && !RunSession.ownsPhone(pkg)) return null
        val window = windowsOnAllDisplays[displayId]?.firstOrNull { it.isFocused } ?: return null
        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
        return window.root?.takeIf { it.packageName?.toString() == pkg }
    }

    internal fun onPhone(pkg: String) = root(0, pkg) != null

    internal fun replaceText(displayId: Int, pkg: String, value: String): Boolean {
        if (displayId <= 0 || value.length > 2048) return false
        val node = root(displayId, pkg)?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.isEditable || node.isPassword || !node.isVisibleToUser || node.packageName?.toString() != pkg) return false
        return setText(node, value)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) =
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })

    internal fun describe(displayId: Int, pkg: String) =
        if (displayId > 0) snapshot(displayId, pkg)?.description.orEmpty() else ""

    internal fun snapshot(displayId: Int, pkg: String): UiSnapshot? {
        val root = root(displayId, pkg) ?: return null
        val area = Rect(0, 0, 720, 1280)
        if (displayId == 0) {
            root.getBoundsInScreen(area)
            if (area.isEmpty) return null
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val elements = mutableListOf<UiElement>()
        val result = StringBuilder()
        var remaining = 200
        while (queue.isNotEmpty() && remaining-- > 0 && result.length < 8000) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() != pkg) continue
            if (node.isPassword && node.isVisibleToUser) throw PlanFailure("sensitive")
            if (node.isVisibleToUser && node.isEnabled) {
                val raw = if (node.isEditable) node.hintText else node.text ?: node.contentDescription
                val label = raw?.take(120)?.toString()?.replace('\n', ' ').orEmpty()
                val click = node.isClickable || node.isLongClickable
                if (label.isNotBlank() || click || node.isEditable || node.isScrollable) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.intersect(area)) {
                        r.offset(-area.left, -area.top)
                        r.set(r.left * 720 / area.width(), r.top * 1280 / area.height(),
                            r.right * 720 / area.width(), r.bottom * 1280 / area.height())
                        elements.add(UiElement(r, TargetInfo(label, node.isEditable, node.isScrollable, node.isCheckable),
                            click, node.isFocused, node))
                        result.append(node.className?.toString()?.substringAfterLast('.'))
                            .append(" (${r.centerX()},${r.centerY()})")
                        if (click) result.append(" • tap")
                        if (node.isScrollable) result.append(" • scroll")
                        if (node.isEditable) result.append(if (node.isFocused) " • input focused" else " • input")
                        if (node.isCheckable) result.append(if (node.isChecked) " • checked" else " • unchecked")
                        if (label.isNotBlank()) result.append(" ").append(label)
                        result.appendLine()
                    }
                }
            }
            repeat(minOf(node.childCount, (remaining - queue.size).coerceAtLeast(0))) { i ->
                node.getChild(i)?.let(queue::addLast)
            }
        }
        if (elements.isEmpty()) return null
        return UiSnapshot(root.windowId, result.toString().trim(), elements)
    }

    internal fun performOnPhone(pkg: String, previous: UiSnapshot, step: DisplayStep): Boolean {
        val now = snapshot(0, pkg) ?: return false
        if (previous.windowId != now.windowId || previous.description != now.description) return false
        val node = now.find(step)?.node ?: return false
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || node.isPassword ||
            node.packageName?.toString() != pkg || node.windowId != now.windowId || !RunSession.ownsPhone(pkg)) return false
        return when (step.kind) {
            "tap" -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            "hold" -> node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            "swipe" -> node.performAction(if (step.endY < step.y) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "type", "replace" -> node.isFocused && node.isEditable && setText(node, step.text)
            "enter" -> node.isFocused && node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            else -> false
        }
    }

    companion object {
        @Volatile internal var connected: PreviewAccessibility? = null
            private set
    }
}
