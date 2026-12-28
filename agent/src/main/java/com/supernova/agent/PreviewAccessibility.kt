package com.supernova.agent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class UiElement(
    val bounds: Rect, val info: TargetInfo, val clickable: Boolean, val focused: Boolean,
    val node: AccessibilityNodeInfo?, val checked: Boolean = false, val longClickable: Boolean = false,
    val role: String = "", val selected: Boolean = false
)

// A phone crop is present only after Porter's foreground-window check.
internal data class UiActionScope(val display: Int, val pkg: String, val crop: Rect? = null)

/** Frozen hit-test fields. Do not query a live node again or compare its object identity. */
internal data class UiHit(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val role: String, val info: TargetInfo, val clickable: Boolean, val longClickable: Boolean,
    val focused: Boolean, val checked: Boolean, val selected: Boolean
) {
    constructor(item: UiElement) : this(item.bounds.left, item.bounds.top, item.bounds.right, item.bounds.bottom,
        item.role, item.info, item.clickable, item.longClickable, item.focused, item.checked, item.selected)

    private fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    private fun contains(box: UiHit) = left <= box.left && top <= box.top && right >= box.right && bottom >= box.bottom
    private fun overlaps(box: UiHit) = left < box.right && box.left < right && top < box.bottom && box.top < bottom
    private val interactive get() = clickable || longClickable || info.editable || info.toggle || info.coordinateOnly

    companion object {
        // Compare the whole row, including child labels and enclosing scroll containers.
        // A second hit, partial overlap, or duplicate row label makes the point ambiguous.
        fun target(items: List<UiHit>, step: DisplayStep): List<UiHit>? {
            if (!step.inScope || (step.kind != "tap" && step.kind != "hold")) return null
            val hit = items.singleOrNull { it.interactive && it.contains(step.x, step.y) } ?: return null
            if (hit.role.isBlank() || hit.info.editable || hit.info.toggle || hit.info.scrollable ||
                hit.info.coordinateOnly || !(if (step.kind == "tap") hit.clickable else hit.longClickable)) return null
            val row = items.filter { hit.overlaps(it) }
            if (row.any { it !== hit && (it.interactive || !(hit.contains(it) ||
                    (it.info.scrollable && it.contains(hit)))) }) return null
            val label = hit.info.label.takeIf { it.isNotBlank() }
                ?: row.firstOrNull { hit.contains(it) && it.info.label.isNotBlank() }?.info?.label ?: return null
            if (items.any { !hit.contains(it) && it.info.label == label }) return null
            return row
        }
    }
}

internal class UiSnapshot(
    val windowId: Int, val description: String, val elements: List<UiElement>, val incomplete: Boolean = false,
    val actionScope: UiActionScope? = null
) {
    fun matches(other: UiSnapshot?) = other != null && windowId == other.windowId &&
        description == other.description && incomplete == other.incomplete && elements.size == other.elements.size &&
        elements.indices.all { i -> UiHit(elements[i]) == UiHit(other.elements[i]) }

    fun sameActionTarget(other: UiSnapshot, step: DisplayStep): Boolean {
        if (actionScope == null || actionScope != other.actionScope || windowId < 0 ||
            windowId != other.windowId || incomplete || other.incomplete) return false
        val before = UiHit.target(elements.map(::UiHit), step) ?: return false
        return before == UiHit.target(other.elements.map(::UiHit), step)
    }

    fun find(step: DisplayStep): UiElement? {
        val input = step.kind in listOf("type", "replace", "enter")
        return elements.asSequence().filter {
            when {
                input -> it.focused && it.info.editable
                !it.bounds.contains(step.x, step.y) -> false
                step.kind == "swipe" -> it.info.scrollable
                step.kind == "hold" -> it.longClickable
                else -> it.clickable || it.info.editable
            }
        }.minByOrNull { it.bounds.width() * it.bounds.height() }
    }

    // Decide before dispatch. A failed accessibility action is never retried as a tap.
    fun canPerform(step: DisplayStep): Boolean {
        val action = when (step.kind) {
            "tap" -> AccessibilityNodeInfo.ACTION_CLICK
            "hold" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
            "swipe" -> {
                if (kotlin.math.abs(step.endY - step.y) <= kotlin.math.abs(step.endX - step.x)) return false
                if (step.endY < step.y) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            else -> return false
        }
        return find(step)?.node?.actionList?.any { it.id == action } == true
    }

    fun target(step: DisplayStep, coordinateOnly: Boolean = false): TargetInfo? {
        // Keep visible labels for review even if only Porter can perform this gesture.
        val target = find(step) ?: if (coordinateOnly && step.kind in setOf("tap", "hold")) {
            elements.filter { it.bounds.contains(step.x, step.y) && (it.info.label.isNotBlank() || it.info.toggle) }
                .minByOrNull { it.bounds.width() * it.bounds.height() }
        } else null
        if (target == null) return null
        if (step.kind == "swipe") return target.info
        val labels = elements.asSequence().filter { target.bounds.contains(it.bounds) }
            .map { it.info.label }.filter { it.isNotBlank() }.distinct().take(6).joinToString(" ")
        return target.info.copy(label = labels)
    }
}

/** Shared by the accessibility service and Porter's scoped, read-only tree collector. */
internal object UiTrees {
    const val MAX_NODES = 200
    const val MAX_TEXT = 8000
    const val MAX_LABEL = 512

    // Restrict only target-only comparisons. A keyboard or dialog must not prevent
    // ordinary observation and verification of an unchanged full snapshot.
    private fun unobscured(window: AccessibilityWindowInfo, windows: List<AccessibilityWindowInfo>,
                           area: Rect): Boolean {
        if (window.isInPictureInPictureMode || window.childCount > 0) return false
        val visible = Region().also(window::getRegionInScreen)
        if (!visible.op(area, Region.Op.INTERSECT) || !visible.isRect || visible.bounds != area) return false
        return windows.none { other ->
            other.id != window.id && other.layer >= window.layer &&
                Rect.intersects(area, Rect().also(other::getBoundsInScreen))
        }
    }

    fun read(root: AccessibilityNodeInfo, displayId: Int, pkg: String, phoneArea: Rect? = null,
             appWindow: Rect? = null, windows: List<AccessibilityWindowInfo>? = null): UiSnapshot? {
        if (displayId < 0 || pkg.isBlank() || root.packageName?.toString() != pkg) return null
        if (displayId > 0 && (phoneArea != null || appWindow != null)) throw PlanFailure("scope")
        val area = Rect(0, 0, IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT)
        val focused = if (windows != null) {
            val window = windows.singleOrNull { it.isFocused } ?: return null
            if (window.id != root.windowId || window.displayId != displayId ||
                window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
            window
        } else null
        // Only a verified full-display window has the same origin as the preview surface.
        // Dialogs and letterboxed apps still need their actual screen coordinates.
        val fullWindow = displayId > 0 && focused != null && Rect().also(focused::getBoundsInScreen) == area
        if (appWindow != null && phoneArea != null && !appWindow.contains(phoneArea))
            throw PlanFailure("scope")
        fun bounds(node: AccessibilityNodeInfo, out: Rect) {
            // Service nodes can report changing screen offsets even on a stationary app.
            // Use one verified window origin for the entire tree. Porter's shell reader
            // already reports display coordinates and has no appWindow argument.
            if (Build.VERSION.SDK_INT >= 34 && (fullWindow ||
                    (displayId == 0 && (phoneArea == null || appWindow != null)))) {
                node.getBoundsInWindow(out)
                // Some virtual WebView nodes expose only screen bounds. Their coordinate
                // origin is identical only for a verified full-size virtual window.
                if (fullWindow && out.isEmpty) node.getBoundsInScreen(out)
                if (appWindow != null) out.offset(appWindow.left, appWindow.top)
            } else node.getBoundsInScreen(out)
        }
        if (displayId == 0) {
            bounds(root, area)
            if (area.isEmpty) return null
            if (phoneArea != null) {
                // Use identical normalization for labels, the cropped image and physical gestures.
                if (phoneArea.isEmpty || !Rect.intersects(area, phoneArea)) throw PlanFailure("scope")
                area.set(phoneArea)
            }
        }
        var clearTarget = (fullWindow || phoneArea != null) && root.isVisibleToUser &&
            focused != null && windows != null && unobscured(focused, windows, area)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val elements = mutableListOf<UiElement>()
        val result = StringBuilder()
        var remaining = MAX_NODES
        var incomplete = false
        while (queue.isNotEmpty() && remaining-- > 0 && result.length < MAX_TEXT) {
            val node = queue.removeFirst()
            // Older releases have no service-wide cache invalidation API.
            if (displayId > 0 && Build.VERSION.SDK_INT < 33 && !node.refresh()) return null
            if (node.packageName?.toString() != pkg || node.windowId != root.windowId) {
                clearTarget = false
                continue
            }
            if (node.isPassword && node.isVisibleToUser) throw PlanFailure("sensitive")
            if (node.isVisibleToUser && !node.isEnabled) clearTarget = false
            if (node.isVisibleToUser && node.isEnabled) {
                val raw = if (node.isEditable) node.hintText else node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription
                val label = raw?.take(MAX_LABEL)?.toString()?.replace('\n', ' ')?.takeIf { it.isNotBlank() }.orEmpty()
                if ((raw?.length ?: 0) > MAX_LABEL) incomplete = true
                val role = node.className?.toString()?.substringAfterLast('.').orEmpty().take(96)
                when (role) {
                    "Dialog", "PopupWindow" -> clearTarget = false
                    "WebView", "SurfaceView", "TextureView", "VideoView" -> incomplete = true
                    "ImageView" -> {
                        val image = Rect().also { bounds(node, it) }
                        if (image.width() > area.width() / 4 && image.height() > area.height() / 10)
                            incomplete = true
                    }
                }
                if (label.isNotBlank() || node.isClickable || node.isLongClickable || node.isEditable || node.isScrollable) {
                    val r = Rect()
                    bounds(node, r)
                    if (r.intersect(area)) {
                        r.offset(-area.left, -area.top)
                        r.set(r.left * 720 / area.width(), r.top * 1280 / area.height(),
                            r.right * 720 / area.width(), r.bottom * 1280 / area.height())
                        elements.add(UiElement(r, TargetInfo(label, node.isEditable, node.isScrollable, node.isCheckable),
                            node.isClickable, node.isFocused, node, node.isChecked, node.isLongClickable,
                            role, node.isSelected))
                        result.append(role)
                            .append(" (${r.centerX()},${r.centerY()})")
                        if (node.isClickable) result.append(" • tap")
                        if (node.isLongClickable) result.append(" • hold")
                        if (node.isScrollable) result.append(" • scroll")
                        if (node.isEditable) result.append(if (node.isFocused) " • input focused" else " • input")
                        if (node.isCheckable) result.append(if (node.isChecked) " • checked" else " • unchecked")
                        if (label.isNotBlank()) result.append(" ").append(label)
                        result.appendLine()
                    }
                }
            }
            val children = minOf(node.childCount, (remaining - queue.size).coerceAtLeast(0))
            if (children < node.childCount) incomplete = true
            repeat(children) { i ->
                val child = node.getChild(i)
                if (child != null) queue.addLast(child) else clearTarget = false
            }
        }
        if (elements.isEmpty()) return null
        return UiSnapshot(root.windowId, result.toString().trim(), elements, incomplete || queue.isNotEmpty(),
            if (clearTarget) UiActionScope(displayId, pkg, phoneArea?.let { Rect(it) }) else null)
    }
}

/** On-demand only. No event recording and no global coordinate injection on the phone. */
class PreviewAccessibility : AccessibilityService() {
    override fun onServiceConnected() { current.value = this }

    override fun onUnbind(intent: Intent?): Boolean {
        current.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        current.compareAndSet(this, null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun permitted(displayId: Int, pkg: String) = when {
        displayId < 0 -> false
        displayId == 0 -> RunSession.ownsPhone(pkg)
        else -> unlocked() || RunSession.ownsVirtual(displayId, pkg)
    }

    private fun root(displayId: Int, pkg: String, windows: List<AccessibilityWindowInfo>? = null): AccessibilityNodeInfo? {
        if (!permitted(displayId, pkg)) return null
        val window = (windows ?: windowsOnAllDisplays[displayId])?.singleOrNull { it.isFocused } ?: return null
        if (window.displayId != displayId || window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
        return window.root?.takeIf { it.windowId == window.id && it.packageName?.toString() == pkg }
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

    internal fun snapshot(displayId: Int, pkg: String, region: PhoneRegion? = null): UiSnapshot? {
        // Focus polling can prefetch nodes while the launch animation is still running.
        // A repeated read from the service's cache cannot establish screen stability.
        if (!permitted(displayId, pkg)) return null
        if (Build.VERSION.SDK_INT >= 33 && isCacheEnabled && !clearCache()) return null
        val windows = windowsOnAllDisplays[displayId] ?: return null
        val root = root(displayId, pkg, windows) ?: return null
        return UiTrees.read(root, displayId, pkg, region?.crop, region?.window, windows)
    }

    internal fun performOnTarget(displayId: Int, pkg: String, previous: UiSnapshot, step: DisplayStep,
                                 phoneArea: PhoneRegion? = null): Boolean {
        fun ownsTarget() = if (displayId == 0) RunSession.ownsPhone(pkg)
            else RunSession.ownsVirtual(displayId, pkg)
        if (!ownsTarget() || (displayId != 0 && (phoneArea != null || !previous.canPerform(step)))) return false
        val now = snapshot(displayId, pkg, phoneArea) ?: return false
        // A live counter elsewhere must not invalidate a freshly verified node.
        val oldTarget = previous.find(step) ?: return false
        val newTarget = now.find(step) ?: return false
        if (previous.windowId != now.windowId || UiHit(oldTarget) != UiHit(newTarget) ||
            previous.target(step) != now.target(step)) return false
        val node = newTarget.node ?: return false
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || node.isPassword ||
            node.packageName?.toString() != pkg || node.windowId != now.windowId || !ownsTarget()) return false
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
        private val current = MutableStateFlow<PreviewAccessibility?>(null)
        internal val connection = current.asStateFlow()
        internal val connected: PreviewAccessibility? get() = current.value
    }
}
