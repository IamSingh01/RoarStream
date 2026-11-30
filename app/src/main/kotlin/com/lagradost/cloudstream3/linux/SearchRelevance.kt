package com.lagradost.cloudstream3.linux

/**
 * Removes provider false-positives from global search and ranks the remaining
 * results by how closely their titles match the user's query.
 *
 * Common grammatical words are ignored when the query has meaningful terms,
 * so a search for "the lure" does not accept every title containing "the".
 */
object SearchRelevance {
    private val ignoredTerms = setOf(
        "a", "an", "and", "are", "as", "at", "be", "by", "for", "from",
        "in", "is", "it", "of", "on", "or", "the", "to", "with"
    )

    private fun normalize(value: String): String =
        value.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun terms(value: String): List<String> =
        normalize(value).split(' ').filter(String::isNotBlank)

    /**
     * Keeps results containing every meaningful query term in the title.
     * Prefix matches are allowed for partially typed words. Exact phrase
     * matches receive the highest score; remaining ties preserve provider order.
     */
    fun <T> filter(query: String, items: List<T>, title: (T) -> String): List<T> {
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isBlank() || items.isEmpty()) return emptyList()

        val queryTerms = terms(normalizedQuery)
        val meaningfulTerms = queryTerms.filterNot { it in ignoredTerms }
        val requiredTerms = meaningfulTerms.ifEmpty { queryTerms }
        val phraseQuery = normalizedQuery

        return items.mapNotNull { item ->
            val normalizedTitle = normalize(title(item))
            if (normalizedTitle.isBlank()) return@mapNotNull null

            val titleTerms = terms(normalizedTitle)
            val matched = requiredTerms.all { queryTerm ->
                titleTerms.any { titleTerm -> titleTerm == queryTerm || titleTerm.startsWith(queryTerm) }
            }
            if (!matched) return@mapNotNull null

            val score = when {
                normalizedTitle == phraseQuery -> 3
                normalizedTitle.startsWith("$phraseQuery ") || normalizedTitle.contains(" $phraseQuery ") -> 2
                else -> 1
            }
            item to score
        }.sortedByDescending { it.second }.map { it.first }
    }
}
