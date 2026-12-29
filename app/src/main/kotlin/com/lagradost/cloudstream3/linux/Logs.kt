package com.lagradost.cloudstream3.linux

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Copies everything written to stderr (android.util.Log, the library, extension stack
 * traces) into a RoarStream log file for bug reports and the in-app log viewer.
 */
object Logs {
    private val directory get() = File(AppDirs.data, "logs")
    private val legacyFile get() = File(directory, "cloudstream.log")
    val file: File get() = File(directory, "roarstream.log")

    const val START_MARKER = "---- RoarStream started"

    fun init() {
        file.parentFile.mkdirs()
        // Keep logs from earlier builds available after the file was renamed.
        if (!file.exists() && legacyFile.isFile) {
            runCatching { Files.move(legacyFile.toPath(), file.toPath()) }
                .onFailure { runCatching { legacyFile.copyTo(file, overwrite = false) } }
        }
        if (file.length() > 2_000_000) runCatching {
            Files.move(file.toPath(), File(file.parentFile, "roarstream.old.log").toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val log = FileOutputStream(file, true)
        val original = System.err
        val tee = object : OutputStream() {
            override fun write(b: Int) {
                original.write(b)
                log.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                original.write(b, off, len)
                log.write(b, off, len)
            }

            override fun flush() {
                original.flush()
                log.flush()
            }
        }
        System.setErr(PrintStream(tee, true, Charsets.UTF_8))
        System.err.println("$START_MARKER ${java.time.LocalDateTime.now()} (os ${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}; java ${System.getProperty("java.version")})")
    }

    fun tail(maxLines: Int = 400): List<String> =
        runCatching { file.readLines().takeLast(maxLines) }.getOrDefault(emptyList())
}
