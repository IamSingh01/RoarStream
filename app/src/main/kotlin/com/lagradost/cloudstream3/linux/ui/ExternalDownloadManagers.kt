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

/** A macOS download target with a verified handoff. */
data class ExternalDownloadManager(
    val id: String,
    val name: String,
    val executable: File,
    val kind: Kind,
) {
    enum class Kind { XDM, HYDRA, ARIA2 }

    fun launch(link: ExtractorLink, choice: Downloads.Choice?) {
        when (kind) {
            Kind.XDM -> launchXdm(link)
            Kind.HYDRA, Kind.ARIA2 -> launchCli(link)
        }
    }

    /**
     * XDM's --headless CLI is a separate downloader: it never adds anything to the visible XDM
     * queue. Start/raise the GUI instance, wait for its local integration server, then use the
     * same /download endpoint as XDM's browser extension.
     */
    private fun launchXdm(link: ExtractorLink) {
        ProcessBuilder(executable.absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()

        val base = "http://127.0.0.1:$XDM_PORT"
        val deadline = System.nanoTime() + XDM_START_TIMEOUT_MS * 1_000_000
        var ready = false
        while (System.nanoTime() < deadline) {
            if (request("$base/sync", "GET", null)?.let {
                    runCatching { JSONObject(it).optString("instanceId").isNotBlank() }.getOrDefault(false)
                } == true) {
                ready = true
                break
            }
            Thread.sleep(250)
        }
        if (!ready) throw IOException("XDM did not start its local integration service")

        val headers = link.getAllHeaders()
        val requestHeaders = JSONObject()
        headers.filterKeys { !it.equals("Cookie", true) }.forEach { (key, value) ->
            requestHeaders.put(key, JSONArray().put(value))
        }
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        val cookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
        val payload = JSONObject()
            .put("url", link.url)
            .put("filename", link.name)
            .put("requestHeaders", requestHeaders)
            .put("referer", referer ?: JSONObject.NULL)
            .put("tabUrl", referer ?: JSONObject.NULL)
            .put("userAgent", userAgent ?: JSONObject.NULL)
            .put("cookie", cookie ?: JSONObject.NULL)

        val reply = request("$base/download", "POST", payload.toString())
            ?: throw IOException("XDM did not acknowledge the download request")
        if (runCatching { JSONObject(reply).optString("instanceId").isBlank() }.getOrDefault(true)) {
            throw IOException("XDM returned an invalid download response")
        }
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
