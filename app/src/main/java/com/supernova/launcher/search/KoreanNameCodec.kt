package com.supernova.launcher.search

import java.text.Normalizer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

internal object KoreanNameCodec {
    const val INPUT_SIZE = 32
    const val OUTPUT_WIDTH = 72

    private const val START = 28
    private const val END = 29
    private const val SPACE = 27
    private const val SPELL_LETTER = 30
    private const val SHORT_INITIALISM = 3
    private const val MAX_INITIALISM = 5
    private const val CANDIDATES = 3
    private const val MEDIAL = 20
    private const val CODA = 41
    private const val CODA_COUNT = 28
    private const val MEDIAL_COUNT = CODA - MEDIAL
    private const val SYLLABLES_PER_ONSET = MEDIAL_COUNT * CODA_COUNT

    private const val LATIN_VOWELS = "AEIOU"
    private val spelledShortNames = setOf("TV", "CPU", "GPU", "USB", "UK", "DJ", "PC", "CD", "DVD", "UI", "AI")
    private val dropped = Regex("""[\p{M}'’.]""")
    private val separators = Regex("""[\s\p{Z}‐–·-]+""")
    private val latinTitle = Regex("[A-Za-z ]+")
    private val wordBoundary = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

    // Return only the occupied positions. The runner pads the remaining tensor with zeros.
    fun encode(title: String): IntArray? {
        val plain = Normalizer.normalize(title, Normalizer.Form.NFKD)
            .replace(dropped, "")
            .replace(separators, " ")
            .trim()
        val capacity = INPUT_SIZE - 2
        if (plain.length > capacity || !latinTitle.matches(plain)) return null

        val marked = plain.replace(wordBoundary, " ").split(' ').joinToString(" ") { word ->
            if (spellsLetters(word)) {
                word.map { letter -> if (letter == 'W') "~~W" else "~$letter" }.joinToString("")
            } else {
                word
            }
        }
        val body = (if (marked.length <= capacity) marked else plain).lowercase(Locale.ROOT)
        return IntArray(body.length + 2).also { tokens ->
            tokens[0] = START
            body.forEachIndexed { index, char ->
                tokens[index + 1] = when (char) {
                    ' ' -> SPACE
                    '~' -> SPELL_LETTER
                    else -> char - 'a' + 1
                }
            }
            tokens[tokens.lastIndex] = END
        }
    }

    private fun spellsLetters(word: String): Boolean {
        if (word.length > MAX_INITIALISM || word.any { it !in 'A'..'Z' }) return false
        return when (word.length) {
            1 -> word != "A" && word != "I"
            in 2..SHORT_INITIALISM -> word in spelledShortNames ||
                word.last() !in LATIN_VOWELS || word.dropLast(1).any { it in LATIN_VOWELS }
            else -> word.none { it in LATIN_VOWELS }
        }
    }

    fun decode(logits: FloatArray, positions: Int): List<String> {
        var beam = listOf(Candidate("", 0.0))
        repeat(positions) { position ->
            val alternatives = syllables(logits, position * OUTPUT_WIDTH)
            beam = beam.flatMap { prefix ->
                alternatives.map { part ->
                    Candidate(prefix.text + part.text, prefix.score + part.score)
                }
            }.sortedByDescending(Candidate::score).distinctBy(Candidate::text).take(CANDIDATES)
        }
        return beam.map(Candidate::text).filter(String::isNotEmpty)
    }

    private fun syllables(logits: FloatArray, offset: Int): List<Candidate> {
        // The output gives separate onset, medial and coda logits. Onset zero skips
        // the position. Marginalizing the other two heads gives that skip its score.
        val onsets = topClasses(logits, offset, 1 until MEDIAL)
            .map { Part((it - 1) * SYLLABLES_PER_ONSET, logits[offset + it].toDouble()) }
        val medials = components(logits, offset + MEDIAL, MEDIAL_COUNT, CODA_COUNT)
        val codas = components(logits, offset + CODA, CODA_COUNT, 1)
        val spoken = combine(combine(onsets, medials), codas)
            .map { Candidate(('가' + it.code).toString(), it.score) }
        val skip = Candidate("", logits[offset].toDouble())
        return (spoken + skip).sortedByDescending(Candidate::score).take(CANDIDATES)
    }

    private fun components(logits: FloatArray, start: Int, count: Int, stride: Int): List<Part> {
        val top = topClasses(logits, start, 0 until count)
        val max = logits[start + top.first()]
        val normalizer = max + ln((0 until count).sumOf { exp((logits[start + it] - max).toDouble()) })
        return top.map { Part(it * stride, logits[start + it] - normalizer) }
    }

    private fun topClasses(logits: FloatArray, offset: Int, classes: IntRange): IntArray {
        val selected = IntArray(CANDIDATES) { -1 }
        for (rank in selected.indices) {
            var best = -1
            for (index in classes) {
                if (index !in selected && (best < 0 || logits[offset + index] > logits[offset + best])) best = index
            }
            selected[rank] = best
        }
        return selected
    }

    private fun combine(left: List<Part>, right: List<Part>): List<Part> =
        left.flatMap { a ->
            right.map { b -> Part(a.code + b.code, a.score + b.score) }
        }.sortedByDescending(Part::score).take(CANDIDATES)

    private data class Part(val code: Int, val score: Double)
    private data class Candidate(val text: String, val score: Double)
}
