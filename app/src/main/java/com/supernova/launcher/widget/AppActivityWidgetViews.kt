package com.supernova.launcher.widget

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.drawable.toBitmap
import com.supernova.launcher.R
import com.supernova.launcher.data.AppCatalog
import com.supernova.launcher.data.LaunchableApp
import kotlin.math.roundToInt

internal class AppActivityWidgetViews(private val context: Context, private val catalog: AppCatalog) {
    fun render(
        title: Int,
        sizes: AppActivityWidgetSizes,
        apps: List<LaunchableApp>,
        icons: MutableMap<LaunchableApp, Bitmap>
    ): RemoteViews {
        val tiles = apps.map { app ->
            val icon = icons.getOrPut(app) { bitmap(app) }
            tile(app, icon)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sizes.exact.isNotEmpty()) {
            return RemoteViews(sizes.exact.mapValues { grid(title, it.value, tiles) })
        }
        val portrait = grid(title, sizes.portrait, tiles)
        return if (sizes.portrait == sizes.landscape) portrait
        else RemoteViews(grid(title, sizes.landscape, tiles), portrait)
    }

    private fun grid(title: Int, size: AppActivityGrid, tiles: List<RemoteViews>): RemoteViews =
        remote(R.layout.widget_app_activity).apply {
            setTextViewText(R.id.widget_activity_title, context.getText(title))
            setViewVisibility(R.id.widget_activity_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
            setTextViewText(
                R.id.widget_activity_empty,
                context.getText(
                    if (title == R.string.widget_new_updated_apps) R.string.widget_no_new_apps
                    else R.string.widget_no_used_apps
                )
            )
            removeAllViews(R.id.widget_activity_rows)
            tiles.take(size.capacity).chunked(size.columns).forEach { group ->
                val row = remote(R.layout.widget_app_activity_row)
                group.forEach { row.addView(R.id.widget_activity_row, it) }
                repeat(size.columns - group.size) {
                    val blank = remote(R.layout.widget_app_activity_tile)
                    blank.setViewVisibility(R.id.widget_activity_tile, View.INVISIBLE)
                    row.addView(R.id.widget_activity_row, blank)
                }
                addView(R.id.widget_activity_rows, row)
            }
        }

    private fun tile(app: LaunchableApp, icon: Bitmap): RemoteViews = remote(R.layout.widget_app_activity_tile).apply {
        setImageViewBitmap(R.id.widget_activity_icon, icon)
        setContentDescription(R.id.widget_activity_tile, app.label)
        setTextViewText(R.id.widget_activity_label, app.label)
        setViewVisibility(R.id.widget_activity_label, if (app.hideLabel) View.GONE else View.VISIBLE)
        setOnClickPendingIntent(R.id.widget_activity_tile, WidgetAppLaunchActivity.pendingIntent(context, app))
    }

    private fun bitmap(app: LaunchableApp): Bitmap {
        val pixels = (ICON_DP * context.resources.displayMetrics.density).roundToInt().coerceIn(1, MAX_ICON_PIXELS)
        val drawable = catalog.iconFor(app) ?: context.packageManager.defaultActivityIcon
        return drawable.toBitmap(pixels, pixels)
    }

    private fun remote(layout: Int): RemoteViews = RemoteViews(context.packageName, layout)

    private companion object {
        const val ICON_DP = 36
        const val MAX_ICON_PIXELS = 128
    }
}
