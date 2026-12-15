package com.supernova.launcher

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.supernova.launcher.data.ItemType
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.data.LauncherItem
import com.supernova.launcher.data.LauncherModel
import com.supernova.launcher.data.RestoredWidgets
import com.supernova.launcher.feed.FeedCard
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.ui.dp
import com.supernova.launcher.widget.ActivityContent
import com.supernova.launcher.widget.AppActivityAppearance
import com.supernova.launcher.widget.AppActivitySpec
import com.supernova.launcher.widget.AppActivityView
import com.supernova.launcher.widget.nativeActivityWidgets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeActivityWidgetTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun oldPlacementsKeepSizeAndStyleAndNeedNoAndroidRebind() {
        val prefs = context.getSharedPreferences("app_activity_widget_appearance", Context.MODE_PRIVATE)
        val look = AppActivityAppearance(showTitle = false, iconDp = 44, background = 0)
        val id = -19453
        val old = prefs.getString(id.toString(), null)
        val provider = "com.supernova.launcher/com.supernova.launcher.widget."
        val recent = LauncherItem(
            id = "recent", itemType = ItemType.WIDGET, page = 2, spanX = 4, spanY = 3,
            appWidgetId = id, widgetProvider = provider + "RecentAppsWidget"
        )
        val other = recent.copy(id = "other", widgetProvider = "other/other.Widget", appWidgetId = 7)
        val card = FeedCard("frequent", featuredType = "WIDGET", widgetProvider = provider + "FrequentAppsWidget")
        try {
            prefs.edit().putString(id.toString(), look.encode()).apply()
            val model = LauncherModel(items = listOf(recent, other), feedCards = listOf(card))
                .nativeActivityWidgets(context)
            val native = model.items.first()
            assertEquals(recent.copy(
                appWidgetId = null, widgetProvider = null,
                activityWidget = AppActivitySpec(SearchAppTab.RECENT, look)
            ), native)
            assertEquals(other, model.items.last())
            assertEquals(SearchAppTab.FREQUENT, model.feedCards.single().activityWidget?.tab)
            assertNull(model.feedCards.single().widgetProvider)
            assertEquals(0, RestoredWidgets.needingRebind(model))
            assertEquals(model, Json.decodeFromString<LauncherModel>(Json.encodeToString(model)))
        } finally {
            prefs.edit().putString(id.toString(), old).apply()
        }
    }

    @Test
    fun nativeGridReusesTilesAndLaunchesTheCurrentAppAfterReorder() {
        val apps = List(12) { LaunchableApp(context.packageName, LauncherActivity::class.java.name, "App $it") }
        val updates = MutableStateFlow(ActivityContent(apps, 1))
        ActivityScenario.launch(LauncherActivity::class.java).use { scenario ->
            lateinit var grid: AppActivityView
            lateinit var first: android.view.View
            var clicked: LaunchableApp? = null
            var held = false
            scenario.onActivity { activity ->
                grid = AppActivityView(activity, AppActivitySpec(SearchAppTab.NEW_UPDATED), updates,
                    context.appGraph.catalog) { app, _ -> clicked = app }
                grid.setOnLongClickListener { held = true; true }
                activity.addContentView(grid, android.view.ViewGroup.LayoutParams(activity.dp(244), activity.dp(180)))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val rows = grid.findViewById<LinearLayout>(R.id.widget_activity_rows)
                assertTrue(rows.childCount >= 2)
                first = (rows.getChildAt(0) as LinearLayout).getChildAt(0)
                assertEquals("App 0", first.findViewById<TextView>(R.id.widget_activity_label).text.toString())
                updates.value = ActivityContent(apps.reversed(), 1)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val rows = grid.findViewById<LinearLayout>(R.id.widget_activity_rows)
                assertSame(first, (rows.getChildAt(0) as LinearLayout).getChildAt(0))
                first.performClick()
                assertEquals(apps.last(), clicked)
                first.performLongClick()
                assertTrue(held)
                grid.layoutParams = grid.layoutParams.apply { width = context.dp(122) }
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val rows = grid.findViewById<LinearLayout>(R.id.widget_activity_rows)
                assertEquals(1, (rows.getChildAt(0) as LinearLayout).childCount)
                updates.value = ActivityContent(emptyList(), 1)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals(0, grid.findViewById<LinearLayout>(R.id.widget_activity_rows).childCount)
                assertTrue(grid.findViewById<TextView>(R.id.widget_activity_empty).isShown)
            }
        }
    }
}
