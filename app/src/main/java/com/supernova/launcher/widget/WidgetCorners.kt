package com.supernova.launcher.widget

import android.content.Context
import android.os.Build
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.ui.dp
import kotlin.math.roundToInt

internal object WidgetCorners {
    val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private fun systemPx(context: Context): Float? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.resources.getDimension(android.R.dimen.system_app_widget_background_radius)
        } else null

    fun systemDp(context: Context): Int =
        ((systemPx(context) ?: 0f) / context.resources.displayMetrics.density).roundToInt()

    fun px(context: Context, prefs: LauncherPrefs): Float =
        resolve(context, prefs.widgetSystemRadius, prefs.widgetCornerRadius)

    fun px(context: Context, spec: ClockSpec): Float =
        resolve(context, spec.systemRadius, spec.radius.coerceIn(0, MAX_CLOCK_RADIUS))

    private fun resolve(context: Context, system: Boolean, manual: Int): Float =
        (if (system) systemPx(context) else null) ?: context.dp(manual.toFloat())

    const val MAX_CLOCK_RADIUS = 120
}
