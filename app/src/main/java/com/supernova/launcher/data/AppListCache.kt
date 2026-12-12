package com.supernova.launcher.data

import android.content.Context
import com.supernova.launcher.runLogged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

// The drawer's app list as the last full listing left it, read back at the
// next start so the drawer has its apps at once; the fresh listing replaces
// it a moment later. Private space apps are left out: the space may be
// locked by then, and its apps must not show.
class AppListCache(context: Context) {
    private val file = File(context.noBackupFilesDir, "app_list.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(LaunchableApp.serializer())

    private val latest = MutableStateFlow<List<LaunchableApp>?>(null)
    internal val snapshots = latest.asStateFlow()

    @Synchronized
    fun load(): List<LaunchableApp> = latest.value ?: runLogged("read app list") {
        if (file.exists()) json.decodeFromString(serializer, file.readText()) else emptyList()
    }.getOrDefault(emptyList()).also { latest.value = it }

    // Off the main thread; skipped when nothing changed since the last save.
    @Synchronized
    fun save(apps: List<LaunchableApp>) {
        val kept = apps.filterNot { it.privateSpace }
        if (kept == latest.value) return
        latest.value = kept
        runLogged("save app list") {
            val partial = File(file.parentFile, "${file.name}.part")
            partial.writeText(json.encodeToString(serializer, kept))
            partial.renameTo(file)
        }
    }
}
