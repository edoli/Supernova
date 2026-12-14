package com.supernova.launcher.ui

import androidx.annotation.StringRes
import com.supernova.launcher.R
import com.supernova.launcher.data.LabelOrder
import com.supernova.launcher.data.LaunchableApp

internal enum class AppActivityCategory(@StringRes val title: Int) {
    FREQUENT(R.string.search_app_tab_frequent),
    RECENT(R.string.search_app_tab_recent),
    NEW_AND_UPDATED(R.string.search_app_tab_new_and_updated);

    companion object {
        fun fromStored(name: String?): AppActivityCategory =
            entries.firstOrNull { it.name == name } ?: RECENT
    }
}

// What the drawer knows about how its apps get used: launch counts and the
// recently opened apps (newest first), both by app key.
class AppUsage(
    val launchCounts: Map<String, Int>,
    val recent: List<String>,
    val keyOf: (LaunchableApp) -> String
) {
    fun count(app: LaunchableApp): Int = launchCounts[keyOf(app)] ?: 0
}

// The drawer's orders: the app list by DrawerSort, the top row by how
// recently its apps were opened. Apps level on the measure keep name order (LabelOrder), so a
// list never shuffles between two opens.
object DrawerOrder {

    fun sorted(apps: List<LaunchableApp>, sort: DrawerSort, usage: AppUsage): List<LaunchableApp> =
        when (sort) {
            DrawerSort.ALPHA -> byName(apps)
            DrawerSort.ALPHA_REVERSE -> LabelOrder.sorted(apps, descending = true) { it.label }
            DrawerSort.INSTALL_DATE -> byName(apps).sortedByDescending { it.installTime }
            DrawerSort.MOST_USED -> byName(apps).sortedByDescending(usage::count)
            DrawerSort.RECENTLY_USED -> recentlyUsed(apps, usage)
        }

    // Up to `limit` apps for the row over the list: the apps opened most
    // recently. Until there is any recency to go on, the most launched
    // stand in.
    fun recentRow(apps: List<LaunchableApp>, usage: AppUsage, limit: Int): List<LaunchableApp> =
        recentlyOpened(apps, usage, limit).ifEmpty { mostUsedRow(apps, usage, limit) }

    internal fun activityApps(
        category: AppActivityCategory,
        apps: List<LaunchableApp>,
        usage: AppUsage,
        limit: Int
    ): List<LaunchableApp> = when (category) {
        AppActivityCategory.FREQUENT -> mostUsedRow(apps, usage, limit)
        AppActivityCategory.RECENT -> recentlyOpened(apps, usage, limit)
        AppActivityCategory.NEW_AND_UPDATED -> newlyInstalledOrUpdated(apps, limit)
    }

    internal fun recentlyOpened(apps: List<LaunchableApp>, usage: AppUsage, limit: Int): List<LaunchableApp> {
        if (usage.recent.isEmpty()) return emptyList()
        val byKey = apps.associateBy(usage.keyOf)
        return usage.recent.asSequence().mapNotNull(byKey::get).take(limit).toList()
    }

    // Only apps opened at least once: a never-opened app is not "most used".
    internal fun mostUsedRow(apps: List<LaunchableApp>, usage: AppUsage, limit: Int): List<LaunchableApp> =
        byName(apps.filter { usage.count(it) > 0 }).sortedByDescending(usage::count).take(limit)

    private const val NEW_INSTALL_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

    // Search and widgets put this week's installs first, even when an older
    // package received an update more recently. Preserve label order on ties.
    internal fun newlyInstalledOrUpdated(
        apps: List<LaunchableApp>,
        limit: Int,
        now: Long = System.currentTimeMillis()
    ): List<LaunchableApp> {
        val (fresh, rest) = byName(apps.filter { it.installTime > 0L || it.updateTime > 0L })
            .partition { it.installTime > 0L && now - it.installTime in 0..NEW_INSTALL_WINDOW_MS }
        val ordered = fresh.sortedByDescending { it.installTime } +
            rest.sortedByDescending { maxOf(it.installTime, it.updateTime) }
        return ordered.distinctBy { it.userSerial to it.packageName }.take(limit)
    }

    // The recently opened apps newest first, then the rest by how often they
    // were opened (the recents only go back so far), then by name.
    private fun recentlyUsed(apps: List<LaunchableApp>, usage: AppUsage): List<LaunchableApp> {
        val rank = usage.recent.withIndex().associate { (index, key) -> key to index }
        return byName(apps).sortedWith(
            compareBy<LaunchableApp> { rank[usage.keyOf(it)] ?: Int.MAX_VALUE }
                .thenByDescending(usage::count)
        )
    }

    private fun byName(apps: List<LaunchableApp>): List<LaunchableApp> = LabelOrder.sorted(apps) { it.label }
}
