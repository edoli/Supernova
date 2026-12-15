package com.supernova.launcher.widget

import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.data.LauncherPreferences
import com.supernova.launcher.data.activityKey
import com.supernova.launcher.data.isVisibleOutsidePrivateSpace
import com.supernova.launcher.data.withLabelOverride
import com.supernova.launcher.ui.AppUsage
import com.supernova.launcher.ui.LauncherUiState
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.ui.SearchAppTabs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn

internal data class ActivityContent(val apps: List<LaunchableApp>, val generation: Int)

// One shared ranking per active tab, even if the same widget appears twice.
// Scrolling the pager or moving a widget does not change any ranking inputs.
internal class AppActivityWidgets(
    state: Flow<LauncherUiState>,
    preferences: LauncherPreferences,
    scope: CoroutineScope
) {
    private val active = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)
    private val visible = state.filter { it.iconsReady }.distinctUntilChanged { a, b ->
        a.apps === b.apps && a.iconGeneration == b.iconGeneration &&
            a.prefs.hiddenApps == b.prefs.hiddenApps && a.model.appOverrides == b.model.appOverrides
    }.map { current ->
        val apps = current.apps.filter { it.isVisibleOutsidePrivateSpace(current.prefs.hiddenApps) }
            .map { it.withLabelOverride(current.model.appOverrides[it.activityKey()]) }
        ActivityContent(apps, current.iconGeneration)
    }.flowOn(Dispatchers.Default).shareIn(scope, active, replay = 1)

    private val rankings = SearchAppTab.entries.associateWith { tab ->
        val usage = when (tab) {
            SearchAppTab.FREQUENT -> preferences.launchCountsFlow.distinctUntilChanged()
                .map { AppUsage(it, emptyList(), LaunchableApp::activityKey) }
            SearchAppTab.RECENT -> preferences.recentLaunchesFlow.distinctUntilChanged()
                .map { AppUsage(emptyMap(), it, LaunchableApp::activityKey) }
            SearchAppTab.NEW_UPDATED -> kotlinx.coroutines.flow.flowOf(
                AppUsage(emptyMap(), emptyList(), LaunchableApp::activityKey)
            )
        }
        combine(visible, usage) { content, counts ->
            val apps = SearchAppTabs.apps(
                tab, content.apps, counts, System.currentTimeMillis(), AppActivityGrid.MAX_APPS
            )
            content.copy(apps = apps)
        }.distinctUntilChanged().flowOn(Dispatchers.Default).shareIn(scope, active, replay = 1)
    }

    fun forTab(tab: SearchAppTab): Flow<ActivityContent> = rankings.getValue(tab)
}
