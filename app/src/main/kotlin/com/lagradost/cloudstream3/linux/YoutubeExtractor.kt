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
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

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

        val stream: VideoStream? = extractor.videoStreams
            .filter { it.isUrl && !it.isVideoOnly }
            .maxWithOrNull(compareBy<VideoStream> { it.height }.thenBy { it.bitrate })
        if (stream != null) return ResolvedMedia(stream.content, headers)

        val dash = extractor.dashMpdUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (!dash.isNullOrBlank()) return ResolvedMedia(dash, headers)
        throw IOException("No playable video stream was returned by YouTube")
    }

    private class DesktopDownloader : Downloader() {
        override fun execute(request: Request): Response {
            val connection = URL(request.url()).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.requestMethod = request.httpMethod()
            request.headers()?.forEach { (name, values) ->
                values.forEach { value -> connection.addRequestProperty(name, value) }
            }
            request.dataToSend()?.let { body ->
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }

            try {
                val status = connection.responseCode
                if (status == 429) throw IOException("YouTube rate-limited the request (HTTP 429)")
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val headers = connection.headerFields
                    .filterKeys { it != null }
                    .mapKeys { it.key!! }
                    .mapValues { it.value.orEmpty() }
                return Response(status, connection.responseMessage, headers, body, connection.url.toString())
            } finally {
                connection.disconnect()
            }
        }
    }
}
