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
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** A user-added website exposed through the same MainAPI/catalogue pipeline as an extension. */
data class WebExtensionSite(
    val name: String,
    val url: String,
    val pages: List<Pair<String, String>>,
    val isNsfw: Boolean = false,
    /** False for sites saved by older builds; they are rechecked before being trusted as normal. */
    val classificationKnown: Boolean = true,
)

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
            WebExtensionSite(
                item.optString("name").ifBlank { URI(url).host ?: url }, url,
                pages.ifEmpty { listOf("Home" to url) },
                isNsfw = item.optBoolean("isNsfw", false),
                classificationKnown = item.optBoolean("classificationKnown", item.has("isNsfw")),
            )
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
        val discoveredTitle = siteDisplayName(document, normalized)
        val duplicateName = Engine.allProviders().any { it.name.equals(discoveredTitle, true) }
        val title = if (duplicateName) discoveredTitle + " (" + siteDisplayName(null, normalized) + ")" else discoveredTitle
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
                val categoryLike = listOf("movie", "film", "series", "show", "tv", "anime", "latest", "new", "trending", "popular", "catalog", "category", "genre", "drama", "video", "videos", "exclusive", "top", "hd", "porn", "xxx", "amateur", "pornstar", "channel").any { label.contains(it, true) || href.contains(it, true) }
                if (!categoryLike || label.length !in 3..42 || label.lowercase() in excluded) return@forEach
                if (!sameHost(normalized, href) || href == normalized || anchor.selectFirst("img") != null) return@forEach
                if (href.contains("search", true) || href.contains("login", true)) return@forEach
                pages.putIfAbsent(label, href)
            }
        }
        val site = WebExtensionSite(
            title, normalized, pages.entries.take(13).map { it.key to it.value },
            isNsfw = isNsfw,
        )
        save(sites().filterNot { it.url.equals(normalized, true) } + site)
        instances[normalized] = WebPageProvider(site)
        PluginManager.bumpVersion()
        site
    }

    /** Re-check sites saved before NSFW classification was introduced. */
    suspend fun recheckClassification(site: WebExtensionSite): WebExtensionSite = withTimeout(18_000) {
        if (site.classificationKnown) return@withTimeout site
        val document = fetch(site.url)
        // A user may have changed the toggle while this background check was running.
        val latest = sites().firstOrNull { it.url.equals(site.url, true) } ?: return@withTimeout site
        if (latest.classificationKnown) return@withTimeout latest
        val updated = latest.copy(isNsfw = detectNsfw(document, site.url), classificationKnown = true)
        save(sites().map { if (it.url.equals(site.url, true)) updated else it })
        instances.remove(site.url)
        PluginManager.bumpVersion()
        updated
    }

    fun isCustomSite(mainUrl: String): Boolean =
        sites().any { it.url.equals(mainUrl.trimEnd('/'), true) }

    /** Let the user correct a site's adult classification without removing and re-adding it. */
    fun setNsfw(url: String, isNsfw: Boolean) {
        val current = sites()
        if (current.none { it.url.equals(url, true) }) return
        val updated = current.map { site ->
            if (site.url.equals(url, true)) site.copy(isNsfw = isNsfw, classificationKnown = true) else site
        }
        save(updated)
        instances.remove(url)
        PluginManager.bumpVersion()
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
            array.put(JSONObject().put("name", site.name).put("url", site.url).put("pages", pages).put("isNsfw", site.isNsfw).put("classificationKnown", site.classificationKnown))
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
    /**
     * Conservative homepage classifier. It uses explicit site metadata and repeated adult-catalogue
     * signals; a single ambiguous word such as "sex" or "adult animation" is not enough.
     */
    internal fun detectNsfw(document: org.jsoup.nodes.Document, url: String): Boolean {
        val title = document.title()
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
        val description = document.selectFirst("meta[name=description], meta[property=og:description]")
            ?.attr("content").orEmpty()
        val metadata = document.select(
            "meta[name=keywords], meta[property=og:title], meta[property=article:tag], " +
                "meta[property=video:tag], meta[itemprop=genre]"
        ).map { it.attr("content") }.filter { it.isNotBlank() }

        val ratingValues = document.select(
            "meta[name=rating], meta[name=content-rating], meta[property=og:rating], meta[itemprop=contentRating]"
        ).map { it.attr("content").trim().lowercase() }
        if (ratingValues.any { rating ->
                rating == "adult" || rating == "18+" || rating == "r18" || rating == "r18+" ||
                    rating == "nc-17" || rating.startsWith("rta") || rating == "xxx"
            }) return true

        val metadataTags = metadata.flatMap { it.split(',', '|', ';').map { value -> value.trim() } }
        if (metadataTags.any { AdultTitles.adultTag(it) }) return true
        if (AdultTitles.explicit("$title $host") || AdultTitles.explicit(description) ||
            metadata.any { AdultTitles.explicit(it) }) return true

        val navigationSignals = document.select("header a[href], nav a[href], [role=navigation] a[href]")
            .map { anchor ->
                val label = cleanTitle(anchor.text().ifBlank { anchor.attr("title") })
                val path = runCatching { URI(anchor.absUrl("href")).path.orEmpty() }.getOrDefault("")
                label to path.substringAfterLast('/').replace('-', ' ')
            }
        val adultNavigation = navigationSignals.count { (label, path) ->
            AdultTitles.adultTag(label) || AdultTitles.adultTag(path) || AdultTitles.explicit(label)
        }
        if (adultNavigation >= 2) return true

        val catalogueTitles = document.select(
            "article a[href], .movie a[href], .item a[href], .film a[href], .card a[href], a[href]:has(img)"
        ).mapNotNull { anchor ->
            val image = anchor.selectFirst("img")
            cleanTitle(image?.attr("alt").orEmpty().ifBlank {
                anchor.attr("title").ifBlank { anchor.attr("data-title").ifBlank { anchor.text() } }
            }).takeIf { it.isNotBlank() }
        }.distinct()
        val flaggedTitles = catalogueTitles.count { AdultTitles.explicit(it) }
        return flaggedTitles >= 3 && flaggedTitles * 4 >= catalogueTitles.size
    }


    /** Return the site's brand name, not the browser title/tagline or a full domain. */
    internal fun siteDisplayName(document: org.jsoup.nodes.Document?, url: String): String {
        fun shortName(value: String): String {
            val withoutTagline = value.trim().split(
                Regex("""\s+(?:\||–|—|:|·|•)\s+|\s+-\s+""")
            ).firstOrNull().orEmpty()
            return cleanTitle(withoutTagline)
                .replace(Regex("""(?i)\.(com|net|org|info|biz|tv|io|co|me|app|site|online|xyz)\b"""), "")
                .trim(' ', '-', '_', '.', '|', ':')
        }

        val metadataName = document?.selectFirst(
            "meta[property=og:site_name], meta[name=application-name], meta[name=apple-mobile-web-app-title]"
        )?.attr("content").orEmpty()
        val logoName = document?.selectFirst(
            "header .logo img[alt], header a[rel=home] img[alt], img.logo[alt]"
        )?.attr("alt").orEmpty()
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
            .removePrefix("www.").removePrefix("m.").removePrefix("amp.")
        val labels = host.split('.').filter { it.isNotBlank() }.toMutableList()
        if (labels.size > 1) labels.removeAt(labels.lastIndex)
        if (labels.size > 1 && labels.last() in setOf("co", "com", "net", "org", "gov", "ac")) {
            labels.removeAt(labels.lastIndex)
        }
        val domainName = labels.lastOrNull().orEmpty()
            .replace('-', ' ').replace('_', ' ')
            .split(Regex("""\s+""")).filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        val titleName = shortName(document?.title().orEmpty())

        return listOf(metadataName, logoName, domainName, titleName)
            .asSequence().map(::shortName).firstOrNull { it.isNotBlank() }
            ?: host.ifBlank { url }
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

internal class WebPageProvider(private val site: WebExtensionSite) : MainAPI() {
    override var name: String = site.name
    override var mainUrl: String = site.url
    override var lang: String = "en"
    override val hasMainPage: Boolean = true
    override val mainPage: List<MainPageData> = site.pages.map { (name, url) -> MainPageData(name, url, false) }
    // Unknown legacy sites are hidden while adult content is off until their homepage is rechecked.
    override val supportedTypes = if (site.isNsfw || !site.classificationKnown) setOf(TvType.NSFW)
        else setOf(TvType.Movie, TvType.TvSeries)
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
        val doc = WebExtensions.fetch(data)
        val candidates = linkedMapOf<String, String>()
        val embeds = doc.select("iframe[src], iframe[data-src], iframe[data-lazy-src]")
            .mapNotNull { frame ->
                val raw = frame.attr("src").ifBlank { frame.attr("data-src").ifBlank { frame.attr("data-lazy-src") } }
                WebExtensions.absolute(data, raw).takeIf { it.startsWith("http") }
            }.distinct().take(8)

        fun addMedia(raw: String, base: String) {
            val value = raw.trim().removeSurrounding("'").removeSurrounding("\"")
            if (value.isBlank() || value.startsWith("data:", true) || value.startsWith("blob:", true)) return
            val absolute = WebExtensions.absolute(base, value)
            if (absolute.startsWith("http") &&
                Regex("""(?i)\.(m3u8|mp4|m4v|webm|mkv)(?:$|[?#&])""").containsMatchIn(absolute)) {
                candidates[absolute] = base
            }
        }

        fun collectMedia(page: org.jsoup.nodes.Document, base: String) {
            page.select("video, video source, source, [data-video], [data-file], [data-src], a[href]").forEach { node ->
                listOf("src", "data-src", "data-file", "data-video", "data-hls", "data-mp4", "href")
                    .forEach { key -> node.attr(key).takeIf { it.isNotBlank() }?.let { addMedia(it, base) } }
            }
            // Players commonly put the stream URL in inline JSON/JavaScript instead of
            // exposing a normal <video><source> element.
            val scripts = page.select("script:not([src])").joinToString("\n") { it.data() + "\n" + it.html() }
            val keyedMedia = Regex(
                """(?i)["']?(?:file|src|url|hls|mp4|video_url|videoUrl|contentUrl|source|playlist)["']?\s*[:=]\s*["']([^"'\s]+\.(?:m3u8|mp4|m4v|webm|mkv)(?:\?[^"'\s]*)?)["']"""
            )
            keyedMedia.findAll(scripts).forEach { match ->
                addMedia(match.groupValues[1].replace("\\/", "/"), base)
            }
            Regex("""https?://[^"'\s<>]+\.(?:m3u8|mp4|m4v|webm|mkv)(?:\?[^"'\s<>]*)?""", RegexOption.IGNORE_CASE)
                .findAll(scripts).forEach { addMedia(it.value, base) }
            page.select("meta[property=og:video], meta[property=og:video:url], meta[itemprop=contentUrl]")
                .forEach { meta -> meta.attr("content").takeIf { it.isNotBlank() }?.let { addMedia(it, base) } }
        }

        collectMedia(doc, data)
        var found = false
        // Run CloudStream's registered extractors for third-party player hosts. A raw iframe
        // URL is not itself a playable video URL, so never label it as a direct video source.
        embeds.forEach { embed ->
            val extracted = runCatching {
                loadExtractor(embed, data, subtitleCallback, callback)
            }.getOrDefault(false)
            if (extracted) {
                found = true
            } else {
                val embeddedPage = runCatching { WebExtensions.fetch(embed) }.getOrNull() ?: return@forEach
                collectMedia(embeddedPage, embed)
            }
        }
        candidates.entries.take(12).forEach { (source, sourceReferer) ->
            found = true
            val hls = source.contains(".m3u8", true)
            callback(newExtractorLink(name, if (hls) "$name HLS" else "$name Source", source,
                if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                referer = sourceReferer
            })
        }
        return found
    }

    internal fun parseCards(doc: org.jsoup.nodes.Document, base: String): List<SearchResponse> {
        val results = linkedMapOf<String, SearchResponse>()
        val anchors = doc.select(
            "article a[href], li[class*=video] a[href], li[class*=item] a[href], " +
                "[class*=video] a[href], [class*=movie] a[href], [class*=item] a[href], " +
                "[class*=thumb] a[href], [class*=card] a[href], a[href]:has(img), a[href]:has(video), a[href]"
        )
        anchors.forEach { anchor ->
            val href = anchor.absUrl("href").ifBlank { WebExtensions.absolute(base, anchor.attr("href")) }
            if (!href.startsWith("http") || !WebExtensions.sameHost(site.url, href) ||
                href.trimEnd('/') == base.trimEnd('/') || href.contains("javascript:", true) ||
                href.contains("mailto:", true) || href.contains("#")) return@forEach

            // Card wrappers differ between sites. Look several levels above the link for
            // the actual item so text-only cards and lazy-loaded poster cards both work.
            val ancestors = sequenceOf(anchor.parent()).plus(anchor.parents().asSequence().take(5))
                .filterNotNull().toList()
            val card = ancestors.firstOrNull { element ->
                element.tagName() in setOf("article", "li") ||
                    element.classNames().any { c ->
                        listOf("video", "movie", "item", "card", "film", "thumb", "post", "entry")
                            .any { key -> c.contains(key, true) }
                    }
            } ?: ancestors.firstOrNull { element ->
                element.selectFirst("h1,h2,h3,h4,.title,[class*=title]") != null
            }
            val image = anchor.selectFirst("img") ?: card?.selectFirst("img")
            val titleCandidates = listOf(
                image?.attr("alt").orEmpty(), anchor.attr("title"), anchor.attr("data-title"),
                anchor.attr("aria-label"), card?.selectFirst("h1,h2,h3,h4,.title,[class*=title]")?.text().orEmpty(),
                anchor.text(), card?.text().orEmpty()
            ).map(WebExtensions::cleanTitle)
            val title = titleCandidates.firstOrNull { candidate ->
                candidate.length in 3..160 && !candidate.equals(site.name, true) &&
                    !candidate.matches(Regex("(?i)(watch|play|view)\\s*(video|now)?"))
            } ?: return@forEach
            if (title.matches(Regex("(?i)(home|videos?|categories|porn|xxx|login|register|next|previous)"))) return@forEach

            val style = listOf(anchor.attr("style"), card?.attr("style").orEmpty(), image?.attr("style").orEmpty())
                .firstOrNull { it.contains("url(", true) }.orEmpty()
            val background = Regex("url\\(['\\\"]?(.*?)['\\\"]?\\)", RegexOption.IGNORE_CASE)
                .find(style)?.groupValues?.getOrNull(1)
            val posterRaw = image?.let { imageUrl(it, base) }?.takeIf { it.isNotBlank() }
                ?: listOf(
                    anchor.attr("data-poster"), anchor.attr("data-thumb"), anchor.attr("data-src"),
                    card?.attr("data-poster").orEmpty(), card?.attr("data-thumb").orEmpty(),
                    image?.attr("data-poster").orEmpty(), background.orEmpty()
                ).firstOrNull { it.isNotBlank() }
            val poster = posterRaw?.let { WebExtensions.absolute(base, it) }?.takeIf { it.startsWith("http") }
            if (results.containsKey(href)) return@forEach
            val year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()
            results[href] = newMovieSearchResponse(title, href, TvType.Movie) {
                // A missing thumbnail must not cause a valid catalogue entry to be dropped.
                posterUrl = poster
                this.year = year
            }
        }
        return results.values.toList()
    }

    private fun imageUrl(image: org.jsoup.nodes.Element, base: String): String {
        val raw = listOf(
            "data-src", "data-lazy-src", "data-original", "data-lazy", "data-original-src",
            "data-thumb", "data-poster", "data-image", "src"
        ).firstNotNullOfOrNull { key -> image.attr(key).takeIf { it.isNotBlank() } }
            ?: image.attr("data-srcset").ifBlank { image.attr("srcset") }
                .substringBefore(',').substringBefore(' ').trim()
        return if (raw.startsWith("data:", true)) "" else WebExtensions.absolute(base, raw)
    }
}
