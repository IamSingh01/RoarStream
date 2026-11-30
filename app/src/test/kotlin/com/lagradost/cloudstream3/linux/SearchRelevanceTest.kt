package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertEquals

class SearchRelevanceTest {
    private data class Result(val name: String)

    @Test
    fun `common query words do not make unrelated titles relevant`() {
        val results = listOf(
            Result("The Good Liar"),
            Result("Lara and the Beat"),
            Result("Larry the Cable Guy Remain Seated"),
            Result("The Lure"),
            Result("Tomb Raider: The Legend of Lara Croft"),
        )

        assertEquals(
            listOf("The Lure"),
            SearchRelevance.filter("the lure", results) { it.name }.map { it.name }
        )
    }

    @Test
    fun `meaningful query terms must all match title words`() {
        val results = listOf(
            Result("The Lure"),
            Result("Lure of the Sea"),
            Result("The Good Liar"),
        )

        assertEquals(
            listOf("The Lure", "Lure of the Sea"),
            SearchRelevance.filter("the lure", results) { it.name }.map { it.name }
        )
    }

    @Test
    fun `partial words and punctuation are supported`() {
        val results = listOf(Result("The Lure: A Story"), Result("Lunar Escape"))

        assertEquals(
            listOf("The Lure: A Story"),
            SearchRelevance.filter("lur", results) { it.name }.map { it.name }
        )
    }

    @Test
    fun `exact phrase is ranked before other matching titles`() {
        val results = listOf(Result("A Lure for the Lost"), Result("The Lure"))

        assertEquals(
            listOf("The Lure", "A Lure for the Lost"),
            SearchRelevance.filter("the lure", results) { it.name }.map { it.name }
        )
    }
}
