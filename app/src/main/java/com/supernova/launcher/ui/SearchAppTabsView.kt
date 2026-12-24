package com.supernova.launcher.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.isVisible
import com.supernova.launcher.R
import com.supernova.launcher.data.Pref
import kotlin.math.abs
import kotlin.math.sign

// Only the app rows slide. The labels, search field and history stay put.
internal class SearchAppTabsView(context: Context) : LinearLayout(context) {
    class Grid(
        val columns: Int,
        val textColor: Int,
        val sidePaddingDp: Int,
        rowCount: Int,
        val look: FrequentAppsRowView.CellLook?
    ) {
        val rows = rowCount.coerceIn(Pref.SEARCH_APP_ACTIVITY_ROWS)
        val capacity = rows * columns.coerceAtLeast(1)
    }

    var onPick: (SearchAppTab) -> Unit = {}
    var animatePages: () -> Boolean = { true }

    private val strip = SearchTabStrip(context, ::tap)
    private var current = SearchTabPage(context)
    private var incoming = SearchTabPage(context)
    private val pages = Pages()
    private val drag = TabSwipeDrag({ current }, pages)
    private var selected = SearchAppTab.RECENT
    private var preview: SearchAppTab? = null
    private var tapped: SearchAppTab? = null
    private val direction get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
    private lateinit var bindPage: (SearchTabPage, SearchAppTab) -> Unit

    init {
        orientation = VERTICAL
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val viewport = FrameLayout(context)
        incoming.isVisible = false
        for (page in listOf(current, incoming)) {
            viewport.addView(page, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(viewport, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(
        tab: SearchAppTab,
        grid: Grid,
        accent: Int,
        apps: (SearchAppTab) -> List<FrequentAppsRowView.Entry>
    ) {
        // A late history load may rebind the same row during a swipe.
        if (tab != selected) reset()
        selected = tab
        bindPage = { page, target -> page.bind(grid, apps(target)) }
        bindPage(current, selected)
        preview?.let { bindPage(incoming, it) }
        strip.bind(grid, accent)
        pages.onOffset(current.translationX)
    }

    private fun tap(tab: SearchAppTab) {
        drag.settle?.end()
        if (tab == selected || drag.isDragging) return
        // A tap can skip the middle tab. Bring just the requested page in.
        tapped = tab
        drag.slide((tab.ordinal - selected.ordinal).sign * direction)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // Finish before hit testing so a quick second swipe starts on the new page.
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) drag.settle?.end()
        return drag.intercept(this, ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // On empty rows there is no child touch target, so moves arrive here directly.
        if (drag.isDragging) {
            drag.touch(ev)
        } else if (ev.actionMasked != MotionEvent.ACTION_DOWN) {
            drag.intercept(this, ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP) performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private inner class Pages : TabSwipeDrag.Host {
        override fun swipeable() = current.width > 0

        override fun animate() = animatePages()

        private fun neighbour(delta: Int) = SearchAppTab.entries.getOrNull(selected.ordinal + delta * direction)

        override fun hasTab(delta: Int) = neighbour(delta) != null

        override fun onOffset(offset: Float) {
            val side = if (offset < 0f) 1 else -1
            val next = if (offset == 0f) null else tapped ?: neighbour(side)
            if (next != null) {
                // Populate once on entering a side, never on each animation frame.
                if (preview != next) {
                    bindPage(incoming, next)
                    preview = next
                }
                incoming.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                incoming.translationX = side * current.width + offset
            }
            incoming.isVisible = next != null
            val progress = (abs(offset) / current.width.coerceAtLeast(1)).coerceAtMost(1f)
            strip.indicate(selected, next ?: selected, progress)
        }

        override fun onLanded(delta: Int) {
            val target = tapped ?: neighbour(delta) ?: return
            // The incoming grid is already laid out, with real click and menu handlers.
            if (preview != target) bindPage(incoming, target)
            val outgoing = current
            current = incoming
            incoming = outgoing
            current.translationX = 0f
            current.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
            current.isVisible = true
            selected = target
            onMoving(false)
            onPick(target)
        }

        override fun onMoving(moving: Boolean) {
            if (!moving) {
                tapped = null
                preview = null
                incoming.isVisible = false
                strip.indicate(selected, selected, 0f)
            }
        }
    }

    private fun reset() {
        drag.reset()
        pages.onMoving(false)
    }

    override fun onDetachedFromWindow() {
        reset()
        super.onDetachedFromWindow()
    }
}

// Every page reserves all configured rows, even when it has no apps.
private class SearchTabPage(context: Context) : FrameLayout(context) {
    private val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val empty = TextView(context).apply {
        setText(R.string.search_app_activity_empty)
        gravity = Gravity.CENTER
    }
    private val rows = mutableListOf<FrequentAppsRowView>()

    init {
        addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun bind(style: SearchAppTabsView.Grid, apps: List<FrequentAppsRowView.Entry>) {
        while (rows.size > style.rows) grid.removeView(rows.removeAt(rows.lastIndex))
        while (rows.size < style.rows) {
            val row = FrequentAppsRowView(context)
            rows.add(row)
            grid.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        empty.setTextColor(style.textColor)
        empty.isVisible = apps.isEmpty()
        val cut = apps.chunked(style.columns.coerceAtLeast(1))
        rows.forEachIndexed { index, row ->
            val entries = cut.getOrNull(index).orEmpty()
            val shown = entries.ifEmpty { listOf(FrequentAppsRowView.Entry(" ", null) {}) }
            row.bindLabeled(shown, style.textColor, style.columns, style.sidePaddingDp, style.look)
            row.visibility = if (entries.isEmpty()) INVISIBLE else VISIBLE
            val top = if (index == 0) row.paddingTop else 0
            val bottom = if (index == rows.lastIndex) row.paddingBottom else 0
            row.setPadding(row.paddingLeft, top, row.paddingRight, bottom)
        }
    }
}

private class SearchTabStrip(context: Context, pick: (SearchAppTab) -> Unit) : LinearLayout(context) {
    private val line = Paint()
    private val labels = SearchAppTab.entries.map { tab ->
        TextView(context).apply {
            setText(
                when (tab) {
                    SearchAppTab.FREQUENT -> R.string.search_tab_frequent
                    SearchAppTab.RECENT -> R.string.search_tab_recent
                    SearchAppTab.NEW_UPDATED -> R.string.search_tab_new_updated
                }
            )
            isAllCaps = true
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, LABEL_SP)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(LABEL_PAD_DP), 0, dp(LABEL_PAD_DP))
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            if (ripple.resourceId != 0) background = AppCompatResources.getDrawable(context, ripple.resourceId)
            setOnClickListener { pick(tab) }
        }
    }
    private var from = labels.first()
    private var to = from
    private var fraction = 0f

    init {
        orientation = HORIZONTAL
        labels.forEach { addView(it, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)) }
    }

    fun bind(grid: SearchAppTabsView.Grid, accent: Int) {
        val side = dp(grid.sidePaddingDp)
        setPadding(side, 0, side, dp(UNDERLINE_DP))
        line.color = accent
        labels.forEach { it.setTextColor(grid.textColor) }
    }

    fun indicate(selected: SearchAppTab, next: SearchAppTab, progress: Float) {
        from = labels[selected.ordinal]
        to = labels[next.ordinal]
        fraction = progress
        labels.forEach {
            it.isSelected = it == from
            it.alpha = DIM + (1f - DIM) * when (it) {
                from -> if (from == to) 1f else 1f - progress
                to -> progress
                else -> 0f
            }
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // Actual cell edges account for side padding, rounding and RTL.
        val left = from.left + (to.left - from.left) * fraction
        val right = from.right + (to.right - from.right) * fraction
        canvas.drawRect(left, (height - paddingBottom).toFloat(), right, height.toFloat(), line)
    }

    private companion object {
        const val LABEL_SP = 14f
        const val LABEL_PAD_DP = 14
        const val UNDERLINE_DP = 3
        const val DIM = 0.6f
    }
}
