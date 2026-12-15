package com.supernova.launcher.widget

import android.content.Context
import android.os.Build
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.WidgetCornerMode
import com.supernova.launcher.ui.dp
import kotlin.math.roundToInt

internal object WidgetCorners {
    private const val LEGACY_RADIUS_DP = 16
    const val MAX_CLOCK_RADIUS = 120

    // Null keeps the provider's own shape. Custom zero is square for our own widgets.
    fun px(context: Context, prefs: LauncherPrefs): Float? = when (prefs.widgetCornerMode) {
        WidgetCornerMode.SYSTEM -> systemPx(context)
        WidgetCornerMode.CUSTOM -> context.dp(prefs.widgetCornerRadius.toFloat())
        WidgetCornerMode.ORIGINAL -> null
    }

    private fun systemPx(context: Context): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.resources.getDimension(android.R.dimen.system_app_widget_background_radius)
        } else context.dp(LEGACY_RADIUS_DP.toFloat())

    fun systemDp(context: Context): Int =
        (systemPx(context) / context.resources.displayMetrics.density).roundToInt()

    fun clockOverrideDp(context: Context, prefs: LauncherPrefs): Int? =
        px(context, prefs)?.let { (it / context.resources.displayMetrics.density).roundToInt() }

    fun clockDp(spec: ClockSpec, widgetRadiusDp: Int?): Int =
        if (spec.followWidgetRadius && widgetRadiusDp != null) widgetRadiusDp
        else spec.radius.coerceIn(0, MAX_CLOCK_RADIUS)
}
