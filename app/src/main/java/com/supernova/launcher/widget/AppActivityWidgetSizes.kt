package com.supernova.launcher.widget

import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.SizeF
import android.util.TypedValue
import androidx.core.os.BundleCompat
import kotlin.math.ceil

internal data class AppActivityGrid(
    val columns: Int,
    val rows: Int,
    val rowDp: Int,
    val iconDp: Int,
    val padding: AppActivityPadding
) {
    val capacity: Int get() = columns * rows

    companion object {
        private const val TITLE_DP = 24
        private const val MIN_ICON_ROOM_DP = 20
        private const val MIN_TILE_DP = 48
        private const val ICON_COLUMN_PADDING_DP = 18
        private const val ICON_EDGE_PADDING_DP = 4
        private const val LABEL_LINE_HEIGHT = 1.25f
        private const val LABEL_PADDING_DP = 10
        private const val MAX_COLUMNS = 6
        private const val MAX_ROWS = 4
        const val MAX_APPS = MAX_COLUMNS * MAX_ROWS

        fun fit(width: Float, height: Float, appearance: AppActivityAppearance, labelDp: Float): AppActivityGrid {
            val title = if (appearance.showTitle) TITLE_DP else 0
            val labelSpace = ceil(labelDp * LABEL_LINE_HEIGHT).toInt() + LABEL_PADDING_DP
            val padding = appearance.padding.fit(
                width.toInt() - MIN_ICON_ROOM_DP - ICON_EDGE_PADDING_DP,
                height.toInt() - title - labelSpace - MIN_ICON_ROOM_DP
            )
            val availableWidth = (width - 2 * padding.horizontal).toInt().coerceAtLeast(1)
            val availableHeight = (height - 2 * padding.vertical - title).toInt().coerceAtLeast(1)
            val icon = minOf(
                appearance.iconDp,
                (availableWidth - ICON_EDGE_PADDING_DP).coerceAtLeast(1),
                (availableHeight - labelSpace).coerceAtLeast(1)
            )
            val row = (icon + labelSpace).coerceAtLeast(MIN_TILE_DP).coerceAtMost(availableHeight)
            val column = (icon + ICON_COLUMN_PADDING_DP).coerceAtLeast(MIN_TILE_DP)
            val columns = (availableWidth / column).coerceIn(1, MAX_COLUMNS)
            val rows = (availableHeight / row).coerceIn(1, MAX_ROWS)
            return AppActivityGrid(columns, rows, row, icon, padding)
        }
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

        fun from(options: Bundle, appearance: AppActivityAppearance, metrics: DisplayMetrics): AppActivityWidgetSizes {
            val labelDp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, appearance.labelSp.toFloat(), metrics) /
                metrics.density
            val exact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                    .orEmpty().filter { it.width > 0 && it.height > 0 }
                    .associateWith { AppActivityGrid.fit(it.width, it.height, appearance, labelDp) }
            } else {
                emptyMap()
            }
            val minWidth = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_WIDTH_DP)
            val minHeight = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_HEIGHT_DP)
            val maxWidth = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minWidth)
            val maxHeight = options.dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minHeight)
            return AppActivityWidgetSizes(
                exact,
                AppActivityGrid.fit(minWidth, maxHeight, appearance, labelDp),
                AppActivityGrid.fit(maxWidth, minHeight, appearance, labelDp)
            )
        }

        private fun Bundle.dimension(key: String, fallback: Float): Float =
            getInt(key).takeIf { it > 0 }?.toFloat() ?: fallback
    }
}
