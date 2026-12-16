package com.supernova.agent

import org.junit.Assert.*
import org.junit.Test

class OrganizerTest {
    private fun photo(name: String, time: Long = 1723500000000, size: Long = 10) =
        Entry(name, name, "image/jpeg", size, time, true, true)

    @Test fun dedupKeepsFirstAndSkipsUnknownOrUniqueSizes() {
        val set = listOf(photo("a"), photo("b"), photo("c"), photo("d", size = -1), photo("e", size = 11))
        val plan = Organizer.plan(set.reversed(), Rule.DUPLICATES, "") {
            when (it.name) {
                "a", "b" -> "first"
                "c" -> "second"
                else -> error("unexpected hash")
            }
        }
        assertEquals(listOf("b"), plan.map { it.name })
        assertEquals("Duplicates", plan.single().folder)
    }

    @Test fun renameAvoidsCollisionsAndPathInput() {
        val plan = Organizer.plan(listOf(photo("File_0001.JPG"), photo("new.jpg"), photo("../skip")),
            Rule.RENAME, "../File:") { error("unexpected hash") }
        assertEquals(listOf("File_0002.JPG", "File_0003.jpg"), plan.map { it.name })
    }

    @Test fun monthSkipsNonMediaUndatedAndUnsupported() {
        val files = listOf(photo("ok"), photo("missing", time = 0), photo("pdf").copy(mime = "application/pdf"),
            photo("blocked").copy(movable = false))
        val plan = Organizer.plan(files, Rule.MONTH, "") { error("unexpected hash") }
        assertEquals("2024-08", plan.single().folder)
        assertEquals("ok", plan.single().name)
    }
}
