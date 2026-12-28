package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.Playable
import com.lagradost.cloudstream3.linux.Settings
import com.lagradost.cloudstream3.linux.StreamProxy
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import javafx.animation.Interpolator
import javafx.animation.PauseTransition
import javafx.animation.TranslateTransition
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.ProgressIndicator
import javafx.scene.image.ImageView
import javafx.scene.input.Clipboard
import javafx.scene.input.ClipboardContent
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.util.Duration
import kotlinx.coroutines.launch
import java.net.URI

/** Starting playback: find sources on the loading screen, then hand over to the player. */
object Playback {
    var active: ActivePlayer? = null

    fun open(api: MainAPI, response: LoadResponse, playable: Playable, chooseManually: Boolean = false, refreshed: Boolean = false) {
        if (active != null) return
        Nav.window.showOverlay(LoadingScreen(api, response, playable, chooseManually, refreshed))
    }

    fun title(response: LoadResponse, playable: Playable, total: Int) =
        if (total > 1) "${response.name} — ${playable.label}" else response.name

    fun start(api: MainAPI, response: LoadResponse, playable: Playable, sources: SourceCollector, link: ExtractorLink) {
        Nav.window.closeOverlay()
        if (com.lagradost.cloudstream3.linux.Os.isMac && Settings.playerEngine == "IINA") {
            sources.cancel()
            openInIina(link)
            return
        }
        // MPV is a supported built-in engine and does not depend on libVLC.
        // Only stop playback when neither MPV nor VLC is available; BuiltinPlayer
        // chooses MPV automatically when VLC is missing, including stale "VLC" prefs.
        if (Vlc.factory == null && !Mpv.available) {
            sources.cancel()
            Toasts.show("No supported playback engine found. Install MPV or VLC and restart RoarStream.", seconds = 12.0)
            return
        }
        active = BuiltinPlayer(api, response, playable, sources, link).also { it.start() }
    }

    /** Launch the standalone IINA app; all stream headers and HLS requests go through StreamProxy. */
    private fun openInIina(link: ExtractorLink) {
        val raw = ((link as? ExtractorLinkPlayList)?.playlist?.firstOrNull()?.url ?: link.url)
            .removeSuffix(com.lagradost.cloudstream3.linux.LiveApi.EXPIRED_MARK)
        val headers = link.getAllHeaders().toMutableMap()
        if (headers.keys.none { it.equals("user-agent", true) }) headers["User-Agent"] = USER_AGENT
        val url = runCatching {
            when {
                raw.startsWith("file:", true) -> raw
                raw.startsWith("data:", true) -> StreamProxy.wrapData(raw, headers)
                    ?: error("This inline stream couldn't be prepared")
                else -> {
                    val wrapped = StreamProxy.wrap(raw, headers, link.name == com.lagradost.cloudstream3.linux.LiveApi.EXPIRED)
                    val hls = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 ||
                        ".m3u8" in raw.lowercase() || (raw.startsWith("data:", true) && "mpegurl" in raw.substringBefore(','))
                    if (hls) wrapped.substringBeforeLast('/') + "/playlist.m3u8" else wrapped
                }
            }
        }.getOrElse {
            Toasts.show("Couldn't prepare this stream for IINA: ${it.message ?: it}", seconds = 8.0)
            return
        }
        runCatching { ProcessBuilder("/usr/bin/open", "-a", "IINA", url).start() }
            .onSuccess { com.lagradost.cloudstream3.linux.Glitch.step("Opened ${link.name} in IINA") }
            .onFailure { Toasts.show("Couldn't launch IINA. Install IINA in Applications and try again.", seconds = 8.0) }
    }
}

/**
 * Full-window loading screen while the extension looks for sources. With auto-play on,
 * the best source starts when the extension finishes, a few seconds after the first
 * source, or immediately once a source reaches the preferred quality.
 */
class LoadingScreen(
    private val api: MainAPI,
    private val response: LoadResponse,
    private val playable: Playable,
    chooseManually: Boolean,
    refreshed: Boolean = false,
) : StackPane(), Disposable {
    private val sources = SourceCollector(api, playable, refreshed)
    private var armed = Settings.autoPlay && !chooseManually
    private var handedOver = false
    private var graceStarted = false
    private var removeSourceListener: (() -> Unit)? = null
    private val status = label("Looking for sources…", "loading-status")
    private val count = label("0 SOURCES", "loading-count")
    private val playNow = button("Play now", Icons.PLAY, "btn-primary") { sources.ranked().firstOrNull()?.let { play(it) } }
    private val bar = Region().apply { styleClass += "loading-bar-fill" }
    private val sweep = TranslateTransition(Duration.millis(1400.0), bar).apply {
        fromX = -260.0; toX = 520.0; cycleCount = TranslateTransition.INDEFINITE; interpolator = Interpolator.EASE_BOTH
    }
    private val grace = PauseTransition(Duration.seconds(4.0)).apply { setOnFinished { autoPlayNow() } }
    private val actions = hbox(12.0)

    init {
        styleClass += "loading-screen"
        val art = ImageView()
        val w = Nav.window.width.coerceAtLeast(1280.0)
        val h = Nav.window.height.coerceAtLeast(720.0)
        Images.load(art, response.backgroundPosterUrl ?: response.posterUrl, w, h, response.posterHeaders)
        art.fitWidthProperty().bind(widthProperty())
        art.fitHeightProperty().bind(heightProperty())
        art.isPreserveRatio = false
        val shade = Region().apply { styleClass += "loading-shade" }

        val track = StackPane(bar).apply {
            styleClass += "loading-bar"
            setMaxSize(520.0, 4.0); setMinSize(520.0, 4.0)
            clip = javafx.scene.shape.Rectangle(520.0, 4.0)
            alignment = Pos.CENTER_LEFT
        }
        bar.setMinSize(220.0, 4.0); bar.setMaxSize(220.0, 4.0)
        sweep.play()

        val total = Engine.playables(response).size
        val heading = vbox(6.0,
            label(response.name, "loading-title").apply { isWrapText = true; maxWidth = 900.0; alignment = Pos.CENTER },
            label(if (total > 1) playable.label else api.name, "loading-subtitle"),
        ).apply { alignment = Pos.CENTER }
        val statusRow = hbox(14.0, status, spacer(), count).apply { maxWidth = 520.0 }
        playNow.isDisable = true
        actions.children.setAll(
            playNow,
            button("Choose source", Icons.MOVIE, "btn-ghost") { showList() },
            button("Cancel", Icons.CLOSE, "btn-ghost") { Nav.window.closeOverlay() },
        )
        actions.alignment = Pos.CENTER
        val center = VBox(22.0, heading, Region().apply { minHeight = 12.0 }, statusRow, track, actions).apply {
            alignment = Pos.CENTER
            maxWidth = 920.0
        }
        children.addAll(art, shade, center)
        removeSourceListener = sources.onUpdate { onUpdate() }
        sources.start()
        if (chooseManually) javafx.application.Platform.runLater { showList() }
    }

    private fun onUpdate() {
        val n = sources.links.size
        // Start the short auto-play grace period as soon as the first source arrives.
        // This lets slower extractors continue searching briefly without leaving the
        // player waiting indefinitely for every extractor to finish.
        if (armed && n > 0 && !graceStarted) {
            graceStarted = true
            grace.playFromStart()
        }
        count.text = "$n SOURCE${if (n == 1) "" else "S"}"
        playNow.isDisable = n == 0
        sources.ranked().firstOrNull()?.let { best ->
            playNow.text = "Play now · " + Qualities.getStringByInt(best.quality).ifEmpty { "Auto" }
        }
        status.text = when {
            !sources.finished && n == 0 -> com.lagradost.cloudstream3.linux.LastSource.name(api.name, response.url)
                ?.let { "Looking for $it (your last source)…" } ?: "Looking for sources…"
            !sources.finished -> "Found ${sources.lastSource ?: "a source"} · still searching"
            n == 0 -> errorText()
            else -> "Ready"
        }
        if (sources.finished) {
            sweep.stop()
            bar.translateX = 0.0
            bar.setMinSize(520.0, 4.0)
        }
        if (sources.finished && n == 0) {
            armed = false
            val pageUrl = runCatching { URI(response.url) }.getOrNull()
            val canOpenPage = pageUrl?.scheme in setOf("http", "https") && !pageUrl?.host.isNullOrBlank()
            actions.children.setAll(
                button("Retry", Icons.REFRESH, "btn-primary") {
                    sweep.play(); bar.setMinSize(220.0, 4.0); sources.start()
                },
                button("Close", Icons.CLOSE, "btn-ghost") { Nav.window.closeOverlay() },
            )
            return
        }
        if (!armed) return
        // An offline copy always wins over remembered online sources. Otherwise Resume could
        // silently reopen the website and buffer even though the complete file is on disk.
        sources.links.firstOrNull { it.source == com.lagradost.cloudstream3.linux.OfflineApi.SOURCE }?.let { local ->
            status.text = "Playing downloaded copy"
            play(local)
            return
        }
        // The source that last played this title (Continue Watching, Resume) starts as soon as it's found.
        com.lagradost.cloudstream3.linux.LastSource.find(api.name, response.url, sources.links.toList())?.let { last ->
            status.text = "Continuing with ${last.name}"
            play(last)
            return
        }
        // Like the official app: the best link plays once the extension has found them all ("Play now" starts
        // at once). Starting with an early, weaker link made extensions that ask many sites at once (Eclipsia)
        // fail over from link to link.
        if (sources.finished) autoPlayNow()
    }

    private fun errorText(): String {
        val t = sources.error ?: return "No sources found. The site may be down or blocked — try Settings → Network."
        return if (t is NotImplementedError || t.toString().contains("WebView")) {
            "This extension needs an Android WebView (e.g. Cloudflare), which ${com.lagradost.cloudstream3.linux.Os.name} doesn't support yet."
        } else "No sources: ${t.message ?: t}"
    }

    private fun autoPlayNow() {
        if (!armed) return
        sources.ranked().firstOrNull()?.let { play(it) }
    }

    private fun play(link: ExtractorLink) {
        if (handedOver) return
        handedOver = true
        armed = false
        removeSourceListener?.invoke()
        removeSourceListener = null
        children.filterIsInstance<SourcesSheet>().forEach { it.dispose() }
        grace.stop()
        sweep.stop()
        Playback.start(api, response, playable, sources, link)
    }

    private fun showList() {
        armed = false
        grace.stop()
        children += SourcesSheet(api, response, playable, sources, onPick = ::play, onClose = {
            children.filterIsInstance<SourcesSheet>().forEach { it.dispose() }
            children.removeIf { it is SourcesSheet }
        })
    }

    override fun dispose() {
        removeSourceListener?.invoke()
        removeSourceListener = null
        children.filterIsInstance<SourcesSheet>().forEach { it.dispose() }
        grace.stop()
        sweep.stop()
        if (!handedOver) sources.cancel()
    }
}

/** Manual source picker over the loading screen, sharing its source collector. */
class SourcesSheet(
    private val api: MainAPI,
    response: LoadResponse,
    playable: Playable,
    private val sources: SourceCollector,
    private val onPick: (ExtractorLink) -> Unit,
    private val onClose: () -> Unit,
) : StackPane() {
    private val list = VBox(8.0)
    private val status = hbox(10.0)
    private val rowCache = mutableMapOf<String, Pair<String, Node>>()
    private var removeSourceListener: (() -> Unit)? = null

    init {
        val scrim = Region().apply { styleClass += "scrim"; onClick(onClose) }
        val total = Engine.playables(response).size
        val header = hbox(14.0,
            vbox(4.0, label("Sources", "h2"), label(Playback.title(response, playable, total), "muted").apply { maxWidth = 600.0 }),
            spacer(),
            button(null, Icons.CLOSE, "btn-ghost") { onClose() }.tooltip("Close"),
        )
        val scroll = pageScroll(list).apply {
            maxHeightProperty().bind(Nav.window.heightProperty().multiply(0.62))
            prefViewportHeightProperty().bind(list.heightProperty())
        }
        val sheet = VBox(16.0, header, status, scroll).apply {
            styleClass += "sheet"
            pad(24.0, 26.0, 24.0, 26.0)
            maxWidth = 780.0
            maxHeight = Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
        removeSourceListener = sources.onUpdate { render() }
        render()
    }

    fun dispose() {
        removeSourceListener?.invoke()
        removeSourceListener = null
    }

    private fun render() {
        val links = sources.ranked()
        status.children.setAll(listOfNotNull(
            if (!sources.finished) ProgressIndicator().apply { setPrefSize(18.0, 18.0) } else null,
            label(
                when {
                    !sources.finished && links.isEmpty() -> "Looking for sources…"
                    !sources.finished -> "${links.size} source(s) so far, still searching…"
                    links.isEmpty() -> "No sources found"
                    else -> "${links.size} source(s)"
                } + if (sources.subtitles.isNotEmpty()) "  ·  ${sources.subtitles.size} subtitle(s)" else "",
                "muted",
            ),
        ))
        if (links.isEmpty()) {
            rowCache.clear()
            list.children.setAll(VBox(8.0).apply {
                repeat(3) { children += Region().apply { styleClass += "skeleton"; minHeight = 58.0 } }
                opacity = 0.6
            })
            return
        }
        // Keep unchanged source rows attached as extractors report more links. Rebuilding
        // every row on each event caused avoidable layout churn in long source lists.
        val nodes = links.mapIndexed { i, link ->
            val health = sources.health(link)
            val signature = "${link.name}|${link.quality}|${link.type}|${link.source}|${health?.state}|${health?.elapsedMs}|${i == 0}"
            rowCache[link.url]?.takeIf { it.first == signature }?.second
                ?: row(link, best = i == 0).also { rowCache[link.url] = signature to it }
        }
        rowCache.keys.retainAll(links.map { it.url }.toSet())
        nodes.forEachIndexed { index, node ->
            val currentIndex = list.children.indexOf(node)
            when {
                currentIndex == index -> Unit
                currentIndex >= 0 -> {
                    list.children.removeAt(currentIndex)
                    list.children.add(index.coerceAtMost(list.children.size), node)
                }
                index >= list.children.size -> list.children.add(node)
                else -> list.children.add(index, node)
            }
        }
        while (list.children.size > nodes.size) list.children.removeAt(list.children.lastIndex)
    }

    private fun row(link: ExtractorLink, best: Boolean): Node {
        val quality = Qualities.getStringByInt(link.quality).ifEmpty { "AUTO" }
        val host = runCatching { URI(link.url).host }.getOrNull()?.removePrefix("www.") ?: ""
        val pill = label(quality, "quality-pill").apply { if (link.quality in 1..479) styleClass += "low" }
        val healthText = sources.health(link)?.let { health ->
            val seconds = (health.elapsedMs + 500L) / 1000L
            when (health.state) {
                SourceHealthState.TRYING -> "TRYING"
                SourceHealthState.WORKING -> "WORKING · ${seconds}s"
                SourceHealthState.FAILED -> "FAILED · ${seconds}s"
            }
        }
        val metadata = (listOf(link.type.name, host, link.source) + listOfNotNull(healthText))
            .filter { it.isNotBlank() }.distinct().joinToString("  ·  ")
        val text = vbox(3.0,
            hbox(8.0, label(link.name, "bold"), if (best) label("BEST", "badge", "accent") else Region()),
            label(metadata, "faint", "small"),
        )
        val copy = button(null, Icons.COPY, "btn-ghost", "btn-small") {
            Clipboard.getSystemClipboard().setContent(ClipboardContent().apply { putString(link.url) })
            Toasts.show("Stream URL copied")
        }.apply {
            tooltip("Copy stream URL")
            addEventHandler(javafx.scene.input.MouseEvent.MOUSE_CLICKED) { it.consume() }
        }
        return hbox(14.0, pill, text, spacer(), copy, icon(Icons.PLAY, 20.0).apply { styleClass += "accent-icon" }).apply {
            styleClass += "source-row"
            if (best) styleClass += "best"
            onClick { onPick(link) }
        }
    }
}
