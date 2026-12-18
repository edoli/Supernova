package com.supernova.launcher.search

import androidx.test.platform.app.InstrumentationRegistry
import com.supernova.launcher.data.LaunchableApp
import com.supernova.shared.search.KoreanAppSearch
import com.supernova.shared.search.KoreanNameModel
import org.junit.Assert.assertEquals
import org.junit.Test

class KoreanNameModelTest {
    @Test
    fun packagedModelProvidesSearchCandidatesForUnknownPackage() {
        val model = KoreanNameModel(InstrumentationRegistry.getInstrumentation().targetContext)
        val app = LaunchableApp("test.bluesky", "Main", "Bluesky")
        val candidates = KoreanAppSearch.modelNames(app, model::names)
        assertEquals(listOf("블루스카", "블루스키", "블루스카이"), candidates)

        val indexed = app.copy(koreanModelNames = candidates)
        val provider = AppSearchProvider(apps = { listOf(indexed) })
        assertEquals(listOf(SearchResult.App(indexed)), provider.search("블루스카이"))
    }
}
