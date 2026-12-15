package com.supernova.launcher.widget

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
