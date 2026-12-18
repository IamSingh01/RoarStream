package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Downloads
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.io.File

/** A macOS download target with a verified command-line handoff. */
data class ExternalDownloadManager(
    val id: String,
    val name: String,
    val executable: File,
    val kind: Kind,
) {
    enum class Kind { XDM, HYDRA, ARIA2 }

    fun launch(link: ExtractorLink, choice: Downloads.Choice?) {
        val folder = Downloads.folder().apply { mkdirs() }
        val headers = link.getAllHeaders()
        val args = mutableListOf(executable.absolutePath)
        when (kind) {
            Kind.XDM -> {
                args += listOf("--headless", "-o", folder.absolutePath)
                choice?.maxHeight?.takeIf { it > 0 }?.let { args += listOf("-q", "${it}p") }
                headers.entries.firstOrNull { it.key.equals("Referer", true) }?.let { args += listOf("-r", it.value) }
                headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.let { args += listOf("-A", it.value) }
                headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.let { args += listOf("-c", it.value) }
                headers.filterNot { it.key.equals("Referer", true) || it.key.equals("User-Agent", true) || it.key.equals("Cookie", true) }
                    .forEach { (key, value) -> args += listOf("-H", "$key: $value") }
            }
            Kind.HYDRA -> {
                args += listOf("--compat=wget", "-P", folder.absolutePath)
                headers.forEach { (key, value) -> args += listOf("--header=$key: $value") }
            }
            Kind.ARIA2 -> {
                args += listOf("--dir=${folder.absolutePath}", "--continue=true")
                headers.forEach { (key, value) -> args += listOf("--header=$key: $value") }
            }
        }
        args += link.url
        ProcessBuilder(args).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }

    companion object {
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
