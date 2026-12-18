package com.supernova.launcher.search

import com.supernova.launcher.data.LaunchableApp
import com.supernova.shared.search.AppMatcher
import com.supernova.shared.search.filterApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The forgiving matcher behind the search window, checked against "pla":
// Play Store, Play Console, Olauncher and Pro Launcher all match, each for
// a different reason.
class AppMatcherTest {

    private fun ranges(label: String, query: String): List<IntRange>? =
        AppMatcher.match(label, query)?.ranges

    private fun tier(label: String, query: String): Int? = AppMatcher.match(label, query)?.tier

    @Test
    fun prefixOfTheLabelIsTheBestTier() {
        assertEquals(AppMatcher.TIER_PREFIX, tier("Play Store", "pla"))
        assertEquals(listOf(0 until 3), ranges("Play Store", "pla"))
    }

    @Test
    fun prefixOfALaterWord() {
        assertEquals(AppMatcher.TIER_WORD_PREFIX, tier("Google Calendar", "cal"))
        assertEquals(listOf(7 until 10), ranges("Google Calendar", "cal"))
    }

    @Test
    fun substringInsideAWord() {
        assertEquals(AppMatcher.TIER_SUBSTRING, tier("LocalSend", "cal"))
        assertEquals(listOf(2 until 5), ranges("LocalSend", "cal"))
    }

    @Test
    fun runsAcrossWordStarts() {
        assertEquals(AppMatcher.TIER_LOOSE, tier("Pro Launcher", "pla"))
        assertEquals(listOf(0 until 1, 4 until 6), ranges("Pro Launcher", "pla"))
        // Initials, the old rule, are the one-letter case of this.
        assertEquals(listOf(0 until 1, 8 until 9), ranges("YouTube Music", "ym"))
        // A greedy first run would eat "pl" and strand the "a"; it backtracks.
        assertEquals(listOf(0 until 1, 4 until 6), ranges("Plx Launcher", "pla"))
    }

    @Test
    fun oneTypoIsForgiven() {
        assertEquals(AppMatcher.TIER_TYPO, tier("Olauncher", "pla"))
        assertEquals(listOf(0 until 3), ranges("Olauncher", "pla"))
        assertEquals(listOf(0 until 3), ranges("Calendar", "cla"))
        // One letter too many: with nothing to substitute against, the
        // extra letter is dropped.
        assertEquals(listOf(0 until 4), ranges("Maps", "mapsx"))
        // A skipped letter: the whole word the query spelled around it.
        assertEquals(listOf(0 until 6), ranges("Chrome", "chome"))
    }

    @Test
    fun typosNeedThreeLettersAndTwoAreTooMany() {
        assertNull(AppMatcher.match("Olauncher", "pl"))
        // Dropping a letter from a three-letter query would leave two.
        assertNull(AppMatcher.match("Zeta Launcher", "pla"))
        assertNull(AppMatcher.match("Olauncher", "xya"))
        assertNull(AppMatcher.match("Chrome", "xyz"))
    }

    @Test
    fun filterKeepsTyposOnlyWhenNothingMatchesBetter() {
        val labels = listOf("Calculator", "Calendar", "Olauncher")
        assertEquals(listOf("Calculator"), AppMatcher.filter(labels, "calc") { it })
        assertEquals(listOf("Olauncher"), AppMatcher.filter(listOf("Olauncher", "Chrome"), "pla") { it })
    }

    @Test
    fun caseAndWhitespaceDoNotMatter() {
        assertTrue(AppMatcher.matches("Play Store", "  PLA "))
        assertNull(AppMatcher.match("Play Store", "   "))
    }

    @Test
    fun englishTitlesFindLocalizedAppsWithoutHighlightingTheDisplayedName() {
        val gallery = LaunchableApp("gallery", "Main", "갤러리", englishTitle = "Gallery")
        val smartThings = LaunchableApp("smartthings", "Main", "스마트싱스", englishTitle = "SmartThings")
        val apps = listOf(gallery, smartThings)
        val provider = AppSearchProvider(apps = { apps })

        for ((query, app) in mapOf("gallery" to gallery, "smart things" to smartThings)) {
            assertEquals(listOf(SearchResult.App(app)), provider.search(query))
            assertEquals(listOf(app), filterApps(apps, query) { it })
        }
        assertEquals(listOf(SearchResult.App(gallery, listOf(0 until 2))), provider.search("갤러"))
    }

    @Test
    fun displayedNameWinsWhenTheEnglishTitleMatchesJustAsWell() {
        val local = LaunchableApp("gallery", "Main", "갤러리", englishTitle = "Gallery")
        val literal = LaunchableApp("other", "Main", "Gallery")
        val provider = AppSearchProvider(
            apps = { listOf(local, literal) },
            launchCounts = { mapOf(AppSearchProvider.countKey(local) to 100) }
        )
        assertEquals(
            listOf(SearchResult.App(literal, listOf(0 until 7)), SearchResult.App(local)),
            provider.search("gallery")
        )
    }

    @Test
    fun koreanQueriesFindTheAppInSearchAndDrawerFilter() {
        val app = com.supernova.launcher.data.LaunchableApp("com.kakao.talk", "Main", "카카오톡")
        val provider = AppSearchProvider(apps = { listOf(app) })
        val queries = mapOf(
            "카카오톡" to (0 until 4),
            "카카" to (0 until 2),
            "카오" to (1 until 3),
            "ㅋㅋㅇㅌ" to (0 until 4),
            "ㅋㅋ" to (0 until 2),
            "카ㅋㅇㅌ" to (0 until 4),
            "카ㅋ" to (0 until 2),
            "zkzkdhxjr" to (0 until 4),
            "zkzkdhxhr" to (0 until 4),
            "카카요톡" to (0 until 4)
        )
        for ((query, range) in queries) {
            assertEquals(query, listOf(SearchResult.App(app, listOf(range))), provider.search(query))
            assertEquals(query, listOf(app), AppMatcher.filter(listOf(app), query) { it.label })
        }
        assertEquals(AppMatcher.TIER_TYPO, tier(app.label, "카카요톡"))
        assertEquals(AppMatcher.TIER_TYPO, tier(app.label, "zkzkdhxjr"))
        assertEquals(AppMatcher.TIER_HANGUL, tier(app.label, "zkzkdhxhr"))
    }

    @Test
    fun incompleteSyllablesMatchFromTheirFirstKeystroke() {
        assertEquals(listOf(0 until 2), ranges("카카오톡", "캌"))
        assertEquals(listOf(0 until 3), ranges("카카오톡", "ㅋㅏㅋㅏㅇ"))
        assertEquals(listOf(0 until 1), ranges("카카오톡", "z"))
        assertEquals(listOf(1 until 2), ranges("학교", "ry"))
        assertEquals(listOf(0 until 1), ranges("까치", "Rk"))
        assertEquals(listOf(0 until 1), ranges("왜", "dho"))
        assertNull(AppMatcher.match("까치", "rk"))
        assertNull(AppMatcher.match("카카오톡", "ㅋㅋㅌ"))
    }

    @Test
    fun hangulQueriesHighlightTheOriginalLabelCharacters() {
        assertEquals(listOf(1 until 3), ranges("카카오톡", "카오"))
        assertEquals(listOf(1 until 3), ranges("카카오톡", "ᄏᄋ"))
        assertEquals(listOf(5 until 9), ranges("İ 😀 카카오톡", "zkzk"))
        assertEquals(listOf(7 until 11), ranges("İ 😀 카카오톡", "카오"))
    }

    @Test
    fun literalAppNamesRankAheadOfHangulKeyboardMatches() {
        val korean = com.supernova.launcher.data.LaunchableApp("com.korean", "Main", "카카오톡")
        val literal = com.supernova.launcher.data.LaunchableApp("com.literal", "Main", "ZKZK")
        val provider = AppSearchProvider(
            apps = { listOf(korean, literal) },
            launchCounts = { mapOf(AppSearchProvider.countKey(korean) to 500) }
        )
        val results = provider.search("zkzk").map { it as SearchResult.App }
        assertEquals(listOf(literal, korean), results.map { it.app })
    }

    @Test
    fun providerRanksByTierThenLaunchesThenName() {
        val apps = listOf("Olauncher", "Play Console", "Play Store", "Pro Launcher").map {
            com.supernova.launcher.data.LaunchableApp("com.$it", "com.$it.Main", it)
        }
        val store = apps[2]
        val provider = AppSearchProvider(
            apps = { apps },
            launchCounts = { mapOf(AppSearchProvider.countKey(store) to 5) }
        )
        val results = provider.search("pla").map { it as SearchResult.App }
        assertEquals(
            listOf("Play Store", "Play Console", "Olauncher", "Pro Launcher"),
            results.map { it.app.label }
        )
        assertEquals(listOf(0 until 1, 4 until 6), results.last().highlight)
    }
}
