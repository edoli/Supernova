package com.supernova.launcher.ui

import com.supernova.launcher.data.LaunchableApp
import org.junit.Assert.assertEquals
import org.junit.Test

// The drawer list's orders and the top row's.
class DrawerOrderTest {

    private fun app(label: String, installed: Long = 0L) = LaunchableApp(
        packageName = "pkg.$label", className = "Main", label = label, installTime = installed
    )

    private fun sorted(sort: DrawerSort, usage: AppUsage = usage()) = labels(DrawerOrder.sorted(apps, sort, usage))

    private fun row(usage: AppUsage, limit: Int) =
        labels(DrawerOrder.recentRow(apps, usage, limit))

    private val camera = app("Camera", installed = 30)
    private val maps = app("maps", installed = 10)
    private val bank = app("Bank", installed = 20)
    private val zoom = app("Zoom", installed = 20)
    private val apps = listOf(zoom, maps, camera, bank)

    private fun usage(counts: Map<LaunchableApp, Int> = emptyMap(), recent: List<LaunchableApp> = emptyList()) =
        AppUsage(counts.mapKeys { it.key.packageName }, recent.map { it.packageName }) { it.packageName }

    private fun labels(list: List<LaunchableApp>) = list.map { it.label }

    @Test
    fun nameOrderIgnoresCase() {
        assertEquals(listOf("Bank", "Camera", "maps", "Zoom"), sorted(DrawerSort.ALPHA))
        assertEquals(
            listOf("Zoom", "maps", "Camera", "Bank"),
            sorted(DrawerSort.ALPHA_REVERSE)
        )
    }

    @Test
    fun anUmlautSortsWithItsLetter() {
        val list = listOf(app("Zug"), app("Öffi"), app("Maps"))
        assertEquals(listOf("Maps", "Öffi", "Zug"), labels(DrawerOrder.sorted(list, DrawerSort.ALPHA, usage())))
    }

    @Test
    fun newestInstalledFirstThenByName() {
        assertEquals(
            listOf("Camera", "Bank", "Zoom", "maps"),
            sorted(DrawerSort.INSTALL_DATE)
        )
    }

    @Test
    fun mostUsedFirstThenTheRestByName() {
        val used = usage(counts = mapOf(zoom to 5, maps to 9))
        assertEquals(listOf("maps", "Zoom", "Bank", "Camera"), sorted(DrawerSort.MOST_USED, used))
    }

    // Apps past the recents go by launch count, then by name.
    @Test
    fun recentlyUsedFirstThenByCountThenByName() {
        val used = usage(counts = mapOf(camera to 3, zoom to 1, maps to 7), recent = listOf(zoom, maps))
        assertEquals(
            listOf("Zoom", "maps", "Camera", "Bank"),
            sorted(DrawerSort.RECENTLY_USED, used)
        )
    }

    @Test
    fun topRowTakesTheRecentAppsInRecencyOrder() {
        val used = usage(counts = mapOf(camera to 9), recent = listOf(zoom, bank, maps))
        assertEquals(listOf("Zoom", "Bank"), row(used, limit = 2))
    }

    // Before anything was opened recently, the most opened stand in.
    @Test
    fun topRowFallsBackToMostUsedWithoutRecents() {
        val used = usage(counts = mapOf(camera to 2, maps to 5))
        assertEquals(listOf("maps", "Camera"), row(used, limit = 4))
    }

    @Test
    fun anEmptyHistoryLeavesTheUsageRowEmpty() {
        assertEquals(emptyList<String>(), row(usage(), limit = 4))
    }

    @Test
    fun recentAndFrequentTabsUseTheirOwnHistory() {
        val history = usage(counts = mapOf(maps to 7, camera to 1), recent = listOf(camera))
        assertEquals(listOf(camera), DrawerOrder.recentlyOpened(apps, history, limit = 3))
        assertEquals(listOf(maps, camera), DrawerOrder.mostUsedRow(apps, history, limit = 3))
        assertEquals(emptyList<LaunchableApp>(), DrawerOrder.recentlyOpened(apps, usage(mapOf(maps to 7)), limit = 3))
    }

    @Test
    fun restoresKnownTabsAndDefaultsToRecent() {
        AppActivityCategory.entries.forEach { assertEquals(it, AppActivityCategory.fromStored(it.name)) }
        assertEquals(AppActivityCategory.RECENT, AppActivityCategory.fromStored(null))
        assertEquals(AppActivityCategory.RECENT, AppActivityCategory.fromStored("UNKNOWN"))
    }

    @Test
    fun thisWeeksInstallsLeadUpdatesInInstallOrder() {
        val week = 7L * 24 * 60 * 60 * 1000
        val now = 2 * week
        val newest = camera.copy(installTime = now)
        val boundary = maps.copy(installTime = now - week, updateTime = now)
        val older = bank.copy(installTime = now - week - 1, updateTime = now)
        val yesterday = zoom.copy(installTime = now - 24 * 60 * 60 * 1000)
        val list = listOf(older, boundary, yesterday, newest, newest.copy(className = "Alias"))
        assertEquals(
            listOf(newest, yesterday, boundary, older),
            DrawerOrder.newlyInstalledOrUpdated(list, limit = 4, now = now)
        )
    }

    @Test
    fun newAndUpdatedSortsByLatestPackageChangeAndKeepsProfilesDistinct() {
        val updated = maps.copy(updateTime = 40)
        val alias = updated.copy(className = "Other", label = "Alternate maps")
        val work = updated.copy(userSerial = 1, installTime = 50, work = true)
        val unknown = app("Unknown")
        val list = listOf(camera, updated, alias, work, unknown)

        assertEquals(
            listOf(work, alias, camera),
            DrawerOrder.newlyInstalledOrUpdated(list, limit = 5)
        )
        assertEquals(listOf(work, alias), DrawerOrder.newlyInstalledOrUpdated(list, limit = 2))
    }
}
