package com.supernova.launcher.widget

import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import androidx.core.os.BundleCompat

internal data class AppActivityGrid(val columns: Int, val rows: Int) {
    val capacity: Int get() = columns * rows

    companion object {
        private const val SIDE_PADDING_DP = 24
        private const val HEADER_DP = 44
        private const val TILE_WIDTH_DP = 54
        private const val ROW_HEIGHT_DP = 60
        private const val MAX_COLUMNS = 6
        private const val MAX_ROWS = 4
        const val MAX_APPS = MAX_COLUMNS * MAX_ROWS

        fun fit(width: Float, height: Float): AppActivityGrid = AppActivityGrid(
            ((width - SIDE_PADDING_DP) / TILE_WIDTH_DP).toInt().coerceIn(1, MAX_COLUMNS),
            ((height - HEADER_DP) / ROW_HEIGHT_DP).toInt().coerceIn(1, MAX_ROWS)
        )
    }
}

internal data class AppActivityWidgetSizes(
    val exact: Map<SizeF, AppActivityGrid>,
    val portrait: AppActivityGrid,
    val landscape: AppActivityGrid
) {
    val maxApps: Int get() = exact.values.maxOfOrNull { it.capacity } ?: maxOf(portrait.capacity, landscape.capacity)

    companion object {
        private const val DEFAULT_WIDTH_DP = 244f
        private const val DEFAULT_HEIGHT_DP = 124f

        fun from(options: Bundle): AppActivityWidgetSizes {
            val exact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                    .orEmpty().filter { it.width > 0 && it.height > 0 }
                    .associateWith { AppActivityGrid.fit(it.width, it.height) }
            } else {
                emptyMap()
            }
            val minWidth = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_WIDTH_DP)
            val minHeight = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_HEIGHT_DP)
            val maxWidth = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minWidth)
            val maxHeight = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minHeight)
            return AppActivityWidgetSizes(
                exact, AppActivityGrid.fit(minWidth, maxHeight), AppActivityGrid.fit(maxWidth, minHeight)
            )
        }

        private fun Bundle.dimension(key: String, fallback: Float): Float =
            getInt(key).takeIf { it > 0 }?.toFloat() ?: fallback
    }
}
