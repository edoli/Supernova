package com.supernova.launcher.ui

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

// WINDOW mode's floating search card, fitted around its pill so the pill
// sits centred in a card with no rows (#560).
internal object SearchWindowFit {
    // Apply the status bar inset and the user's gap outside the card.
    // Reset the margin to zero when returning to full-screen search.
    fun placeTop(card: View, top: Int): Int {
        val params = card.layoutParams as? ViewGroup.MarginLayoutParams ?: return top
        if (params.topMargin != top) {
            params.topMargin = top
            card.layoutParams = params
        }
        return top
    }

    // The last row's own spacing already sits under it, and the card ends
    // rowsFoot below, near its side margins. A card with no rows (every
    // zero-state list off) ends as far under the pill as it starts above it.
    fun fitFoot(results: RecyclerView, pill: View, rowsFoot: Int) {
        val gaps = pill.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val empty = (results.adapter?.itemCount ?: 0) == 0
        val foot = if (empty) (gaps.topMargin - gaps.bottomMargin).coerceAtLeast(0) else rowsFoot
        if (results.paddingBottom != foot) results.setPadding(0, 0, 0, foot)
    }

    // Runs [action] whenever the list may have gained or lost its rows.
    fun onRowCountChange(adapter: RecyclerView.Adapter<*>, action: () -> Unit) {
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() = action()

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = action()

            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = action()
        })
    }
}
