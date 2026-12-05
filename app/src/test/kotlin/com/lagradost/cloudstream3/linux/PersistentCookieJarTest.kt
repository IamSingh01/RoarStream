package com.lagradost.cloudstream3.linux

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class PersistentCookieJarTest {
    @Test
    fun `expired cookies are removed when loading a request`() {
        val dir = Files.createTempDirectory("cookie-jar")
        try {
            val jar = PersistentCookieJar(dir.resolve("cookies.json").toFile())
            val url = "https://example.com/watch".toHttpUrl()
            val expired = Cookie.Builder()
                .name("session")
                .value("old")
                .domain("example.com")
                .path("/")
                .expiresAt(System.currentTimeMillis() - 1_000)
                .build()

            jar.saveFromResponse(url, listOf(expired))
            assertEquals(1, jar.size)

            assertEquals(emptyList(), jar.loadForRequest(url))
            assertEquals(0, jar.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `valid cookies remain available for matching requests`() {
        val dir = Files.createTempDirectory("cookie-jar")
        try {
            val jar = PersistentCookieJar(dir.resolve("cookies.json").toFile())
            val url = "https://example.com/watch".toHttpUrl()
            val cookie = Cookie.Builder()
                .name("session")
                .value("current")
                .domain("example.com")
                .path("/")
                .expiresAt(System.currentTimeMillis() + 60_000)
                .build()

            jar.saveFromResponse(url, listOf(cookie))

            assertEquals(listOf(cookie), jar.loadForRequest(url))
            assertEquals(1, jar.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
