package com.supernova.launcher.widget

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView

// Launcher3's background selection, scoped to the widget shell. An adapter's
// recycled rows can have their own background IDs and are never the shell.
internal class WidgetBackgroundResolver {
    private var cached: View? = null
    private var duplicate = false

    fun clear() {
        cached = null
    }

    fun resolve(host: ViewGroup, out: Rect): Boolean {
        val previous = cached
        if (previous != null && bounds(previous, host, out)) return !selfClipped(previous)

        cached = null
        duplicate = false
        host.getChildAt(0)?.let { root ->
            findMarked(root)
            if (duplicate || cached == null) cached = infer(root)
        }
        val background = cached
        return background != null && bounds(background, host, out) && !selfClipped(background)
    }

    private fun selfClipped(view: View) = view.id == android.R.id.background && view.clipToOutline

    private fun findMarked(view: View) {
        if (view.visibility != View.VISIBLE) return
        if (view.id == android.R.id.background) {
            duplicate = cached != null
            cached = view
        } else if (view is ViewGroup && view !is AdapterView<*>) {
            for (i in 0 until view.childCount) {
                findMarked(view.getChildAt(i))
                if (duplicate) return
            }
        }
    }

    // The first drawing view, or the common parent of separate drawing branches.
    private fun infer(view: View): View? {
        if (view.visibility != View.VISIBLE) return null
        return when {
            !view.willNotDraw() || view.background != null || view.foreground != null -> view
            view is ViewGroup && view !is AdapterView<*> -> commonBackground(view)
            else -> null
        }
    }

    private fun commonBackground(parent: ViewGroup): View? {
        var result: View? = null
        for (i in 0 until parent.childCount) {
            val child = infer(parent.getChildAt(i))
            if (child != null) {
                if (result != null) return parent
                result = child
            }
        }
        return result
    }

    // Recheck ancestry even on a cache hit. RemoteViews can replace a subtree
    // without replacing the host child, and the same view can move on resize.
    private fun bounds(background: View, host: ViewGroup, out: Rect): Boolean {
        var view = background
        out.set(0, 0, view.width, view.height)
        while (view !== host) {
            val parent = view.parent
            if (view.visibility != View.VISIBLE || parent !is ViewGroup) return false
            out.offset(view.left - parent.scrollX, view.top - parent.scrollY)
            view = parent
        }
        return out.intersect(0, 0, host.width, host.height)
    }
}
