package com.supernova.launcher.data

import android.content.pm.PackageManager
import java.util.concurrent.atomic.AtomicBoolean

// Shared across the catalog's scans and the launcher, Settings and wizard.
// A package event can invalidate it while another scan is reading the system.
internal class PackageUpdateTimes(private val load: () -> Map<String, Long>) {
    constructor(pm: PackageManager) : this({
        pm.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES)
            .associate { it.packageName to it.lastUpdateTime }
    })

    private val refreshPending = AtomicBoolean(true)
    private var lastRead: Map<String, Long> = emptyMap()

    fun invalidate() {
        refreshPending.set(true)
    }

    @Synchronized
    fun snapshot(): Map<String, Long> {
        // Consume the request before reading so an event arriving during the
        // call stays pending. A failed read leaves the last known times intact.
        if (refreshPending.getAndSet(false)) {
            lastRead = runCatching(load).getOrDefault(lastRead)
        }
        return lastRead
    }
}
