package com.supernova.agent

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import com.supernova.shared.search.AppMatcher
import com.supernova.shared.search.KoreanAppSearch
import com.supernova.shared.search.KoreanNameModel
import com.supernova.shared.search.KoreanNameSource
import com.supernova.shared.search.englishAppTitle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

// The picker needs every match, including packages with no current launcher entry.
internal fun historyAppMatches(apps: List<AlertApp>, text: String): List<AlertApp> {
    val query = text.trim()
    if (query.isEmpty()) return apps
    val matcher = AppMatcher.Query(query)
    val names = mutableListOf<Pair<AlertApp, AppMatcher.Match>>()
    val packages = mutableListOf<AlertApp>()
    for (app in apps) {
        val match = matcher.matchApp(app)
        if (match != null) names.add(app to match)
        else if (app.pkg.contains(query, ignoreCase = true)) packages.add(app)
    }
    names.sortWith(compareBy(AppMatcher.appOrder) { it.second })
    return names.map { it.first } + packages
}

internal object HistoryAppIndex {
    suspend fun index(context: Context, apps: List<AlertApp>): List<AlertApp> {
        val config = Configuration().apply { setLocale(Locale.ENGLISH) }
        return index(apps, KoreanNameModel(context.applicationContext)) { app ->
            try {
                val activity = app.activity?.let { context.packageManager.getActivityInfo(ComponentName(app.pkg, it), 0) }
                val info = activity?.applicationInfo ?: context.packageManager.getApplicationInfo(app.pkg, 0)
                context.englishAppTitle(info, config, activity)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }
    }

    // Only the generated strings are needed for filtering. Each indexing job owns its
    // interpreter until the list is ready or the dialog cancels the job.
    suspend fun index(
        apps: List<AlertApp>,
        model: KoreanNameSource,
        englishTitle: (AlertApp) -> String?
    ): List<AlertApp> = model.use { source ->
        val job = currentCoroutineContext()
        val transcribe = source::names
        apps.map { app ->
            job.ensureActive()
            val entry = app.copy(englishTitle = englishTitle(app))
            job.ensureActive()
            entry.copy(koreanModelNames = KoreanAppSearch.modelNames(entry, transcribe))
        }
    }
}
