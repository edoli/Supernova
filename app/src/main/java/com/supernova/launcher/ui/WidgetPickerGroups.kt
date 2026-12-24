package com.supernova.launcher.ui

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import android.os.UserManager
import com.supernova.launcher.R
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.WorkProfiles
import com.supernova.launcher.gesture.ActionShortcut
import com.supernova.launcher.gesture.GestureAction
import com.supernova.launcher.search.SearchResult
import com.supernova.launcher.ui.settings.EnumLabels
import com.supernova.launcher.widget.AppActivitySpec
import com.supernova.launcher.widget.ClockPreset
import com.supernova.launcher.widget.WidgetCorners
import com.supernova.launcher.widget.WidgetFeatures
import com.supernova.launcher.widget.WidgetSizing

// One app's worth of addable things: its widgets and its
// CREATE_SHORTCUT shortcuts together under one collapsible row. The row
// itself is cheap; its contents read every widget's and shortcut's name,
// icon and size out of the app's own files, so they are only worked out
// (off the main thread) once the app is opened or searched.
class WidgetPickerGroup(
    // The app's package; "serial/package" for a work profile's copy.
    val key: String,
    val label: String,
    val icon: Drawable?,
    val widgetCount: Int,
    val shortcutCount: Int,
    // Works the contents out; slow, never call it on the main thread.
    val load: () -> WidgetPickerContents
)

class WidgetPickerContents(
    val widgets: List<WidgetPickerEntry.Widget>,
    val shortcuts: List<WidgetPickerEntry.Shortcut>
)

// What tapping a shortcut row does.
sealed interface ShortcutTarget {
    // An app's CREATE_SHORTCUT activity (direct dial, a settings page, ...).
    data class Create(val packageName: String, val activityName: String) : ShortcutTarget

    // One of the launcher's own actions placed as a home icon.
    data class Action(val action: GestureAction) : ShortcutTarget

    // A contact picked up from search, already resolved.
    data class Contact(val contact: SearchResult.Contact) : ShortcutTarget

    // Opens the any-activity picker.
    object Activities : ShortcutTarget
}

sealed interface WidgetSource {
    class External(val info: AppWidgetProviderInfo) : WidgetSource
    sealed interface Native : WidgetSource {
        fun spans(prefs: LauncherPrefs): Pair<Int, Int>
    }
    class Apps(val spec: AppActivitySpec) : Native {
        override fun spans(prefs: LauncherPrefs) = minOf(COLUMNS, prefs.gridCols) to minOf(ROWS, prefs.gridRows)
        companion object {
            const val COLUMNS = 4
            const val ROWS = 2
        }
    }
    class Clock(val preset: ClockPreset, val widgetRadiusDp: Int?) : Native {
        override fun spans(prefs: LauncherPrefs) = preset.spans(prefs)
    }
}

sealed interface WidgetPickerEntry {
    // A collapsible app row: icon, name, "N widgets, M shortcuts".
    data class Header(
        val key: String,
        val label: String,
        val icon: Drawable?,
        val widgetCount: Int,
        val shortcutCount: Int,
        val expanded: Boolean
    ) : WidgetPickerEntry

    data class Widget(
        val source: WidgetSource,
        val label: String,
        val appLabel: String,
        val spanX: Int,
        val spanY: Int,
        // Its app's icon, standing in for a preview the provider has none of.
        val appIcon: Drawable? = null,
        val aliases: List<String> = emptyList()
    ) : WidgetPickerEntry {
        fun matches(query: String): Boolean =
            label.contains(query, ignoreCase = true) || aliases.any { it.contains(query, ignoreCase = true) }
    }

    // Two widgets side by side - a two-column preview grid.
    data class WidgetRow(val first: Widget, val second: Widget?) : WidgetPickerEntry

    data class Shortcut(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        val target: ShortcutTarget
    ) : WidgetPickerEntry
}

// How the sheet's icons are drawn. The launcher's own: every app icon as it
// shows on the home screen and in the drawer (pack, shape, glass, Edit), and
// any other icon through the same shape and glass. The default leaves them
// as the system hands them over.
class WidgetPickerIcons(
    // An app's icon, by package and profile serial, badged for its profile.
    val app: (packageName: String, userSerial: Long) -> Drawable? = { _, _ -> null },
    // Anything else: a shortcut's own icon, a launcher action tile.
    val render: (Drawable) -> Drawable = { it }
) {
    companion object {
        fun of(catalog: com.supernova.launcher.data.AppCatalog) =
            WidgetPickerIcons(catalog::appIconFor, catalog::renderActionTile)
    }
}

object WidgetPickerGroups {

    // Whether an app has anything for the picker: a listable widget in any
    // profile, or a shortcut activity. The long-press "Widgets" row shows
    // only then, where it opened a blank sheet before.
    fun offersAny(context: Context, packageName: String): Boolean {
        val widgets = runCatching {
            AppWidgetManager.getInstance(context).getInstalledProvidersForPackage(packageName, null)
        }.getOrDefault(emptyList())
        if (packageName == context.packageName || widgets.any(WidgetFeatures::listable)) return true
        return runCatching {
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_CREATE_SHORTCUT).setPackage(packageName), 0
            ).isNotEmpty()
        }.getOrDefault(false)
    }

    // Every installed app that offers widgets and/or shortcuts, grouped by
    // package and sorted by label. Runs off the main thread (binder + icons).
    fun build(
        context: Context,
        cellWidthPx: Int,
        cellHeightPx: Int,
        cols: Int,
        rows: Int,
        filterPackage: String? = null,
        filter: ((android.appwidget.AppWidgetProviderInfo) -> Boolean)? = null,
        icons: WidgetPickerIcons = WidgetPickerIcons()
    ): List<WidgetPickerGroup> {
        val pm = context.packageManager
        val me = Process.myUserHandle()
        val mySerial = runCatching {
            context.getSystemService(UserManager::class.java)?.getSerialNumberForUser(me)
        }.getOrNull() ?: 0L
        val grid = CellGrid(cellWidthPx, cellHeightPx, cols, rows)
        val providers = AppWidgetManager.getInstance(context)
            .getInstalledProvidersForProfile(me)
            .filter(WidgetFeatures::listable)
            .filter { filterPackage == null || it.provider.packageName == filterPackage }
            .filter { filter == null || filter(it) }

        val widgetsByPackage = providers.groupBy { it.provider.packageName }

        val shortcutsByPackage = runCatching {
            pm.queryIntentActivities(Intent(Intent.ACTION_CREATE_SHORTCUT), 0)
        }.getOrDefault(emptyList())
            .filter { filterPackage == null || it.activityInfo.packageName == filterPackage }
            .filter { filter == null }
            .groupBy { it.activityInfo.packageName }

        val packages = (widgetsByPackage.keys + shortcutsByPackage.keys).distinct()
        val personal = packages.mapNotNull { packageName ->
            val appLabel = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            }.getOrNull() ?: return@mapNotNull null
            val icon = icons.app(packageName, mySerial)
                ?: runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
            val infos = widgetsByPackage[packageName].orEmpty()
            val resolves = shortcutsByPackage[packageName].orEmpty()
            WidgetPickerGroup(packageName, appLabel, icon, infos.size, resolves.size) {
                WidgetPickerContents(
                    widgetEntries(context, infos, appLabel, icon, grid),
                    shortcutEntries(pm, appLabel, icon, resolves, icons)
                )
            }
        }
        return (personal + workGroups(context, filterPackage, filter, grid, icons))
            .sortedWith(com.supernova.launcher.data.LabelOrder.by { it.label })
    }

    // Put Supernova's app widget providers and launcher actions in one row.
    internal fun withLauncher(launcher: WidgetPickerGroup, groups: List<WidgetPickerGroup>): List<WidgetPickerGroup> {
        val installed = groups.firstOrNull { it.key == launcher.key } ?: return listOf(launcher) + groups
        val combined = WidgetPickerGroup(
            launcher.key, launcher.label, launcher.icon,
            launcher.widgetCount + installed.widgetCount, launcher.shortcutCount + installed.shortcutCount
        ) {
            val apps = installed.load()
            val own = launcher.load()
            WidgetPickerContents(own.widgets + apps.widgets, own.shortcuts + apps.shortcuts)
        }
        return listOf(combined) + groups.filterNot { it.key == launcher.key }
    }

    private fun shortcutEntries(
        pm: android.content.pm.PackageManager,
        appLabel: String,
        icon: Drawable?,
        resolves: List<android.content.pm.ResolveInfo>,
        icons: WidgetPickerIcons
    ): List<WidgetPickerEntry.Shortcut> = resolves.map { resolve ->
        val activity = resolve.activityInfo
        // A shortcut with no icon of its own wears its app's, as the
        // app's row does; one with its own gets the same shape and
        // glass.
        val own = if (activity.icon != 0) {
            runCatching { resolve.loadIcon(pm) }.getOrNull()?.let(icons.render)
        } else {
            null
        }
        WidgetPickerEntry.Shortcut(
            packageName = activity.packageName,
            label = runCatching { resolve.loadLabel(pm).toString() }.getOrNull().orEmpty().ifBlank { appLabel },
            icon = own ?: icon,
            target = ShortcutTarget.Create(activity.packageName, activity.name)
        )
    }.sortedWith(com.supernova.launcher.data.LabelOrder.by { it.label })

    // Widgets from work profiles, with the work badge on the app's name and
    // icon. Paused profiles offer none, and the private space stays out.
    private fun workGroups(
        context: Context,
        filterPackage: String?,
        filter: ((AppWidgetProviderInfo) -> Boolean)?,
        grid: CellGrid,
        icons: WidgetPickerIcons
    ): List<WidgetPickerGroup> {
        val pm = context.packageManager
        val userManager = context.getSystemService(UserManager::class.java)
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        if (userManager == null || launcherApps == null) return emptyList()
        val me = Process.myUserHandle()
        val profiles = runCatching { userManager.userProfiles }.getOrDefault(emptyList()).filter { user ->
            user != me && !isPrivateSpace(launcherApps, user) &&
                !runCatching { userManager.isQuietModeEnabled(user) }.getOrDefault(true)
        }
        return profiles.flatMap { user ->
            val serial = userManager.getSerialNumberForUser(user)
            runCatching { AppWidgetManager.getInstance(context).getInstalledProvidersForProfile(user) }
                .getOrDefault(emptyList())
                .filter(WidgetFeatures::listable)
                .filter { filterPackage == null || it.provider.packageName == filterPackage }
                .filter { filter == null || filter(it) }
                .groupBy { it.provider.packageName }
                .mapNotNull { (packageName, infos) ->
                    val app = runCatching { launcherApps.getApplicationInfo(packageName, 0, user) }.getOrNull()
                        ?: return@mapNotNull null
                    val appLabel = pm.getUserBadgedLabel(app.loadLabel(pm), user).toString()
                    val icon = icons.app(packageName, serial)
                        ?: runCatching { pm.getUserBadgedIcon(app.loadUnbadgedIcon(pm), user) }.getOrNull()
                    WidgetPickerGroup("$serial/$packageName", appLabel, icon, infos.size, 0) {
                        WidgetPickerContents(widgetEntries(context, infos, appLabel, icon, grid), emptyList())
                    }
                }
        }
    }

    private fun isPrivateSpace(launcherApps: LauncherApps, user: android.os.UserHandle): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && runCatching {
            launcherApps.getLauncherUserInfo(user)?.userType == UserManager.USER_TYPE_PROFILE_PRIVATE
        }.getOrDefault(false)

    // The cell size and grid a widget's starting spans are worked out on.
    private class CellGrid(val cellWidthPx: Int, val cellHeightPx: Int, val cols: Int, val rows: Int)

    private fun widgetEntries(
        context: Context,
        infos: List<AppWidgetProviderInfo>,
        appLabel: String,
        appIcon: Drawable?,
        grid: CellGrid
    ): List<WidgetPickerEntry.Widget> = infos.map { info ->
        val spans = WidgetSizing.defaultSpans(context, info, grid.cellWidthPx, grid.cellHeightPx, grid.cols, grid.rows)
        WidgetPickerEntry.Widget(
            source = WidgetSource.External(info),
            label = runCatching { info.loadLabel(context.packageManager) }.getOrNull().orEmpty().ifBlank { appLabel },
            appLabel = appLabel,
            spanX = spans.first,
            spanY = spans.second,
            appIcon = appIcon
        )
    }.sortedWith(com.supernova.launcher.data.LabelOrder.by { it.label })

    // The launcher's own row, listed first: every launcher action plus the Activities picker, as shortcuts.
    fun launcherGroup(
        context: Context, icons: WidgetPickerIcons, homePrefs: LauncherPrefs? = null
    ): WidgetPickerGroup {
        val appName = context.getString(R.string.app_name)
        val widgets = buildList {
            // The clock is workspace-only. The editor exposes all faces and app lists.
            if (homePrefs != null) {
                val clock = WidgetSource.Clock(ClockPreset.DIGITAL, WidgetCorners.clockOverrideDp(context, homePrefs))
                val (cols, rows) = clock.spans(homePrefs)
                add(WidgetPickerEntry.Widget(
                    clock, context.getString(R.string.clock_title), appName, cols, rows,
                    aliases = ClockPreset.entries.map { context.getString(it.title) }
                ))
            }
            val apps = WidgetSource.Apps(AppActivitySpec(SearchAppTab.RECENT))
            val (cols, rows) = homePrefs?.let(apps::spans) ?: (WidgetSource.Apps.COLUMNS to WidgetSource.Apps.ROWS)
            add(WidgetPickerEntry.Widget(
                apps, context.getString(R.string.widget_app_activity), appName, cols, rows,
                aliases = SearchAppTab.entries.map { context.getString(AppActivitySpec(it).title) }
            ))
        }
        val renderTile = icons.render
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val hasPrivateSpace = launcherApps != null && runCatching {
            WorkProfiles.privateSpace(launcherApps.profiles, Process.myUserHandle()) {
                isPrivateSpace(launcherApps, it)
            } != null
        }.getOrDefault(false)
        val offered = ActionShortcut.offered(ActionShortcut.homeChoices, hasPrivateSpace)
        // Only the row's own icon is drawn up front, so this row is ready
        // to show the moment the sheet opens; the action tiles are drawn
        // when it is opened.
        return WidgetPickerGroup(
            key = context.packageName,
            label = appName,
            icon = context.getDrawable(R.mipmap.ic_launcher)?.let(renderTile),
            widgetCount = widgets.size,
            shortcutCount = offered.size + 1,
        ) {
            val actions = offered.map { action ->
                WidgetPickerEntry.Shortcut(
                    packageName = context.packageName,
                    label = context.getString(EnumLabels.of(action)),
                    icon = context.getDrawable(ActionIcons.of(action))?.let(renderTile),
                    target = ShortcutTarget.Action(action)
                )
            }
            val activities = WidgetPickerEntry.Shortcut(
                packageName = context.packageName,
                label = context.getString(R.string.add_category_activities),
                icon = context.getDrawable(R.drawable.ic_action_drawer)?.let(renderTile),
                target = ShortcutTarget.Activities
            )
            WidgetPickerContents(widgets, actions + activities)
        }
    }
}
