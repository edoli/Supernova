package com.supernova.launcher.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import com.supernova.launcher.AppGraph
import com.supernova.launcher.Diagnostics
import com.supernova.launcher.R
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.data.activityKey
import com.supernova.launcher.data.isVisibleOutsidePrivateSpace
import com.supernova.launcher.data.withLabelOverride
import com.supernova.launcher.runLogged
import com.supernova.launcher.ui.AppActivityCategory
import com.supernova.launcher.ui.AppUsage
import com.supernova.launcher.ui.DrawerOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

// One observer while any activity widget is placed. Provider events discover
// instances and sizes, and the normal launcher scans supply their app list.
internal class AppActivityWidgets(private val graph: AppGraph) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val manager by lazy { AppWidgetManager.getInstance(graph.application) }
    private val views by lazy { AppActivityWidgetViews(graph.application, graph.catalog) }
    internal val appearance by lazy { AppActivityAppearanceStore(graph.application) }
    private val categories = MutableStateFlow(emptySet<AppActivityCategory>())
    private var hosts = emptyMap<Int, Host>()
    private var observer: Job? = null
    private val displayed = mutableMapOf<Int, Displayed>()
    private val content by lazy {
        val visible = combine(
            graph.appListCache.snapshots.filterNotNull(),
            graph.preferences.flow.map { it.hiddenApps }.distinctUntilChanged(),
            graph.repository.modelFlow.map { it.appOverrides }.distinctUntilChanged()
        ) { apps, hidden, overrides ->
            apps.filter { it.isVisibleOutsidePrivateSpace(hidden) }
                .map { it.withLabelOverride(overrides[it.activityKey()]) }
        }
        combine(
            visible, graph.preferences.launchCountsFlow, graph.preferences.recentLaunchesFlow, categories
        ) { apps, counts, recent, active ->
            val usage = AppUsage(counts, recent, LaunchableApp::activityKey)
            active.associateWith { DrawerOrder.activityApps(it, apps, usage, AppActivityGrid.MAX_APPS) }
        }.retryWhen { failure, attempts ->
            failure is IOException && attempts < 1
        }.catch { Diagnostics.caught("observe widget apps", it) }
            .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)
    }

    fun syncHosts(forceIds: IntArray = intArrayOf(), finish: () -> Unit = {}) {
        scope.launch {
            try {
                runLogged("sync app activity widgets") {
                    hosts = types.flatMap { type ->
                        manager.getAppWidgetIds(ComponentName(graph.application, type.provider)).map { id ->
                            val style = appearance.read(id)
                            val metrics = graph.application.resources.displayMetrics
                            val sizes = AppActivityWidgetSizes.from(manager.getAppWidgetOptions(id), style, metrics)
                            id to Host(type, sizes, style)
                        }
                    }.toMap()
                    displayed.keys.retainAll(hosts.keys)
                    forceIds.forEach { displayed.remove(it) }
                    categories.value = hosts.values.mapTo(mutableSetOf()) { it.type.category }
                    updateObserver()
                }
            } finally {
                finish()
            }
        }
    }

    private suspend fun updateObserver() {
        if (hosts.isEmpty()) {
            observer?.cancel()
            observer = null
            return
        }
        if (observer?.isActive != true) {
            graph.appListCache.load()
            observer = scope.launch { content.filterNotNull().collect(::publish) }
        }
        // Keep the receiver alive through its first draw after a cold start.
        withTimeoutOrNull(BROADCAST_WAIT_MS) {
            content.filterNotNull().first { it.keys.containsAll(categories.value) }.let(::publish)
        }
    }

    private fun publish(ranked: Map<AppActivityCategory, List<LaunchableApp>>) {
        val icons = mutableMapOf<Pair<LaunchableApp, Int>, Bitmap>()
        hosts.forEach { (id, host) ->
            val apps = ranked[host.type.category]?.take(host.sizes.maxApps) ?: return@forEach
            val next = Displayed(host, apps)
            if (displayed[id] != next) {
                runLogged("draw app activity widget") {
                    val widget = views.render(host.type.title, host.sizes, host.appearance, apps, icons)
                    manager.updateAppWidget(id, widget)
                    displayed[id] = next
                }
            }
        }
    }

    internal fun recordLaunch(app: LaunchableApp) {
        scope.launch { runLogged("record widget app launch") { graph.preferences.recordLaunch(app.activityKey()) } }
    }

    private data class Host(val type: Type, val sizes: AppActivityWidgetSizes, val appearance: AppActivityAppearance)
    private data class Displayed(val host: Host, val apps: List<LaunchableApp>)
    private data class Type(
        val provider: Class<out AppActivityWidgetProvider>,
        val category: AppActivityCategory,
        val title: Int
    )

    private companion object {
        const val BROADCAST_WAIT_MS = 5_000L
        val types = listOf(
            Type(FrequentAppsWidget::class.java, AppActivityCategory.FREQUENT, R.string.widget_frequent_apps),
            Type(RecentAppsWidget::class.java, AppActivityCategory.RECENT, R.string.widget_recent_apps),
            Type(
                NewAndUpdatedAppsWidget::class.java,
                AppActivityCategory.NEW_AND_UPDATED,
                R.string.widget_new_updated_apps
            )
        )
    }
}
