package com.supernova.launcher.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.drawable.toBitmap
import com.supernova.launcher.R
import com.supernova.launcher.data.AppCatalog
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.ui.PressScale
import com.supernova.launcher.ui.dp
import kotlin.math.roundToInt

internal class AppActivityWidgetViews(private val context: Context, private val catalog: AppCatalog) {
    fun render(
        title: Int,
        sizes: AppActivityWidgetSizes,
        appearance: AppActivityAppearance,
        apps: List<LaunchableApp>,
        icons: MutableMap<Pair<LaunchableApp, Int>, Bitmap>
    ): RemoteViews {
        val fill = appearance.background
        val textColor = when {
            fill == null -> context.getColor(R.color.textPrimary)
            Color.alpha(fill) < OPAQUE_ENOUGH -> context.getColor(R.color.onWallpaper)
            else -> PressScale.contrast(fill)
        }
        fun layout(size: AppActivityGrid): RemoteViews {
            val tiles = apps.take(size.capacity).map { app ->
                val icon = icons.getOrPut(app to size.iconDp) { bitmap(app, size.iconDp) }
                tile(app, icon, appearance.labelSp, textColor)
            }
            return grid(title, size, appearance, textColor, tiles)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sizes.exact.isNotEmpty()) {
            return RemoteViews(sizes.exact.mapValues { layout(it.value) })
        }
        val portrait = layout(sizes.portrait)
        return if (sizes.portrait == sizes.landscape) portrait
        else RemoteViews(layout(sizes.landscape), portrait)
    }

    private fun grid(
        title: Int,
        size: AppActivityGrid,
        appearance: AppActivityAppearance,
        textColor: Int,
        tiles: List<RemoteViews>
    ): RemoteViews = remote(R.layout.widget_app_activity).apply {
        applyBackground(appearance.background)
        val horizontal = context.dp(size.padding.horizontal)
        val vertical = context.dp(size.padding.vertical)
        setViewPadding(android.R.id.background, horizontal, vertical, horizontal, vertical)
        setTextViewText(R.id.widget_activity_title, context.getText(title))
        setTextColor(R.id.widget_activity_title, textColor)
        setViewVisibility(R.id.widget_activity_title, if (appearance.showTitle) View.VISIBLE else View.GONE)
        setViewVisibility(R.id.widget_activity_empty, if (tiles.isEmpty()) View.VISIBLE else View.GONE)
        setTextColor(
            R.id.widget_activity_empty,
            if (appearance.background == null) context.getColor(R.color.textSecondary) else textColor
        )
        setTextViewText(
            R.id.widget_activity_empty,
            context.getText(
                if (title == R.string.widget_new_updated_apps) R.string.widget_no_new_apps
                else R.string.widget_no_used_apps
            )
        )
        removeAllViews(R.id.widget_activity_rows)
        tiles.chunked(size.columns).forEach { group ->
            val row = remote(R.layout.widget_app_activity_row)
            row.setInt(R.id.widget_activity_row, "setMinimumHeight", context.dp(size.rowDp))
            group.forEach { row.addView(R.id.widget_activity_row, it) }
            repeat(size.columns - group.size) {
                val blank = remote(R.layout.widget_app_activity_tile)
                blank.setViewVisibility(R.id.widget_activity_tile, View.INVISIBLE)
                row.addView(R.id.widget_activity_row, blank)
            }
            addView(R.id.widget_activity_rows, row)
        }
    }

    private fun RemoteViews.applyBackground(fill: Int?) {
        val background = android.R.id.background
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setColorStateList(background, "setBackgroundTintList", fill?.let(ColorStateList::valueOf))
        } else if (fill == null) {
            setInt(background, "setBackgroundResource", R.drawable.app_activity_widget_background)
        } else {
            setInt(background, "setBackgroundColor", fill)
        }
    }

    private fun tile(app: LaunchableApp, icon: Bitmap, labelSp: Int, textColor: Int): RemoteViews =
        remote(R.layout.widget_app_activity_tile).apply {
            setImageViewBitmap(R.id.widget_activity_icon, icon)
            setContentDescription(R.id.widget_activity_tile, app.label)
            setTextViewText(R.id.widget_activity_label, app.label)
            setTextViewTextSize(R.id.widget_activity_label, TypedValue.COMPLEX_UNIT_SP, labelSp.toFloat())
            setTextColor(R.id.widget_activity_label, textColor)
            setViewVisibility(R.id.widget_activity_label, if (app.hideLabel) View.GONE else View.VISIBLE)
            setOnClickPendingIntent(R.id.widget_activity_tile, WidgetAppLaunchActivity.pendingIntent(context, app))
        }

    private fun bitmap(app: LaunchableApp, iconDp: Int): Bitmap {
        val pixels = context.dp(iconDp).coerceIn(1, MAX_ICON_PIXELS)
        val drawable = catalog.iconFor(app) ?: context.packageManager.defaultActivityIcon
        val bitmap = drawable.toBitmap(pixels, pixels)
        // ImageView uses the bitmap's intrinsic dp size even when clamped
        // to a smaller bitmap for the RemoteViews binder transaction.
        val density = (pixels * DisplayMetrics.DENSITY_DEFAULT.toFloat() / iconDp).roundToInt()
        return if (bitmap.density == density) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, false).apply { this.density = density }
    }

    private fun remote(layout: Int): RemoteViews = RemoteViews(context.packageName, layout)

    private companion object {
        const val MAX_ICON_PIXELS = 128
        const val OPAQUE_ENOUGH = 128
    }
}
