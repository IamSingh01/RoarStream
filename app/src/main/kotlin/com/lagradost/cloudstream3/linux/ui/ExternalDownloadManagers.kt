package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Downloads
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID

/** A macOS download target with a supported handoff. */
data class ExternalDownloadManager(
    val id: String,
    val name: String,
    val executable: File,
    val kind: Kind,
) {
    enum class Kind { XDM, HYDRA, ARIA2 }

    fun launch(link: ExtractorLink, choice: Downloads.Choice?, title: String) {
        when (kind) {
            Kind.XDM -> launchXdm(link, choice, title)
            Kind.HYDRA, Kind.ARIA2 -> launchCli(link)
        }
    }

    /**
     * XDM's --headless CLI is a separate downloader: it never adds anything to the visible XDM
     * queue. Start/raise the GUI instance, wait for its local integration server, then use its
     * browser-extension protocol to add the download.
     */
    private fun launchXdm(link: ExtractorLink, choice: Downloads.Choice?, title: String) {
        ProcessBuilder(executable.absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()

        val base = "http://127.0.0.1:$XDM_PORT"
        awaitXdm(base)

        val headers = link.getAllHeaders()
        val requestHeaders = headersJson(headers)
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        val cookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value

        val isStream = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 ||
            link.url.substringBefore('?').substringBefore('#').endsWith(".m3u8", true)

        if (isStream) {
            // HLS uses XDM's media-capture protocol so it can inspect variants and apply
            // the quality selected in RoarStream.
            val tabId = "roarstream-${UUID.randomUUID()}"
            val tabUrl = referer ?: link.url
            val mediaPayload = JSONObject()
                .put("url", link.url)
                .put("requestHeaders", requestHeaders)
                .put("referer", referer ?: JSONObject.NULL)
                .put("userAgent", userAgent ?: JSONObject.NULL)
                .put("cookie", cookie ?: JSONObject.NULL)
                .put("tabId", tabId)
                .put("tabUrl", tabUrl)
                .put("tabTitle", title)
                .put("resourceType", "media")
            request("$base/media", "POST", mediaPayload.toString())
                ?: throw IOException("XDM did not accept the stream")

            val video = awaitDetectedVideo(base, tabId, choice?.maxHeight)
            val pickPayload = JSONObject().put("vid", video.optString("id").toLong())
            request("$base/vid", "POST", pickPayload.toString())
                ?: throw IOException("XDM did not accept the selected stream")
        } else {
            // Direct files must use XDM's ordinary download endpoint, not its media
            // detector. The detector can reject a valid file URL and never queue it.
            val downloadPayload = JSONObject()
                .put("url", link.url)
                .put("requestHeaders", requestHeaders)
                .put("referer", referer ?: JSONObject.NULL)
                .put("tabUrl", referer ?: JSONObject.NULL)
                .put("userAgent", userAgent ?: JSONObject.NULL)
                .put("cookie", cookie ?: JSONObject.NULL)
            request("$base/download", "POST", downloadPayload.toString())
                ?: throw IOException("XDM did not accept the download")
        }
    }

    private fun headersJson(headers: Map<String, String>): JSONObject = JSONObject().apply {
        headers.filterKeys { !it.equals("Cookie", true) }.forEach { (key, value) ->
            put(key, JSONArray().put(value))
        }
    }

    private fun awaitXdm(base: String) {
        val deadline = System.nanoTime() + XDM_START_TIMEOUT_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val sync = request("$base/sync", "GET", null)
            if (sync?.let {
                    runCatching { JSONObject(it).optString("instanceId").isNotBlank() }.getOrDefault(false)
                } == true) return
            Thread.sleep(250)
        }
        throw IOException("XDM did not start its local integration service")
    }

    private fun awaitDetectedVideo(base: String, tabId: String, maxHeight: Int?): JSONObject {
        val deadline = System.nanoTime() + XDM_MEDIA_TIMEOUT_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            val sync = request("$base/sync", "GET", null)
            val videos = runCatching {
                val array = JSONObject(sync ?: return@runCatching emptyList<JSONObject>()).optJSONArray("videoList")
                    ?: return@runCatching emptyList<JSONObject>()
                (0 until array.length()).mapNotNull { array.optJSONObject(it) }
                    .filter { it.optString("tabId") == tabId && it.optString("id").toLongOrNull() != null }
            }.getOrDefault(emptyList())
            if (videos.isNotEmpty()) {
                val selectedHeight = maxHeight?.takeIf { it > 0 }
                return selectedHeight?.let { wanted ->
                    videos.firstOrNull { video -> videoHeight(video.optString("info")) == wanted }
                        ?: videos.filter { videoHeight(it.optString("info")) in 1..wanted }
                            .maxByOrNull { videoHeight(it.optString("info")) }
                        ?: videos.minByOrNull { videoHeight(it.optString("info")) }
                } ?: videos.maxByOrNull { videoHeight(it.optString("info")) } ?: videos.first()
            }
            Thread.sleep(350)
        }
        throw IOException("XDM couldn't detect the stream. Check that the link is still valid.")
    }

    private fun videoHeight(info: String): Int {
        val resolution = Regex("""\d+x(\d+)""").find(info)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return resolution ?: Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
            .find(info)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun request(url: String, method: String, body: String?): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 700
            readTimeout = 1800
            useCaches = false
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun launchCli(link: ExtractorLink) {
        val headers = link.getAllHeaders()
        val folder = Downloads.folder().apply { mkdirs() }
        val args = mutableListOf(executable.absolutePath)
        when (kind) {
            Kind.HYDRA -> {
                args += listOf("--compat=wget", "-P", folder.absolutePath)
                headers.forEach { (key, value) -> args += listOf("--header=$key: $value") }
            }
            Kind.ARIA2 -> {
                args += listOf("--dir=${folder.absolutePath}", "--continue=true")
                headers.forEach { (key, value) -> args += listOf("--header=$key: $value") }
            }
            Kind.XDM -> error("XDM uses its GUI integration endpoint")
        }
        args += link.url
        ProcessBuilder(args).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }

    companion object {
        private const val XDM_PORT = 8597
        private const val XDM_START_TIMEOUT_MS = 12_000L
        private const val XDM_MEDIA_TIMEOUT_MS = 30_000L

        fun detect(): List<ExternalDownloadManager> {
            if (!com.lagradost.cloudstream3.linux.Os.isMac) return emptyList()
            val found = mutableListOf<ExternalDownloadManager>()
            fun add(id: String, name: String, kind: Kind, candidates: List<File>) {
                val executable = candidates.firstOrNull { it.isFile && it.canExecute() } ?: return
                found += ExternalDownloadManager(id, name, executable, kind)
            }
            val home = System.getProperty("user.home") ?: ""
            add("xdm", "XDM", Kind.XDM, listOf(
                File("/Applications/xdm-app.app/Contents/MacOS/xdm-app"),
                File("$home/Applications/xdm-app.app/Contents/MacOS/xdm-app"),
            ))
            add("hydra", "Hydra Download Manager", Kind.HYDRA, pathCandidates("hydra"))
            add("aria2", "aria2", Kind.ARIA2, pathCandidates("aria2c"))
            return found
        }

        private fun pathCandidates(command: String): List<File> {
            val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            val standard = listOf("/opt/homebrew/bin", "/usr/local/bin", "/opt/local/bin", "/usr/bin")
            return (path + standard).distinct().map { File(it, command) }
        }
    }
}
