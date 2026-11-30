package com.lagradost.cloudstream3.linux

import java.text.Normalizer

/**
 * Conservative title matching for the macOS global-search results.
 *
 * Providers sometimes return broad or unrelated rows for a query. Keep titles that
 * match the complete meaningful query (allowing punctuation, accents, and partial
 * final words), then put the closest title matches first. A trailing release year
 * is ignored because most provider titles don't include it.
 */
object MacSearchRelevance {
    private val separators = Regex("[^\\p{L}\\p{N}]+")
    private val marks = Regex("\\p{M}+")
    private val year = Regex("(18[7-9]\\d|19\\d\\d|20\\d\\d|2100)")
    private val stopWords = setOf("a", "an", "and", "at", "for", "in", "of", "on", "the", "to")

    private fun normalize(value: String): String =
        separators.replace(
            marks.replace(Normalizer.normalize(value, Normalizer.Form.NFKD).lowercase(), ""),
            " ",
        ).trim().replace(Regex("\\s+"), " ")

    private fun queryTerms(query: String): List<String> {
        val all = normalize(query).split(' ').filter { it.isNotBlank() }
        val withoutYear = all.filterNot { year.matches(it) }
        val meaningful = withoutYear.filterNot { it in stopWords }
        return (meaningful.ifEmpty { withoutYear }).ifEmpty { all }
    }

    /** Higher scores are better; zero means the title does not match the query. */
    fun score(query: String, title: String): Int {
        val terms = queryTerms(query)
        if (terms.isEmpty()) return 1
        val normalizedTitle = normalize(title)
        if (normalizedTitle.isBlank()) return 0

        val phrase = terms.joinToString(" ")
        if (normalizedTitle == phrase) return 1_000
        if (normalizedTitle.startsWith("$phrase ")) return 950
        if (normalizedTitle.contains(phrase)) return 900

        val titleTerms = normalizedTitle.split(' ')
        val matched = terms.count { term -> titleTerms.any { it == term || it.startsWith(term) } }
        if (matched != terms.size) return 0

        val exact = terms.count { term -> titleTerms.any { it == term } }
        return 700 + exact * 10 + matched
    }

    /** Stable ranking: ties preserve the order returned by the extension. */
    fun <T> rank(query: String, items: List<T>, titleOf: (T) -> String): List<T> =
        items.withIndex()
            .map { indexed -> Triple(indexed.index, indexed.value, score(query, titleOf(indexed.value))) }
            .filter { it.third > 0 }
            .sortedWith(compareByDescending<Triple<Int, T, Int>> { it.third }.thenBy { it.first })
            .map { it.second }
}
