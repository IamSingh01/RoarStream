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
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.Request
import okhttp3.Headers.Companion.toHeaders
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A user-added website exposed through the same MainAPI/catalogue pipeline as an extension. */
data class WebExtensionSite(val name: String, val url: String, val pages: List<Pair<String, String>>, val isNsfw: Boolean = false, val tagline: String = "") {
    /** Name shown in source selectors; custom websites stay visibly identifiable. */
    val dropdownName: String get() = name
}

object WebExtensions {
    private const val PREFS = "custom_web_extensions"
    private const val KEY = "sites"
    private const val BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val prefs get() = Platform.context.getSharedPreferences(PREFS, 0)

    /** Reproduce the page context used by browser-based media players for hotlink-protected files. */
    internal fun streamHeaders(referer: String): Map<String, String> = buildMap {
        put("User-Agent", BROWSER_USER_AGENT)
        put("Accept", "*/*")
        put("Accept-Encoding", "identity")
        put("Accept-Language", "en-US,en;q=0.9")
        if (referer.isNotBlank()) {
            // Keep the exact exposing page as Referer. Some media hosts return 404
            // unless both Referer and the initiating page's Origin are present.
            put("Referer", referer)
            runCatching {
                val page = URI(referer)
                if (!page.scheme.isNullOrBlank() && !page.rawAuthority.isNullOrBlank()) {
                    put("Origin", "${page.scheme}://${page.rawAuthority}")
                }
            }
        }
    }

    internal fun isMediaUrl(url: String): Boolean {
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault(url)
        return Regex("(?i)\\.(m3u8|mp4|m4v|mpd|mp3|webm|mkv|mov|ts)$").containsMatchIn(path) ||
            Regex("(?i)[?&](file|url|src|source|video)=https?%3a").containsMatchIn(url)
    }

    /** Reject extension-looking URLs that actually return an HTML error/placeholder page. */
    internal fun isPlayableMediaResponse(contentType: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val type = contentType.substringBefore(';').trim().lowercase()
        val textHead = bytes.take(512).toByteArray().toString(Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        val lowerHead = textHead.lowercase()
        val playlist = textHead.startsWith("#EXTM3U")
        val dash = textHead.contains("<MPD", ignoreCase = true)
        if (type == "text/html" || type == "application/xhtml+xml" ||
            lowerHead.startsWith("<!doctype html") || lowerHead.startsWith("<html") ||
            lowerHead.startsWith("access denied") || lowerHead.startsWith("not found")) return false
        if (type.startsWith("text/")) return playlist || dash

        val mp4 = bytes.size >= 16 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
        val webm = bytes.size >= 16 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        val transportStream = bytes.size >= 3 * 188 && (0..2).all { bytes[it * 188] == 0x47.toByte() }
        val mediaMime = type.startsWith("video/") || type.startsWith("audio/") ||
            type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml")
        return mp4 || webm || transportStream || playlist || dash || (mediaMime && bytes.size >= 32)
    }

    internal suspend fun isPlayableMediaCandidate(url: String, referer: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val headers = streamHeaders(referer) + ("Range" to "bytes=0-1023")
                val request = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
                val client = app.baseClient.newBuilder()
                    .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                client.newCall(request).execute().use { response ->
                    response.isSuccessful && isPlayableMediaResponse(
                        response.header("Content-Type").orEmpty(),
                        response.peekBody(1024).bytes()
                    )
                }
            }.getOrDefault(false)
        }
    private val instances = ConcurrentHashMap<String, WebPageProvider>()
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Notify UI consumers without forcing a global provider-registry refresh. */
    fun onChange(listener: () -> Unit) {
        changeListeners += listener
    }

    private fun notifyChanged() {
        changeListeners.forEach { listener -> runCatching { listener() } }
    }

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
            val storedName = item.optString("name").trim()
            val storedTagline = item.optString("tagline").trim()
            val hostName = URI(url).host.orEmpty().removePrefix("www.").substringBefore('.')
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                .ifBlank { url }
            // Older entries could have the SEO page title stored as the website name
            // and the short brand stored in the tagline field. Repair that mapping.
            val nameLooksLikeSeoTitle = storedName.length > 28 ||
                storedName.contains(" | ") || storedName.contains(" — ") || storedName.contains(" - ")
            val taglineLooksLikeBrand = storedTagline.isNotBlank() && storedTagline.length in 2..24 &&
                !storedTagline.contains(" | ") && !storedTagline.contains(" — ")
            val siteName = when {
                isChallengeTitle(storedName) -> hostName
                nameLooksLikeSeoTitle && taglineLooksLikeBrand -> storedTagline
                storedName.isBlank() -> hostName
                else -> storedName
            }
            val siteTagline = if (nameLooksLikeSeoTitle && taglineLooksLikeBrand) storedName else storedTagline
            WebExtensionSite(siteName, url, pages.ifEmpty { listOf("Home" to url) }, item.optBoolean("isNsfw", false), siteTagline)
        }
    }.getOrDefault(emptyList())

    /** Re-apply the saved custom-website label after generic provider overrides. The URL is the stable identity; names may be edited. */
    internal fun applyDisplayName(api: MainAPI) {
        val site = sites().firstOrNull {
            it.url.trimEnd('/').equals(api.mainUrl.trimEnd('/'), ignoreCase = true)
        } ?: return
        api.name = site.dropdownName
    }

    fun providers(): List<MainAPI> {
        val current = sites()
        val keys = current.map { it.url }.toSet()
        instances.keys.removeIf { it !in keys }
        return current.map { site ->
            instances.computeIfAbsent(site.url) { WebPageProvider(site) }.also { it.updateDisplayDetails(site) }
        }
    }

    internal fun isCustomProvider(providerName: String): Boolean =
        sites().any { it.dropdownName.equals(providerName, ignoreCase = true) || it.name.equals(providerName, ignoreCase = true) }

    /** Match a custom website by host, not exact URL text (slashes, ports and paths may differ). */
    internal fun isCustomSiteUrl(value: String): Boolean {
        val candidateHost = runCatching { URI(value).host?.lowercase()?.removePrefix("www.") }.getOrNull()
            ?: return false
        return sites().any { site ->
            runCatching { URI(site.url).host?.lowercase()?.removePrefix("www.") == candidateHost }
                .getOrDefault(false)
        }
    }

    /**
     * Provider names can be wrapped or rewritten by the source pipeline. Identify a manual
     * webpage by its saved site host too, using both the media URL and its Referer.
     */
    internal fun isCustomStream(
        providerName: String,
        streamUrl: String,
        headers: Map<String, String>,
    ): Boolean {
        val saved = sites()
        if (saved.any { it.dropdownName.equals(providerName, ignoreCase = true) || it.name.equals(providerName, ignoreCase = true) }) return true
        fun host(value: String): String? = runCatching {
            URI(value).host?.lowercase()?.removePrefix("www.")
        }.getOrNull()
        val requestHosts = buildSet<String> {
            host(streamUrl)?.let { add(it) }
            headers.entries.firstOrNull { it.key.equals("Referer", true) }
                ?.value?.let(::host)?.let { add(it) }
        }
        return saved.any { site -> host(site.url)?.let { it in requestHosts } == true }
    }

    /** Host and file extension only; never expose token-bearing paths or query strings in logs. */
    internal fun diagnosticEndpoint(rawUrl: String): String = runCatching {
        val uri = URI(rawUrl)
        val extension = uri.path.substringAfterLast('.', "none").take(8)
        "${uri.host ?: "?"}/….$extension"
    }.getOrDefault("unknown")

    suspend fun add(rawUrl: String, isNsfw: Boolean = false): WebExtensionSite = withTimeout(18_000) {
        val normalized = normalize(rawUrl)
        require(sites().none { it.url.equals(normalized, true) }) { "This webpage is already added." }
        val document = fetch(normalized)
        val discoveredTitle = cleanTitle(document.title()).ifBlank { URI(normalized).host ?: normalized }
        val hostName = URI(normalized).host.orEmpty().removePrefix("www.").substringBefore('.')
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            .ifBlank { discoveredTitle }
        val duplicateName = Engine.allProviders().any { it.name.equals(hostName, true) }
        val title = if (duplicateName) hostName + " (" + URI(normalized).host + ")" else hostName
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
                val categoryLike = listOf("video", "videos", "movie", "movies", "film", "films", "series", "show", "tv", "anime", "latest", "trending", "popular", "catalog", "category", "categories", "genre", "drama", "channel", "channels", "model", "models", "pornstar", "performer", "most viewed", "top rated").any { label.contains(it, true) || href.contains(it, true) }
                if (!categoryLike || label.length !in 3..42 || label.lowercase() in excluded) return@forEach
                if (!sameHost(normalized, href) || href == normalized || anchor.selectFirst("img") != null) return@forEach
                if (href.contains("search", true) || href.contains("login", true)) return@forEach
                pages.putIfAbsent(label, href)
            }
        }
        val site = WebExtensionSite(title, normalized, pages.entries.take(13).map { it.key to it.value }, isNsfw, discoveredTitle.takeIf { !it.equals(title, true) }.orEmpty())
        save(sites().filterNot { it.url.equals(normalized, true) } + site)
        instances[normalized] = WebPageProvider(site)
        notifyChanged()
        site
    }

    /** Change one saved webpage's classification and replace its live provider immediately. */
    fun setNsfw(url: String, isNsfw: Boolean): WebExtensionSite? {
        val current = sites().firstOrNull { it.url.equals(url, true) } ?: return null
        if (current.isNsfw == isNsfw) return current
        val updated = current.copy(isNsfw = isNsfw)
        save(sites().map { if (it.url.equals(url, true)) updated else it })
        // Replace the cached instance so its supportedTypes reflects the new classification.
        instances[updated.url] = WebPageProvider(updated)
        notifyChanged()
        return updated
    }

    /** Persist editable display metadata and notify source selectors without restarting active providers. */
    fun updateDetails(url: String, name: String, tagline: String): WebExtensionSite? {
        val current = sites().firstOrNull { it.url.equals(url, true) } ?: return null
        val cleanName = name.trim().ifBlank { URI(url).host.orEmpty().removePrefix("www.") }
        val cleanTagline = tagline.trim()
        if (current.name == cleanName && current.tagline == cleanTagline) return current
        val updated = current.copy(name = cleanName, tagline = cleanTagline)
        save(sites().map { if (it.url.equals(url, true)) updated else it })
        // Keep the provider object stable: active shelves and selected sources may hold it.
        // Updating its display name in place avoids restarting Home or flashing the picker.
        instances[updated.url]?.updateDisplayDetails(updated) ?: run {
            instances[updated.url] = WebPageProvider(updated)
        }
        notifyChanged()
        return updated
    }

    fun remove(url: String) {
        save(sites().filterNot { it.url.equals(url, true) })
        instances.remove(url)
        notifyChanged()
    }

    private fun save(sites: List<WebExtensionSite>) {
        val array = JSONArray()
        sites.forEach { site ->
            val pages = JSONArray()
            site.pages.forEach { (name, url) -> pages.put(JSONObject().put("name", name).put("url", url)) }
            array.put(JSONObject().put("name", site.name).put("tagline", site.tagline).put("url", site.url).put("pages", pages).put("isNsfw", site.isNsfw))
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

    internal suspend fun fetch(url: String): org.jsoup.nodes.Document {
        val response = app.get(url, headers = mapOf(
            "User-Agent" to BROWSER_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Upgrade-Insecure-Requests" to "1"
        )).text
        val document = Jsoup.parse(response, url)
        if (isBrowserChallenge(document)) {
            throw IllegalStateException(
                "This website is showing a Cloudflare browser verification page. RoarStream's native catalogue reader cannot complete that check, so no catalogue content was loaded. Open the site in a regular browser; if the site owner allows automated access, a supported catalogue/API endpoint is needed."
            )
        }
        return document
    }

    internal fun isChallengeTitle(title: String): Boolean =
        title.trim().equals("just a moment...", true) ||
            title.trim().equals("just a moment", true) ||
            title.trim().equals("attention required! | cloudflare", true)

    internal fun isBrowserChallenge(document: org.jsoup.nodes.Document): Boolean {
        if (isChallengeTitle(document.title())) return true
        val html = document.html().lowercase()
        val body = document.body()?.text().orEmpty().lowercase()
        return html.contains("/cdn-cgi/challenge-platform/") ||
            html.contains("cf-chl-") ||
            (body.contains("performing security verification") && body.contains("cloudflare")) ||
            (body.contains("checking if the site connection is secure") && body.contains("cloudflare"))
    }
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

private class WebPageProvider(@Volatile private var site: WebExtensionSite) : MainAPI() {
    override var name: String = site.dropdownName

    fun updateDisplayDetails(updated: WebExtensionSite) {
        site = updated
        name = updated.dropdownName
    }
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
        val term = query.trim()
        if (term.isBlank()) return emptyList()

        val home = WebExtensions.fetch(site.url)
        val searchNames = setOf("s", "q", "query", "search", "keyword", "keywords", "term")
        // Prefer a real search form, including forms whose input is type=search but
        // uses a site-specific parameter name.
        val form = home.select("form").firstOrNull { candidate ->
            candidate.select("input[name], textarea[name]").any { input ->
                input.attr("name").lowercase() in searchNames ||
                    input.attr("type").equals("search", true) ||
                    input.attr("placeholder").contains("search", true)
            } || candidate.attr("role").equals("search", true)
        }
        val searchUrl = if (form != null &&
            (form.attr("method").isBlank() || form.attr("method").equals("get", true))) {
            val inputs = form.select("input[name], textarea[name]")
            val field = inputs.firstOrNull {
                it.attr("name").lowercase() in searchNames ||
                    it.attr("type").equals("search", true) ||
                    it.attr("placeholder").contains("search", true)
            } ?: inputs.firstOrNull()
            if (field != null) {
                val action = form.absUrl("action").ifBlank { site.url }
                val params = linkedMapOf<String, String>()
                inputs.forEach { input ->
                    val name = input.attr("name").trim()
                    if (name.isNotBlank() && !input.attr("type").equals("submit", true) &&
                        !input.attr("type").equals("password", true)) {
                        params[name] = if (input == field) term else input.attr("value")
                    }
                }
                if (field.attr("name").isBlank()) null
                else action + (if (action.contains("?")) "&" else "?") +
                    params.entries.joinToString("&") {
                        URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
                    }
            } else null
        } else null

        // WordPress and many video catalogues use the standard ?s= search route,
        // even when their search form is injected by JavaScript and absent in HTML.
        val candidates = linkedSetOf<String>()
        if (!searchUrl.isNullOrBlank()) candidates += searchUrl
        val encoded = URLEncoder.encode(term, "UTF-8")
        candidates += site.url + (if (site.url.contains("?")) "&" else "?") + "s=" + encoded
        candidates += site.url.trimEnd('/') + "/?s=" + encoded
        candidates += site.url.trimEnd('/') + "/search/" + encoded + "/"

        for (candidate in candidates) {
            val results = runCatching {
                val document = WebExtensions.fetch(candidate)
                parseCards(document, candidate, searchResults = true)
            }.getOrDefault(emptyList())
            if (results.isNotEmpty()) return results.distinctBy { it.url }
        }
        return emptyList()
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
        // Keep the page that exposed each stream: nested players may require that
        // exact iframe URL as Referer, rather than the original title page URL.
        val media = linkedMapOf<String, String>()
        val pending = ArrayDeque<Pair<String, String>>()
        var found = false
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

        val mediaPattern = Regex(
            """(?i)(https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|m4v|mpd|webm|mkv|mov)(?:\?[^\s"'<>\\]*)?|//[^\s"'<>\\]+?\.(?:m3u8|mp4|m4v|mpd|webm|mkv|mov)(?:\?[^\s"'<>\\]*))"""
        )
        val playerUrlPattern = Regex(
            """(?i)["'](?:file|src|source|hls|dash|video|url|contentUrl)["']\s*:\s*["']([^"'<>]+)["']"""
        )

        while (pending.isNotEmpty() && visited.size < 10) {
            val (pageUrl, referer) = pending.removeFirst()
            if (!visited.add(pageUrl)) continue
            // A cross-host iframe may itself be a direct MP4/HLS file. Preserve it
            // as a stream instead of passing it to an embed-page extractor.
            if (WebExtensions.isMediaUrl(pageUrl)) {
                media.putIfAbsent(pageUrl, referer)
                continue
            }
            // Delegate external player pages to CloudStream's registered extractors.
            if (!WebExtensions.sameHost(site.url, pageUrl)) {
                runCatching {
                    loadExtractor(pageUrl, referer, subtitleCallback) { link ->
                        found = true
                        android.util.Log.w("custom-stream", "extractor provider=$name source=${WebExtensions.diagnosticEndpoint(link.url)} type=${link.type} headers=${link.getAllHeaders().keys.joinToString()}")
                        callback(link)
                    }
                }.onFailure {
                    android.util.Log.w("custom-stream", "extractor provider=$name embed=${WebExtensions.diagnosticEndpoint(pageUrl)} failed=${it.javaClass.simpleName}")
                }
                continue
            }
            val page = runCatching { WebExtensions.fetch(pageUrl) }.getOrNull() ?: continue

            // Native media tags, common lazy-load attributes and player data attributes.
            page.select("a[href], video, video source, source, iframe, [data-video], [data-file], [data-src], [data-hls], [data-mp4], [data-url], [data-embed]").forEach { node ->
                val attrs = listOf(
                    "href", "src", "data-src", "data-lazy-src", "data-original", "data-video",
                    "data-file", "data-hls", "data-mp4", "data-url", "data-embed",
                    "data-player", "content"
                )
                attrs.forEach { attr ->
                    val raw = node.attr(attr).takeIf { it.isNotBlank() } ?: return@forEach
                    val target = resolve(pageUrl, raw)
                    if (!target.startsWith("http")) return@forEach
                    if (WebExtensions.isMediaUrl(target)) media.putIfAbsent(target, pageUrl)
                    else if (node.tagName().equals("iframe", true) || attr in setOf("data-embed", "data-player")) {
                        if (visited.size + pending.size < 10) pending.add(target to pageUrl)
                    }
                }
            }

            // Player configs are frequently embedded in inline scripts (JWPlayer,
            // Video.js, custom players) and are invisible to Jsoup's media selectors.
            val html = page.html()
            val searchableHtml = html
                .replace("\\/", "/")
                .replace("\\u0026", "&").replace("\\u003d", "=")
                .replace("\\u003a", ":").replace("\\u002F", "/")
                .replace("\\x3A", ":").replace("\\x2F", "/")
            val expandedPlayerKeys = Regex(
                """(?i)["'](?:file|src|source|hls|dash|video|url|contentUrl|content_url|video_url|stream_url|mp4|m3u8)["']\s*[:=]\s*["']([^"'<>]+)["']"""
            )
            (mediaPattern.findAll(searchableHtml).map { it.value } +
                playerUrlPattern.findAll(searchableHtml).map { it.groupValues[1] } +
                expandedPlayerKeys.findAll(searchableHtml).map { it.groupValues[1] })
                .forEach { raw ->
                    val target = resolve(pageUrl, raw)
                    if (target.startsWith("http") && WebExtensions.isMediaUrl(target)) media.putIfAbsent(target, pageUrl)
                }

            // Also follow player iframe URLs found inside scripts or JSON attributes.
            Regex("""(?i)["'](?:embed|iframe|player_url|embed_url)["']\\s*:\\s*["']([^"'<>]+)["']""")
                .findAll(html).forEach { match ->
                    val target = resolve(pageUrl, match.groupValues[1])
                    if (target.startsWith("http") && !WebExtensions.isMediaUrl(target) &&
                        visited.size + pending.size < 10) pending.add(target to pageUrl)
                }

            // Some pages expose the actual media URL in OpenGraph / JSON-LD metadata.
            page.select("meta[property=og:video], meta[property=og:video:url], meta[name=twitter:player:stream], video[content]").forEach { node ->
                val raw = node.attr("content").ifBlank { node.attr("src") }
                val target = resolve(pageUrl, raw)
                if (target.startsWith("http") && WebExtensions.isMediaUrl(target)) media.putIfAbsent(target, pageUrl)
            }
        }

        android.util.Log.w("custom-stream", "discovery provider=$name title=${WebExtensions.diagnosticEndpoint(data)} pagesVisited=${visited.size} directMedia=${media.size} found=$found")
        val verified = media.entries.take(12).mapNotNull { entry ->
            val source = entry.key
            val sourceReferer = entry.value
            val valid = WebExtensions.isPlayableMediaCandidate(source, sourceReferer)
            android.util.Log.w(
                "custom-stream",
                "candidate provider=$name source=${WebExtensions.diagnosticEndpoint(source)} verified=$valid " +
                    "refererHost=${runCatching { URI(sourceReferer).host }.getOrNull() ?: "none"}"
            )
            entry.takeIf { valid }
        }
        verified.forEachIndexed { index, entry ->
            val source = entry.key
            val sourceReferer = entry.value
            found = true
            val path = runCatching { URI(source).path.orEmpty() }.getOrDefault(source)
            val type = when {
                path.endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
                path.endsWith(".mpd", true) -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            val label = if (verified.size > 1) "$name Source " + (index + 1) else "$name Source"
            callback(newExtractorLink(name, label, source, type) {
                referer = sourceReferer
                headers = WebExtensions.streamHeaders(sourceReferer)
            })
        }
        if (media.isNotEmpty() && verified.isEmpty()) {
            android.util.Log.w("custom-stream", "no playable candidates provider=$name rejected=${media.size.coerceAtMost(12)} reason=non-media-response")
        }
        return found
    }

    private fun parseCards(doc: org.jsoup.nodes.Document, base: String, searchResults: Boolean = false): List<SearchResponse> {
        val results = linkedMapOf<String, SearchResponse>()

        // Inspect each same-site link and walk its ancestors: many sites put the
        // thumbnail and title beside the anchor rather than inside it.
        doc.select("a[href]").forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { WebExtensions.absolute(base, anchor.attr("href")) }
            if (!href.startsWith("http") || !WebExtensions.sameHost(site.url, href) || href == base) return@forEach
            if (href.startsWith("mailto:", true) || href.startsWith("javascript:", true)) return@forEach

            val ancestors = mutableListOf<org.jsoup.nodes.Element>()
            var parent = anchor.parent()
            repeat(5) {
                if (parent != null) {
                    ancestors.add(parent!!)
                    parent = parent!!.parent()
                }
            }
            val image = anchor.selectFirst("img") ?: ancestors.firstNotNullOfOrNull { it.selectFirst("img") }
            val nearbyTitle = ancestors.asSequence()
                .mapNotNull { it.selectFirst("[title], [data-title], [data-name], h1, h2, h3, h4, .title, .name, figcaption") }
                .map { it.attr("title").ifBlank { it.attr("data-title").ifBlank { it.attr("data-name").ifBlank { it.text() } } } }
                .firstOrNull { it.isNotBlank() }
            val titleRaw = sequenceOf(
                image?.attr("alt"), anchor.attr("title"), anchor.attr("data-title"),
                anchor.attr("data-name"), anchor.attr("aria-label"), nearbyTitle, anchor.text()
            ).filterNotNull().firstOrNull { it.isNotBlank() }.orEmpty()
            val title = WebExtensions.cleanTitle(titleRaw)
            if (title.length !in 2..160 || title.equals(site.name, true)) return@forEach

            val style = sequenceOf(anchor.attr("style"), *ancestors.map { it.attr("style") }.toTypedArray())
                .firstOrNull { it.contains("url(", true) }.orEmpty()
            val background = Regex("url\\(['\\\"]?(.*?)['\\\"]?\\)", RegexOption.IGNORE_CASE)
                .find(style)?.groupValues?.getOrNull(1)
            val posterRaw = image?.let { imageUrl(it, base) }
                ?: sequenceOf(
                    anchor.attr("data-poster"), anchor.attr("data-src"), anchor.attr("data-image"),
                    anchor.attr("data-thumb"), background.orEmpty()
                ).firstOrNull { it.isNotBlank() }?.let { WebExtensions.absolute(base, it) }
            val poster = posterRaw?.takeIf { it.startsWith("http") }
            val path = runCatching { URI(href).path.orEmpty().lowercase() }.getOrDefault("")
            val cardLike = ancestors.any { node ->
                node.tagName() in setOf("article", "li") ||
                    node.classNames().any { c ->
                        listOf("item", "movie", "video", "card", "film", "thumb", "post", "entry", "result").any { c.contains(it) }
                    }
            }
            val explicitLink = listOf("title", "data-title", "data-name", "aria-label").any { anchor.attr(it).isNotBlank() }
            val hasVisual = image != null || poster != null
            val detailPath = listOf("/video/", "/videos/", "/movie/", "/movies/", "/watch/", "/view/", "/clip/", "/episode/")
                .any { path.contains(it) }
            if (!hasVisual && !cardLike && !explicitLink && !detailPath && !searchResults) return@forEach
            val identity = title.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            if (identity.isBlank() || results.containsKey(identity)) return@forEach

            val year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()
            results[identity] = newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                this.year = year
            }
        }

        // Read JSON-LD and embedded application state where catalogue entries are
        // present in the response even if JavaScript normally renders the cards.
        doc.select("script[type=application/ld+json], script#__NEXT_DATA__, script#__NUXT_DATA__, script[type=application/json]").forEach { script ->
            val raw = script.data().ifBlank { script.html() }
            runCatching {
                fun walk(value: Any?) {
                    when (value) {
                        is JSONObject -> {
                            val url = value.optString("url").ifBlank { value.optString("@id") }
                            val title = value.optString("name").ifBlank { value.optString("headline") }
                            val imageValue = value.opt("image")
                            val imageRaw = when (imageValue) {
                                is JSONArray -> imageValue.optString(0)
                                is JSONObject -> imageValue.optString("url")
                                is String -> imageValue
                                else -> ""
                            }
                            if (url.isNotBlank() && title.isNotBlank()) {
                                val target = WebExtensions.absolute(base, url)
                                val poster = if (imageRaw.isNotBlank()) WebExtensions.absolute(base, imageRaw) else null
                                if (target.startsWith("http") && WebExtensions.sameHost(site.url, target) && target != base) {
                                    val cleanName = WebExtensions.cleanTitle(title)
                                    val identity = cleanName.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
                                    if (identity.isNotBlank()) results.putIfAbsent(identity, newMovieSearchResponse(cleanName, target, TvType.Movie) {
                                        posterUrl = poster
                                        year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()
                                    })
                                }
                            }
                            value.keys().forEach { key -> walk(value.opt(key)) }
                        }
                        is JSONArray -> for (i in 0 until value.length()) walk(value.opt(i))
                    }
                }
                walk(org.json.JSONTokener(raw).nextValue())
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
