package com.supernova.launcher.widget

import android.graphics.Outline
import android.graphics.Rect
import android.view.View
import android.view.ViewOutlineProvider

// One outline and two reusable rectangles per host. Layout resolves the
// geometry. Neither animation frames nor drag captures traverse the tree.
internal class WidgetCornerClip(private val host: SupernovaWidgetHostView) : ViewOutlineProvider() {
    val backgrounds = WidgetBackgroundResolver()
    private val candidate = Rect()
    private val bounds = Rect()
    private var radius = 0f

    val pinned: Boolean get() = radius > 0f || host.squareCorners || host.cardInset.inUse

    fun update(force: Boolean = false) {
        val requested = host.cornerRadiusPx ?: 0f
        if (host.squareCorners || requested <= 0f || !backgrounds.resolve(host, candidate)) candidate.setEmpty()
        val effective = if (candidate.isEmpty) 0f else requested
        if (!force && candidate == bounds && radius == effective) return
        bounds.set(candidate)
        radius = effective
        applyOutline()
    }

    fun applyOutline() {
        val active = pinned
        val provider = if (active) this else BACKGROUND
        if (host.outlineProvider !== provider) host.outlineProvider = provider
        else if (active) host.invalidateOutline()
        host.clipToOutline = active
    }

    override fun getOutline(view: View, outline: Outline) {
        val inset = host.cardInset
        if (inset.inUse || host.squareCorners) {
            outline.setRoundRect(
                inset.x.toInt(), inset.y.toInt(),
                (view.width - inset.x).toInt(), (view.height - inset.y).toInt(),
                inset.radius
            )
        } else {
            outline.setRoundRect(bounds, radius)
        }
    }

    // drawToBitmap skips the hardware outline. Reuse the workspace clip.
    fun snapshotRadius(out: Rect): Float {
        out.set(bounds)
        return radius
    }
}
