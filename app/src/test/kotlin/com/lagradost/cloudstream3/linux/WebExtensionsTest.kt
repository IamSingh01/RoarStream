package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
}
