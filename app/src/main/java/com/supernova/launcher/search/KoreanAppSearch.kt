package com.supernova.launcher.search

import com.supernova.launcher.data.LaunchableApp
import com.supernova.shared.KoreanAppNames

internal object KoreanAppSearch {
    data class Name(val text: String, val conventional: Boolean)

    // The next rank in each tier is reserved for an automatically generated name.
    private const val EXACT_RANK = 0
    private const val PREFIX_RANK = 2
    private const val PARTIAL_RANK = 4

    fun names(app: LaunchableApp): List<Name> =
        KoreanAppNames[app.packageName]?.korean?.map { Name(it, conventional = true) }
            ?: app.koreanModelNames.map { Name(it, conventional = false) }

    fun modelNames(app: LaunchableApp, transcribe: (String) -> List<String>): List<String> {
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

        fun rank(app: LaunchableApp): Int? {
            val query = hangul ?: return null
            return app.koreanSearchNames.mapNotNull { name ->
                matchRank(name, query)?.plus(if (name.conventional) 0 else 1)
            }.minOrNull()
        }

        private fun matchRank(name: Name, query: HangulSearch.Query): Int? = when {
            name.text == compact -> EXACT_RANK
            compact.length < 2 && !name.conventional -> null
            name.text.startsWith(compact) -> PREFIX_RANK
            query.match(name.text, emptyList()) != null -> PARTIAL_RANK
            else -> null
        }
    }
}

private fun Char.isHangul(): Boolean = this in '가'..'힣' || this in 'ㄱ'..'ㅣ' || this in 'ᄀ'..'ᇿ'
