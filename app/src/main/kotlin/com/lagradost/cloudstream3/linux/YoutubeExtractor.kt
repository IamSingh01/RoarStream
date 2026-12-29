package com.lagradost.cloudstream3.linux

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeMusicSearchExtractor
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import com.lagradost.cloudstream3.app
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.io.IOException

/** Minimal desktop NewPipe Extractor bridge shared by YouTube and Music. */
object YoutubeExtractor {
    data class SearchItem(
        val title: String,
        val url: String,
        val uploader: String,
        val durationSeconds: Long,
    )

    data class ResolvedMedia(
        val url: String,
        val headers: Map<String, String>,
    )

    private const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile private var initialized = false

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        NewPipe.init(DesktopDownloader())
        initialized = true
    }

    fun search(query: String, music: Boolean = false): List<SearchItem> {
        ensureInitialized()
        val service = ServiceList.YouTube
        val extractor = if (music) {
            val handler = service.getSearchQHFactory().fromQuery(
                query,
                listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
                null,
            )
            YoutubeMusicSearchExtractor(service, handler)
        } else {
            service.getSearchExtractor(query)
        }
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val url = item.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return@mapNotNull null
                SearchItem(
                    title = item.name.orEmpty().ifBlank { "Untitled video" },
                    url = url,
                    uploader = item.uploaderName.orEmpty(),
                    durationSeconds = item.duration,
                )
            }
    }

    fun resolve(url: String, audioOnly: Boolean): ResolvedMedia {
        ensureInitialized()
        val extractor: StreamExtractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://www.youtube.com/",
        )

        if (audioOnly) {
            val stream: AudioStream = extractor.audioStreams
                .filter { it.isUrl }
                .maxByOrNull { it.averageBitrate }
                ?: throw IOException("No audio-only stream was returned by YouTube")
            return ResolvedMedia(stream.content, headers)
        }

        // Prefer DASH so VLC can select the best video and audio representations instead of
        // being limited to YouTube's lower-resolution muxed streams.
        val dash = extractor.dashMpdUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (!dash.isNullOrBlank()) return ResolvedMedia(dash, headers)

        val stream: VideoStream? = extractor.videoStreams
            .filter { it.isUrl && !it.isVideoOnly }
            .maxWithOrNull(compareBy<VideoStream> { it.height }.thenBy { it.bitrate })
        if (stream != null) return ResolvedMedia(stream.content, headers)
        throw IOException("No playable video stream was returned by YouTube")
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
            val client = app.baseClient.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .build()
            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 429) throw IOException("YouTube rate-limited the request (HTTP 429)")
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
