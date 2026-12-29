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
import org.schabi.newpipe.extractor.stream.StreamExtractor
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
    )

    data class ResolvedMedia(
        val url: String,
        val headers: Map<String, String>,
        val averageBitrateKbps: Int,
        val proxyAddress: String? = null,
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
    private val audioCache = ConcurrentHashMap<String, Cached<ResolvedMedia>>()
    private val prefetchedAudioCache = ConcurrentHashMap<String, Cached<PrefetchedAudio>>()
    private val prefetchJobs = ConcurrentHashMap<String, CompletableFuture<PrefetchedAudio>>()
    private const val MAX_PREFETCH_BYTES = 32L * 1024L * 1024L

    private const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile private var initialized = false

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        NewPipe.init(DesktopDownloader())
        initialized = true
    }

    fun search(query: String): List<SearchItem> {
        ensureInitialized()
        val normalized = query.trim().replace(Regex("\\s+"), " ")
        if (normalized.length < 2) return emptyList()
        val now = System.currentTimeMillis()
        searchCache[normalized]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val service = ServiceList.YouTube
        val handler = service.getSearchQHFactory().fromQuery(
            normalized,
            listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
            null,
        )
        val extractor = YoutubeMusicSearchExtractor(service, handler)
        extractor.fetchPage()
        val found = extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val url = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: return@mapNotNull null
                SearchItem(
                    title = item.name.orEmpty().ifBlank { "Untitled track" },
                    url = url,
                    uploader = item.uploaderName.orEmpty(),
                    durationSeconds = item.duration,
                    thumbnailUrl = (item.thumbnails.maxByOrNull { thumbnail ->
                        thumbnail.width.toLong().coerceAtLeast(0L) * thumbnail.height.toLong().coerceAtLeast(0L)
                    } ?: item.thumbnails.firstOrNull())?.url.orEmpty(),
                )
            }
            .distinctBy { it.url }
        searchCache[normalized] = Cached(found, now + 45_000L)
        if (searchCache.size > 80) searchCache.entries.removeIf { it.value.expiresAt <= now }
        return found
    }

    fun resolveAudio(url: String): ResolvedMedia {
        ensureInitialized()
        val now = System.currentTimeMillis()
        audioCache[url]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val extractor: StreamExtractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://www.youtube.com/",
        )
        val availableStreams = extractor.audioStreams.filter { it.isUrl }
        // Prefer a quick-start audio-only rendition. The current VLC pipeline cannot
        // switch renditions mid-track without interrupting playback, so do not fake
        // adaptive quality changes in the UI.
        // Prefer AAC/M4A: it is the most broadly compatible YouTube audio
        // rendition for the bundled VLC engine. Fall back to other audio formats
        // only when YouTube does not provide an M4A stream.
        val m4aStreams = availableStreams.filter {
            it.format?.name?.equals("M4A", ignoreCase = true) == true
        }
        val candidates = m4aStreams.ifEmpty { availableStreams }
        val stream: AudioStream = candidates
            .filter { it.averageBitrate in 1..128_000 }
            .maxByOrNull { it.averageBitrate }
            ?: candidates.minByOrNull { it.averageBitrate }
            ?: throw IOException("No audio-only stream was returned by the music service")
        val resolved = ResolvedMedia(
            url = stream.content,
            headers = headers,
            averageBitrateKbps = (stream.averageBitrate / 1000).coerceAtLeast(0),
            proxyAddress = configuredProxyAddress(),
        )
        audioCache[url] = Cached(resolved, now + 10 * 60_000L)
        if (audioCache.size > 80) audioCache.entries.removeIf { it.value.expiresAt <= now }
        return resolved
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
            val completed = downloadPrefetchedAudio(url)
            pending.complete(completed)
            return completed
        } catch (error: Throwable) {
            pending.completeExceptionally(error)
            throw error
        } finally {
            prefetchJobs.remove(url, pending)
        }
    }

    /** Perform one download per URL even when search and queue prefetch overlap. */
    private fun downloadPrefetchedAudio(url: String): PrefetchedAudio {
        val media = resolveAudio(url)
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
            if (prefetchedAudioCache.size > 12) {
                prefetchedAudioCache.entries.minByOrNull { it.value.expiresAt }?.let { oldest ->
                    if (prefetchedAudioCache.remove(oldest.key, oldest.value)) oldest.value.value.file.delete()
                }
            }
            return completed
        } catch (error: Throwable) {
            target?.delete()
            throw error
        }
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
