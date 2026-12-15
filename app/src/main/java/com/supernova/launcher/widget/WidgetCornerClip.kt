package com.supernova.launcher.widget

import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import com.supernova.launcher.R

// One outline and two reusable rectangles per host. Layout resolves the
// geometry. Neither animation frames nor drag captures traverse the tree.
internal class WidgetCornerClip(private val host: SupernovaWidgetHostView) : ViewOutlineProvider() {
    val backgrounds = WidgetBackgroundResolver()
    private val candidate = Rect()
    private val bounds = Rect()
    private var radius = 0f

    val pinned: Boolean get() = radius > 0f || host.squareCorners || host.cardInset.inUse

    fun update(force: Boolean = false) {
        updateActivityBackground()
        val requested = host.cornerRadiusPx ?: 0f
        if (host.squareCorners || requested <= 0f || !backgrounds.resolve(host, candidate)) candidate.setEmpty()
        val effective = if (candidate.isEmpty) 0f else requested
        if (!force && candidate == bounds && radius == effective) return
        bounds.set(candidate)
        radius = effective
        applyOutline()
    }

    // Only our own widgets have a known rounded drawable we can flatten.
    // The provider still sends its original rounded XML to other launchers.
    private fun updateActivityBackground() {
        val root = host.getChildAt(0) ?: return
        if (root.id == android.R.id.background &&
            host.appWidgetInfo?.provider?.packageName == host.context.packageName
        ) {
            val shape = root.background as? GradientDrawable ?: return
            val original = host.cornerRadiusPx == null && !host.squareCorners
            val target = if (original) host.resources.getDimension(R.dimen.app_activity_widget_radius) else 0f
            if (shape.cornerRadius != target) (shape.mutate() as GradientDrawable).cornerRadius = target
        }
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
