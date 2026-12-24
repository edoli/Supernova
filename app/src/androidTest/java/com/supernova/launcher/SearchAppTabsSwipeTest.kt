package com.supernova.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.graphics.createBitmap
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.supernova.launcher.ui.FrequentAppsRowView
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.ui.SearchAppTabsView
import com.supernova.launcher.ui.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Dispatch real touch events to an isolated card. No launcher preferences or app launches.
@RunWith(AndroidJUnit4::class)
class SearchAppTabsSwipeTest {
    private class Card(rtl: Boolean) {
        val context = ContextThemeWrapper(
            InstrumentationRegistry.getInstrumentation().targetContext, R.style.Theme_Supernova
        )
        val tabs = SearchAppTabsView(context)
        val strip get() = tabs.getChildAt(0) as ViewGroup
        val viewport get() = tabs.getChildAt(1) as ViewGroup
        val visible get() = viewport.children.filter { it.visibility == View.VISIBLE }.toList()
        val picks = mutableListOf<SearchAppTab>()
        val launches = mutableListOf<SearchAppTab>()
        val menus = mutableListOf<SearchAppTab>()
        val loads = mutableListOf<SearchAppTab>()
        private var time = 0L
        private var down = 0L

        init {
            tabs.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            tabs.onPick = { picks.add(it) }
            tabs.animatePages = { false }
            bind(SearchAppTab.RECENT)
        }

        fun bind(selected: SearchAppTab) {
            val grid = SearchAppTabsView.Grid(1, Color.BLACK, 8, 2, null)
            tabs.bind(selected, grid, Color.BLUE) { tab ->
                loads.add(tab)
                if (tab == SearchAppTab.FREQUENT) emptyList() else listOf(
                    FrequentAppsRowView.Entry(tab.name, null, onLongPress = { menus.add(tab) }) { launches.add(tab) }
                )
            }
            layout()
        }

        private fun layout() {
            tabs.measure(
                View.MeasureSpec.makeMeasureSpec(context.dp(360), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            tabs.layout(0, 0, tabs.measuredWidth, tabs.measuredHeight)
        }

        fun event(action: Int, x: Float, y: Float = 0.25f) {
            // A deliberate drag, slow enough to exercise distance rather than fling velocity.
            time += 200L
            if (action == MotionEvent.ACTION_DOWN) down = time
            val event = MotionEvent.obtain(down, time, action, tabs.width * x, viewport.top + viewport.height * y, 0)
            try {
                tabs.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
            layout()
        }

        fun swipeLeft() {
            event(MotionEvent.ACTION_DOWN, 0.85f)
            event(MotionEvent.ACTION_MOVE, 0.75f)
            event(MotionEvent.ACTION_MOVE, 0.25f)
        }
    }

    private fun withCard(rtl: Boolean = false, block: Card.() -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Card(rtl).block() }
    }

    @Test
    fun pagesAndUnderlineFollowTheFingerBeforeCommittingOnce() = withCard {
        val before = tabs.height
        swipeLeft()
        assertEquals(2, visible.size)
        assertEquals(-tabs.width / 2f, visible[0].translationX, 1f)
        assertEquals(tabs.width / 2f, visible[1].translationX, 1f)
        assertTrue(picks.isEmpty())
        assertTrue(launches.isEmpty())
        val image = createBitmap(strip.width, strip.height)
        strip.draw(Canvas(image))
        assertEquals(Color.BLUE, image.getPixel(strip.getChildAt(2).left, strip.height - 1))
        event(MotionEvent.ACTION_MOVE, 0.2f)
        event(MotionEvent.ACTION_UP, 0.2f)
        assertEquals(listOf(SearchAppTab.RECENT, SearchAppTab.NEW_UPDATED), loads)
        assertEquals(listOf(SearchAppTab.NEW_UPDATED), picks)
        assertEquals(before, tabs.height)
        assertTrue(launches.isEmpty())
        val landed = visible.single() as ViewGroup
        assertEquals(0f, landed.translationX, 0f)
        val cell = landed.descendants.filterIsInstance<FrequentAppsRowView>().first().getChildAt(0)
        cell.performClick()
        cell.performLongClick()
        assertEquals(picks, launches)
        assertEquals(picks, menus)
    }

    @Test
    fun aShortDragCancelOrVerticalMoveDoesNotSwitchOrOpenAnApp() = withCard {
        event(MotionEvent.ACTION_DOWN, 0.8f)
        event(MotionEvent.ACTION_MOVE, 0.7f)
        event(MotionEvent.ACTION_MOVE, 0.55f)
        event(MotionEvent.ACTION_UP, 0.55f)
        assertEquals(0f, visible.single().translationX, 0f)
        swipeLeft()
        event(MotionEvent.ACTION_CANCEL, 0.25f)
        assertEquals(0f, visible.single().translationX, 0f)
        event(MotionEvent.ACTION_DOWN, 0.6f)
        event(MotionEvent.ACTION_MOVE, 0.55f, 0.8f)
        assertEquals(0f, visible.single().translationX, 0f)
        event(MotionEvent.ACTION_CANCEL, 0.55f)
        assertTrue(picks.isEmpty())
        assertTrue(launches.isEmpty())
    }

    @Test
    fun emptyPageAllowsDraggingAndEndsResistWithoutWrapping() = withCard {
        val before = tabs.height
        strip.getChildAt(0).performClick()
        event(MotionEvent.ACTION_DOWN, 0.1f)
        event(MotionEvent.ACTION_MOVE, 0.2f)
        event(MotionEvent.ACTION_MOVE, 0.8f)
        assertTrue(visible.single().translationX in 1f..(tabs.width * 0.2f))
        event(MotionEvent.ACTION_UP, 0.8f)
        assertEquals(listOf(SearchAppTab.FREQUENT), picks)
        assertEquals(before, tabs.height)
        swipeLeft()
        event(MotionEvent.ACTION_UP, 0.25f)
        assertEquals(SearchAppTab.RECENT, picks.last())
        strip.getChildAt(0).performClick()
        strip.getChildAt(2).performClick()
        assertEquals(SearchAppTab.NEW_UPDATED, picks.last())
        assertTrue((strip.getChildAt(2) as TextView).isSelected)
    }

    @Test
    fun rtlAndRebindingDuringADragKeepTheRightNeighbour() = withCard(rtl = true) {
        swipeLeft()
        bind(SearchAppTab.RECENT)
        assertEquals(2, visible.size)
        event(MotionEvent.ACTION_UP, 0.25f)
        assertEquals(listOf(SearchAppTab.FREQUENT), picks)
        assertEquals(0f, visible.single().translationX, 0f)
    }
}
