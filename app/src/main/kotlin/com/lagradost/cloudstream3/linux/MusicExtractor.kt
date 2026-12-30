package com.lagradost.cloudstream3.linux

import com.lagradost.cloudstream3.app
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeMusicSearchExtractor
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import java.io.IOException
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture

/** Desktop NewPipe bridge for music search and audio stream resolution. */
object MusicExtractor {
    data class SearchItem(
        val title: String,
        val url: String,
        val uploader: String,
        val durationSeconds: Long,
        val thumbnailUrl: String = "",
        val uploaderAvatarUrl: String = "",
    )

    enum class CollectionKind { ARTIST, ALBUM, PLAYLIST }

    data class CollectionItem(
        val title: String,
        val url: String,
        val creator: String,
        val thumbnailUrl: String,
        val itemCount: Long = -1L,
        val kind: CollectionKind,
    )

    data class ResolvedMedia(
        val url: String,
        val headers: Map<String, String>,
        val averageBitrateKbps: Int,
        val proxyAddress: String? = null,
        val fallbacks: List<ResolvedMedia> = emptyList(),
    )

    data class PrefetchedAudio(val file: File, val media: ResolvedMedia)

    @Volatile private var cachedHttpClient: okhttp3.OkHttpClient? = null
    @Volatile private var cachedProxyValue: String? = null

    /** Clear after the user changes the optional YouTube proxy in Settings. */
    fun resetHttpClient() = synchronized(this) {
        cachedHttpClient = null
        cachedProxyValue = null
    }

    private fun configuredProxyUri(): URI? {
        val raw = Settings.youtubeProxy
        if (raw.isBlank()) return null
        val uri = try { URI(raw) } catch (error: Exception) {
            throw IOException("Invalid YouTube proxy. Use http://host:port.", error)
        }
        if (!uri.scheme.equals("http", true) || uri.host.isNullOrBlank() || uri.port !in 1..65535 || uri.userInfo != null) {
            throw IOException("Invalid YouTube proxy. Use http://host:port (without proxy login).")
        }
        return uri
    }

    private fun configuredProxyAddress(): String? =
        configuredProxyUri()?.let { "http://${it.host}:${it.port}/" }

    private fun httpClient(): okhttp3.OkHttpClient {
        val raw = Settings.youtubeProxy.trim()
        cachedHttpClient?.takeIf { cachedProxyValue == raw }?.let { return it }
        return synchronized(this) {
            cachedHttpClient?.takeIf { cachedProxyValue == raw }?.let { return@synchronized it }
            val builder = app.baseClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
            configuredProxyUri()?.let { uri ->
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(uri.host, uri.port)))
            }
            builder.build().also {
                cachedProxyValue = raw
                cachedHttpClient = it
            }
        }
    }

    private data class Cached<T>(val value: T, val expiresAt: Long)
    private val searchCache = ConcurrentHashMap<String, Cached<List<SearchItem>>>()
    private val collectionSearchCache = ConcurrentHashMap<String, Cached<List<CollectionItem>>>()
    private val relatedCache = ConcurrentHashMap<String, Cached<List<SearchItem>>>()
    private val audioCache = ConcurrentHashMap<String, Cached<ResolvedMedia>>()
    private val prefetchedAudioCache = ConcurrentHashMap<String, Cached<PrefetchedAudio>>()
    private val prefetchJobs = ConcurrentHashMap<String, CompletableFuture<PrefetchedAudio>>()
    private val offlineJobs = ConcurrentHashMap<String, CompletableFuture<File>>()
    private const val MAX_PREFETCH_BYTES = 32L * 1024L * 1024L
    private const val MAX_PREFETCH_CACHE_BYTES = 96L * 1024L * 1024L
    private const val MAX_PREFETCH_CACHE_FILES = 6
    private const val MAX_OFFLINE_DOWNLOAD_BYTES = 256L * 1024L * 1024L

    private const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile private var initialized = false

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        NewPipe.init(DesktopDownloader())
        initialized = true
    }

    fun search(query: String, includeSecondPage: Boolean = true): List<SearchItem> {
        ensureInitialized()
        val normalized = query.trim().replace(Regex("\\s+"), " ")
        if (normalized.length < 2) return emptyList()
        val cacheKey = if (includeSecondPage) normalized else "$normalized::first-page"
        val now = System.currentTimeMillis()
        searchCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val service = ServiceList.YouTube
        val handler = service.getSearchQHFactory().fromQuery(
            normalized,
            listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
            null,
        )
        val extractor = YoutubeMusicSearchExtractor(service, handler)
        extractor.fetchPage()
        fun mapItems(items: List<org.schabi.newpipe.extractor.InfoItem>): List<SearchItem> =
            items.filterIsInstance<StreamInfoItem>()
                .mapNotNull { item ->
                    val url = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                        ?: return@mapNotNull null
                    SearchItem(
                        title = item.name.orEmpty().ifBlank { "Untitled track" },
                        url = url,
                        uploader = item.uploaderName.orEmpty().removeSuffix(" - Topic"),
                        durationSeconds = item.duration,
                        thumbnailUrl = (item.thumbnails.maxByOrNull { thumbnail ->
                            thumbnail.width.toLong().coerceAtLeast(0L) * thumbnail.height.toLong().coerceAtLeast(0L)
                        } ?: item.thumbnails.firstOrNull())?.url.orEmpty(),
                        uploaderAvatarUrl = (item.uploaderAvatars.maxByOrNull { avatar ->
                            avatar.width.toLong().coerceAtLeast(0L) * avatar.height.toLong().coerceAtLeast(0L)
                        } ?: item.uploaderAvatars.firstOrNull())?.url.orEmpty(),
                    )
                }
                .distinctBy { it.url }
        val firstPage = extractor.initialPage
        val musicResults = mapItems(firstPage.items)
        val secondPage = if (includeSecondPage) {
            firstPage.nextPage?.let { page ->
                runCatching { mapItems(extractor.getPage(page).items) }.getOrDefault(emptyList())
            }.orEmpty()
        } else emptyList()
        val found = (musicResults + secondPage).distinctBy { it.url }.ifEmpty {
            runCatching {
                val videoHandler = service.getSearchQHFactory().fromQuery(
                    normalized,
                    listOf(YoutubeSearchQueryHandlerFactory.VIDEOS),
                    null,
                )
                mapItems(SearchInfo.getInfo(service, videoHandler).relatedItems)
            }.getOrDefault(emptyList())
        }
        searchCache[cacheKey] = Cached(found, now + 45_000L)
        if (searchCache.size > 80) searchCache.entries.removeIf { it.value.expiresAt <= now }
        return found
    }

    /** Search songs, artists, albums and playlists through YouTube Music's native search filters. */
    fun searchCollections(query: String, kind: CollectionKind): List<CollectionItem> {
        ensureInitialized()
        val normalized = query.trim().replace(Regex("\\s+"), " ")
        if (normalized.length < 2) return emptyList()
        val filter = when (kind) {
            CollectionKind.ARTIST -> YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS
            CollectionKind.ALBUM -> YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS
            CollectionKind.PLAYLIST -> YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS
        }
        val cacheKey = "${kind.name}:$normalized"
        val now = System.currentTimeMillis()
        collectionSearchCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val handler = ServiceList.YouTube.getSearchQHFactory().fromQuery(normalized, listOf(filter), null)
        val extractor = YoutubeMusicSearchExtractor(ServiceList.YouTube, handler)
        extractor.fetchPage()
        val found = when (kind) {
            CollectionKind.ARTIST -> extractor.initialPage.items.filterIsInstance<ChannelInfoItem>().mapNotNull { item ->
                val url = item.url?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                CollectionItem(item.name.orEmpty(), url, "", item.thumbnails.maxByOrNull {
                    it.width.toLong().coerceAtLeast(0L) * it.height.toLong().coerceAtLeast(0L)
                }?.url.orEmpty(), item.subscriberCount, kind)
            }
            CollectionKind.ALBUM, CollectionKind.PLAYLIST -> extractor.initialPage.items.filterIsInstance<PlaylistInfoItem>().mapNotNull { item ->
                val url = item.url?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                CollectionItem(item.name.orEmpty(), url, item.uploaderName.orEmpty(), item.thumbnails.maxByOrNull {
                    it.width.toLong().coerceAtLeast(0L) * it.height.toLong().coerceAtLeast(0L)
                }?.url.orEmpty(), item.streamCount, kind)
            }
        }.distinctBy { it.url }
        collectionSearchCache[cacheKey] = Cached(found, now + 90_000L)
        if (collectionSearchCache.size > 60) collectionSearchCache.entries.removeIf { it.value.expiresAt <= now }
        return found
    }

    /** Resolve an album or playlist into playable tracks; artist collections use the Music songs filter. */
    fun collectionTracks(collection: CollectionItem): List<SearchItem> {
        if (collection.kind == CollectionKind.ARTIST) return search("${collection.title} songs")
        val info = PlaylistInfo.getInfo(ServiceList.YouTube, collection.url)
        val streamItems = info.relatedItems.toMutableList()
        var nextPage = info.nextPage
        var pages = 0
        while (nextPage != null && pages < 4 && streamItems.size < 200) {
            val page = PlaylistInfo.getMoreItems(ServiceList.YouTube, collection.url, nextPage)
            streamItems += page.items
            nextPage = page.nextPage
            pages++
        }
        return streamItems.mapNotNull { item ->
            val url = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@mapNotNull null
            SearchItem(
                title = item.name.orEmpty().ifBlank { "Untitled track" },
                url = url,
                uploader = item.uploaderName.orEmpty().removeSuffix(" - Topic").ifBlank { collection.creator },
                durationSeconds = item.duration,
                thumbnailUrl = (item.thumbnails.maxByOrNull {
                    it.width.toLong().coerceAtLeast(0L) * it.height.toLong().coerceAtLeast(0L)
                } ?: item.thumbnails.firstOrNull())?.url.orEmpty(),
                uploaderAvatarUrl = item.uploaderAvatars.maxByOrNull { it.width.toLong() * it.height.toLong() }?.url.orEmpty(),
            )
        }.distinctBy { it.url }
    }

    /** Related tracks are cached independently so multiple shelves don't refetch the same seed. */
    fun relatedTracks(url: String): List<SearchItem> {
        ensureInitialized()
        val now = System.currentTimeMillis()
        relatedCache[url]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val found = info.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .asSequence()
            .filter { it.url != url && it.duration in 60L..1800L }
            .mapNotNull { item ->
                val trackUrl = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: return@mapNotNull null
                SearchItem(
                    title = item.name.orEmpty().ifBlank { "Untitled track" },
                    url = trackUrl,
                    uploader = item.uploaderName.orEmpty().removeSuffix(" - Topic"),
                    durationSeconds = item.duration,
                    thumbnailUrl = (item.thumbnails.maxByOrNull { it.width.toLong().coerceAtLeast(0L) * it.height.toLong().coerceAtLeast(0L) }
                        ?: item.thumbnails.firstOrNull())?.url.orEmpty(),
                    uploaderAvatarUrl = item.uploaderAvatars.maxByOrNull { it.width }?.url.orEmpty(),
                )
            }
            .distinctBy { it.url }
            .take(30)
            .toList()
        relatedCache[url] = Cached(found, now + 5 * 60_000L)
        if (relatedCache.size > 80) relatedCache.entries.removeIf { it.value.expiresAt <= now }
        return found
    }

    /** Search-based chart fallback for first-run discovery when there is no listening history. */
    fun popularTracks(): List<SearchItem> = search("popular songs")

    fun resolveAudio(url: String, forceRefresh: Boolean = false): ResolvedMedia {
        ensureInitialized()
        if (forceRefresh) audioCache.remove(url)
        val now = System.currentTimeMillis()
        if (!forceRefresh) audioCache[url]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val extractor: StreamExtractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://www.youtube.com/",
        )
        val availableStreams = extractor.audioStreams.filter { it.isUrl }
        val m4aStreams = availableStreams.filter {
            it.format?.name?.equals("M4A", ignoreCase = true) == true
        }
        val orderedStreams = (
            m4aStreams.sortedByDescending { it.averageBitrate } +
                availableStreams.filterNot { it in m4aStreams }
                    .sortedByDescending { it.averageBitrate }
            ).distinctBy { it.content }
        val validStreams = orderedStreams.filter { it.averageBitrate in 1..128_000 }
            .ifEmpty { orderedStreams }
        if (validStreams.isEmpty()) throw IOException("No audio-only stream was returned by the music service")
        val proxy = configuredProxyAddress()
        val resolvedCandidates = validStreams.map { stream ->
            ResolvedMedia(
                url = stream.content,
                headers = headers,
                averageBitrateKbps = (stream.averageBitrate / 1000).coerceAtLeast(0),
                proxyAddress = proxy,
            )
        }
        val resolved = resolvedCandidates.first().copy(fallbacks = resolvedCandidates.drop(1))
        audioCache[url] = Cached(resolved, now + 90_000L)
        if (audioCache.size > 80) audioCache.entries.removeIf { it.value.expiresAt <= now }
        return resolved
    }

    private fun offlineDirectory(): File =
        File(AppDirs.data, "music-offline").apply { mkdirs() }

    private fun offlineTarget(url: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(offlineDirectory(), "$digest.audio")
    }

    /** A validated permanent offline copy, if the user has downloaded this track. */
    fun offlineFile(url: String): File? =
        offlineTarget(url).takeIf { it.isFile && it.length() > 0L }

    /**
     * Save a track for offline playback. Uses the same bounded, de-duplicated
     * audio prefetch pipeline as gapless queue playback, then atomically moves
     * the completed file into the app's persistent music directory.
     */
    fun downloadOffline(url: String): File {
        offlineFile(url)?.let { return it }
        val pending = CompletableFuture<File>()
        val existing = offlineJobs.putIfAbsent(url, pending)
        if (existing != null) return existing.join()
        try {
            val file = downloadOfflineNow(url)
            pending.complete(file)
            return file
        } catch (error: Throwable) {
            pending.completeExceptionally(error)
            throw error
        } finally {
            offlineJobs.remove(url, pending)
        }
    }

    private fun downloadOfflineNow(url: String): File {
        offlineFile(url)?.let { return it }
        val target = offlineTarget(url)
        var media = resolveAudio(url)
        var lastError: Throwable? = null
        repeat(2) { refreshAttempt ->
            val candidates = listOf(media.copy(fallbacks = emptyList())) + media.fallbacks
            for ((index, candidate) in candidates.withIndex()) {
                val temporary = File(target.parentFile, target.name + ".part")
                try {
                    val request = okhttp3.Request.Builder().url(candidate.url).apply {
                        candidate.headers.forEach { (name, value) -> header(name, value) }
                    }.get().build()
                    val client = httpClient().newBuilder()
                        .callTimeout(15, TimeUnit.MINUTES)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Offline download failed (HTTP ${response.code})")
                        val body = response.body ?: throw IOException("Offline download returned an empty response")
                        if (body.contentLength() > MAX_OFFLINE_DOWNLOAD_BYTES) {
                            throw IOException("Track exceeds the 256 MB offline download limit")
                        }
                        var copied = 0L
                        body.byteStream().use { input ->
                            temporary.outputStream().buffered().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    copied += count
                                    if (copied > MAX_OFFLINE_DOWNLOAD_BYTES) {
                                        throw IOException("Track exceeded the 256 MB offline download limit")
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                        if (copied <= 0L) throw IOException("Offline download returned no audio data")
                    }
                    if (!temporary.renameTo(target)) {
                        temporary.copyTo(target, overwrite = true)
                        temporary.delete()
                    }
                    return target
                } catch (error: Throwable) {
                    temporary.delete()
                    lastError = error
                    val forbidden = error.message?.contains("HTTP 403", ignoreCase = true) == true
                    if (!forbidden) throw error
                    System.err.println("W/music-download: rendition rejected (HTTP 403); trying fallback ${index + 1}/${candidates.size}")
                }
            }
            if (refreshAttempt == 0) media = resolveAudio(url, forceRefresh = true)
        }
        throw IOException("All audio formats were rejected by the source", lastError)
    }

    fun deleteOffline(url: String): Boolean {
        val target = offlineTarget(url)
        return !target.exists() || target.delete()
    }

    /** Return a completed local copy when the next track has already been downloaded. */
    fun getPrefetchedAudio(url: String): PrefetchedAudio? {
        val now = System.currentTimeMillis()
        val cached = prefetchedAudioCache[url] ?: return null
        if (cached.expiresAt <= now || !cached.value.file.isFile || cached.value.file.length() <= 0L) {
            prefetchedAudioCache.remove(url, cached)
            cached.value.file.delete()
            return null
        }
        prefetchedAudioCache[url] = cached.copy(expiresAt = now + 30 * 60_000L)
        return cached.value
    }

    /**
     * Download the next audio-only stream to a bounded temporary file while the
     * current track is playing. Playback can then switch to local bytes instead
     * of opening a fresh YouTube connection at the queue boundary.
     */
    fun prefetchAudio(url: String): PrefetchedAudio {
        getPrefetchedAudio(url)?.let { return it }
        val pending = CompletableFuture<PrefetchedAudio>()
        val existing = prefetchJobs.putIfAbsent(url, pending)
        if (existing != null) return existing.join()
        try {
            val completed = downloadPrefetchedAudioWithFallbacks(url)
            pending.complete(completed)
            return completed
        } catch (error: Throwable) {
            pending.completeExceptionally(error)
            throw error
        } finally {
            prefetchJobs.remove(url, pending)
        }
    }

    /** Try each extracted audio rendition; YouTube can reject one itag with HTTP 403. */
    private fun downloadPrefetchedAudioWithFallbacks(url: String): PrefetchedAudio {
        var media = resolveAudio(url)
        var lastError: Throwable? = null
        val candidates = listOf(media.copy(fallbacks = emptyList())) + media.fallbacks
        candidates.forEachIndexed { index, candidate ->
            try {
                return downloadPrefetchedAudio(url, candidate.copy(fallbacks = candidates.drop(index + 1)))
            } catch (error: Throwable) {
                lastError = error
                val isForbidden = error.message?.contains("HTTP 403", ignoreCase = true) == true
                if (!isForbidden) throw error
                System.err.println("W/music-playback: audio rendition rejected (HTTP 403); trying next format (${index + 1}/${candidates.size})")
            }
        }
        // The extracted URL may have expired while waiting in the queue. Refresh once.
        audioCache.remove(url)
        media = resolveAudio(url)
        val refreshed = listOf(media.copy(fallbacks = emptyList())) + media.fallbacks
        refreshed.forEachIndexed { index, candidate ->
            try {
                return downloadPrefetchedAudio(url, candidate.copy(fallbacks = refreshed.drop(index + 1)))
            } catch (error: Throwable) {
                lastError = error
                if (error.message?.contains("HTTP 403", ignoreCase = true) != true) throw error
            }
        }
        throw IOException("All ${refreshed.size} audio formats were rejected by the source (HTTP 403)", lastError)
    }

    /** Perform one download per URL even when search and queue prefetch overlap. */
    private fun downloadPrefetchedAudio(url: String, media: ResolvedMedia): PrefetchedAudio {
        val request = okhttp3.Request.Builder().url(media.url).apply {
            media.headers.forEach { (name, value) -> header(name, value) }
        }.get().build()
        val downloadClient = httpClient().newBuilder()
            .callTimeout(8, TimeUnit.MINUTES)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
        var target: File? = null
        try {
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Audio prefetch failed (HTTP ${response.code})")
                val body = response.body ?: throw IOException("Audio prefetch returned an empty response")
                val length = body.contentLength()
                if (length > MAX_PREFETCH_BYTES) throw IOException("Audio file is too large to prebuffer safely")
                val extension = when (body.contentType()?.subtype?.lowercase()) {
                    "mp4", "m4a", "x-m4a" -> "m4a"
                    "webm" -> "webm"
                    "mpeg", "mp3" -> "mp3"
                    "ogg", "opus" -> "ogg"
                    else -> "media"
                }
                target = File.createTempFile("roarstream-audio-", ".$extension")
                var copied = 0L
                body.byteStream().use { input ->
                    target!!.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            if (copied > MAX_PREFETCH_BYTES) throw IOException("Audio file exceeded the prebuffer size limit")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (copied == 0L) throw IOException("Audio prefetch downloaded no data")
            }
            val completed = PrefetchedAudio(target!!, media)
            completed.file.deleteOnExit()
            prefetchedAudioCache[url] = Cached(completed, System.currentTimeMillis() + 30 * 60_000L)
            synchronized(prefetchedAudioCache) {
                var entries = prefetchedAudioCache.entries.toList()
                var cachedBytes = entries.sumOf { it.value.value.file.length().coerceAtLeast(0L) }
                while (entries.size > MAX_PREFETCH_CACHE_FILES || cachedBytes > MAX_PREFETCH_CACHE_BYTES) {
                    val oldest = entries.minByOrNull { it.value.expiresAt } ?: break
                    if (prefetchedAudioCache.remove(oldest.key, oldest.value)) {
                        cachedBytes -= oldest.value.value.file.length().coerceAtLeast(0L)
                        oldest.value.value.file.delete()
                    }
                    entries = prefetchedAudioCache.entries.toList()
                }
            }
            return completed
        } catch (error: Throwable) {
            target?.delete()
            throw error
        }
    }


    data class LyricLine(val timeMs: Long, val text: String)

    /**
     * Fetch time-synchronised lyrics from LRCLIB. Search results are matched
     * against the active track instead of blindly taking the first result.
     */
    fun syncedLyrics(item: SearchItem): List<LyricLine> {
        val query = java.net.URLEncoder.encode("${item.title} ${item.uploader}", Charsets.UTF_8.name())
        val request = okhttp3.Request.Builder()
            .url("https://lrclib.net/api/search?q=$query")
            .header("User-Agent", "RoarStream/1.0 (desktop music player)")
            .get()
            .build()
        val client = app.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
        val json = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Lyrics lookup failed (HTTP ${response.code})")
            response.body?.string().orEmpty()
        }
        val objects = Regex("\\{[^{}]*\\}").findAll(json).map { it.value }.toList()
        fun field(obj: String, name: String): String? {
            val raw = Regex("\"$name\"\\s*:\\s*(null|\"(?:\\\\.|[^\"\\\\])*\")")
                .find(obj)?.groupValues?.getOrNull(1) ?: return null
            if (raw == "null") return null
            return decodeJsonString(raw.substring(1, raw.length - 1))
        }
        fun number(obj: String, name: String): Double? =
            Regex("\"$name\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)")
                .find(obj)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

        val wantedTitle = item.title.trim().lowercase()
        val wantedArtist = item.uploader.trim().lowercase().removeSuffix(" - topic")
        val candidate = objects.mapNotNull { obj ->
            val title = field(obj, "trackName") ?: return@mapNotNull null
            val artist = field(obj, "artistName").orEmpty()
            val synced = field(obj, "syncedLyrics")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val titleNorm = title.trim().lowercase()
            val artistNorm = artist.trim().lowercase().removeSuffix(" - topic")
            val titleScore = when {
                titleNorm == wantedTitle -> 4
                titleNorm.contains(wantedTitle) || wantedTitle.contains(titleNorm) -> 2
                else -> 0
            }
            val artistScore = when {
                artistNorm == wantedArtist -> 3
                artistNorm.contains(wantedArtist) || wantedArtist.contains(artistNorm) -> 1
                else -> 0
            }
            val duration = number(obj, "duration")
            val durationScore = if (duration != null && item.durationSeconds > 0 &&
                kotlin.math.abs(duration - item.durationSeconds) <= 8.0) 2 else 0
            Triple(titleScore + artistScore + durationScore, synced, durationScore)
        }.maxByOrNull { it.first } ?: return emptyList()

        if (candidate.first < 4) return emptyList()
        val timestamp = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]")
        return candidate.second.lineSequence().flatMap { line ->
            val matches = timestamp.findAll(line).toList()
            if (matches.isEmpty()) emptySequence()
            else {
                val text = line.replace(timestamp, "").trim()
                if (text.isBlank()) emptySequence()
                else matches.asSequence().map { match ->
                    val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                    val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                    val fraction = match.groupValues[3]
                    val millis = when (fraction.length) {
                        1 -> (fraction.toLongOrNull() ?: 0L) * 100L
                        2 -> (fraction.toLongOrNull() ?: 0L) * 10L
                        3 -> fraction.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    LyricLine((minutes * 60_000L) + (seconds * 1_000L) + millis, text)
                }
            }
        }.sortedBy { it.timeMs }.toList()
    }

    private fun decodeJsonString(value: String): String {
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (char != '\\' || index >= value.length) {
                out.append(char)
                continue
            }
            when (val escaped = value[index++]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    if (index + 4 <= value.length) {
                        value.substring(index, index + 4).toIntOrNull(16)?.let { out.append(it.toChar()) }
                        index += 4
                    }
                }
                else -> out.append(escaped)
            }
        }
        return out.toString()
    }

    private class DesktopDownloader : Downloader() {
        override fun execute(request: Request): Response {
            val body = request.dataToSend()?.toRequestBody(null)
            val builder = okhttp3.Request.Builder()
                .url(request.url())
                .method(request.httpMethod(), body)
            request.headers()?.forEach { (name, values) ->
                values.forEach { value -> builder.addHeader(name, value) }
            }
            httpClient().newCall(builder.build()).execute().use { response ->
                if (response.code == 429) throw IOException("Music service rate-limited the request (HTTP 429)")
                return Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    response.body?.string().orEmpty(),
                    response.request.url.toString(),
                )
            }
        }
    }
}
