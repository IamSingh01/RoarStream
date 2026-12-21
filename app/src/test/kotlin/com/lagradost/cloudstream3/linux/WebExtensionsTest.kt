package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jsoup.Jsoup

class WebExtensionsTest {
    @Test
    fun acceptsTheSiteAndItsSubdomains() {
        assertTrue(WebExtensions.sameHost("https://example.com", "https://www.example.com/catalog"))
        assertTrue(WebExtensions.sameHost("https://www.example.com", "https://example.com/title/one"))
        assertTrue(WebExtensions.sameHost("https://example.com", "https://example.com/title/one"))
    }

    @Test
    fun rejectsLookalikeAndUnrelatedHosts() {
        assertFalse(WebExtensions.sameHost("https://example.com", "https://example.com.evil.test/title"))
        assertFalse(WebExtensions.sameHost("https://example.com", "https://another.test/title"))
        assertFalse(WebExtensions.sameHost("https://example.com", "javascript:alert(1)"))
    }
    @Test
    fun detectsExplicitAdultRatingMetadata() {
        val document = Jsoup.parse(
            """<html><head><title>Example</title><meta name="rating" content="RTA-5042-1996-1400-1577-RTA"></head></html>"""
        )
        assertTrue(WebExtensions.detectNsfw(document, "https://example.test"))
    }

    @Test
    fun detectsAdultCataloguesWithoutFlaggingMainstreamSexTitles() {
        val adult = Jsoup.parse(
            """<html><head><title>Family Movies</title></head><body>
                <article><a href="/one"><img alt="FAMILYXXX - Stepsister Wants a Ride"></a></article>
                <article><a href="/two"><img alt="Step-son shares bed with MILF stepmom"></a></article>
                <article><a href="/three"><img alt="busty 18yo TEEN enjoys pussy fucking"></a></article>
                <article><a href="/four"><img alt="A normal comedy"></a></article>
            </body></html>"""
        )
        assertTrue(WebExtensions.detectNsfw(adult, "https://family.example"))

        val normal = Jsoup.parse(
            """<html><head><title>Sex and the City</title>
                <meta name="description" content="Sex and the City: a mainstream comedy catalogue">
            </head><body><h1>Popular films</h1></body></html>"""
        )
        assertFalse(WebExtensions.detectNsfw(normal, "https://movies.example"))
    }


    @Test
    fun usesBrandNameInsteadOfDomainAndTagline() {
        val document = Jsoup.parse(
            """<html><head>
                <title>MyFlix.com - Watch Movies and TV Shows Online</title>
                <meta property="og:site_name" content="MyFlix.com | Free Movies Online">
            </head></html>"""
        )
        assertTrue(WebExtensions.siteDisplayName(document, "https://www.myflix.com") == "MyFlix")
    }

    @Test
    fun fallsBackToCleanDomainBrandWhenMetadataIsMissing() {
        val document = Jsoup.parse(
            """<html><head><title>Watch thousands of movies free - Stream now</title></head></html>"""
        )
        assertTrue(WebExtensions.siteDisplayName(document, "https://www.cine-world.net") == "Cine World")
    }

    @Test
    fun keepsTextOnlyCatalogueCardsWithoutPosters() {
        val site = WebExtensionSite("Example", "https://example.test", listOf("Home" to "https://example.test"))
        val provider = WebPageProvider(site)
        val document = Jsoup.parse(
            """<div class="video-item">
                <h3><a href="/watch/one">A complete video title</a></h3>
                <a class="watch" href="/watch/one">Watch video</a>
            </div>""",
            "https://example.test/"
        )

        val results = provider.parseCards(document, "https://example.test/")
        assertTrue(results.size == 1)
        assertTrue(results.first().name == "A complete video title")
        assertTrue(results.first().posterUrl == null)
    }

    @Test
    fun readsLazyLoadedCataloguePosters() {
        val site = WebExtensionSite("Example", "https://example.test", listOf("Home" to "https://example.test"))
        val provider = WebPageProvider(site)
        val document = Jsoup.parse(
            """<article class="movie-item">
                <a href="/watch/one"><img data-src="/images/poster.jpg" alt="A movie title"></a>
            </article>""",
            "https://example.test/"
        )

        val result = provider.parseCards(document, "https://example.test/").single()
        assertTrue(result.posterUrl == "https://example.test/images/poster.jpg")
    }

}
