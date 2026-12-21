package com.lagradost.cloudstream3.linux

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** A user-added website exposed through the same MainAPI/catalogue pipeline as an extension. */
data class WebExtensionSite(val name: String, val url: String, val pages: List<Pair<String, String>>, val isNsfw: Boolean = false)

object WebExtensions {
    private const val PREFS = "custom_web_extensions"
    private const val KEY = "sites"
    private val prefs get() = Platform.context.getSharedPreferences(PREFS, 0)
    private val instances = ConcurrentHashMap<String, WebPageProvider>()

    fun sites(): List<WebExtensionSite> = runCatching {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val pagesJson = item.optJSONArray("pages") ?: JSONArray()
            val pages = (0 until pagesJson.length()).mapNotNull { p ->
                val page = pagesJson.optJSONObject(p) ?: return@mapNotNull null
                val name = page.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = page.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                name to url
            }
            val url = item.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            WebExtensionSite(item.optString("name").ifBlank { URI(url).host ?: url }, url, pages.ifEmpty { listOf("Home" to url) }, item.optBoolean("isNsfw", false))
        }
    }.getOrDefault(emptyList())

    fun providers(): List<MainAPI> {
        val current = sites()
        val keys = current.map { it.url }.toSet()
        instances.keys.removeIf { it !in keys }
        return current.map { site -> instances.computeIfAbsent(site.url) { WebPageProvider(site) } }
    }

    suspend fun add(rawUrl: String, isNsfw: Boolean = false): WebExtensionSite = withTimeout(18_000) {
        val normalized = normalize(rawUrl)
        require(sites().none { it.url.equals(normalized, true) }) { "This webpage is already added." }
        val document = fetch(normalized)
        val discoveredTitle = cleanTitle(document.title()).ifBlank { URI(normalized).host ?: normalized }
        val duplicateName = Engine.allProviders().any { it.name.equals(discoveredTitle, true) }
        val title = if (duplicateName) discoveredTitle + " (" + URI(normalized).host + ")" else discoveredTitle
        val pages = linkedMapOf("Home" to normalized)
        val excluded = setOf("home", "about", "contact", "login", "log in", "register", "sign up", "privacy", "terms", "dmca", "faq")
        document.select("header a[href], nav a[href], [role=navigation] a[href]").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { return@forEach }
            val label = cleanTitle(anchor.text().ifBlank { anchor.attr("title") })
            if (label.length !in 2..42 || label.lowercase() in excluded) return@forEach
            if (!sameHost(normalized, href) || href == normalized) return@forEach
            if (href.startsWith("mailto:") || href.startsWith("javascript:")) return@forEach
            pages.putIfAbsent(label, href)
        }
        if (pages.size == 1) {
            document.select("a[href]").take(80).forEach { anchor ->
                val href = anchor.absUrl("href").ifBlank { return@forEach }
                val label = cleanTitle(anchor.text().ifBlank { anchor.attr("title") })
                val categoryLike = listOf("movie", "film", "series", "show", "tv", "anime", "latest", "trending", "popular", "catalog", "category", "genre", "drama").any { label.contains(it, true) || href.contains(it, true) }
                if (!categoryLike || label.length !in 3..42 || label.lowercase() in excluded) return@forEach
                if (!sameHost(normalized, href) || href == normalized || anchor.selectFirst("img") != null) return@forEach
                if (href.contains("search", true) || href.contains("login", true)) return@forEach
                pages.putIfAbsent(label, href)
            }
        }
        val site = WebExtensionSite(title, normalized, pages.entries.take(13).map { it.key to it.value }, isNsfw)
        save(sites().filterNot { it.url.equals(normalized, true) } + site)
        instances[normalized] = WebPageProvider(site)
        PluginManager.bumpVersion()
        site
    }

    fun remove(url: String) {
        save(sites().filterNot { it.url.equals(url, true) })
        instances.remove(url)
        PluginManager.bumpVersion()
    }

    private fun save(sites: List<WebExtensionSite>) {
        val array = JSONArray()
        sites.forEach { site ->
            val pages = JSONArray()
            site.pages.forEach { (name, url) -> pages.put(JSONObject().put("name", name).put("url", url)) }
            array.put(JSONObject().put("name", site.name).put("url", site.url).put("pages", pages).put("isNsfw", site.isNsfw))
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private fun normalize(raw: String): String {
        val input = raw.trim().let { if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it" }
        val uri = URI(input).normalize()
        require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) { "Only HTTP and HTTPS webpages are supported." }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null) { "Enter a valid webpage URL." }
        return URI(uri.scheme.lowercase(), null, uri.host.lowercase(), uri.port, uri.path?.takeIf { it.isNotBlank() } ?: "/", uri.query, null).toASCIIString().trimEnd('/')
    }

    internal suspend fun fetch(url: String) = Jsoup.parse(app.get(url).text, url)
    internal fun sameHost(base: String, candidate: String): Boolean = runCatching {
        val root = URI(base).host?.lowercase() ?: return@runCatching false
        val target = URI(candidate).host?.lowercase() ?: return@runCatching false
        target == root || target.endsWith(".$root") || root.endsWith(".$target")
    }.getOrDefault(false)
    internal fun absolute(base: String, value: String): String =
        runCatching { URI(base).resolve(value).toString() }.getOrDefault("")
    internal fun cleanTitle(value: String): String =
        value.replace(Regex("\\s+"), " ").replace(Regex("(?i)\\.(html?|php|aspx?)$"), "").trim()
}

private class WebPageProvider(private val site: WebExtensionSite) : MainAPI() {
    override var name: String = site.name
    override var mainUrl: String = site.url
    override var lang: String = "en"
    override val hasMainPage: Boolean = true
    override val mainPage: List<MainPageData> = site.pages.map { (name, url) -> MainPageData(name, url, false) }
    override val supportedTypes = if (site.isNsfw) setOf(TvType.NSFW) else setOf(TvType.Movie, TvType.TvSeries)
    override val getMainPageTimeoutMs: Long = 15_000
    override val searchTimeoutMs: Long = 12_000
    private val pageUrls = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageMap = pageUrls.computeIfAbsent(request.data) { ConcurrentHashMap<Int, String>().apply { put(1, request.data) } }
        val currentUrl = pageMap[page] ?: return newHomePageResponse(request, emptyList(), hasNext = false)
        val doc = WebExtensions.fetch(currentUrl)
        val items = parseCards(doc, currentUrl)
        val next = doc.selectFirst("a[rel=next], link[rel=next]")?.absUrl("href")
            ?.takeIf { WebExtensions.sameHost(site.url, it) }
            ?: doc.select("a[href]").firstOrNull { it.text().trim().matches(Regex("(?i)(next|older|›|»|→)")) }
                ?.absUrl("href")?.takeIf { WebExtensions.sameHost(site.url, it) }
        if (!next.isNullOrBlank() && next != currentUrl) pageMap[page + 1] = next
        return newHomePageResponse(request, items, hasNext = !next.isNullOrBlank() && next != currentUrl)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val home = WebExtensions.fetch(site.url)
        val form = home.select("form").firstOrNull { candidate ->
            candidate.select("input[name]").any { input ->
                input.attr("name").lowercase() in setOf("s", "q", "query", "search", "keyword", "keywords")
            }
        } ?: return emptyList()
        if (!form.attr("method").equals("get", true) && form.attr("method").isNotBlank()) return emptyList()
        val field = form.select("input[name]").firstOrNull {
            it.attr("name").lowercase() in setOf("s", "q", "query", "search", "keyword", "keywords")
        } ?: return emptyList()
        val action = form.absUrl("action").ifBlank { site.url }
        val separator = if (action.contains("?")) "&" else "?"
        val searchUrl = action + separator + URLEncoder.encode(field.attr("name"), "UTF-8") +
            "=" + URLEncoder.encode(query, "UTF-8")
        return parseCards(WebExtensions.fetch(searchUrl), searchUrl)
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? {
        if (!WebExtensions.sameHost(site.url, url)) return null
        val doc = WebExtensions.fetch(url)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: doc.title()
        if (title.isBlank()) return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { WebExtensions.absolute(url, it) }
            ?: doc.selectFirst("img")?.let { imageUrl(it, url) }
        val description = doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst("article p, main p, .description, .plot")?.text()
        val year = Regex("\\b(19|20)\\d{2}\\b").find(doc.text())?.value?.toIntOrNull()
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            posterUrl = poster
            plot = description?.takeIf { it.isNotBlank() }
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!WebExtensions.sameHost(site.url, data)) return false

        // Many catalogues render an empty HTML shell and put the real player URL in
        // lazy iframe attributes or JavaScript player configuration. Walk those
        // references instead of relying only on literal <video src> tags.
        val visited = linkedSetOf<String>()
        val media = linkedSetOf<String>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(data to data)

        fun resolve(base: String, raw: String): String {
            val value = raw.trim()
                .removeSurrounding("\"", "\"")
                .removeSurrounding("'", "'")
                .replace("&amp;", "&")
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("\\u003d", "=")
                .replace("\\u002F", "/")
            if (value.isBlank() || value.startsWith("data:", true) ||
                value.startsWith("blob:", true) || value.startsWith("javascript:", true)) return ""
            return WebExtensions.absolute(base, value)
        }

        fun isMedia(url: String): Boolean {
            val path = runCatching { URI(url).path.orEmpty() }.getOrDefault(url)
            return Regex("(?i)\\.(m3u8|mp4|m4v|mpd|mp3|webm|mkv|mov|ts)$").containsMatchIn(path) ||
                Regex("(?i)[?&](file|url|src|source|video)=https?%3a").containsMatchIn(url)
        }

        val mediaPattern = Regex(
            """(?i)(https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|m4v|mpd|webm|mkv|mov)(?:\?[^\s"'<>\\]*)?|//[^\s"'<>\\]+?\.(?:m3u8|mp4|m4v|mpd|webm|mkv|mov)(?:\?[^\s"'<>\\]*))"""
        )
        val playerUrlPattern = Regex(
            """(?i)["'](?:file|src|source|hls|dash|video|url|contentUrl)["']\s*:\s*["']([^"'<>]+)["']"""
        )

        while (pending.isNotEmpty() && visited.size < 10) {
            val (pageUrl, referer) = pending.removeFirst()
            if (!visited.add(pageUrl)) continue
            val page = runCatching { WebExtensions.fetch(pageUrl) }.getOrNull() ?: continue

            // Native media tags, common lazy-load attributes and player data attributes.
            page.select("video, video source, source, iframe, [data-video], [data-file], [data-src], [data-hls], [data-mp4], [data-url], [data-embed]").forEach { node ->
                val attrs = listOf(
                    "src", "data-src", "data-lazy-src", "data-original", "data-video",
                    "data-file", "data-hls", "data-mp4", "data-url", "data-embed",
                    "data-player", "content"
                )
                attrs.forEach { attr ->
                    val raw = node.attr(attr).takeIf { it.isNotBlank() } ?: return@forEach
                    val target = resolve(pageUrl, raw)
                    if (!target.startsWith("http")) return@forEach
                    if (isMedia(target)) media.add(target)
                    else if (node.tagName().equals("iframe", true) || attr in setOf("data-embed", "data-player")) {
                        if (visited.size + pending.size < 10) pending.add(target to pageUrl)
                    }
                }
            }

            // Player configs are frequently embedded in inline scripts (JWPlayer,
            // Video.js, custom players) and are invisible to Jsoup's media selectors.
            val html = page.html()
            val searchableHtml = html.replace("\\/", "/")
            (mediaPattern.findAll(searchableHtml).map { it.value } +
                playerUrlPattern.findAll(html).map { it.groupValues[1] })
                .forEach { raw ->
                    val target = resolve(pageUrl, raw)
                    if (target.startsWith("http") && isMedia(target)) media.add(target)
                }

            // Also follow player iframe URLs found inside scripts or JSON attributes.
            Regex("""(?i)["'](?:embed|iframe|player_url|embed_url)["']\\s*:\\s*["']([^"'<>]+)["']""")
                .findAll(html).forEach { match ->
                    val target = resolve(pageUrl, match.groupValues[1])
                    if (target.startsWith("http") && !isMedia(target) &&
                        visited.size + pending.size < 10) pending.add(target to pageUrl)
                }

            // Some pages expose the actual media URL in OpenGraph / JSON-LD metadata.
            page.select("meta[property=og:video], meta[property=og:video:url], meta[name=twitter:player:stream], video[content]").forEach { node ->
                val raw = node.attr("content").ifBlank { node.attr("src") }
                val target = resolve(pageUrl, raw)
                if (target.startsWith("http") && isMedia(target)) media.add(target)
            }
        }

        var found = false
        media.take(12).forEachIndexed { index, source ->
            found = true
            val type = when {
                source.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                source.contains(".mpd", true) -> ExtractorLinkType.M3U8
                else -> ExtractorLinkType.VIDEO
            }
            val label = if (media.size > 1) "$name Source ${index + 1}" else "$name Source"
            callback(newExtractorLink(name, label, source, type) {
                referer = data
            })
        }
        return found
    }

    private fun parseCards(doc: org.jsoup.nodes.Document, base: String): List<SearchResponse> {
        val results = linkedMapOf<String, SearchResponse>()
        doc.select("article a[href], .movie a[href], .item a[href], .film a[href], .card a[href], a[href]").forEach { anchor ->
            val card = anchor.parent()?.takeIf {
                it.tagName() in setOf("article", "li") || it.classNames().any { c -> c.contains("item") || c.contains("movie") || c.contains("card") || c.contains("film") }
            }
            val image = anchor.selectFirst("img") ?: card?.selectFirst("img")
            val href = anchor.absUrl("href").ifBlank { WebExtensions.absolute(base, anchor.attr("href")) }
            if (!href.startsWith("http") || !WebExtensions.sameHost(site.url, href) || href == base) return@forEach
            val title = WebExtensions.cleanTitle(
                image?.attr("alt").orEmpty().ifBlank {
                    anchor.attr("title").ifBlank { anchor.attr("data-title").ifBlank { anchor.text() } }
                }
            )
            if (title.length !in 1..160 || title.equals(site.name, true)) return@forEach
            val style = anchor.attr("style").ifBlank { card?.attr("style").orEmpty() }
            val background = Regex("url\\(['\\\"]?(.*?)['\\\"]?\\)", RegexOption.IGNORE_CASE).find(style)?.groupValues?.getOrNull(1)
            val posterRaw = image?.let { imageUrl(it, base) }
                ?: listOf(anchor.attr("data-poster"), anchor.attr("data-src"), background.orEmpty()).firstOrNull { it.isNotBlank() }?.let { WebExtensions.absolute(base, it) }
            val poster = posterRaw?.takeIf { it.startsWith("http") } ?: return@forEach
            if (results.containsKey(href)) return@forEach
            val year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()
            results[href] = newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                this.year = year
            }
        }
        return results.values.toList()
    }

    private fun imageUrl(image: org.jsoup.nodes.Element, base: String): String {
        val raw = image.attr("data-src").ifBlank {
            image.attr("data-lazy-src").ifBlank { image.attr("data-original").ifBlank { image.attr("src") } }
        }.ifBlank { image.attr("srcset").substringBefore(',').substringBefore(' ').trim() }
        return WebExtensions.absolute(base, raw)
    }
}
