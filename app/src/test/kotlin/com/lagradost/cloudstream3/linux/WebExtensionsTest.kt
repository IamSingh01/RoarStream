package com.lagradost.cloudstream3.linux

import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun recognisesDirectMediaFileEndpoints() {
        assertTrue(WebExtensions.isMediaUrl("https://viralxxxporn.com/get_file/3/4321e38b39b2e37c773809477f4e9e09/559000/559317/559317_720p.mp4"))
        assertTrue(WebExtensions.isMediaUrl("https://cdn.example.test/video/stream.m3u8?token=abc"))
        assertTrue(WebExtensions.isMediaUrl("https://example.test/watch?file=https%3A%2F%2Fcdn.example.test%2Fvideo.mp4"))
        assertFalse(WebExtensions.isMediaUrl("https://example.test/watch/559317"))
    }

    @Test
    fun suppliesBrowserHeadersForDiscoveredStreams() {
        val headers = WebExtensions.streamHeaders("https://example.test/watch/559317")
        assertEquals("https://example.test/watch/559317", headers["Referer"])
        assertEquals("*/*", headers["Accept"])
        assertEquals("identity", headers["Accept-Encoding"])
        assertEquals("https://example.test", headers["Origin"])
        assertTrue(headers["User-Agent"]?.contains("Chrome/131") == true)
    }

    @Test
    fun rejectsHtmlResponsesEvenWhenTheUrlLooksLikeVideo() {
        val html = "<html>no</html>".toByteArray()
        assertFalse(WebExtensions.isPlayableMediaResponse("text/html; charset=UTF-8", html))
        assertFalse(WebExtensions.isPlayableMediaResponse("text/html; charset=UTF-8", "error".toByteArray()))
    }

    @Test
    fun recognisesActualMediaSignatures() {
        val mp4 = ByteArray(32).also { "ftyp".toByteArray().copyInto(it, 4) }
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(20)
        val ts = ByteArray(188 * 3).also { for (i in 0..2) it[i * 188] = 0x47 }
        assertTrue(WebExtensions.isPlayableMediaResponse("application/octet-stream", mp4))
        assertTrue(WebExtensions.isPlayableMediaResponse("application/octet-stream", webm))
        assertTrue(WebExtensions.isPlayableMediaResponse("video/mp2t", ts))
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
