package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.linux.Network
import com.lagradost.cloudstream3.linux.Platform
import javafx.geometry.Rectangle2D
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.image.PixelFormat
import javafx.scene.image.WritableImage
import javafx.stage.Screen
import javafx.util.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.javafx.JavaFx
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.IntBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/**
 * Poster/backdrop loading that keeps scrolling smooth:
 * - downloads through the shared OkHttp client (DNS-over-HTTPS, poster headers), max 8 at once
 * - on a slow connection: the disk cache is read without waiting for a download slot, posters that
 *   left the screen (page closed, card reused) give their slot up, TMDB images are fetched at the
 *   size shown instead of "original", and a failed download is retried once
 * - decodes off the UI thread straight to the displayed size (never rescaled while painting)
 * - memory LRU + on-disk cache, WebP via ImageIO when JavaFX can't decode it
 */
object Images {
    private val scale: Double by lazy { runCatching { Screen.getPrimary().outputScaleX }.getOrDefault(1.0) }
    private val permits = Semaphore(8)
    // Keep simultaneous image decodes bounded so poster bursts cannot saturate CPU during scroll.
    private val decodePermits = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
    private val imageIoPluginsReady by lazy { runCatching { ImageIO.scanForPlugins() }; true }
    // Concurrent cards often request the same poster before its first download finishes.
    // Entries are reference-counted so a lock is removed only after its owner and all waiters
    // have left. This keeps single-flight behaviour without retaining every URL forever.
    private val downloadLocks = KeyedMutex()
    // Bound decoded images by estimated pixel memory, not just entry count: one backdrop
    // can occupy as much RAM as dozens of small posters.
    private const val MAX_MEMORY_BYTES = 128L * 1024 * 1024
    private val memory = LinkedHashMap<String, Image>(128, 0.75f, true)
    private var memoryBytes = 0L

    private fun rememberMemory(key: String, image: Image) {
        synchronized(memory) {
            memory.remove(key)?.let { memoryBytes -= estimatedBytes(it) }
            val bytes = estimatedBytes(image)
            if (bytes > MAX_MEMORY_BYTES) return
            memory[key] = image
            memoryBytes += bytes
            val entries = memory.entries.iterator()
            while (memoryBytes > MAX_MEMORY_BYTES && entries.hasNext()) {
                val eldest = entries.next()
                memoryBytes -= estimatedBytes(eldest.value)
                entries.remove()
            }
        }
    }

    private fun estimatedBytes(image: Image): Long {
        val pixels = image.width * image.height
        return if (pixels.isFinite() && pixels > 0.0) (pixels * 4.0).toLong().coerceAtLeast(4L) else 4L
    }
    private val diskDir by lazy { File(Platform.context.getCacheDir(), "images").apply { mkdirs() } }
    // Keep poster downloads from growing the profile cache without bound. Pruning is
    // amortized across writes and removes oldest files until the cache is comfortably
    // below its ceiling, so normal image reads never scan the directory.
    private const val MAX_DISK_BYTES = 256L * 1024 * 1024
    private const val DISK_LOW_WATER_BYTES = 208L * 1024 * 1024
    private val diskWrites = AtomicInteger()
    @Volatile private var diskCacheChecked = false
    private val diskCacheLock = Any()

    fun clearDisk() {
        synchronized(diskCacheLock) {
            diskDir.listFiles()?.forEach { it.delete() }
            diskCacheChecked = true
        }
        synchronized(memory) { memory.clear(); memoryBytes = 0L }
    }

    /**
     * Shows [url] in [view] cropped to cover [w]x[h] (like CSS object-fit: cover).
     * Stale results are dropped if the view was reused for another url meanwhile.
     */
    fun load(view: ImageView, url: String?, w: Double, h: Double, headers: Map<String, String>? = null) {
        // Some cards tie the picture's size to their own ("A bound value cannot be set" otherwise).
        if (!view.fitWidthProperty().isBound) view.fitWidth = w
        if (!view.fitHeightProperty().isBound) view.fitHeight = h
        view.isSmooth = true
        if (url.isNullOrBlank()) {
            (view.properties.remove(JOB) as? Job)?.cancel()
            view.properties.remove(RETRY)
            view.image = null
            return
        }
        val key = "$url@${w.toInt()}x${h.toInt()}"
        view.userData = key
        (view.properties.remove(JOB) as? Job)?.cancel()
        synchronized(memory) { memory[key] }?.let { show(view, it, w, h); return }
        view.image = null

        // Home builds complete catalogue shelves up front. Loading every poster as soon
        // as its card joins the scene creates a burst of downloads/decodes, including
        // cards far below the fold and outside a horizontal shelf's clipped viewport.
        // Start a poster only when its ImageView intersects the actual visible ancestor
        // bounds. Transform listeners wake it as the user scrolls either direction.
        var started = false
        fun startWhenVisible() {
            if (started || view.userData != key || view.scene == null || !visibleInViewport(view)) return
            started = true
            val job = ui.launch {
                val image = withContext(Dispatchers.IO) {
                    fetch(url, headers, w * scale, h * scale) { view.userData == key && !left(view) }
                } ?: return@launch
                rememberMemory(key, image)
                if (view.userData == key) show(view, image, w, h)
            }
            view.properties[JOB] = job
        }
        view.sceneProperty().addListener { _, _, _ -> startWhenVisible() }
        view.localToSceneTransformProperty().addListener { _, _, _ -> startWhenVisible() }
        view.boundsInLocalProperty().addListener { _, _, _ -> startWhenVisible() }
        javafx.application.Platform.runLater { startWhenVisible() }
        view.properties[RETRY] = { load(view, url, w, h, headers) }
        if (view.properties.put(WATCHED, true) == null) view.sceneProperty().addListener { _, _, scene ->
            if (scene == null) return@addListener
            view.properties[SHOWN] = true
            // Back on screen (e.g. after Back) with a download that was skipped meanwhile: try again.
            if (view.image == null && visibleInViewport(view) && (view.properties[JOB] as? Job)?.isActive != true) (view.properties[RETRY] as? () -> Unit)?.invoke()
        }
    }

    private const val JOB = "cs.images.job"
    private const val SHOWN = "cs.images.shown"
    private const val WATCHED = "cs.images.watched"
    private const val RETRY = "cs.images.retry"

    /** Whether the view was on screen once and has been taken off since (its page was closed). */
    private fun left(view: ImageView): Boolean {
        if (view.scene != null) view.properties[SHOWN] = true
        return view.scene == null && view.properties[SHOWN] == true
    }

    /** True only when the image intersects the scene and every ancestor's visible bounds. */
    private fun visibleInViewport(view: ImageView): Boolean {
        val scene = view.scene ?: return false
        if (scene.width <= 0.0 || scene.height <= 0.0) return false
        val imageBounds = runCatching { view.localToScene(view.boundsInLocal) }.getOrNull() ?: return false
        if (imageBounds.width <= 0.0 || imageBounds.height <= 0.0) return false

        var left = 0.0
        var top = 0.0
        var right = scene.width
        var bottom = scene.height
        var parent = view.parent
        while (parent != null) {
            val bounds = runCatching { parent.localToScene(parent.boundsInLocal) }.getOrNull()
            if (bounds != null && bounds.width > 0.0 && bounds.height > 0.0) {
                left = maxOf(left, bounds.minX)
                top = maxOf(top, bounds.minY)
                right = minOf(right, bounds.maxX)
                bottom = minOf(bottom, bounds.maxY)
                if (right <= left || bottom <= top) return false
            }
            parent = parent.parent
        }
        return imageBounds.maxX > left && imageBounds.minX < right &&
            imageBounds.maxY > top && imageBounds.minY < bottom
    }

    /**
     * [url] decoded to cover [w]×[h] without cropping (show it with preserveRatio), e.g. a
     * channel logo. Null when it can't be downloaded or decoded (SVG, broken links).
     */
    suspend fun image(url: String, w: Double, h: Double): Image? {
        val key = "fit:$url@${w.toInt()}x${h.toInt()}"
        synchronized(memory) { memory[key] }?.let { return it }
        val image = withContext(Dispatchers.IO) { fetch(url, null, w * scale, h * scale) { true } } ?: return null
        rememberMemory(key, image)
        return image
    }

    private fun show(view: ImageView, image: Image, w: Double, h: Double) {
        view.image = image
        // Center-crop to the target aspect ratio.
        val iw = image.width
        val ih = image.height
        if (iw <= 0 || ih <= 0) return
        val target = w / h
        view.viewport = if (iw / ih > target) {
            val cw = ih * target
            Rectangle2D((iw - cw) / 2, 0.0, cw, ih)
        } else {
            val ch = iw / target
            Rectangle2D(0.0, (ih - ch) / 4, iw, ch) // bias toward the top: faces/titles live there
        }
    }

    /** Disk cache first; otherwise waits for a download slot, unless the poster is no longer [wanted] by then. */
    private suspend fun fetch(url: String, headers: Map<String, String>?, w: Double, h: Double, wanted: () -> Boolean): Image? = try {
        val decodedKey = "decoded:$url@${w.toInt()}x${h.toInt()}"
        synchronized(memory) { memory[decodedKey] }?.let { return it }
        val bytes = readCached(url) ?: downloadLocks.withLock(url) {
            // Another card may have completed this exact image while we waited.
            readCached(url) ?: permits.withPermit {
                if (withContext(Dispatchers.JavaFx) { wanted() }) {
                    downloadSized(url, headers, w)?.also { writeCached(url, it) }
                } else null
            }
        } ?: return null
        downloadLocks.withLock(decodedKey) {
            // Share the decoded JavaFX image too, not just the downloaded bytes.
            synchronized(memory) { memory[decodedKey] } ?: decodePermits.withPermit { decode(bytes, w, h) }?.also {
                rememberMemory(decodedKey, it)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        System.err.println("W/images: $url: $e")
        null
    }

    /** TMDB serves every image in several widths: take the smallest that still covers [w] (falls back to the original). */
    internal fun tmdbSized(url: String, w: Double): String? {
        val m = TMDB.find(url) ?: return null
        val size = listOf(185, 342, 500, 780).firstOrNull { it >= w } ?: return null
        val current = m.groupValues[1].removePrefix("w").toIntOrNull()
        if (current != null && current <= size) return null
        return url.replaceRange(m.groups[1]!!.range, "w$size")
    }
    private val TMDB = Regex("""^https?://image\.tmdb\.org/t/p/(original|w\d+)/""")

    private suspend fun downloadSized(url: String, headers: Map<String, String>?, w: Double): ByteArray? {
        tmdbSized(url, w)?.let { small -> runCatching { download(small, headers) }.getOrNull()?.let { return it } }
        return try {
            download(url, headers)
        } catch (e: java.io.IOException) {
            delay(800) // one retry: slow or flaky connections often drop the first attempt
            download(url, headers)
        }
    }

    private fun decode(bytes: ByteArray, w: Double, h: Double): Image? {
        // Ensure third-party ImageIO readers (notably WebP) are registered in packaged builds.
        imageIoPluginsReady
        // Decode once, directly at the size needed to cover the box (dimensions come from the header).
        val (iw, ih) = dimensions(bytes) ?: return null
        val (rw, rh) = coverSize(iw.toDouble(), ih.toDouble(), w, h)
        val fx = runCatching { Image(ByteArrayInputStream(bytes), rw, rh, true, true) }.getOrNull()
        if (fx != null && !fx.isError && fx.width > 0) return fx
        // JavaFX lacks WebP/AVIF; use the registered ImageIO reader when available.
        val buffered = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        val (sw, sh) = coverSize(buffered.width.toDouble(), buffered.height.toDouble(), w, h)
        val scaled = java.awt.image.BufferedImage(sw.toInt().coerceAtLeast(1), sh.toInt().coerceAtLeast(1), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        scaled.createGraphics().apply {
            setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(buffered, 0, 0, scaled.width, scaled.height, null)
            dispose()
        }
        val pixels = IntArray(scaled.width * scaled.height)
        scaled.getRGB(0, 0, scaled.width, scaled.height, pixels, 0, scaled.width)
        return WritableImage(scaled.width, scaled.height).apply {
            pixelWriter.setPixels(0, 0, scaled.width, scaled.height, PixelFormat.getIntArgbInstance(), IntBuffer.wrap(pixels), scaled.width)
        }
    }

    private fun dimensions(bytes: ByteArray): Pair<Int, Int>? {
        imageIoPluginsReady
        return runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
                val readers = ImageIO.getImageReaders(input)
                while (readers.hasNext()) {
                    val reader = readers.next()
                    try {
                        reader.input = input
                        val width = reader.getWidth(0)
                        val height = reader.getHeight(0)
                        if (width > 0 && height > 0) return@use width to height
                    } catch (_: Exception) {
                        // A reader may recognize the container but not its codec/features.
                    } finally {
                        reader.dispose()
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun coverSize(iw: Double, ih: Double, w: Double, h: Double): Pair<Double, Double> {
        if (iw <= 0 || ih <= 0) return w to h
        val s = maxOf(w / iw, h / ih).coerceAtMost(1.0)
        return iw * s to ih * s
    }

    private fun download(url: String, headers: Map<String, String>?): ByteArray? {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).apply {
            headers?.forEach { (k, v) -> header(k, v) }
        }.build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            return response.body.bytes()
        }
    }

    /** Shorter limits than page requests: a stuck poster shouldn't hold a download slot for long. */
    private val client by lazy {
        Network.client.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }

    private fun cacheFile(url: String) = File(diskDir, MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) })

    private fun readCached(url: String): ByteArray? = synchronized(diskCacheLock) {
        val file = cacheFile(url)
        if (!file.isFile || file.length() == 0L) return@synchronized null
        runCatching {
            // Pruning uses lastModified as its recency signal. Refresh it on cache
            // hits (at most once per minute) so frequently viewed posters survive
            // while genuinely cold files are reclaimed first.
            val now = System.currentTimeMillis()
            if (now - file.lastModified() > 60_000L) file.setLastModified(now)
            file.readBytes()
        }.getOrNull()
    }

    private fun writeCached(url: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(diskCacheLock) {
            runCatching {
                val target = cacheFile(url)
                val temporary = File(target.parentFile, target.name + ".tmp")
                temporary.writeBytes(bytes)
                try {
                    java.nio.file.Files.move(
                        temporary.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(temporary.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                val writes = diskWrites.incrementAndGet()
                if (!diskCacheChecked || writes % 16 == 0) pruneDiskCache()
            }.onFailure { System.err.println("W/images: couldn't cache $url: $it") }
        }
    }

    /** Caller holds [diskCacheLock]. */
    private fun pruneDiskCache() {
        val entries = diskDir.listFiles()?.toList().orEmpty()
        entries.filter { it.isFile && it.name.endsWith(".tmp") }.forEach { it.delete() }
        val files = entries.filter { it.isFile && !it.name.endsWith(".tmp") }
        var total = files.sumOf { it.length() }
        diskCacheChecked = true
        if (total <= MAX_DISK_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_LOW_WATER_BYTES) break
            val size = file.length()
            if (file.delete()) total -= size
        }
        // A failed deletion is harmless; the next scheduled pass will try again.
    }
}


/**
 * A mutex per in-flight key, without an unbounded key-to-mutex map.
 *
 * The reference count includes the lock owner and queued waiters. The entry is removed
 * only after the final caller exits, so a new caller cannot accidentally bypass an
 * existing waiter and start duplicate work for the same key.
 */
internal class KeyedMutex {
    private data class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)

    private val entries = HashMap<String, Entry>()

    internal val retainedKeyCount: Int
        get() = synchronized(entries) { entries.size }

    suspend fun <T> withLock(key: String, action: suspend () -> T): T {
        val entry = synchronized(entries) {
            entries.getOrPut(key) { Entry() }.also { it.users++ }
        }
        try {
            return entry.mutex.withLock { action() }
        } finally {
            synchronized(entries) {
                entry.users--
                if (entry.users == 0 && !entry.mutex.isLocked && entries[key] === entry) {
                    entries.remove(key)
                }
            }
        }
    }
}
