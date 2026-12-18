package com.supernova.launcher.search

import com.supernova.shared.search.KoreanNameCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KoreanNameCodecTest {
    @Test
    fun encodesWordBoundariesAndLetterNamesForTheModel() {
        assertArrayEquals(
            intArrayOf(28, 3, 8, 1, 20, 27, 30, 7, 30, 16, 30, 20, 29),
            KoreanNameCodec.encode("ChatGPT")
        )
        assertArrayEquals(
            intArrayOf(28, 3, 1, 6, 5, 27, 12, 1, 20, 20, 5, 29),
            KoreanNameCodec.encode("Café – Latte")
        )
        assertNull(KoreanNameCodec.encode("9GAG"))
        assertNull(KoreanNameCodec.encode("A".repeat(31)))
    }

    @Test
    fun decodesDistinctSyllablesInScoreOrderAndSkipsBlankPositions() {
        val width = KoreanNameCodec.OUTPUT_WIDTH
        val logits = FloatArray(2 * width) { -100f }
        logits[0] = 100f
        logits[width + 1] = 5f
        logits[width + 3] = 3f
        logits[width + 20] = 5f
        logits[width + 21] = 4f
        logits[width + 41] = 5f

        assertEquals(listOf("가", "개", "나"), KoreanNameCodec.decode(logits, 2))
    }
}
