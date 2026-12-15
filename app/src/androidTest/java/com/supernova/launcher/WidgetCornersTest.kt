package com.supernova.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.widget.AppActivityView
import com.supernova.launcher.widget.AppActivitySpec
import kotlinx.coroutines.flow.emptyFlow
import android.graphics.Outline
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.widget.FrameLayout
import android.widget.ListView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.WidgetCornerMode
import com.supernova.launcher.ui.dp
import com.supernova.launcher.widget.SupernovaWidgetHostView
import com.supernova.launcher.widget.WidgetBackgroundResolver
import com.supernova.launcher.widget.WidgetCorners
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetCornersTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun systemCustomAndOriginalAreDistinct() {
        val prefs = LauncherPrefs(widgetCornerRadius = 0)
        val system = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.resources.getDimension(android.R.dimen.system_app_widget_background_radius)
        } else context.dp(16f)
        assertEquals(system, WidgetCorners.px(context, prefs))
        assertEquals(0f, WidgetCorners.px(context, prefs.copy(widgetCornerMode = WidgetCornerMode.CUSTOM)))
        assertNull(WidgetCorners.px(context, prefs.copy(widgetCornerMode = WidgetCornerMode.ORIGINAL)))
    }

    @Test
    fun insetBackgroundTracksResizeAndRespectsSelfClipping() = instrumentation.runOnMainSync {
        val host = SupernovaWidgetHostView(context)
        val root = FrameLayout(context)
        val panel = View(context).apply { id = android.R.id.background }
        root.addView(panel, FrameLayout.LayoutParams(-1, -1).apply { setMargins(12, 8, 10, 5) })
        host.addView(root, FrameLayout.LayoutParams(-1, -1))
        host.cornerRadiusPx = 24f
        fun layout(width: Int) {
            host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, width, 100)
        }
        layout(200)
        val outline = Outline()
        host.outlineProvider.getOutline(host, outline)
        val rect = Rect()
        assertTrue(host.clipToOutline)
        assertTrue(outline.getRect(rect))
        assertEquals(Rect(12, 8, 190, 95), rect)
        layout(260)
        assertEquals(24f, host.cornerClip.snapshotRadius(rect))
        assertEquals(Rect(12, 8, 250, 95), rect)
        panel.clipToOutline = true
        host.cornerRadiusPx = 16f
        assertFalse(host.clipToOutline)
        assertEquals(0f, host.cornerClip.snapshotRadius(rect))
        panel.clipToOutline = false
        host.cornerRadiusPx = 12f
        assertTrue(host.clipToOutline)
        host.squareCorners = true
        host.cardInset = SupernovaWidgetHostView.CardInset(4f, 6f, 8f)
        host.outlineProvider.getOutline(host, outline)
        assertTrue(outline.getRect(rect))
        assertEquals(Rect(4, 6, 256, 94), rect)
        assertEquals(8f, outline.radius)
        host.cardInset = SupernovaWidgetHostView.CardInset()
        host.squareCorners = false
        host.cornerRadiusPx = null
        assertFalse(host.clipToOutline)
    }

    @Test
    fun activityWidgetCanShrinkBelowItsOwnRadiusAndRestoreIt() = instrumentation.runOnMainSync {
        val view = AppActivityView(context, AppActivitySpec(SearchAppTab.RECENT), emptyFlow(), context.appGraph.catalog) { _, _ -> }
        val plate = view.getChildAt(0).background as GradientDrawable
        view.cornerRadiusPx = context.dp(4f)
        assertEquals(context.dp(4f), plate.cornerRadius)
        view.cornerRadiusPx = 0f
        assertEquals(0f, plate.cornerRadius)
        view.cornerRadiusPx = null
        assertEquals(context.resources.getDimension(R.dimen.app_activity_widget_radius), plate.cornerRadius)
        view.squareCorners = true
        assertEquals(0f, plate.cornerRadius)
    }

    @Test
    fun fallbackHandlesEmptyReplacedAndAmbiguousBackgrounds() = instrumentation.runOnMainSync {
        val host = FrameLayout(context)
        val root = FrameLayout(context)
        host.addView(root)
        host.layout(0, 0, 300, 300)
        root.layout(10, 20, 290, 280)
        val resolver = WidgetBackgroundResolver()
        val rect = Rect()
        assertFalse(resolver.resolve(host, rect))
        val panel = FrameLayout(context).apply { setBackgroundColor(Color.BLUE) }
        root.addView(panel)
        panel.layout(5, 10, 105, 110)
        assertTrue(resolver.resolve(host, rect))
        assertEquals(Rect(15, 30, 115, 130), rect)
        root.removeView(panel)
        repeat(2) {
            val child = View(context).apply { id = android.R.id.background }
            root.addView(child)
            child.layout(0, it * 80, 100, it * 80 + 80)
        }
        assertTrue(resolver.resolve(host, rect))
        assertEquals(Rect(10, 20, 290, 280), rect)
        root.removeAllViews()
        resolver.clear()
        val list = ListView(context)
        root.addView(list)
        list.layout(0, 0, 200, 180)
        list.setBackgroundColor(Color.GREEN)
        assertTrue(resolver.resolve(host, rect))
        assertEquals(Rect(10, 20, 210, 200), rect)
    }
}
