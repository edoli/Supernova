package com.supernova.launcher.search

import com.supernova.launcher.data.LaunchableApp
import com.supernova.shared.search.KoreanAppSearch
import com.supernova.shared.search.filterApps
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class KoreanAppSearchTest {
    private val youtube = LaunchableApp("com.google.android.youtube", "Main", "YouTube")
    private val youtubeMusic = LaunchableApp("com.google.android.apps.youtube.music", "Main", "YouTube Music")

    @Test
    fun conventionalNamesMatchWithSpacesAndInitials() {
        val apps = listOf(youtube, youtubeMusic)
        val provider = AppSearchProvider(apps = { apps })
        for (query in listOf("유튜브", "유투브", "유 튜브", "ㅇㅌㅂ")) {
            assertEquals(query, SearchResult.App(youtube), provider.search(query).first())
            assertEquals(query, apps, filterApps(apps, query) { it })
        }
        assertEquals(listOf(SearchResult.App(youtubeMusic)), provider.search("유튜브 뮤직"))
    }

    @Test
    fun tableSuppliesNamesAndSkipsInference() {
        val maps = LaunchableApp("com.google.android.apps.maps", "Main", "지도")
        val provider = AppSearchProvider(apps = { listOf(maps) })
        assertEquals(emptyList<String>(), KoreanAppSearch.modelNames(maps) { error("Unexpected inference") })
        assertEquals(listOf(SearchResult.App(maps)), provider.search("Google Maps"))
        assertEquals(listOf(SearchResult.App(maps)), provider.search("구글맵"))
    }

    @Test
    fun unknownPackageUsesModelCandidatesInBothSearchSurfaces() {
        val velvet = LaunchableApp("test.velvet", "Main", "자료함", englishTitle = "VelvetDock")
        val moon = LaunchableApp("test.moon", "Main", "MoonClip")
        val titles = mutableListOf<String>()
        val apps = listOf(velvet, moon).map { app ->
            val names = KoreanAppSearch.modelNames(app) { title ->
                titles += title
                if (title == "VelvetDock") listOf("벨벳도크", "벨벳독") else listOf("문클립")
            }
            app.copy(koreanModelNames = names)
        }
        assertEquals(listOf("VelvetDock", "MoonClip"), titles)
        val provider = AppSearchProvider(apps = { apps })
        for ((query, app) in listOf("벨벳독" to apps[0], "문클립" to apps[1])) {
            assertEquals(query, listOf(SearchResult.App(app)), provider.search(query))
            assertEquals(query, listOf(app), filterApps(apps, query) { it })
        }
        assertEquals(emptyList<SearchResult>(), provider.search("벨"))
    }

    @Test
    fun displayedMatchesKeepTheirHighlightAndRankBeforeAliases() {
        val local = LaunchableApp("test.korean", "Main", "유튜브 가이드")
        val provider = AppSearchProvider(
            apps = { listOf(youtube, local) },
            launchCounts = { mapOf(AppSearchProvider.countKey(youtube) to 100) }
        )
        assertEquals(
            listOf(SearchResult.App(local, listOf(0 until 3)), SearchResult.App(youtube)),
            provider.search("유튜브")
        )
        assertEquals(listOf(SearchResult.App(youtube, listOf(0 until 7))), provider.search("youtube"))
    }

    @Test
    fun oldCacheLoadsAndNewCacheRetainsModelNames() {
        val serializer = LaunchableApp.serializer()
        val app = Json.decodeFromString(
            serializer,
            """{"packageName":"test.moon","className":"Main","label":"MoonClip"}"""
        )
        assertEquals(emptyList<String>(), app.koreanModelNames)
        val updated = app.copy(koreanModelNames = listOf("문클립"))
        assertEquals(updated, Json.decodeFromString(serializer, Json.encodeToString(serializer, updated)))
    }
}
