package com.supernova.launcher

import android.appwidget.AppWidgetManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.RemoteViews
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
        val info = AppWidgetManager.getInstance(context).installedProviders.first {
            it.provider.packageName == context.packageName
        }
        val host = SupernovaWidgetHostView(context)
        host.setAppWidget(0, info)
        host.cornerRadiusPx = context.dp(4f)
        repeat(2) {
            host.updateAppWidget(RemoteViews(context.packageName, R.layout.widget_app_activity))
            host.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(250, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, 400, 250)
            assertEquals(0f, (host.getChildAt(0).background as GradientDrawable).cornerRadius)
            assertEquals(context.dp(4f), host.cornerClip.snapshotRadius(Rect()))
        }
        host.cornerRadiusPx = 0f
        assertFalse(host.clipToOutline)
        assertEquals(0f, (host.getChildAt(0).background as GradientDrawable).cornerRadius)
        host.cornerRadiusPx = null
        assertEquals(context.resources.getDimension(R.dimen.app_activity_widget_radius),
            (host.getChildAt(0).background as GradientDrawable).cornerRadius)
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
