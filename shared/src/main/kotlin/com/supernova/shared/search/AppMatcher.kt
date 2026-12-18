package com.supernova.shared.search

import com.supernova.shared.KoreanAppNames

interface SearchableApp {
    val packageName: String
    val label: String
    val englishTitle: String?
    val koreanModelNames: List<String>
}

// Label matching shared by the drawer filter, the search window and card
// search. It accepts substrings, Hangul initials and keystrokes, runs across
// word starts ("ym" finds YouTube Music), and one typo. Tiers rank the results
// and ranges identify the original label characters to embolden.
object AppMatcher {

    // Lower tier = better. Ranges are char indices into the label.
    class Match(val tier: Int, val ranges: List<IntRange>, internal val pronunciationRank: Int = 0)

    const val TIER_PREFIX = 0
    const val TIER_WORD_PREFIX = 1
    const val TIER_SUBSTRING = 2
    internal const val TIER_HANGUL = 3
    // A run across word starts.
    const val TIER_LOOSE = 4
    // One typo off a word start.
    const val TIER_TYPO = 5

    // A typo stands level with a run in ranked results. Prefer the visible title to an alias.
    internal val appOrder = compareBy<Match> { it.tier.coerceAtMost(TIER_LOOSE) }
        .thenBy { it.ranges.isEmpty() }
        .thenBy { it.pronunciationRank }

    fun matches(label: String, query: String): Boolean = match(label, query) != null

    // A filtered list (drawer, Select apps): typo matches only when nothing
    // matches better, so "calc" lists Calculator without Calendar.
    fun <T> filter(items: List<T>, query: String, label: (T) -> String): List<T> =
        filterAny(items, query) { listOf(label(it)) }

    // The same, for items with more than one name (a shortcut screen and its
    // app): an item ranks by its best-matching name.
    fun <T> filterAny(items: List<T>, query: String, labels: (T) -> List<String>): List<T> {
        val matcher = Query(query)
        return filterByTier(items) { item -> labels(item).mapNotNull { matcher.match(it)?.tier }.minOrNull() }
    }

    fun match(label: String, query: String): Match? = Query(query).match(label)

    internal class Query(query: String) {
        private val text = HangulSearch.composeQuery(query.trim())
        private val literal = text.lowercase()
        private val compactLiteral = literal.filterNot(Char::isWhitespace)
        private val hangul = HangulSearch.Query(text)
        private val pronunciation by lazy(LazyThreadSafetyMode.NONE) { KoreanAppSearch.Query(text) }

        fun matchApp(app: SearchableApp): Match? {
            val titleMatch = matchAppTitles(app)
            if (titleMatch != null && titleMatch.tier <= TIER_HANGUL) return titleMatch
            return pronunciation.rank(app)?.let { Match(TIER_HANGUL, emptyList(), it) } ?: titleMatch
        }

        private fun matchAppTitles(app: SearchableApp): Match? {
            val labelMatch = match(app.label)
            if (compactLiteral.isEmpty() || labelMatch?.tier == TIER_PREFIX) return labelMatch
            val tier = sequenceOf(app.englishTitle, KoreanAppNames[app.packageName]?.english)
                .filterNotNull()
                .filter { it.isNotBlank() && it != app.label }
                .distinct()
                .mapNotNull(::englishTier)
                .minOrNull()
            // English title ranges are not offsets into the displayed label.
            return if (tier != null && (labelMatch == null || tier < labelMatch.tier)) {
                Match(tier, emptyList())
            } else {
                labelMatch
            }
        }

        private fun englishTier(title: String): Int? {
            val tier = match(title)?.tier
            return tier?.takeIf { it <= TIER_SUBSTRING } ?: compactEnglishTier(title) ?: tier
        }

        private fun compactEnglishTier(title: String): Int? {
            val compactTitle = title.lowercase().filterNot(Char::isWhitespace)
            return when {
                compactTitle.startsWith(compactLiteral) -> TIER_PREFIX
                compactLiteral in compactTitle -> TIER_SUBSTRING
                else -> null
            }
        }

        fun match(label: String): Match? {
            if (literal.isEmpty()) return null
            val composed = HangulSearch.composeLabel(label)
            val match = matchLabel(composed?.text ?: label)
            return if (composed == null) match else match?.let {
                Match(it.tier, it.ranges.map(composed::originalRange))
            }
        }

        private fun matchLabel(label: String): Match? {
            val lowercase = label.lowercase()
            val match = matchLowercase(lowercase) ?: return null
            return if (lowercase.length == label.length) match else restoreCaseOffsets(label, lowercase.length, match)
        }

        // Lowercasing can expand a character (İ becomes i + combining dot).
        private fun restoreCaseOffsets(label: String, lowercaseLength: Int, match: Match): Match {
            val offsets = IntArray(lowercaseLength)
            var offset = 0
            for (i in label.indices) {
                repeat(label[i].lowercase().length) { offsets[offset++] = i }
            }
            return Match(match.tier, match.ranges.map { offsets[it.first]..offsets[it.last] })
        }

        private fun matchLowercase(label: String): Match? {
            val length = literal.length
            if (label.startsWith(literal)) return Match(TIER_PREFIX, listOf(0 until length))
            val starts = wordStarts(label)
            val word = starts.firstOrNull { it > 0 && label.startsWith(literal, it) }
            val substring = word ?: label.indexOf(literal)
            return when {
                word != null -> Match(TIER_WORD_PREFIX, listOf(word until word + length))
                substring >= 0 -> Match(TIER_SUBSTRING, listOf(substring until substring + length))
                else -> matchApproximate(label, starts)
            }
        }

        private fun matchApproximate(label: String, starts: List<Int>): Match? {
            val korean = hangul.match(label, starts)
            return korean?.takeIf { it.tier == TIER_HANGUL }
                ?: runsFrom(label, starts, 0, literal, 0)?.let { Match(TIER_LOOSE, it) }
                ?: korean
                ?: oneTypo(label, starts, literal)?.let { Match(TIER_TYPO, listOf(it)) }
        }
    }

    private fun isSeparator(c: Char): Boolean = c == ' ' || c == '-' || c == '_' || c == '.' || c == '&' || c == '+' || c == '/'

    private fun wordStarts(l: String): List<Int> {
        val starts = ArrayList<Int>(4)
        for (i in l.indices) {
            if (!isSeparator(l[i]) && (i == 0 || isSeparator(l[i - 1]))) starts.add(i)
        }
        return starts
    }

    // Each query letter is spent either continuing the current run or at the
    // start of a later word. Runs are tried longest first and backtrack, so
    // "pla" still finds "Plx Launcher" as P + La.
    private fun runsFrom(l: String, starts: List<Int>, from: Int, q: String, qi: Int): List<IntRange>? {
        if (qi == q.length) return emptyList()
        for (k in from until starts.size) {
            val s = starts[k]
            if (l[s] != q[qi]) continue
            var max = 0
            while (s + max < l.length && qi + max < q.length &&
                l[s + max] == q[qi + max] && (max == 0 || !isSeparator(l[s + max]))
            ) {
                max++
            }
            for (len in max downTo 1) {
                val rest = runsFrom(l, starts, k + 1, q, qi + len) ?: continue
                return listOf(s until s + len) + rest
            }
        }
        return null
    }

    // One edit against a word-start prefix: a wrong letter, two letters
    // swapped, one letter too many, or one letter missing.
    private fun oneTypo(l: String, starts: List<Int>, q: String): IntRange? =
        starts.firstNotNullOfOrNull { typoAt(l, it, q) }

    internal fun typoAt(l: String, s: Int, q: String): IntRange? {
        val n = q.length
        val remaining = l.length - s
        return when {
            n < TYPO_MIN_CHARS -> null
            remaining >= n && substitutionOrSwap(l, s, q) -> s until s + n
            // Dropping a query letter must leave at least three letters.
            n > TYPO_MIN_CHARS && q.indices.any {
                l.regionMatches(s, q, 0, it) && l.regionMatches(s + it, q, it + 1, n - it - 1)
            } -> s until s + n - 1
            remaining > n && (1 until n).any {
                l.regionMatches(s, q, 0, it) && l.regionMatches(s + it + 1, q, it, n - it)
            } -> s until s + n + 1
            else -> null
        }
    }

    private fun substitutionOrSwap(l: String, s: Int, q: String): Boolean {
        val first = q.indices.firstOrNull { l[s + it] != q[it] } ?: return false
        val next = first + 1
        return l.regionMatches(s + next, q, next, q.length - next) ||
            (next < q.length && l[s + first] == q[next] && l[s + next] == q[first] &&
                l.regionMatches(s + next + 1, q, next + 1, q.length - next - 1))
    }

    private const val TYPO_MIN_CHARS = 3
}

internal fun <T> filterApps(items: List<T>, query: String, app: (T) -> SearchableApp): List<T> {
    val matcher = AppMatcher.Query(query)
    return filterByTier(items) { matcher.matchApp(app(it))?.tier }
}

private fun <T> filterByTier(items: List<T>, tier: (T) -> Int?): List<T> {
    val found = items.mapNotNull { item -> tier(item)?.let { item to it } }
    val exact = found.filter { it.second < AppMatcher.TIER_TYPO }
    return (exact.ifEmpty { found }).map { it.first }
}
