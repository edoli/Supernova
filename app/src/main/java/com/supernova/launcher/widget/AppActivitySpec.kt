package com.supernova.launcher.widget

import android.content.Context
import com.supernova.launcher.R
import com.supernova.launcher.data.LauncherModel
import com.supernova.launcher.ui.SearchAppTab
import kotlinx.serialization.Serializable

@Serializable
data class AppActivitySpec(
    val tab: SearchAppTab,
    val appearance: AppActivityAppearance = AppActivityAppearance()
) {
    val title: Int get() = when (tab) {
        SearchAppTab.FREQUENT -> R.string.widget_frequent_apps
        SearchAppTab.RECENT -> R.string.widget_recent_apps
        SearchAppTab.NEW_UPDATED -> R.string.widget_new_updated_apps
    }
}

// Existing placements name the old receiver, even once Android drops its host ID.
// Fold their per-ID style into the item so copies, undo and backups are self-contained.
internal fun LauncherModel.nativeActivityWidgets(context: Context): LauncherModel {
    fun from(provider: String?, id: Int?): AppActivitySpec? {
        val tab = legacyTab(provider) ?: return null
        val raw = id?.let {
            context.getSharedPreferences("app_activity_widget_appearance", Context.MODE_PRIVATE)
                .getString(it.toString(), null)
        }
        return AppActivitySpec(tab, AppActivityAppearance.decode(raw))
    }
    if (items.none { isActivityProvider(it.widgetProvider) } &&
        feedCards.none { isActivityProvider(it.widgetProvider) }
    ) return this
    return copy(
        items = items.map { item ->
            val spec = from(item.widgetProvider, item.appWidgetId)
            if (spec == null) item else item.copy(activityWidget = spec, widgetProvider = null, appWidgetId = null)
        },
        feedCards = feedCards.map { card ->
            val spec = from(card.widgetProvider, card.appWidgetId)
            if (spec == null) card else card.copy(
                activityWidget = spec, widgetProvider = null, appWidgetId = null, featuredTarget = spec.tab.name
            )
        }
    )
}

private fun isActivityProvider(provider: String?) = provider != null &&
    (provider.startsWith("com.supernova.launcher/") || provider.startsWith("com.supernova.launcher.debug/"))

private fun legacyTab(provider: String?): SearchAppTab? {
    if (!isActivityProvider(provider)) return null
    return when (provider?.substringAfter('/')) {
        "com.supernova.launcher.widget.FrequentAppsWidget", ".widget.FrequentAppsWidget" -> SearchAppTab.FREQUENT
        "com.supernova.launcher.widget.RecentAppsWidget", ".widget.RecentAppsWidget" -> SearchAppTab.RECENT
        "com.supernova.launcher.widget.NewAndUpdatedAppsWidget", ".widget.NewAndUpdatedAppsWidget" ->
            SearchAppTab.NEW_UPDATED
        else -> null
    }
}
