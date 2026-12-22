package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebExtensionsTest {
    @Test
    fun identifiesCloudflareBrowserChallengePages() {
        val justAMoment = org.jsoup.Jsoup.parse("<html><head><title>Just a moment...</title></head><body>Enable JavaScript</body></html>")
        val challengeScript = org.jsoup.Jsoup.parse("<html><head><title>Welcome</title></head><body><script src='/cdn-cgi/challenge-platform/scripts/jsd/main.js'></script></body></html>")
        val normal = org.jsoup.Jsoup.parse("<html><head><title>PussySpace</title></head><body>Recently posted videos</body></html>")

        assertTrue(WebExtensions.isBrowserChallenge(justAMoment))
        assertTrue(WebExtensions.isBrowserChallenge(challengeScript))
        assertFalse(WebExtensions.isBrowserChallenge(normal))
    }

    @Test
    fun doesNotUseChallengeTitleAsSavedSiteName() {
        assertTrue(WebExtensions.isChallengeTitle("Just a moment..."))
        assertFalse(WebExtensions.isChallengeTitle("PussySpace"))
    }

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
}
