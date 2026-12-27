package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AppDirs
import com.lagradost.cloudstream3.linux.Os
import com.lagradost.cloudstream3.linux.Settings
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.TextField
import javafx.scene.layout.BorderPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.embed.swing.SwingNode
import me.friwi.jcefmaven.CefAppBuilder
import me.friwi.jcefmaven.MavenCefAppHandlerAdapter
import me.friwi.jcefmaven.EnumProgress
import me.friwi.jcefmaven.IProgressHandler
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefMessageRouter
import org.cef.callback.CefBeforeDownloadCallback
import org.cef.callback.CefDownloadItem
import org.cef.callback.CefDownloadItemCallback
import org.cef.callback.CefQueryCallback
import org.cef.callback.CefCookieVisitor
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import org.cef.misc.BoolRef
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefDownloadHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefMessageRouterHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.browser.CefFrame
import java.awt.BorderLayout
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentLinkedDeque
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Chromium-based in-app browser for manually added webpage extensions.
 *
 * JCEF provides real network-request interception, popup handling and browser downloads.
 * Ad/tracker domains are blocked before requests leave Chromium; filter lists are cached
 * locally and refreshed in the background. Direct media files can be downloaded with the
 * page's browser cookies. HLS/DASH manifests are detected but are not falsely presented as
 * complete video downloads.
 */
class BrowserPage(
    private val initialUrl: String,
    private val pageTitle: String = "Website",
) : BorderPane(), Disposable, GlitchNamed {
    override val glitchName get() = "Website: $pageTitle"

    private val address = TextField(initialUrl)
    private val status = Label("Starting secure browser…")
    private val adBlockButton = browserButton(if (Settings.browserAdBlocking) "Ads: Blocked" else "Ads: Allowed") { toggleAdBlocking() }
    private val progress = ProgressIndicator()
    private val browserSurface = SwingNode()
    private val downloadDir = File(Os.downloadsDir(), "RoarStream").apply { mkdirs() }
    private val mediaCandidates = ConcurrentLinkedDeque<String>()
    @Volatile private var browser: CefBrowser? = null
    @Volatile private var client: CefClient? = null
    @Volatile private var messageRouter: CefMessageRouter? = null
    @Volatile private var disposed = false

    init {
        styleClass += "page"
        address.promptText = "Enter website address"
        address.maxWidth = Double.MAX_VALUE
        address.setOnAction { navigate(address.text) }
        HBox.setHgrow(address, Priority.ALWAYS)

        val toolbar = HBox(8.0,
            browserButton("←") { onBrowser { if (it.canGoBack()) it.goBack() } },
            browserButton("→") { onBrowser { if (it.canGoForward()) it.goForward() } },
            browserButton("↻") { onBrowser { it.reload() } },
            address,
            browserButton("Go") { navigate(address.text) },
            browserButton("Download video") { requestVideoDownload() },
            browserButton("Cancel download") { BrowserVideoDownloader.cancel(); status.text = "Cancelling video download…" },
            browserButton("Downloads") { openDownloads() },
            adBlockButton,
            progress,
        ).apply {
            alignment = Pos.CENTER_LEFT
            padding = Insets(10.0, 14.0, 10.0, 14.0)
            styleClass += "browser-toolbar"
        }
        progress.setMaxSize(18.0, 18.0)
        progress.isVisible = false
        top = toolbar
        center = browserSurface
        bottom = HBox(status).apply {
            padding = Insets(5.0, 14.0, 5.0, 14.0)
            styleClass += "browser-status"
        }

        CefRuntime.start { state, percent ->
            Platform.runLater {
                progress.isVisible = state != EnumProgress.INITIALIZED
                progress.progress = if (percent >= 0f) percent / 100.0 else -1.0
                status.text = when (state) {
                    EnumProgress.LOCATING -> "Checking the bundled Chromium runtime…"
                    EnumProgress.DOWNLOADING -> "Downloading Chromium runtime (bundled copy unavailable)…"
                    EnumProgress.EXTRACTING -> "Installing bundled Chromium runtime (first launch only)…"
                    EnumProgress.INSTALL -> "Preparing Chromium for this Mac…"
                    EnumProgress.INITIALIZING -> "Starting Chromium…"
                    EnumProgress.INITIALIZED -> "Chromium ready"
                    else -> "Preparing in-app browser…"
                }
            }
        }.whenComplete { cef, error ->
            if (disposed) return@whenComplete
            if (error != null || cef == null) {
                Platform.runLater {
                    status.text = "Chromium couldn't start: ${error?.cause?.message ?: error?.message ?: "unknown error"}"
                }
                return@whenComplete
            }
            SwingUtilities.invokeLater {
                runCatching {
                    val cefClient = cef.createClient()
                    client = cefClient
                    configureClient(cefClient)
                    val cefBrowser = cefClient.createBrowser("about:blank", false, false)
                    browser = cefBrowser
                    val panel = JPanel(BorderLayout()).apply {
                        add(cefBrowser.getUIComponent(), BorderLayout.CENTER)
                    }
                    Platform.runLater {
                        if (disposed) {
                            SwingUtilities.invokeLater { cefBrowser.close(true) }
                        } else {
                            browserSurface.content = panel
                            navigate(initialUrl)
                            status.text = browserStatus()
                        }
                    }
                }.onFailure { failure ->
                    Platform.runLater {
                        status.text = "Chromium couldn't create a browser: ${failure.message ?: failure.javaClass.simpleName}"
                    }
                }
            }
        }
    }

    private fun configureClient(cefClient: CefClient) {
        cefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun getResourceRequestHandler(
                browser: CefBrowser,
                frame: CefFrame?,
                request: org.cef.network.CefRequest,
                isNavigation: Boolean,
                isDownload: Boolean,
                requestInitiator: String?,
                disableDefaultHandling: org.cef.misc.BoolRef,
            ): org.cef.handler.CefResourceRequestHandler? {
                if (isNavigation && frame?.isMain == true && requestInitiator.isNullOrBlank()) return null
                val resourceType = when (request.getResourceType().name) {
                    "RT_SCRIPT" -> "script"
                    "RT_IMAGE", "RT_FAVICON" -> "image"
                    "RT_STYLESHEET" -> "stylesheet"
                    "RT_OBJECT", "RT_PLUGIN_RESOURCE" -> "object"
                    "RT_XHR", "RT_SERVICE_WORKER", "RT_SHARED_WORKER", "RT_WORKER" -> "xmlhttprequest"
                    "RT_MAIN_FRAME" -> "document"
                    "RT_SUB_FRAME" -> "subdocument"
                    "RT_PING" -> "ping"
                    "RT_MEDIA" -> "media"
                    "RT_FONT_RESOURCE" -> "font"
                    else -> "other"
                }
                val requestUrl = request.getURL()
                val blocked = BrowserAdBlock.shouldBlock(requestUrl, requestInitiator.orEmpty(), resourceType)
                val mediaLike = resourceType == "media" ||
                    Regex("""\.(m3u8|mpd|mp4|m4v|webm|mov)(?:$|[?#])""", RegexOption.IGNORE_CASE).containsMatchIn(requestUrl)
                val mediaSegment = Regex("""\.(ts|m4s|aac|m4a|mp3|ogg|wav|vtt|key)(?:$|[?#])""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(requestUrl)
                if (!blocked && mediaLike && !mediaSegment && requestUrl.startsWith("http", true)) {
                    mediaCandidates.remove(requestUrl)
                    mediaCandidates.addLast(requestUrl)
                    while (mediaCandidates.size > 60) mediaCandidates.pollFirst()
                }
                // Keep request interception for ad blocking, but leave normal browser
                // cookie policy untouched: many streaming sites require third-party cookies.
                return object : CefResourceRequestHandlerAdapter() {
                    override fun onBeforeResourceLoad(
                        browser: CefBrowser,
                        frame: CefFrame?,
                        request: org.cef.network.CefRequest,
                    ): Boolean = blocked
                }
            }
        })

        cefClient.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onAfterCreated(browser: CefBrowser) {
                // Preserve Chromium's default cookie policy. Blocking third-party cookies
                // breaks sign-in, player bootstrapping and embedded video on many sites.
                val error = browser.getRequestContext()
                    .setPreference("profile.cookie_controls_mode", 0)
                Platform.runLater {
                    status.text = if (error == null) {
                        "Browser ready · ${if (Settings.browserAdBlocking) "ad blocking on" else "ad blocking off"}"
                    } else {
                        "Browser ready · Cookie policy unchanged ($error)"
                    }
                }
            }

            override fun onBeforePopup(
                browser: CefBrowser,
                frame: CefFrame,
                target_url: String,
                target_frame_name: String,
            ): Boolean {
                Platform.runLater { status.text = "Blocked an unwanted pop-up" }
                return true
            }
        })

        cefClient.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onAddressChange(browser: CefBrowser, frame: CefFrame, url: String) {
                if (frame.isMain) {
                    mediaCandidates.clear()
                    Platform.runLater {
                    if (!address.isFocused) address.text = url
                    }
                }
            }

            override fun onTitleChange(browser: CefBrowser, title: String) {
                if (title.isNotBlank()) Platform.runLater {
                    status.text = "$title · ${if (Settings.browserAdBlocking) "ad blocking on" else "ad blocking off"}"
                }
            }
        })

        cefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadingStateChange(
                browser: CefBrowser,
                isLoading: Boolean,
                canGoBack: Boolean,
                canGoForward: Boolean,
            ) {
                Platform.runLater {
                    progress.isVisible = isLoading
                    if (!isLoading) {
                        status.text = "Ad and tracker filtering active · ${BrowserAdBlock.ruleCount()} rules"
                        installPageProtections(browser)
                    }
                }
            }

            override fun onLoadError(
                browser: CefBrowser,
                frame: CefFrame,
                errorCode: org.cef.handler.CefLoadHandler.ErrorCode,
                errorText: String,
                failedUrl: String,
            ) {
                if (frame.isMain) Platform.runLater {
                    status.text = "Page load failed ($errorCode): $errorText · $failedUrl"
                }
            }
        })

        cefClient.addDownloadHandler(object : CefDownloadHandlerAdapter() {
            override fun onBeforeDownload(
                browser: CefBrowser,
                downloadItem: CefDownloadItem,
                suggestedName: String,
                callback: CefBeforeDownloadCallback,
            ): Boolean {
                val safeName = suggestedName
                    .replace(Regex("""[/\\\\:*?"<>|]"""), "_")
                    .trim()
                    .ifBlank { "video-${downloadItem.id}.mp4" }
                val destination = uniqueDownloadFile(safeName)
                Platform.runLater { status.text = "Downloading $safeName…" }
                callback.Continue(destination.absolutePath, false)
                return true
            }

            override fun onDownloadUpdated(
                browser: CefBrowser,
                downloadItem: CefDownloadItem,
                callback: CefDownloadItemCallback,
            ) {
                if (!downloadItem.isValid) return
                val name = File(downloadItem.fullPath.ifBlank { downloadItem.suggestedFileName }).name
                val percent = downloadItem.percentComplete
                val message = when {
                    downloadItem.isComplete -> "Downloaded $name"
                    downloadItem.isCanceled -> "Download cancelled: $name"
                    percent >= 0 -> "Downloading $name · $percent%"
                    else -> "Downloading $name · ${downloadItem.receivedBytes / 1024 / 1024} MB"
                }
                Platform.runLater { status.text = message }
            }
        })

        val router = CefMessageRouter.create()
        router.addHandler(object : CefMessageRouterHandlerAdapter() {
            override fun onQuery(
                browser: CefBrowser,
                frame: CefFrame,
                queryId: Long,
                request: String,
                persistent: Boolean,
                callback: CefQueryCallback,
            ): Boolean {
                if (request.startsWith("message|")) {
                    val message = runCatching {
                        URLDecoder.decode(request.removePrefix("message|"), StandardCharsets.UTF_8.name())
                    }.getOrDefault("Browser action failed")
                    Platform.runLater { status.text = message }
                    callback.success("Message displayed")
                    return true
                }
                if (!request.startsWith("download|")) return false
                val encoded = request.removePrefix("download|")
                val mediaUrl = runCatching {
                    URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
                }.getOrNull().orEmpty()
                when {
                    mediaUrl.isBlank() -> callback.failure(400, "No downloadable video was found on this page.")
                    mediaUrl.startsWith("blob:", true) ->
                        callback.failure(415, "This video uses a temporary blob URL and cannot be downloaded directly.")
                    mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mpd", true) ->
                        callback.failure(415, "This is an HLS/DASH stream. A stream remuxer is needed to save it as a video file.")
                    !isDirectVideoUrl(mediaUrl) ->
                        callback.failure(415, "Only direct MP4, M4V, WebM and MOV files are supported by this download action.")
                    else -> {
                        browser.startDownload(mediaUrl)
                        callback.success("Download started")
                    }
                }
                return true
            }
        }, true)
        messageRouter = router
        cefClient.addMessageRouter(router)
    }

    private fun installPageProtections(cefBrowser: CefBrowser) {
        if (!Settings.browserAdBlocking) {
            cefBrowser.executeJavaScript(
                "if(window.__roarBrowserProtections){window.__roarBrowserProtections.adObserver?.disconnect();window.__roarBrowserProtections.adStyle?.remove();window.__roarBrowserProtections={};}",
                cefBrowser.getURL(), 0
            )
            return
        }
        val cosmeticCss = BrowserAdBlock.cosmeticCssFor(cefBrowser.getURL())
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\r", "")
            .replace("\n", "")
        val script = """
            (function() {
                window.__roarBrowserProtections = window.__roarBrowserProtections || {};
                window.__roarBrowserProtections.adObserver?.disconnect();
                window.__roarBrowserProtections.adStyle?.remove();
                var css = [
                    '.adsbygoogle',
                    'iframe[src*="doubleclick.net"]',
                    'iframe[src*="googlesyndication.com"]',
                    'iframe[src*="adnxs.com"]',
                    '[id^="google_ads"]',
                    '[id^="div-gpt-ad"]',
                    '[class~="ad-banner"]',
                    '[class~="advertisement"]',
                    '[data-ad-slot]',
                    '[data-ad-client]'
                ].join(',');
                var style = document.createElement('style');
                style.id = 'roarstream-adblock-style';
                var cosmetic = '$cosmeticCss';
                style.textContent = css + '{display:none!important;visibility:hidden!important;pointer-events:none!important}' + (cosmetic ? ',' + cosmetic + '{display:none!important;visibility:hidden!important;pointer-events:none!important}' : '');
                (document.head || document.documentElement).appendChild(style);
                window.__roarBrowserProtections.adStyle = style;
                try {
                    var observer = new MutationObserver(function() {
                        document.querySelectorAll(css).forEach(function(node) { node.remove(); });
                    });
                    observer.observe(document.documentElement, {childList:true,subtree:true});
                    window.__roarBrowserProtections.adObserver = observer;
                } catch (e) {}
                function exposeVideos(root) {
                    try {
                        var videos = [];
                        if (root && root.matches && root.matches('video')) videos.push(root);
                        if (root && root.querySelectorAll) videos = videos.concat(Array.from(root.querySelectorAll('video')));
                        videos.forEach(function(video) {
                            video.controls = true;
                            video.setAttribute('controls', 'controls');
                            video.setAttribute('playsinline', 'playsinline');
                        });
                    } catch (e) {}
                }
                exposeVideos(document);
                try {
                    var observer = new MutationObserver(function(records) {
                        records.forEach(function(record) {
                            record.addedNodes.forEach(exposeVideos);
                        });
                    });
                    observer.observe(document.documentElement, {childList:true,subtree:true});
                } catch (e) {}
            })();
        """.trimIndent()
        runCatching { cefBrowser.executeJavaScript(script, cefBrowser.getURL(), 0) }
    }

    private fun requestVideoDownload() {
        onBrowser { cefBrowser ->
            val pageUrl = cefBrowser.getURL()
            if (!pageUrl.startsWith("http://", true) && !pageUrl.startsWith("https://", true)) {
                Platform.runLater { status.text = "Open a website before starting a video download." }
                return@onBrowser
            }
            // First let yt-dlp inspect the actual page. If its site extractor cannot
            // resolve the player, it will retry media/manifest URLs observed by CEF.
            val observedMedia = mediaCandidates.toList().asReversed()
            Platform.runLater { status.text = "Reading browser session and detecting video streams…" }
            exportBrowserCookies(pageUrl).whenComplete { cookiesFile, cookieError ->
                if (cookieError != null) {
                    Platform.runLater {
                        if (!disposed) status.text = "Browser cookies unavailable; trying public stream extraction…"
                    }
                }
                BrowserVideoDownloader.download(
                    pageUrl = pageUrl,
                    candidateUrls = observedMedia,
                    referer = pageUrl,
                    cookiesFile = cookiesFile,
                    outputDir = downloadDir,
                ) { message ->
                    Platform.runLater { if (!disposed) status.text = message }
                }
            }
        }
    }

    /**
     * Export only cookies applicable to the active page (including HttpOnly cookies)
     * through CEF's cookie API. This avoids decrypting Chromium's profile database
     * externally and gives yt-dlp the embedded browser's current session.
     */
    private fun exportBrowserCookies(pageUrl: String): CompletableFuture<File> {
        val result = CompletableFuture<File>()
        val cookieFile = File.createTempFile("roarstream-session-", ".cookies", downloadDir)
        val rows = StringBuilder("# Netscape HTTP Cookie File\n")
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun finish() {
            if (!completed.compareAndSet(false, true)) return
            runCatching {
                cookieFile.writeText(rows.toString(), Charsets.UTF_8)
                runCatching {
                    java.nio.file.Files.setPosixFilePermissions(
                        cookieFile.toPath(),
                        setOf(
                            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                        ),
                    )
                }
                result.complete(cookieFile)
            }.onFailure {
                cookieFile.delete()
                result.completeExceptionally(it)
            }
        }

        val accepted = runCatching {
            CefCookieManager.getGlobalManager().visitUrlCookies(pageUrl, true, object : CefCookieVisitor {
                override fun visit(cookie: CefCookie, count: Int, total: Int, delete: BoolRef): Boolean {
                    val fields = listOf(cookie.name, cookie.value, cookie.path)
                    if (fields.any { it.contains('\t') || it.contains('\r') || it.contains('\n') }) {
                        if (count == total - 1) finish()
                        return true
                    }
                    val domain = cookie.domain.ifBlank {
                        runCatching { URI(pageUrl).host.orEmpty() }.getOrDefault("")
                    }
                    if (domain.isBlank()) {
                        if (count == total - 1) finish()
                        return true
                    }
                    val expiry = if (cookie.hasExpires) cookie.expires.time / 1000L else 0L
                    val httpOnlyDomain = if (cookie.httponly) "#HttpOnly_$domain" else domain
                    synchronized(rows) {
                        rows.append(httpOnlyDomain).append('\t')
                            .append(domain.startsWith(".")).append('\t')
                            .append(cookie.path.ifBlank { "/" }).append('\t')
                            .append(cookie.secure).append('\t')
                            .append(expiry).append('\t')
                            .append(cookie.name).append('\t')
                            .append(cookie.value).append('\n')
                    }
                    if (count == total - 1) finish()
                    return true
                }
            })
        }.getOrElse {
            cookieFile.delete()
            result.completeExceptionally(it)
            false
        }

        if (!accepted && !result.isDone) {
            cookieFile.delete()
            result.completeExceptionally(IllegalStateException("CEF could not read browser cookies"))
        } else {
            // CEF does not invoke the visitor when the page has no cookies.
            CompletableFuture.delayedExecutor(2, java.util.concurrent.TimeUnit.SECONDS).execute { finish() }
        }
        return result
    }

    private fun isDirectVideoUrl(value: String): Boolean {
        val path = runCatching { URI(value).path.orEmpty() }.getOrDefault("")
        return path.endsWith(".mp4", true) || path.endsWith(".m4v", true) ||
            path.endsWith(".webm", true) || path.endsWith(".mov", true)
    }

    private fun uniqueDownloadFile(name: String): File {
        var file = File(downloadDir, name)
        if (!file.exists()) return file
        val base = file.nameWithoutExtension
        val extension = file.extension.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
        var index = 2
        while (file.exists()) {
            file = File(downloadDir, "$base ($index)$extension")
            index++
        }
        return file
    }

    private fun openDownloads() {
        runCatching {
            downloadDir.mkdirs()
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().open(downloadDir)
            else status.text = "Downloads are saved in ${downloadDir.absolutePath}"
        }.onFailure { status.text = "Couldn't open Downloads: ${it.message}" }
    }

    private fun browserStatus(): String =
        if (Settings.browserAdBlocking) "Ad and tracker filtering active · ${BrowserAdBlock.ruleCount()} rules"
        else "Ad and tracker filtering disabled · all page requests allowed"

    private fun toggleAdBlocking() {
        Settings.browserAdBlocking = !Settings.browserAdBlocking
        val enabled = Settings.browserAdBlocking
        adBlockButton.text = if (enabled) "Ads: Blocked" else "Ads: Allowed"
        onBrowser { cefBrowser ->
            if (enabled) installPageProtections(cefBrowser)
            else cefBrowser.executeJavaScript(
                "if(window.__roarBrowserProtections){window.__roarBrowserProtections.adObserver?.disconnect();window.__roarBrowserProtections.adStyle?.remove();window.__roarBrowserProtections={};}",
                cefBrowser.getURL(), 0
            )
        }
        status.text = if (enabled) "Ad and tracker blocking enabled" else "Ad and tracker blocking disabled — reload the page if it was blocked"
    }

    private fun browserButton(text: String, action: () -> Unit) = Button(text).apply {
        styleClass += "btn-ghost"
        setOnAction { action() }
    }

    private fun onBrowser(action: (CefBrowser) -> Unit) {
        val current = browser ?: return
        SwingUtilities.invokeLater { if (!disposed) runCatching { action(current) } }
    }

    private fun navigate(raw: String) {
        val value = raw.trim()
        if (value.isBlank()) return
        val normalized = if (value.startsWith("http://", true) || value.startsWith("https://", true)) value else "https://$value"
        val uri = runCatching { URI(normalized) }.getOrNull()
        if (uri?.scheme !in setOf("http", "https") || uri?.host.isNullOrBlank()) {
            status.text = "Enter a valid HTTP or HTTPS website address."
            return
        }
        address.text = normalized
        mediaCandidates.clear()
        status.text = Settings.browserAdBlocking ? "Loading with ad blocking…" : "Loading with ad blocking disabled…"
        onBrowser { it.loadURL(normalized) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        Platform.runLater { browserSurface.content = null }
        val cefBrowser = browser
        val cefClient = client
        val router = messageRouter
        SwingUtilities.invokeLater {
            runCatching { router?.dispose() }
            runCatching { cefBrowser?.close(true) }
            runCatching { cefClient?.dispose() }
        }
        browser = null
        client = null
        messageRouter = null
    }
}

/** JCEF is initialized once per process; its native bundle is cached under the app data directory. */
private object CefRuntime {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "roarstream-chromium-startup").apply { isDaemon = true }
    }
    @Volatile private var instance: CefApp? = null
    @Volatile private var startup: CompletableFuture<CefApp>? = null

    fun start(onProgress: (EnumProgress, Float) -> Unit): CompletableFuture<CefApp> {
        instance?.let { return CompletableFuture.completedFuture(it) }
        synchronized(this) {
            instance?.let { return CompletableFuture.completedFuture(it) }
            startup?.let { return it }
            val future = CompletableFuture.supplyAsync({
                BrowserAdBlock.ruleCount() // Load cached rules off the JavaFX thread before the first page request.
                val builder = CefAppBuilder()
                val codeSource = runCatching {
                    File(CefRuntime::class.java.protectionDomain.codeSource.location.toURI())
                }.getOrNull()
                val appLibDir = codeSource?.let { if (it.isFile) it.parentFile else it }
                val packagedRuntime = appLibDir?.resolve("jcef-runtime")
                    ?.takeIf { it.isDirectory && File(it, "install.lock").isFile }
                // Packaged builds use the pre-extracted runtime beside app.jar; developer
                // runs fall back to the per-user cache and extract the classpath bundle once.
                builder.setInstallDir(packagedRuntime ?: File(AppDirs.data, "jcef-runtime"))
                builder.getCefSettings().cache_path = File(AppDirs.data, "jcef-profile").absolutePath
                builder.setProgressHandler(object : IProgressHandler {
                    override fun handleProgress(state: EnumProgress, percent: Float) {
                        onProgress(state, percent)
                    }
                })
                builder.setAppHandler(object : MavenCefAppHandlerAdapter() {})
                builder.getCefSettings().windowless_rendering_enabled = false
                builder.build().also { instance = it }
            }, executor)
            startup = future
            return future
        }
    }
}
