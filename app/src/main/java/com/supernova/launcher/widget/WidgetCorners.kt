package com.supernova.launcher.widget

import android.content.Context
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.data.LauncherItem
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.ui.dp

internal object WidgetCorners {
    fun px(context: Context, prefs: LauncherPrefs): Float =
        context.dp(prefs.widgetCornerRadius.toFloat())

    fun clockDp(spec: ClockSpec, widgetRadiusDp: Int): Int =
        if (spec.followWidgetRadius) widgetRadiusDp else spec.radius.coerceIn(0, MAX_CLOCK_RADIUS)

    // Snapshots skip a host's outline clip. Native clocks already paint their own corners.
    fun snapshotPx(context: Context, prefs: LauncherPrefs, item: LauncherItem): Float =
        if (item.clock == null) px(context, prefs) else 0f

    const val MAX_CLOCK_RADIUS = 120
}
