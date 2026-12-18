package com.supernova.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryAppSearchTest {
    private val chat = AlertApp("com.kakao.talk", "카카오톡")
    private val youtube = AlertApp("com.google.android.youtube", "YouTube")
    private val apps = listOf(chat, youtube)

    @Test fun initialsPartialInputAndTwoSetKeyboardUseLauncherRules() {
        for (query in listOf("ㅋㅋㅇㅌ", "카ㅋㅇㅌ", "캌", "zkzkdhxhr", "카카요톡", "카톡", "kakaotalk")) {
            assertEquals(query, listOf(chat), historyAppMatches(apps, query))
        }
        for (query in listOf("유튜브", "유 투브", "ㅇㅌㅂ")) {
            assertEquals(query, listOf(youtube), historyAppMatches(apps, query))
        }
    }

    @Test fun localizedAndModelNamesAreSearchable() {
        val app = AlertApp("org.example.velvet", "자료함", englishTitle = "VelvetDock",
            koreanModelNames = listOf("벨벳도크", "벨벳독"))
        for (query in listOf("velvet dock", "벨벳독", "ㅂㅂㄷㅋ")) {
            assertEquals(query, listOf(app), historyAppMatches(apps + app, query))
        }
    }

    @Test fun displayedNamesRankBeforeAliasesAndPackageMatches() {
        val literal = AlertApp("test.local", "유튜브 가이드")
        assertEquals(listOf(literal, youtube), historyAppMatches(apps + literal, "유튜브"))
        val other = AlertApp("com.test.youtube", "Video")
        assertEquals(listOf(youtube, other), historyAppMatches(listOf(other, youtube), "YouTube"))
    }

    @Test fun packagesDisambiguateEqualNamesAndAllRowsRemainReachable() {
        val entries = (1..24).map { AlertApp("org.example.app$it", "메시지") }
        assertEquals(entries, historyAppMatches(entries, "  "))
        assertEquals(entries, historyAppMatches(entries, "ㅁㅅㅈ"))
        assertEquals(listOf(entries.last()), historyAppMatches(entries, " EXAMPLE.APP24 "))
        assertEquals(emptyList<AlertApp>(), historyAppMatches(entries, "없는앱이름"))
    }
}
