package com.supernova.agent

import com.supernova.shared.search.KoreanNameSource
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryAppIndexTest {
    private val app = AlertApp("test.bluesky", "Bluesky")

    private class Model : KoreanNameSource {
        var calls = 0
        var closes = 0

        override fun names(title: String): List<String> {
            check(closes == 0)
            calls++
            return listOf("블루스카이")
        }

        override fun close() { closes++ }
    }

    @Test fun filteringUsesOnlyStringsAfterIndexingAndReopening() = runBlocking {
        repeat(2) {
            val model = Model()
            val entries = HistoryAppIndex.index(listOf(app), model) { null }
            assertEquals(1, model.closes)
            for (query in listOf("블루스카이", "ㅂㄹㅅㅋㅇ", "bluesky")) {
                assertEquals(entries, historyAppMatches(entries, query))
            }
            assertEquals(1, model.calls)
        }
    }

    @Test fun knownAliasesNeedNoInference() = runBlocking {
        val model = Model()
        val entries = HistoryAppIndex.index(listOf(AlertApp("com.kakao.talk", "KakaoTalk")), model) { null }
        assertEquals(0, model.calls)
        assertEquals(1, model.closes)
        assertEquals(entries, historyAppMatches(entries, "카톡"))
    }

    @Test fun closingThePickerDuringLookupReleasesTheModelAndStopsInference() = runBlocking {
        val model = Model()
        val job = launch {
            HistoryAppIndex.index(listOf(app, app.copy(pkg = "other")), model) {
                if (it.pkg == "other") cancel()
                null
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, model.calls)
        assertEquals(1, model.closes)
    }

    @Test fun failedLookupAlsoReleasesTheModel() = runBlocking {
        val model = Model()
        val failure = runCatching {
            HistoryAppIndex.index(listOf(app), model) { error("lookup failed") }
        }
        assertEquals("lookup failed", failure.exceptionOrNull()?.message)
        assertEquals(1, model.closes)
    }
}
