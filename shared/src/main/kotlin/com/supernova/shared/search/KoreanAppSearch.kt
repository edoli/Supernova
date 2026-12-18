package com.supernova.shared.search

import com.supernova.shared.KoreanAppNames

internal object KoreanAppSearch {
    // The next rank in each tier is reserved for an automatically generated name.
    private const val EXACT_RANK = 0
    private const val PREFIX_RANK = 2
    private const val PARTIAL_RANK = 4

    fun modelNames(app: SearchableApp, transcribe: (String) -> List<String>): List<String> {
        if (KoreanAppNames[app.packageName] != null) return emptyList()
        return sequenceOf(app.englishTitle, app.label)
            .filterNotNull()
            .distinct()
            .firstNotNullOfOrNull { title -> transcribe(title).takeIf { it.isNotEmpty() } }
            .orEmpty()
    }

    class Query(text: String) {
        private val compact = text.filterNot(Char::isWhitespace)
        private val hangul = compact.takeIf { it.any(Char::isHangul) && it.all { c -> c.isHangul() || c in '0'..'9' } }
            ?.let { HangulSearch.Query(it) }

        fun rank(app: SearchableApp): Int? {
            val query = hangul ?: return null
            val conventional = KoreanAppNames[app.packageName]?.korean
            val names = conventional ?: app.koreanModelNames
            return names.mapNotNull { matchRank(it, query, conventional != null) }
                .minOrNull()?.plus(if (conventional != null) 0 else 1)
        }

        private fun matchRank(name: String, query: HangulSearch.Query, conventional: Boolean): Int? = when {
            name == compact -> EXACT_RANK
            compact.length < 2 && !conventional -> null
            name.startsWith(compact) -> PREFIX_RANK
            query.match(name, emptyList()) != null -> PARTIAL_RANK
            else -> null
        }
    }
}

private fun Char.isHangul(): Boolean = this in '가'..'힣' || this in 'ㄱ'..'ㅣ' || this in 'ᄀ'..'ᇿ'
