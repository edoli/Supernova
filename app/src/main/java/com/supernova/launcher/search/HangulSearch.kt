package com.supernova.launcher.search

import java.text.Normalizer

internal object HangulSearch {
    private const val INITIALS = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val VOWELS = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private const val FINALS = "\u0000ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"
    private const val INITIAL_KEYS = "rRseEfaqQtTdwWczxvg"
    private val vowelKeys = listOf("k", "o", "i", "O", "j", "p", "u", "P", "h", "hk", "ho", "hl", "y",
        "n", "nj", "np", "nl", "b", "m", "ml", "l")
    private val finalKeys = listOf("", "r", "R", "rt", "s", "sw", "sg", "e", "f", "fr", "fa", "fq", "ft",
        "fx", "fv", "fg", "a", "q", "qt", "t", "T", "d", "w", "c", "z", "x", "v", "g")
    private const val SYLLABLES_PER_INITIAL = 21 * 28
    private const val FINAL_COUNT = 28
    private const val MIN_KEYBOARD_TYPO_QUERY = 6
    private const val SHIFTED_KEYS = "QWERTOP"
    private const val NON_HANGUL_KEY = '\u0000'
    private val decomposedSyllable = Regex("[ᄀ-ᄒ][ᅡ-ᅵ][ᆨ-ᇂ]?|[가-힣][ᆨ-ᇂ]")

    fun composeQuery(text: String): String =
        decomposedSyllable.replace(text) { Normalizer.normalize(it.value, Normalizer.Form.NFC) }

    class ComposedLabel(val text: String, private val offsets: IntArray) {
        fun originalRange(range: IntRange): IntRange = offsets[range.first] until offsets[range.last + 1]
    }

    // A decomposed syllable becomes one search character. Keep its full
    // original span for highlighting.
    fun composeLabel(label: String): ComposedLabel? {
        val syllables = decomposedSyllable.findAll(label).iterator()
        if (!syllables.hasNext()) return null
        val offsets = IntArray(label.length + 1)
        val text = buildString(label.length) {
            var source = 0
            while (syllables.hasNext()) {
                val syllable = syllables.next()
                while (source < syllable.range.first) {
                    offsets[length] = source
                    append(label[source++])
                }
                val composed = Normalizer.normalize(syllable.value, Normalizer.Form.NFC)
                offsets[length] = source
                append(composed[0])
                // A syllable that already has a final cannot absorb another one.
                if (composed.length > 1) {
                    offsets[length] = syllable.range.last
                    append(composed[1])
                }
                source = syllable.range.last + 1
            }
            while (source < label.length) {
                offsets[length] = source
                append(label[source++])
            }
            offsets[length] = label.length
        }
        return ComposedLabel(text, offsets)
    }

    class Query(text: String) {
        private val syllables = text.takeIf { it.any { char -> char.isHangul() } }
            ?.map { it.compatibilityJamo() }
        private val keys = keyboardQuery(text)
        private val allowKeyTypo = syllables == null && text.length >= MIN_KEYBOARD_TYPO_QUERY

        fun match(label: String, wordStarts: List<Int>): AppMatcher.Match? {
            if ((syllables == null && keys == null) || label.none { it.isHangul() }) return null
            return syllables?.let { findSyllables(label, it) }
                ?.let { AppMatcher.Match(AppMatcher.TIER_HANGUL, listOf(it)) }
                ?: keys?.let { matchKeys(label, it, if (allowKeyTypo) wordStarts else emptyList()) }
        }
    }

    private fun findSyllables(label: String, query: List<Char>): IntRange? {
        for (start in 0..label.length - query.size) {
            if (query.indices.all { matchesSyllable(label[start + it], query[it]) }) {
                return start until start + query.size
            }
        }
        return null
    }

    private fun matchesSyllable(label: Char, query: Char): Boolean =
        label.compatibilityJamo().equals(query, ignoreCase = true) ||
            (label in '가'..'힣' && INITIALS[(label - '가') / SYLLABLES_PER_INITIAL] == query)

    private fun Char.isHangul(): Boolean =
        this in '가'..'힣' || this in 'ㄱ'..'ㅣ' || this in 'ᄀ'..'ᄒ' || this in 'ᅡ'..'ᅵ' || this in 'ᆨ'..'ᇂ'

    private fun Char.compatibilityJamo(): Char = when (this) {
        in 'ᄀ'..'ᄒ' -> INITIALS[this - 'ᄀ']
        in 'ᅡ'..'ᅵ' -> VOWELS[this - 'ᅡ']
        in 'ᆨ'..'ᇂ' -> FINALS[this - 'ᆨ' + 1]
        else -> this
    }

    private fun keyboardQuery(text: String): String? = when {
        text.any { it.isHangul() } && text.all { it.isHangul() || it == ' ' } ->
            buildString { text.forEach { appendKeys(it) } }
        text.isNotEmpty() && text.all { it in 'a'..'z' || it in 'A'..'Z' || it == ' ' } ->
            buildString(text.length) { text.forEach { append(if (it in SHIFTED_KEYS) it else it.lowercaseChar()) } }
        else -> null
    }

    // The same Dubeolsik keys describe Latin input and the intermediate text
    // produced by a Korean IME. For example, 캌 and 카ㅋ both start 카카오톡.
    private fun matchKeys(label: String, query: String, typoStarts: List<Int>): AppMatcher.Match? {
        val offsets = IntArray(label.length + 1)
        val keys = buildString {
            for (i in label.indices) {
                offsets[i] = length
                appendKeys(label[i])
            }
            offsets[label.length] = length
        }
        val start = label.indices.firstOrNull { label[it].isHangul() && keys.startsWith(query, offsets[it]) }
        val exact = start?.let { offsets[it] until offsets[it] + query.length }
        val found = exact ?: typoStarts.firstNotNullOfOrNull { startOfWord ->
            if (!label[startOfWord].isHangul()) null else AppMatcher.typoAt(keys, offsets[startOfWord], query)
                ?.takeUnless { keys.indexOf(NON_HANGUL_KEY, it.first) in it }
        } ?: return null

        val first = offsets.binarySearch(found.first)
        val end = offsets.binarySearch(found.last)
        val last = if (end >= 0) end else -end - 2
        val tier = if (exact != null) AppMatcher.TIER_HANGUL else AppMatcher.TIER_TYPO
        return AppMatcher.Match(tier, listOf(first..last))
    }

    private fun StringBuilder.appendKeys(char: Char) {
        if (char in '가'..'힣') {
            val index = char - '가'
            append(INITIAL_KEYS[index / SYLLABLES_PER_INITIAL])
            append(vowelKeys[index % SYLLABLES_PER_INITIAL / FINAL_COUNT])
            append(finalKeys[index % FINAL_COUNT])
        } else {
            appendJamoKeys(char.compatibilityJamo())
        }
    }

    private fun StringBuilder.appendJamoKeys(char: Char) {
        val initial = INITIALS.indexOf(char)
        val vowel = VOWELS.indexOf(char)
        val final = FINALS.indexOf(char)
        when {
            initial >= 0 -> append(INITIAL_KEYS[initial])
            vowel >= 0 -> append(vowelKeys[vowel])
            final > 0 -> append(finalKeys[final])
            char == ' ' -> append(char)
            else -> append(NON_HANGUL_KEY)
        }
    }
}
