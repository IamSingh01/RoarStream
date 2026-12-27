package com.lagradost.cloudstream3.linux.ui

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Website-level media extraction and downloading using the official yt-dlp release.
 * Handles extractor-supported websites, direct media URLs and common HLS/DASH sources.
 * FFmpeg is used automatically by yt-dlp when it is available on PATH.
 */
internal object BrowserVideoDownloader {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "roarstream-video-download").apply { isDaemon = true }
    }
    @Volatile private var activeProcess: Process? = null
    private val cancelRequested = AtomicBoolean(false)

    fun cancel() { cancelRequested.set(true); activeProcess?.destroy() }

    fun download(
        pageUrl: String,
        candidateUrls: List<String>,
        referer: String,
        cookiesFile: File?,
        outputDir: File,
        onStatus: (String) -> Unit,
    ) {
        executor.execute {
            var process: Process? = null
            try {
                cancelRequested.set(false)
                outputDir.mkdirs()
                val executable = ensureYtDlp()
                val ffmpeg = findExecutable("ffmpeg")
                val output = File(outputDir, "%(title).180B [%(id)s].%(ext)s").absolutePath
                val targets = (listOf(pageUrl) + candidateUrls)
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    .distinct()
                    .take(12)
                var completed = false
                var lastFailure = "No supported media stream was found."

                onStatus(if (ffmpeg == null)
                    "Video extractor ready · FFmpeg not installed; selecting a single-file stream where possible"
                else "Detecting video and audio streams…")

                for ((index, target) in targets.withIndex()) {
                    if (cancelRequested.get()) break
                    val command = mutableListOf(
                        executable.absolutePath,
                        "--newline", "--no-playlist", "--continue", "--no-overwrites",
                        "--socket-timeout", "25", "--retries", "10", "--fragment-retries", "20",
                        "--concurrent-fragments", "4",
                        "--progress", "--progress-template",
                        "download:ROAR_PROGRESS:%(progress._percent_str)s|%(progress.downloaded_bytes)s|%(progress.total_bytes_estimate)s",
                        "--format", if (ffmpeg != null) "bv*+ba/b" else "best",
                        "--output", output,
                        "--referer", referer,
                        "--add-header", "Referer: $referer",
                    )
                    cookiesFile?.takeIf { it.isFile && it.length() > 32L }?.let {
                        command.addAll(listOf("--cookies", it.absolutePath))
                    }
                    if (ffmpeg != null) command.addAll(listOf(
                        "--merge-output-format", "mp4",
                        "--embed-metadata",
                        "--ffmpeg-location", ffmpeg.absolutePath,
                    ))
                    command += target

                    onStatus(if (index == 0) "Extracting video from website…" else "Trying detected video stream ${index}…")
                    val runningProcess = ProcessBuilder(command).directory(outputDir).redirectErrorStream(true).start()
                    process = runningProcess
                    activeProcess = runningProcess
                    runningProcess.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            when {
                                line.startsWith("ROAR_PROGRESS:") ->
                                    onStatus("Downloading · " + line.removePrefix("ROAR_PROGRESS:").substringBefore('|').trim())
                                line.startsWith("[Merger]") || line.contains("Merging formats") ->
                                    onStatus("Merging video and audio…")
                                line.startsWith("[ExtractAudio]") -> onStatus("Processing downloaded media…")
                                line.contains("ERROR:", true) -> lastFailure = line.take(300)
                                line.startsWith("WARNING:", true) -> onStatus(line.take(220))
                                line.startsWith("[download] Destination:") ->
                                    onStatus("Saving " + File(line.substringAfter(": ").trim()).name + "…")
                            }
                        }
                    }
                    val exit = runningProcess.waitFor()
                    if (activeProcess === runningProcess) activeProcess = null
                    process = null
                    if (exit == 0) {
                        completed = true
                        break
                    }
                    if (index < targets.lastIndex && !cancelRequested.get()) {
                        onStatus("Page extraction did not work; trying a detected media URL…")
                    } else if (lastFailure == "No supported media stream was found.") {
                        lastFailure = "yt-dlp exited with code $exit."
                    }
                }

                onStatus(when {
                    cancelRequested.get() -> "Video download cancelled."
                    completed -> "Video download completed · ${outputDir.absolutePath}"
                    targets.isEmpty() -> "No video or stream requests were detected on this page."
                    else -> "Video extraction failed: $lastFailure"
                })
            } catch (error: Throwable) {
                onStatus(if (cancelRequested.get()) "Video download cancelled."
                    else "Video download failed: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                process?.destroy()
                if (activeProcess === process) activeProcess = null
                cookiesFile?.delete()
            }
        }
    }

    private fun ensureYtDlp(): File {
        val toolsDir = File(System.getProperty("user.home"), ".roarstream/tools").apply { mkdirs() }
        val executableName = if (isWindows()) "yt-dlp.exe" else "yt-dlp"
        val target = File(toolsDir, executableName)
        if (target.isFile && target.length() > 1_000_000L) {
            makeExecutable(target)
            return target
        }

        val asset = when {
            isWindows() && isArm64() -> "yt-dlp_arm64.exe"
            isWindows() -> "yt-dlp.exe"
            isMac() -> "yt-dlp_macos"
            isLinux() && isArm64() -> "yt-dlp_linux_aarch64"
            isLinux() -> "yt-dlp_linux"
            else -> error("Automatic yt-dlp installation is not supported on this operating system.")
        }
        val temporary = File(toolsDir, "$executableName.part")
        val connection = URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/$asset")
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "RoarStream/1.0")
        try {
            connection.inputStream.use { input -> temporary.outputStream().use { output -> input.copyTo(output) } }
        } finally {
            connection.disconnect()
        }
        check(temporary.isFile && temporary.length() > 1_000_000L) { "The official yt-dlp executable download was incomplete." }
        val checksumsConnection = URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/SHA2-512SUMS")
            .openConnection() as HttpURLConnection
        checksumsConnection.connectTimeout = 15_000
        checksumsConnection.readTimeout = 30_000
        val expectedHash = try {
            checksumsConnection.getInputStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map { it.trim().split(Regex("\\s+"), limit = 2) }
                    .firstOrNull { it.size == 2 && it[1].trimStart('*') == asset }?.first()
            }
        } finally {
            checksumsConnection.disconnect()
        }
        check(!expectedHash.isNullOrBlank()) { "The official yt-dlp release checksum was not found for $asset." }
        val actualHash = MessageDigest.getInstance("SHA-512").digest(temporary.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actualHash.equals(expectedHash, ignoreCase = true)) {
            "The yt-dlp download failed SHA-512 verification."
        }
        Files.move(temporary.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        makeExecutable(target)
        return target
    }

    private fun makeExecutable(file: File) {
        if (isWindows()) return
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), setOf(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE,
            ))
        }.onFailure { file.setExecutable(true, false) }
    }

    private fun findExecutable(name: String): File? {
        val executableName = if (isWindows()) "$name.exe" else name
        val bundled = runCatching {
            val codeSource = File(BrowserVideoDownloader::class.java.protectionDomain.codeSource.location.toURI())
            val appLibDir = if (codeSource.isFile) codeSource.parentFile else codeSource
            appLibDir.resolve(name).resolve(executableName)
        }.getOrNull()
        val candidates = listOfNotNull(bundled) +
            (System.getenv("PATH").orEmpty().split(File.pathSeparator) +
                listOf("/opt/homebrew/bin", "/usr/local/bin", "/opt/local/bin", "/usr/bin"))
                .map { File(it, executableName) }
        return candidates.firstOrNull { candidate ->
            candidate.isFile && Files.isExecutable(candidate.toPath())
        }
    }

    private fun isWindows() = System.getProperty("os.name").startsWith("Windows", true)
    private fun isMac() = System.getProperty("os.name").startsWith("Mac", true)
    private fun isLinux() = System.getProperty("os.name").startsWith("Linux", true)
    private fun isArm64(): Boolean = System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")
}
