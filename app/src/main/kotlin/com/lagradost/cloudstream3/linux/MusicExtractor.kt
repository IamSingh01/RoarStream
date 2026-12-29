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
import java.util.concurrent.TimeUnit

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
    )

    private val httpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        app.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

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
        val service = ServiceList.YouTube
        val handler = service.getSearchQHFactory().fromQuery(
            query.trim(),
            listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
            null,
        )
        val extractor = YoutubeMusicSearchExtractor(service, handler)
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val url = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: return@mapNotNull null
                SearchItem(
                    title = item.name.orEmpty().ifBlank { "Untitled track" },
                    url = url,
                    uploader = item.uploaderName.orEmpty(),
                    durationSeconds = item.duration,
                    thumbnailUrl = item.thumbnails.firstOrNull()?.url.orEmpty(),
                )
            }
    }

    fun resolveAudio(url: String): ResolvedMedia {
        ensureInitialized()
        val extractor: StreamExtractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://www.youtube.com/",
        )
        val stream: AudioStream = extractor.audioStreams
            .filter { it.isUrl }
            .maxByOrNull { it.averageBitrate }
            ?: throw IOException("No audio-only stream was returned by the music service")
        return ResolvedMedia(stream.content, headers)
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
            httpClient.newCall(builder.build()).execute().use { response ->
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
