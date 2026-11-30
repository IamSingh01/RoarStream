package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MacSearchRelevanceTest {
    private data class Result(val title: String)

    @Test
    fun `ranks exact and prefix title matches ahead of broader matches`() {
        val results = listOf(
            Result("The Dune Sea"),
            Result("Dune: Part Two"),
            Result("Dune"),
            Result("Moon"),
        )

        val ranked = MacSearchRelevance.rank("Dune", results) { it.title }

        assertEquals(listOf("Dune", "Dune: Part Two", "The Dune Sea"), ranked.map { it.title })
        assertTrue(ranked.none { it.title == "Moon" })
    }

    @Test
    fun `matches punctuation separated words and ignores a trailing release year`() {
        val results = listOf(
            Result("Man of Steel"),
            Result("Spider-Man: No Way Home"),
            Result("Spider-Man"),
            Result("Spider Island"),
        )

        val ranked = MacSearchRelevance.rank("spider man 2021", results) { it.title }

        assertEquals(listOf("Spider-Man", "Spider-Man: No Way Home"), ranked.map { it.title })
    }

    @Test
    fun `matches accents without allowing only a partial multiword match`() {
        val results = listOf(
            Result("Amélie"),
            Result("Amelie"),
            Result("A Million Ways"),
        )

        val ranked = MacSearchRelevance.rank("amelie", results) { it.title }

        assertEquals(listOf("Amélie", "Amelie"), ranked.map { it.title })
    }

    @Test
    fun `keeps original provider order for equal relevance scores`() {
        val results = listOf(Result("Spider-Man: Homecoming"), Result("Spider-Man: Far From Home"))

        assertEquals(results, MacSearchRelevance.rank("spider man", results) { it.title })
    }
}
