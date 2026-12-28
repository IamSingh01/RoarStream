package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.linux.AppDirs
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.OnlineSubtitles
import com.lagradost.cloudstream3.linux.Picture
import com.lagradost.cloudstream3.linux.Playable
import com.lagradost.cloudstream3.linux.Settings
import com.lagradost.cloudstream3.linux.SubtitleTranslator
import com.lagradost.cloudstream3.linux.StreamProxy
import com.lagradost.cloudstream3.linux.WatchEntry
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.Qualities
import javafx.animation.PauseTransition
import com.lagradost.cloudstream3.linux.SkipTimes
import javafx.animation.KeyFrame
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.geometry.Pos
import javafx.scene.Cursor
import javafx.scene.Node
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.Slider
import javafx.scene.control.TextField
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.MouseButton
import javafx.scene.input.MouseEvent
import javafx.scene.input.ScrollEvent
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.Scene
import javafx.scene.paint.Color
import javafx.stage.FileChooser
import javafx.stage.Stage
import javafx.stage.StageStyle
import javafx.stage.Screen
import javafx.util.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.caprica.vlcj.media.MediaSlaveType
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import java.io.File
import java.net.URI
import kotlin.math.abs

/** A running player the rest of the app can stop. */
interface ActivePlayer {
    fun quit(then: (() -> Unit)? = null)

    /** The app is closing: persist the last playback position before the process exits. */
    fun quitForExit()
}

/** A full-window player that wants every key press, whatever node has focus. */
interface PlayerKeys {
    fun handle(e: KeyEvent)
}

/**
 * The built-in player: libVLC decoding (every format VLC plays, hardware-accelerated
 * when the system supports it) drawn inside the app window, with CloudStream's own
 * controls. Works the same on X11, Wayland/XWayland and ChromeOS, because it never
 * embeds a native window: frames are drawn by JavaFX (see [VideoView]).
 */
class BuiltinPlayer(
    private val api: MainAPI,
    private val response: LoadResponse,
    private val playable: Playable,
    private val sources: SourceCollector,
    private var current: ExtractorLink,
) : StackPane(), ActivePlayer, PlayerKeys {
    private val all = Engine.playables(response)
    /** A Live TV channel's key in its list (for "Hide not working"). */
    private val channelKey: String? = if (api is com.lagradost.cloudstream3.linux.LiveApi)
        runCatching { org.json.JSONObject(response.url).optString("key").ifBlank { null } }.getOrNull() else null
    private val next = all.getOrNull(all.indexOfFirst { it.data == playable.data } + 1)?.takeIf { it.dub == playable.dub }
    private val title = Playback.title(response, playable, all.size)
    private val video = VideoView()
    private val events = Events()
    /** The player playing now: the RoarStream player (streams) or VLC (Live TV, files, torrents…), see [kindFor]. */
    private var engine: PlayerEngine = makeEngine(kindFor(current))
    /** Players already tried on each source: one that fails is tried on the other before the next source. */
    private val enginesTried = mutableMapOf<String, MutableSet<EngineKind>>()
    /** The player picked in the player menu for this playback (null: Settings). */
    private var pinnedEngine: EngineKind? = null
    private var forcedEngine: EngineKind? = null

    private var position = 0L
    private var duration = 0L
    private var saved = -100_000L
    private var playing = false
    /** Restores the last playback speed once the newly opened stream is ready. */
    private var resumeRateApplied = false
    private val playbackMemoryKey: String by lazy {
        val identity = "${api.name}|${response.url}|${playable.data}"
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest(identity.toByteArray())
            .take(10).joinToString("") { "%02x".format(it) }
        "playback_rate:$hash"
    }
    /** Tracked here: libVLC reports "muted" when there is no audio output yet. */
    private var muted = false
    private var leaving: (() -> Unit)? = null
    private var finished = false
    /** The process is closing; do not defer the final resume-position write to a coroutine. */
    private var exiting = false
    private val failed = mutableSetOf<String>()
    private var retryWhenAvailable = false
    /** Position to restore after a source switch, applied once the new source can seek. */
    private var pendingSeek: Long? = null
    private val addedSubtitles = mutableSetOf<String>()
    /** Names for subtitle files added at runtime, in order; libVLC only calls them "Track N". */
    private val slaveNames = mutableListOf<String>()
    /** The file behind each of [slaveNames], for translation. */
    private val slaveFiles = mutableListOf<File>()
    private var translateJob: Job? = null
    private var subtitlesFor: String? = null
    private var onlineJob: Job? = null
    private var onlineResults: List<OnlineSubtitles.Result>? = null
    private var onlineError: String? = null
    /** Intro/recap/credits times (anime, from AniSkip) and the next-episode countdown. */
    private var segments: List<SkipTimes.Segment> = emptyList()
    private var segmentsRequested = false
    private val autoSkipped = mutableSetOf<SkipTimes.Segment>()
    private var countdownCancelled = false
    private var countdown: Timeline? = null
    private var countdownLeft = 0

    // ----- controls -----
    private val spinner = ProgressIndicator().apply { setMaxSize(54.0, 54.0); isMouseTransparent = true }
    private val osd = label("", "player-osd").apply { isVisible = false; isMouseTransparent = true }
    private val osdTimer = PauseTransition(Duration.seconds(2.2)).apply { setOnFinished { osd.isVisible = false } }
    private val seek = SeekBar { ms -> seekTo(ms) }
    private val timeLabel = label("0:00", "player-time")
    private val durationLabel = label("0:00", "player-time")
    private val playButton = iconButton(Icons.PLAY, "Play / pause (Space)") { togglePause() }
    private val pipPlayButton = button(null, Icons.PLAY, "player-button") {
        togglePause()
        showPipChrome()
    }.apply { tooltip("Play / pause"); isFocusTraversable = false }
    private val muteButton = iconButton(Icons.VOLUME_UP, "Mute (M)") { toggleMute() }
    private val volume = Slider(0.0, 200.0, Settings.playerVolume.toDouble()).apply {
        styleClass += "player-volume"
        prefWidth = 110.0; maxWidth = 110.0
        valueProperty().addListener { _, _, v -> setVolume(v.toInt(), show = true) }
    }
    private val sourceChip = label("", "player-chip")
    /** Wall clock and when the video will end, e.g. "21:34 · ends 22:51". */
    private val clock = label("", "player-clock")
    private var clockMinute = -1L
    /** Audio language is picked once per opened source. */
    private var audioPicked = false
    private val top: Node
    private val bottom: Node
    private lateinit var chrome: Node
    private val pipResizeGrip = Region()
    private val pipControls = VBox(12.0).apply {
        styleClass += "pip-controls"
        isVisible = false
        maxWidth = Double.MAX_VALUE
    }
    private val pipTopControls = HBox(8.0).apply {
        styleClass += "pip-top-row"
        isVisible = false
        maxWidth = Double.MAX_VALUE
    }
    private val pipHideTimer = PauseTransition(Duration.seconds(2.7)).apply {
        setOnFinished { hidePipChrome() }
    }
    private var pipStage: Stage? = null
    private var pipRestoreFullscreen = false
    private var pipDragStarted = false
    private var pipDragMoved = false
    private var pipPointerX = 0.0
    private var pipPointerY = 0.0
    private var pipWindowX = 0.0
    private var pipWindowY = 0.0
    private var pipResizeX = 0.0
    private var pipResizeY = 0.0
    private var pipResizeWidth = 0.0
    private var pipResizeHeight = 0.0
    private val menu = PlayerMenu()

    // ---------- qualities inside one source (an HLS link with 4K / 1080p / 720p… in it) ----------
    private var master: com.lagradost.cloudstream3.linux.HlsVariants.Master? = null
    private var pinned: com.lagradost.cloudstream3.linux.HlsVariants.Variant? = null
    private val qualityButton: javafx.scene.Node = iconButton(Icons.TUNE, "Quality (Q)") { showQuality() }.apply { isVisible = false; isManaged = false }

    /** Reads the source's master playlist in the background; the Quality button shows when it has 2+ qualities. */
    private fun findQualities(link: ExtractorLink) {
        master = null; pinned = null
        qualityButton.isVisible = false; qualityButton.isManaged = false
        if (!(link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 || link.url.substringBefore('?').endsWith(".m3u8"))) return
        Thread({
            val m = runCatching {
                val req = okhttp3.Request.Builder().url(link.url).apply {
                    link.getAllHeaders().forEach { (k, v) -> header(k, v) }
                    if (link.getAllHeaders().keys.none { it.equals("user-agent", true) }) header("User-Agent", USER_AGENT)
                }.build()
                com.lagradost.cloudstream3.app.baseClient.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) null else com.lagradost.cloudstream3.linux.HlsVariants.parse(r.body.string().take(512 * 1024), r.request.url.toString())
                }
            }.getOrNull()
            javafx.application.Platform.runLater {
                if (current === link && m != null) { master = m; qualityButton.isVisible = true; qualityButton.isManaged = true }
            }
        }, "hls-qualities").apply { isDaemon = true }.start()
    }

    private fun showQuality() {
        val m = master ?: return
        menu.open("quality", "Quality", listOf(PlayerMenu.Item("Auto (adapts to your connection)", active = pinned == null) { setQuality(null); menu.close() }) +
            m.variants.map { v -> PlayerMenu.Item(v.label + (v.bandwidth?.let { " · ${it / 1000} kbps" } ?: ""), active = v == pinned) { setQuality(v); menu.close() } })
    }

    /** Plays the same source at one quality (or back to Auto), from the same moment. */
    private fun setQuality(v: com.lagradost.cloudstream3.linux.HlsVariants.Variant?) {
        val m = master ?: return
        val link = current
        val at = position
        pinned = v
        if (v == null) { val keep = m; open(link, at); master = keep; pinned = null; qualityButton.isVisible = true; qualityButton.isManaged = true; return }
        // A copy of the master with only this quality (and its audio), saved as a file VLC opens; addresses that
        // need headers go through the local proxy.
        val headers = link.getAllHeaders()
        sourceChip.text = "${link.name} · ${v.label}"
        if (engine.kind == EngineKind.MPV) {
            // mpv gets streams from the local proxy: the one-quality playlist is served there.
            val all = headers.toMutableMap().apply { if (keys.none { it.equals("user-agent", true) }) put("User-Agent", USER_AGENT) }
            val text = com.lagradost.cloudstream3.linux.HlsVariants.single(m, v) { u -> u }
            val data = "data:application/vnd.apple.mpegurl;base64," + java.util.Base64.getEncoder().encodeToString(text.toByteArray())
            val url = StreamProxy.wrapData(data, all) ?: return onError()
            if (!engine.open(url, emptyList(), at.takeIf { it > 1000 })) onError()
            return
        }
        val needsProxy = headers.keys.any { !it.equals("referer", true) && !it.equals("user-agent", true) }
        val text = com.lagradost.cloudstream3.linux.HlsVariants.single(m, v) { u -> if (needsProxy) com.lagradost.cloudstream3.linux.StreamProxy.wrap(u, headers) else u }
        val file = java.io.File.createTempFile("quality-", ".m3u8").apply { deleteOnExit(); writeText(text) }
        val opts = mrl(link).second
        if (!engine.open(file.toURI().toString(), opts, at.takeIf { it > 1000 })) onError()
    }
    private val hideTimer = PauseTransition(Duration.seconds(2.8)).apply { setOnFinished { hideControls() } }
    private var controlsVisible = true
    private val skipButton = button("Skip intro", Icons.SKIP_NEXT, "player-skip") { skipSegment() }.apply { isVisible = false }
    private val nextTitle = label("", "player-next-title")
    private val nextCount = label("", "player-next-count")
    private val nextCard = vbox(10.0,
        label("NEXT EPISODE", "player-next-label"), nextTitle, nextCount,
        hbox(8.0,
            button("Play now", Icons.PLAY, "btn-accent", "btn-small") { playNext() },
            button("Cancel", null, "btn-ghost", "btn-small") { cancelCountdown() }),
    ).apply { styleClass += "player-next"; isVisible = false; maxWidth = Region.USE_PREF_SIZE; maxHeight = Region.USE_PREF_SIZE }

    init {
        styleClass += "builtin-player"
        isFocusTraversable = true
        video.zoom = runCatching { Zoom.valueOf(Settings.playerZoom) }.getOrDefault(Zoom.FIT)

        top = hbox(10.0,
            iconButton(Icons.BACK, "Back") { back() }.apply { styleClass += "player-back-button" },
        ).apply { styleClass += "player-top"; maxWidth = Double.MAX_VALUE }

        val leftControls = hbox(5.0, muteButton, volume).apply {
            alignment = Pos.CENTER_LEFT
        }
        // Keep transport controls geometrically centered. A single HBox with spacers
        // shifts the play cluster because the right-hand action group is much wider.
        val centerControls = hbox(5.0,
            iconButton(Icons.REPLAY_10, "Back 10 s (←)") { skip(-10_000) },
            playButton,
            iconButton(Icons.FORWARD_10, "Forward 10 s (→)") { skip(10_000) },
        ).apply { alignment = Pos.CENTER }
        val rightControls = hbox(3.0,
            *listOfNotNull(next?.let { iconButton(Icons.SKIP_NEXT, "Next episode (N)") { playNext() } }).toTypedArray(),
            iconButton(Icons.SPEED, "Playback speed") { showSpeed() },
            iconButton(Icons.SOURCES, "Sources (S)") { showSources() },
            iconButton(Icons.SUBTITLES, "Subtitles (C)") { showSubtitles() },
            iconButton(Icons.LANGUAGE, "Audio language (A)") { showAudio() },
            qualityButton,
            iconButton(Icons.ASPECT, "Picture: zoom, anime enhance, HDR (Z)") { showZoom() },
            iconButton(Icons.DOWNLOAD, "Download this media") { DownloadsUi.start(api, response, playable) },
            iconButton(Icons.PICTURE_IN_PICTURE, "Picture in picture") { enterPip() },
            iconButton(Icons.FULLSCREEN, "Full screen (F)") { toggleFullscreen() },
        ).apply { alignment = Pos.CENTER_RIGHT }
        val transport = StackPane(leftControls, centerControls, rightControls).apply {
            styleClass += "player-control-row"
            alignment = Pos.CENTER
            StackPane.setAlignment(leftControls, Pos.CENTER_LEFT)
            StackPane.setAlignment(centerControls, Pos.CENTER)
            StackPane.setAlignment(rightControls, Pos.CENTER_RIGHT)
            prefWidth = 900.0
            maxWidth = Double.MAX_VALUE
            minHeight = 42.0
        }
        val timeline = hbox(8.0, timeLabel, seek, durationLabel).apply {
            styleClass += "player-timeline"
            alignment = Pos.CENTER
            HBox.setHgrow(seek, Priority.ALWAYS)
            seek.maxWidth = Double.MAX_VALUE
        }
        bottom = VBox(7.0, transport, timeline).apply {
            styleClass += "player-bottom"
            prefWidth = 900.0
            maxWidth = 900.0
        }

        chrome = VBox(top, spacer(), bottom).apply {
            isPickOnBounds = false
            alignment = Pos.TOP_CENTER
        }
        buildPipControls()
        children.addAll(video, spinner, osd, chrome, pipTopControls, pipControls, skipButton, nextCard, menu)
        children += pipResizeGrip
        StackPane.setAlignment(osd, Pos.TOP_CENTER)
        StackPane.setAlignment(skipButton, Pos.BOTTOM_RIGHT)
        StackPane.setMargin(skipButton, javafx.geometry.Insets(0.0, 36.0, 120.0, 0.0))
        StackPane.setAlignment(nextCard, Pos.BOTTOM_RIGHT)
        StackPane.setMargin(nextCard, javafx.geometry.Insets(0.0, 36.0, 120.0, 0.0))
        StackPane.setAlignment(menu, Pos.BOTTOM_RIGHT)
        menu.isVisible = false

        // Mouse: move shows controls; click pauses; double-click toggles full screen; wheel = volume.
        addEventFilter(MouseEvent.MOUSE_MOVED) { if (pipStage != null) showPipChrome() else showControls() }
        addEventFilter(MouseEvent.MOUSE_DRAGGED) { if (pipStage != null) showPipChrome() else showControls() }
        addEventFilter(MouseEvent.MOUSE_PRESSED) { e ->
            val stage = pipStage ?: return@addEventFilter
            if (e.button != MouseButton.PRIMARY || generateSequence(e.target as? Node) { it.parent }.any {
                    it is javafx.scene.control.Button || it === pipResizeGrip
                }) return@addEventFilter
            pipDragStarted = true
            pipDragMoved = false
            pipPointerX = e.screenX
            pipPointerY = e.screenY
            pipWindowX = stage.x
            pipWindowY = stage.y
        }
        addEventFilter(MouseEvent.MOUSE_DRAGGED) { e ->
            val stage = pipStage ?: return@addEventFilter
            if (!pipDragStarted) return@addEventFilter
            val dx = e.screenX - pipPointerX
            val dy = e.screenY - pipPointerY
            if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 3.0) pipDragMoved = true
            if (pipDragMoved) {
                stage.x = pipWindowX + dx
                stage.y = pipWindowY + dy
                e.consume()
            }
        }
        addEventFilter(MouseEvent.MOUSE_RELEASED) { pipDragStarted = false }
        video.setOnMouseClicked { e ->
            if (e.button != MouseButton.PRIMARY) return@setOnMouseClicked
            if (pipDragMoved) { pipDragMoved = false; e.consume(); return@setOnMouseClicked }
            if (menu.isVisible) { menu.close(); return@setOnMouseClicked }
            if (e.clickCount == 2) toggleFullscreen() else togglePause()
        }
        video.setOnScroll { e: ScrollEvent -> setVolume(volume.value.toInt() + if (e.deltaY > 0) 5 else -5) }
        menu.onClosed = { if (pipStage != null) showPipChrome() else scheduleHide() }

        sources.onUpdate { Platform.runLater { onSourcesChanged() } }
    }

    // ---------- lifecycle ----------

    fun start() {
        Nav.window.enterPlayer(this)
        requestFocus()
        val resume = Library.progress(api.name, playable.data)
            ?.takeIf { it.duration > 0 && it.position / it.duration < 0.92 && it.position > 5 }?.position
        open(current, startAt = resume?.times(1000)?.toLong())
        showControls()
    }

    private var openedAt = 0L
    /** Picture menu choices for this playback (null: follow Settings). */
    private var enhanceOverride: Boolean? = null
    private var hdrOverride: Boolean? = null
    private var enhancing = false

    /** A TV channel that hasn't started after 12 s counts as failed (it has nothing else to wait for). */
    private var liveWatch: javafx.animation.PauseTransition? = null

    private fun open(link: ExtractorLink, startAt: Long?) {
        openedAt = System.currentTimeMillis()
        liveWatch?.stop()
        if (api is com.lagradost.cloudstream3.linux.LiveApi) liveWatch = javafx.animation.PauseTransition(javafx.util.Duration.seconds(12.0)).apply {
            setOnFinished { if (!finished && current === link && position == 0L) onError() }
            play()
        }
        current = link
        sources.markAttempt(link)
        findQualities(link)
        com.lagradost.cloudstream3.linux.Glitch.screen = "Player: $title (${api.name})"
        com.lagradost.cloudstream3.linux.Glitch.playing = "$title (${api.name}), source ${link.name} [${link.type}] from " +
            (runCatching { java.net.URI(link.url).host }.getOrNull() ?: "?")
        spinner.isVisible = true
        val quality = Qualities.getStringByInt(link.quality)
        sourceChip.text = if (quality.isBlank() || link.name.contains(quality, true)) link.name else "${link.name} · $quality"
        val (url, options) = mrl(link)
        val opts = options.toMutableList()
        // macOS: VLC's Mac build doesn't sharpen when it upscales (measured: slightly softer), so it's left off there.
        enhancing = !com.lagradost.cloudstream3.linux.Os.isMac && (enhanceOverride ?: Picture.enhance(response, link))
        video.upscale = enhancing
        video.hdrFix = hdrOverride ?: Picture.hdrFix(link)
        addedSubtitles.clear()
        slaveNames.clear()
        slaveFiles.clear()
        audioPicked = false
        subtitlesFor = null
        // The player for this source (Settings, the player menu, or the other one after a failure).
        val kind = kindFor(link)
        if (engine.kind != kind) {
            // A selected engine may fail to initialise (for example, missing mpv libraries).
            // Keep the current working engine instead of breaking playback during a switch.
            runCatching { makeEngine(kind) }.onSuccess { made ->
                val old = engine
                engine = made
                releaseEngine(old)
            }.onFailure { android.util.Log.w("player", "Couldn't switch player to $kind: ${it.message}") }
        }
        enginesTried.getOrPut(link.url) { mutableSetOf() } += engine.kind
        val target = if (engine.kind == EngineKind.MPV) streamUrl(link) else url
        val customHeaders = link.getAllHeaders()
        val customSite = com.lagradost.cloudstream3.linux.WebExtensions.isCustomStream(api.name, link.url, customHeaders)
        if (customSite) {
            val headers = customHeaders
            com.lagradost.cloudstream3.linux.Glitch.step("Custom webpage source opened: ${com.lagradost.cloudstream3.linux.WebExtensions.diagnosticEndpoint(link.url)} via ${engine.kind.label}")
            val refererHost = headers.entries.firstOrNull { it.key.equals("Referer", true) }
                ?.value?.let { runCatching { URI(it).host }.getOrNull() } ?: "none"
            android.util.Log.w("custom-playback", "OPEN provider=${api.name} source=${com.lagradost.cloudstream3.linux.WebExtensions.diagnosticEndpoint(link.url)} " +
                "type=${link.type} engine=${engine.kind} route=${if (target.startsWith("http://127.0.0.1")) "proxy" else "direct"} " +
                "headers=${headers.keys.joinToString()} refererHost=$refererHost")
        }
        com.lagradost.cloudstream3.linux.Glitch.step("Playing ${link.name} with ${engine.kind.label}")
        val opened = runCatching { engine.open(target, opts, startAt, link.getAllHeaders()) }
            .onFailure { android.util.Log.w("player", "${engine.kind.label} failed to open ${link.name}: ${it.message}") }
            .getOrDefault(false)
        if (!opened) onError()
    }

    /** libVLC sends only User-Agent and Referer; anything else goes through the local proxy. */
    private fun mrl(link: ExtractorLink): Pair<String, List<String>> {
        val url = ((link as? ExtractorLinkPlayList)?.playlist?.firstOrNull()?.url ?: link.url).removeSuffix(com.lagradost.cloudstream3.linux.LiveApi.EXPIRED_MARK)
        val headers = link.getAllHeaders()
        val referer = headers.entries.firstOrNull { it.key.equals("referer", true) }?.value
        val ua = headers.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: USER_AGENT
        val other = headers.filterKeys { !it.equals("referer", true) && !it.equals("user-agent", true) }
        val options = buildList {
            add(":http-user-agent=$ua")
            referer?.let { add(":http-referrer=$it") }
            add(":network-caching=${if (Settings.batterySaver) 3000 else 1500}")
            link.audioTracks.forEach { add(":input-slave=${it.url}") }
        }
        // A playlist given inline (data: address, NetMirror): VLC can't open those; the proxy serves it.
        if (url.startsWith("data:", true)) {
            val all = buildMap { putAll(other); put("User-Agent", ua); referer?.let { put("Referer", it) } }
            StreamProxy.wrapData(url, all)?.let { return it to options }
        }
        val isHttp = url.startsWith("http://") || url.startsWith("https://")
        // A Live TV server with an expired (but genuine) certificate: through the local proxy, which accepts it.
        val expiredOk = link.name == com.lagradost.cloudstream3.linux.LiveApi.EXPIRED
        if (isHttp && (other.isNotEmpty() || expiredOk)) {
            val all = buildMap { putAll(other); put("User-Agent", ua); referer?.let { put("Referer", it) } }
            return StreamProxy.wrap(url, all, expiredOk) to options
        }
        return url to options
    }

    override fun quitForExit() {
        exiting = true
        quit()
    }

    override fun quit(then: (() -> Unit)?) {
        if (finished) return
        com.lagradost.cloudstream3.linux.Glitch.playing = null
        com.lagradost.cloudstream3.linux.Glitch.step("Closed the player")
        leaving = then
        finish()
    }

    private fun finish() {
        if (finished) return
        finished = true
        val restoreFullscreen = pipRestoreFullscreen
        com.lagradost.cloudstream3.linux.KeepAwake.off()
        record()
        hideTimer.stop()
        pipHideTimer.stop()
        pipStage?.let { stage ->
            stage.scene?.root = StackPane()
            stage.close()
            pipStage = null
        }
        pipControls.isVisible = false
        onlineJob?.cancel()
        sources.cancel()
        video.close()
        scene?.cursor = Cursor.DEFAULT
        if (Nav.window.stage.isFullScreen) Nav.window.stage.isFullScreen = false
        Nav.window.exitPlayer(this)
        if (restoreFullscreen) Nav.window.stage.isFullScreen = true
        pipRestoreFullscreen = false
        Playback.active = null
        // stop() waits for VLC's threads; never block the UI on it.
        releaseEngine(engine)
        val then = leaving
        when {
            then != null -> then()
            !exiting && duration >= 180_000 && position.toDouble() / duration > 0.92 && next != null ->
                if (Settings.autoPlayNext) Playback.open(api, response, next)
                else Toasts.show("Up next: ${next.label}", "Play" to { Playback.open(api, response, next) }, 12.0)
        }
    }

    private fun record() {
        // Live channels have no resume point and don't belong in Continue Watching.
        if (duration <= 0 || position < 5_000 || response.type == com.lagradost.cloudstream3.TvType.Live) return
        val entry = WatchEntry(api.name, response.url, response.name, response.posterUrl, playable.data,
            if (all.size > 1) playable.label else null, position / 1000.0, duration / 1000.0, System.currentTimeMillis())
        if (exiting) runCatching { Library.record(entry) }
        else ui.launch(Dispatchers.IO) { Library.record(entry) }
    }

    // ---------- VLC events (arrive on VLC's threads) ----------

    private inner class Events : EngineEvents {
        override fun playing() = fx {
            com.lagradost.cloudstream3.linux.KeepAwake.on()
            sources.markWorking(current.url)
            // Next time (Continue Watching, Resume) this title starts with the same source.
            if (api !is com.lagradost.cloudstream3.linux.LiveApi) com.lagradost.cloudstream3.linux.LastSource.remember(api.name, response.url, current)
            channelKey?.let { com.lagradost.cloudstream3.linux.LiveTv.markWorking(it) }
            playing = true
            if (!resumeRateApplied) {
                resumeRateApplied = true
                val savedRate = com.lagradost.cloudstream3.linux.Settings.profilePrefs
                    .getString(playbackMemoryKey, null)?.toFloatOrNull()?.takeIf { it in 0.25f..2.0f }
                if (savedRate != null && abs(savedRate - engine.rate()) >= 0.01f) {
                    engine.setRate(savedRate)
                }
            }
            spinner.isVisible = false
            playButton.graphic = icon(Icons.PAUSE, 22.0)
            pipPlayButton.graphic = icon(Icons.PAUSE, 22.0)
            setVolume(volume.value.toInt(), show = false)
            applyEqualizer(Settings.playerEqualizer)
            pickAudioLanguage()
            if (pipStage != null) showPipChrome() else scheduleHide()
        }

        override fun paused() = fx {
            // Releasing the previous engine during a source/player switch can emit a late
            // pause callback. Ignore it if the replacement engine is already playing.
            if (engine.isPlaying) return@fx
            com.lagradost.cloudstream3.linux.KeepAwake.off()
            playing = false
            playButton.graphic = icon(Icons.PLAY, 22.0)
            pipPlayButton.graphic = icon(Icons.PLAY, 22.0)
            if (pipStage != null) showPipChrome() else showControls()
        }

        override fun buffering(cache: Float) = fx {
            val newCache = cache
            spinner.isVisible = newCache < 100f && (playing || position == 0L)
        }

        override fun timeChanged(ms: Long) = fx {
            val newTime = ms
            position = newTime
            if (!seek.dragging) seek.set(newTime, duration)
            timeLabel.text = format(newTime)
            updateClock()
            if (duration > 0 && abs(newTime - saved) >= 10_000) { saved = newTime; record() }
            if (newTime > 0) spinner.isVisible = false
            updateSkip(newTime)
            updateCountdown(newTime)
        }

        override fun lengthChanged(ms: Long) = fx {
            val newLength = ms
            duration = newLength
            durationLabel.text = format(newLength)
            loadSegments()
        }

        override fun seekableChanged(seekable: Boolean) = fx {
            if (seekable) pendingSeek?.let { pendingSeek = null; engine.setTime(it) }
        }

        override fun streamAdded(audio: Boolean) = fx {
            if (subtitlesFor != current.url) { subtitlesFor = current.url; addExtensionSubtitles() }
            if (audio) pickAudioLanguage()
        }

        override fun finished() = fx {
            // A late finish event from the previous source must not release the wake lock
            // while the replacement source is opening. finish() releases it on a real end.
            // VLC also says "finished" when a source fails to open or drops mid-way: only a real end
            // (close to the length) ends the episode; anything else is a failed source.
            // Ignore callbacks emitted by a previous engine after a replacement has started.
            if (engine.isPlaying) return@fx
            if (!engine.ended() && System.currentTimeMillis() - openedAt < 5000) return@fx
            val t = engine.time().takeIf { it > 0 } ?: position
            // Some hosts send a short "error" clip instead of failing; a real episode is longer than 3 minutes.
            if (duration >= 180_000 && t >= duration - maxOf(20_000L, duration / 20)) {
                position = duration
                finish()
            } else onError()
        }

        override fun error() = fx { onError() }
    }

    private fun fx(block: () -> Unit) = Platform.runLater { if (!finished) block() }

    // ---------- players ----------

    private fun makeEngine(kind: EngineKind): PlayerEngine {
        if (kind == EngineKind.MPV || Vlc.factory == null) {
            runCatching { MpvEngine(video, events) }.onSuccess { return it }
                .onFailure { android.util.Log.w("player", "mpv: ${it.message}") }
        }
        return VlcEngine(video, events)
    }

    /** Both players' stop() waits for their threads: never on the UI thread. */
    private fun releaseEngine(old: PlayerEngine) {
        Thread({
            runCatching { old.stop() }
            runCatching { old.release() }
            if (old.kind == EngineKind.VLC) Vlc.playbackEnded()
        }, "player-release").start()
    }

    /** HLS: an .m3u8 address, an HLS link, or a playlist given inline. */
    private fun isHls(link: ExtractorLink): Boolean {
        val url = link.url.lowercase()
        return link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 || ".m3u8" in url ||
            (url.startsWith("data:") && "mpegurl" in url.substringBefore(','))
    }

    /** Which player plays [link]: the menu's choice, else Settings; Auto = mpv (VLC when mpv isn't there). */
    private fun kindFor(link: ExtractorLink): EngineKind {
        forcedEngine?.let { return it }
        pinnedEngine?.let { return it }
        // Prefer the embedded VLC engine for downloaded local files: it has mature local-file
        // demuxing and codec support. MPV is the in-app fallback if VLC cannot open the file.
        // Keep explicit player-menu choices (pinnedEngine/forcedEngine above) respected.
        val preferred = if (link.source == com.lagradost.cloudstream3.linux.OfflineApi.SOURCE && Vlc.factory != null) {
            EngineKind.VLC
        } else when (com.lagradost.cloudstream3.linux.Settings.playerEngine) {
            "VLC" -> EngineKind.VLC
            else -> EngineKind.MPV
        }
        return when {
            preferred == EngineKind.MPV && !Mpv.available && Vlc.factory != null -> EngineKind.VLC
            preferred == EngineKind.VLC && Vlc.factory == null && Mpv.available -> EngineKind.MPV
            else -> preferred
        }
    }

    /** mpv gets every stream from the local proxy (headers, disguised segments, inline playlists), HLS as an .m3u8 address. */
    private fun streamUrl(link: ExtractorLink): String {
        val url = ((link as? ExtractorLinkPlayList)?.playlist?.firstOrNull()?.url ?: link.url).removeSuffix(com.lagradost.cloudstream3.linux.LiveApi.EXPIRED_MARK)
        if (url.startsWith("file:")) return url
        // DASH is an XML manifest with segment templates. The proxy rewrites HLS playlists, not MPD templates;
        // let mpv fetch the MPD and all its segments directly with the extractor headers applied by MpvEngine.
        if (link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH ||
            url.substringBefore('?').endsWith(".mpd", ignoreCase = true)) return url
        val headers = link.getAllHeaders().toMutableMap()
        if (headers.keys.none { it.equals("user-agent", true) }) headers["User-Agent"] = USER_AGENT
        val wrapped = StreamProxy.wrap(url, headers, link.name == com.lagradost.cloudstream3.linux.LiveApi.EXPIRED)
        return if (isHls(link)) wrapped.substringBeforeLast('/') + "/playlist.m3u8" else wrapped
    }

    /** The player menu's choice: plays the current source again on [kind], where it was. */
    private fun useEngine(kind: EngineKind?) {
        pinnedEngine = kind
        forcedEngine = null
        enginesTried.remove(current.url)
        menu.close()
        flash("Playing with ${kindFor(current).label}")
        open(current, startAt = position.takeIf { it > 1000 })
    }

    /** A source that fails is skipped automatically, keeping the position. */
    private fun onError() {
        val failureHeaders = current.getAllHeaders()
        if (com.lagradost.cloudstream3.linux.WebExtensions.isCustomStream(api.name, current.url, failureHeaders)) {
            val headers = failureHeaders
            val triedNow = enginesTried[current.url].orEmpty().joinToString()
            android.util.Log.w("custom-playback", "FAIL provider=${api.name} source=${com.lagradost.cloudstream3.linux.WebExtensions.diagnosticEndpoint(current.url)} " +
                "type=${current.type} engine=${engine.kind} enginesTried=$triedNow headers=${headers.keys.joinToString()}")
            com.lagradost.cloudstream3.linux.Glitch.step("Custom webpage playback failed: ${engine.kind} / ${com.lagradost.cloudstream3.linux.WebExtensions.diagnosticEndpoint(current.url)}")
            StreamProxy.diagnose(current.url, headers)
        }
        // First the same source on the other player, then the next source.
        val other = if (engine.kind == EngineKind.MPV) EngineKind.VLC else EngineKind.MPV
        val tried = enginesTried[current.url].orEmpty()
        if (other !in tried && (other == EngineKind.MPV && Mpv.available || other == EngineKind.VLC && Vlc.factory != null)) {
            flash("${engine.kind.label} couldn't play it — trying ${other.label}")
            forcedEngine = other
            open(current, startAt = position.takeIf { it > 1000 })
            return
        }
        forcedEngine = null
        sources.markFailed(current.url)
        // Keep downloaded playback inside RoarStream. IINA remains available as an explicit
        // user action in the player menu, but must never replace the embedded-player fallback.
        failed += current.url
        val alternative = sources.ranked().firstOrNull { it.url !in failed }
        when {
            alternative != null -> {
                flash("Source failed — trying ${alternative.name}")
                switchTo(alternative)
            }
            !sources.finished -> {
                // No stream is active while the extractor finishes searching. Release the
                // wake lock here; the next successful playing event will reacquire it.
                com.lagradost.cloudstream3.linux.KeepAwake.off()
                flash("Source failed — waiting for another source…")
                retryWhenAvailable = true
            }
            // A TV channel has one stream: find out what stops it (an expired certificate, no answer…) and say so.
            api is com.lagradost.cloudstream3.linux.LiveApi -> {
                val first = sources.ranked().firstOrNull { it.name != com.lagradost.cloudstream3.linux.LiveApi.PLAIN } ?: current
                val plainTried = failed.any { it.startsWith("http://") } && first.url.startsWith("https://")
                finish()
                ui.launch {
                    val why = com.lagradost.cloudstream3.linux.LiveTv.diagnose(first.url, first.getAllHeaders())
                    if (why == null) {
                        // The stream answers like a stream, yet the player couldn't play it: likely the app's fault, not the link's.
                        val details = "Live TV channel that answers but doesn't play\nChannel: ${response.name}\nAddress: ${first.url.take(300)}\n" +
                            (if (first.getAllHeaders().isNotEmpty()) "Headers sent: ${first.getAllHeaders().keys.joinToString()}\n" else "") +
                            "Addresses tried: ${failed.size}"
                        Toasts.show("${response.name}'s stream is online, but the player couldn't play it. This looks like a problem in RoarStream, not the channel.",
                            "Report to the developer" to { GlitchWindow.reportProblem(Nav.window.stage, details) }, 15.0)
                    } else {
                        Toasts.show(com.lagradost.cloudstream3.linux.LiveTv.failureMessage(response.name, first.url, first.getAllHeaders(), plainTried), null, 12.0)
                        // A broken link: "Hide not working" then leaves it out of the list too.
                        channelKey?.let { com.lagradost.cloudstream3.linux.LiveTv.markNotWorking(it, why) }
                    }
                }
            }
            // Every remembered source failed (the 20-minute cache): they've probably expired, so look again, once.
            sources.fromCache && !sources.refreshed -> {
                com.lagradost.cloudstream3.linux.Engine.forget(api, playable.data)
                Toasts.show("Those sources expired; looking again…")
                finish()
                Playback.open(api, response, playable, refreshed = true)
            }
            else -> {
                Toasts.show("This stream couldn't be played", "Try another source" to { Playback.open(api, response, playable, chooseManually = true) }, 10.0)
                finish()
            }
        }
    }

    private fun onSourcesChanged() {
        if (finished) return
        if (menu.isVisible && menu.kind == "sources") showSources()
        if (retryWhenAvailable) sources.ranked().firstOrNull { it.url !in failed }?.let {
            retryWhenAvailable = false
            switchTo(it)
        }
        if (subtitlesFor == current.url) addExtensionSubtitles()
    }

    private fun switchTo(link: ExtractorLink) {
        forcedEngine = null
        val at = position.takeIf { it > 1000 }
        flash("Source: ${link.name}")
        open(link, startAt = at)
    }

    // ---------- playback controls ----------


    private fun togglePause() {
        if (engine.isPlaying) engine.pause() else engine.play()
    }

    private fun skip(ms: Long) {
        seekTo((position + ms).coerceIn(0, if (duration > 0) duration - 1000 else Long.MAX_VALUE))
        flash(if (ms > 0) "+${ms / 1000} s" else "−${-ms / 1000} s")
    }

    internal fun seekTo(ms: Long) {
        if (!engine.isSeekable) { pendingSeek = ms; return }
        engine.setTime(ms)
        position = ms
        seek.set(ms, duration)
        timeLabel.text = format(ms)
        showControls()
    }

    private fun setVolume(v: Int, show: Boolean = true) {
        val clamped = v.coerceIn(0, 200)
        if (volume.value.toInt() != clamped) volume.value = clamped.toDouble()
        engine.setVolume(clamped)
        Settings.playerVolume = clamped
        muteButton.graphic = icon(if (clamped == 0 || muted) Icons.VOLUME_OFF else Icons.VOLUME_UP, 22.0)
        if (show) flash("Volume $clamped%")
    }

    private fun toggleMute() {
        muted = !muted
        engine.setMute(muted)
        muteButton.graphic = icon(if (muted) Icons.VOLUME_OFF else Icons.VOLUME_UP, 22.0)
        flash(if (muted) "Muted" else "Sound on")
    }

    private fun setRate(rate: Float) {
        engine.setRate(rate)
        com.lagradost.cloudstream3.linux.Settings.profilePrefs.edit()
            .putString(playbackMemoryKey, rate.coerceIn(0.25f, 2.0f).toString()).apply()
        flash("Speed ${rate}×")
    }

    private fun toggleFullscreen() {
        Nav.window.stage.fullScreenExitHint = ""
        Nav.window.stage.isFullScreen = !Nav.window.stage.isFullScreen
    }

    private fun buildPipControls() {
        val titleLabel = label(title, "player-title").apply {
            styleClass += "pip-title"
            maxWidth = Double.MAX_VALUE
        }
        val close = pipButton(Icons.CLOSE, "Close picture in picture") { returnFromPip(pause = true) }
        val expand = pipButton(Icons.FULLSCREEN, "Open in player") { returnFromPip(pause = false) }
        val controls = hbox(14.0,
            pipButton(Icons.REPLAY_10, "Back 10 seconds") { skip(-10_000) },
            pipPlayButton,
            pipButton(Icons.FORWARD_10, "Forward 10 seconds") { skip(10_000) },
        ).apply { alignment = Pos.CENTER }
        pipTopControls.children.setAll(titleLabel, spacer(), expand, close)
        pipTopControls.alignment = Pos.CENTER_LEFT
        pipControls.children.setAll(controls)
        StackPane.setAlignment(pipTopControls, Pos.TOP_CENTER)
        StackPane.setMargin(pipTopControls, javafx.geometry.Insets(8.0))
        StackPane.setAlignment(pipControls, Pos.BOTTOM_CENTER)
        StackPane.setMargin(pipControls, javafx.geometry.Insets(8.0))

        pipResizeGrip.apply {
            styleClass += "pip-resize-grip"
            isVisible = false
            setMinSize(20.0, 20.0)
            setMaxSize(20.0, 20.0)
            cursor = Cursor.SE_RESIZE
            setOnMousePressed { e ->
                val stage = pipStage ?: return@setOnMousePressed
                pipResizeX = e.screenX
                pipResizeY = e.screenY
                pipResizeWidth = stage.width
                pipResizeHeight = stage.height
                e.consume()
            }
            setOnMouseDragged { e ->
                val stage = pipStage ?: return@setOnMouseDragged
                stage.width = (pipResizeWidth + e.screenX - pipResizeX).coerceAtLeast(stage.minWidth)
                stage.height = (pipResizeHeight + e.screenY - pipResizeY).coerceAtLeast(stage.minHeight)
                e.consume()
            }
        }
        pipControls.maxHeight = Region.USE_PREF_SIZE
        StackPane.setAlignment(pipResizeGrip, Pos.BOTTOM_RIGHT)
        StackPane.setMargin(pipResizeGrip, javafx.geometry.Insets(2.0))
    }

    private fun pipButton(path: String, tip: String, action: () -> Unit) =
        button(null, path, "player-button") { action(); showPipChrome() }.apply {
            tooltip(tip)
            isFocusTraversable = false
        }

    private fun showPipChrome() {
        val stage = pipStage ?: return
        stage.scene?.cursor = Cursor.DEFAULT
        pipTopControls.isVisible = true
        pipControls.isVisible = true
        pipResizeGrip.isVisible = true
        pipHideTimer.playFromStart()
    }

    private fun hidePipChrome() {
        val stage = pipStage ?: return
        if (pipTopControls.isHover || pipControls.isHover) {
            pipHideTimer.playFromStart()
            return
        }
        stage.scene?.cursor = Cursor.DEFAULT
        pipTopControls.isVisible = false
        pipControls.isVisible = false
        pipResizeGrip.isVisible = false
    }

    private fun enterPip() {
        if (finished || pipStage != null) return
        pipRestoreFullscreen = Nav.window.stage.isFullScreen
        val stage = Stage(StageStyle.UNDECORATED)
        stage.title = title
        stage.isAlwaysOnTop = true
        stage.isResizable = true
        stage.minWidth = 360.0
        stage.minHeight = 216.0
        stage.width = 480.0
        stage.height = 270.0
        stage.initOwner(Nav.window.stage)
        stage.setOnCloseRequest { e ->
            e.consume()
            returnFromPip(pause = true)
        }

        Nav.window.exitPlayer(this)
        if (pipRestoreFullscreen) Nav.window.stage.isFullScreen = false
        hideTimer.stop()
        pipStage = stage
        chrome.isVisible = false
        menu.close()
        skipButton.isVisible = false
        nextCard.isVisible = false
        pipTopControls.isVisible = false
        pipControls.isVisible = false
        pipResizeGrip.isVisible = false
        video.cursor = Cursor.MOVE
        val pipScene = Scene(this, 480.0, 270.0, Color.BLACK)
        pipScene.stylesheets.setAll(Nav.window.stage.scene.stylesheets)
        pipScene.addEventFilter(KeyEvent.KEY_PRESSED) { handle(it) }
        stage.scene = pipScene
        val bounds = Screen.getPrimary().visualBounds
        stage.x = bounds.maxX - stage.width - 28.0
        stage.y = bounds.maxY - stage.height - 28.0
        stage.show()
        showPipChrome()
        requestFocus()
    }

    private fun returnFromPip(pause: Boolean) {
        val stage = pipStage ?: return
        pipHideTimer.stop()
        hideTimer.stop()
        if (pause) engine.pause()
        stage.hide()
        stage.scene?.root = StackPane()
        pipStage = null
        pipControls.isVisible = false
        pipTopControls.isVisible = false
        pipResizeGrip.isVisible = false
        video.cursor = Cursor.DEFAULT
        chrome.isVisible = true
        top.isVisible = false
        bottom.isVisible = false
        controlsVisible = false
        stage.close()
        Nav.window.enterPlayer(this)
        if (Nav.window.stage.isIconified) Nav.window.stage.isIconified = false
        Nav.window.stage.isFullScreen = pipRestoreFullscreen
        pipRestoreFullscreen = false
        scene?.cursor = Cursor.DEFAULT
        requestFocus()
        showControls()
        updateSkip(position)
        updateCountdown(position)
    }

    private fun back() {
        when {
            menu.isVisible -> menu.close()
            Nav.window.stage.isFullScreen -> Nav.window.stage.isFullScreen = false
            else -> quit()
        }
    }

    // ---------- skip intro and the next-episode countdown ----------

    private fun loadSegments() {
        if (segmentsRequested || duration <= 0 || !(Settings.skipButtons || Settings.autoSkip) || !SkipTimes.applies(response)) return
        segmentsRequested = true
        ui.launch { segments = SkipTimes.forEpisode(response, playable.episode, duration) }
    }

    /** The intro/recap (or credits, when no countdown will follow) being played now. */
    private fun segmentAt(t: Long): SkipTimes.Segment? = segments.firstOrNull { s ->
        t >= s.start && t < s.end - 1500 && (s.kind != SkipTimes.Kind.CREDITS || next == null || !Settings.autoPlayNext)
    }

    private fun updateSkip(t: Long) {
        val s = segmentAt(t)
        // With Auto-skip enabled, skip every detected segment. Credits are left
        // for the next-episode countdown when autoplay is enabled and a next episode exists.
        if (s != null && Settings.autoSkip && autoSkipped.add(s)) {
            seekTo(s.end)
            flash("Skipped ${if (s.kind == SkipTimes.Kind.RECAP) "recap" else "intro"}")
            return
        }
        skipButton.isVisible = s != null && Settings.skipButtons && !nextCard.isVisible
        s?.let { skipButton.text = it.kind.label }
    }

    private fun skipSegment() {
        val s = segmentAt(position) ?: return
        skipButton.isVisible = false
        if (s.end >= duration - 2000 && next != null) playNext() else seekTo(s.end)
    }

    /** At the credits (from AniSkip), or 20 s before the end: "Next episode in 10…", then plays it. */
    private fun updateCountdown(t: Long) {
        val n = next ?: return
        if (!Settings.autoPlayNext || duration < (System.getProperty("cs.countdown.min")?.toLongOrNull() ?: (5 * 60_000L))) return
        val credits = segments.firstOrNull { it.kind == SkipTimes.Kind.CREDITS && it.start > duration / 2 && it.start < duration - 5000 }?.start
        val startAt = credits ?: (duration - 20_000)
        if (t < startAt - 1000) {
            // Seeking back before the credits resets it.
            if (countdown != null || nextCard.isVisible) stopCountdown()
            countdownCancelled = false
            return
        }
        if (countdownCancelled || countdown != null) return
        nextTitle.text = n.label
        countdownLeft = 10
        nextCount.text = "Starts in $countdownLeft s"
        nextCard.isVisible = true
        skipButton.isVisible = false
        countdown = Timeline(KeyFrame(Duration.seconds(1.0), {
            countdownLeft--
            nextCount.text = "Starts in $countdownLeft s"
            if (countdownLeft <= 0) { stopCountdown(); playNext() }
        })).apply { cycleCount = 10; play() }
    }

    private fun stopCountdown() {
        countdown?.stop()
        countdown = null
        nextCard.isVisible = false
    }

    private fun cancelCountdown() {
        countdownCancelled = true
        stopCountdown()
    }

    private fun playNext() {
        stopCountdown()
        val n = next ?: return
        quit { Playback.open(api, response, n) }
    }

    // ---------- menus ----------

    private fun showSpeed() {
        val rate = engine.rate()
        menu.open("speed", "Speed", listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).map { r ->
            PlayerMenu.Item(if (r == 1.0f) "Normal" else "$r×", active = abs(rate - r) < 0.01f) { setRate(r); menu.close() }
        })
    }

    internal fun showZoom() {
        val items = Zoom.entries.map { z ->
            PlayerMenu.Item(z.label, active = video.zoom == z) { setZoom(z); menu.close() }
        } + listOfNotNull(
            PlayerMenu.Item("Anime enhance (E)", hint = enhanceStatus(), active = enhancing, keepOpen = true) {
                toggleEnhance()
                showZoom()
            }.takeIf { !com.lagradost.cloudstream3.linux.Os.isMac },
            PlayerMenu.Item("HDR colour fix", hint = if (video.hdrFix) "on" else if (Picture.looksHdr(current)) "off (source is HDR)" else "off", active = video.hdrFix, keepOpen = true) {
                hdrOverride = !video.hdrFix
                video.hdrFix = !video.hdrFix
                flash(if (video.hdrFix) "HDR colour fix on" else "HDR colour fix off")
                showZoom()
            },
        )
        menu.open("zoom", "Picture", items)
    }

    /** Whether anime enhance is on, and whether it's sharpening this video (only video smaller than the screen gains). */
    private fun enhanceStatus(): String = when {
        !enhancing -> "off"
        video.sourceH <= 0 -> "on"
        else -> video.enhanceTarget()?.let { "on: ${video.sourceH}p sharpened to ${it}p for your screen" }
            ?: "on, but this ${video.sourceH}p video already fills your screen (nothing to sharpen)"
    }

    /** Anime enhance on/off for this playback (E, or the Picture menu); the video reopens where it was. */
    private fun toggleEnhance() {
        enhanceOverride = !enhancing
        open(current, startAt = position.takeIf { it > 1000 })
        flash("Anime enhance " + enhanceStatus())
    }

    private fun setZoom(z: Zoom) {
        video.zoom = z
        Settings.playerZoom = z.name
        flash("Zoom: ${z.label}")
    }

    private fun showEqualizer() {
        val presets = Vlc.factory?.equalizer()?.presets().orEmpty()
        val now = Settings.playerEqualizer
        val items = listOf(PlayerMenu.Item("Back", icon = Icons.BACK, keepOpen = true) { showAudio() },
            PlayerMenu.Item("Off", active = now.isBlank()) { setEqualizer("") }) +
            presets.filter { it != "Flat" }.map { name -> PlayerMenu.Item(name, active = name == now) { setEqualizer(name) } }
        menu.open("equalizer", "Equalizer", items)
    }

    private fun setEqualizer(name: String) {
        Settings.playerEqualizer = name
        applyEqualizer(name)
        flash(if (name.isBlank()) "Equalizer off" else "Equalizer: $name")
        menu.close()
    }

    private fun applyEqualizer(name: String) {
        val eq = name.takeIf { it.isNotBlank() }?.let { runCatching { Vlc.factory?.equalizer()?.newEqualizer(it) }.getOrNull() }
        engine.setEqualizer(eq)
    }

    /** Selects the first audio track in a preferred language (Settings → Playback). */
    private fun pickAudioLanguage() {
        val wanted = Settings.audioLanguage
        if (audioPicked || wanted.isBlank()) return
        val tracks = engine.audioTracks().filter { it.id() >= 0 }
        if (tracks.size < 2) return
        val match = tracks.firstOrNull { t ->
            val d = t.description().lowercase()
            wanted.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.any { w ->
                val name = OnlineSubtitles.languageName(w).lowercase()
                d.contains("[$w]") || d.contains(name) || runCatching { d.contains(java.util.Locale(w).isO3Language) }.getOrDefault(false)
            }
        } ?: return
        audioPicked = true
        if (match.id() != engine.audioTrack()) {
            engine.setAudioTrack(match.id())
            flash("Audio: ${cleanTrack(match.description())}")
        }
    }

    private fun updateClock() {
        val now = System.currentTimeMillis()
        val minute = now / 60_000 + (if (duration > 0) (duration - position) / 60_000 else 0)
        if (minute == clockMinute) return
        clockMinute = minute
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        val zone = java.time.ZoneId.systemDefault()
        val time = java.time.Instant.ofEpochMilli(now).atZone(zone).format(fmt)
        val rate = engine.rate().takeIf { it > 0 } ?: 1f
        val ends = if (duration > 0) java.time.Instant.ofEpochMilli(now + ((duration - position) / rate).toLong()).atZone(zone).format(fmt) else null
        clock.text = if (ends != null) "$time · ends $ends" else time
    }

    private fun cycleZoom() = setZoom(Zoom.entries[(video.zoom.ordinal + 1) % Zoom.entries.size])

    private fun showAudio() {
        val tracks = engine.audioTracks().filter { it.id() >= 0 }
        val selected = engine.audioTrack()
        val delay = engine.audioDelay() / 1000
        val eq = Settings.playerEqualizer.ifBlank { "Off" }
        val items = tracks.map { t ->
            PlayerMenu.Item(cleanTrack(t.description()), active = t.id() == selected) { engine.setAudioTrack(t.id()); flash("Audio: ${cleanTrack(t.description())}"); menu.close() }
        }.ifEmpty { listOf(PlayerMenu.Item("No audio tracks yet", enabled = false) {}) } + listOf(
            PlayerMenu.Item("Equalizer: $eq", icon = Icons.TUNE, keepOpen = true) { showEqualizer() },
            PlayerMenu.Item("Audio delay: $delay ms", enabled = false) {},
            PlayerMenu.Item("Delay −50 ms", keepOpen = true) { engine.setAudioDelay(engine.audioDelay() - 50_000); showAudio() },
            PlayerMenu.Item("Delay +50 ms", keepOpen = true) { engine.setAudioDelay(engine.audioDelay() + 50_000); showAudio() },
        )
        menu.open("audio", "Audio language", items)
    }

    private fun showSubtitles() {
        val tracks = engine.subtitleTracks()
        val selected = engine.subtitleTrack()
        val delay = engine.subtitleDelay() / 1000
        val items = mutableListOf<PlayerMenu.Item>()
        items += PlayerMenu.Item("Off", active = selected < 0) { engine.setSubtitleTrack(-1); flash("Subtitles off"); menu.close() }
        val real = tracks.filter { it.id() >= 0 }
        // Added files come after the stream's own tracks, in the order they were added.
        val firstAdded = real.size - slaveNames.size
        real.forEachIndexed { i, t ->
            val name = slaveNames.getOrNull(i - firstAdded)?.takeIf { i >= firstAdded && t.description().startsWith("Track") }
                ?: cleanTrack(t.description())
            items += PlayerMenu.Item(name, active = t.id() == selected) {
                engine.setSubtitleTrack(t.id()); flash("Subtitles: $name"); menu.close()
            }
        }
        items += PlayerMenu.Item("Search online (OpenSubtitles)…", hint = "free, no account", icon = Icons.CLOUD_DOWNLOAD, keepOpen = true) { showOnline() }
        items += PlayerMenu.Item("Load from file…", icon = Icons.FILE) { menu.close(); loadSubtitleFile() }
        items += PlayerMenu.Item("Translate subtitles to…", hint = "AI", icon = Icons.LANGUAGE, keepOpen = true) { showTranslate() }
        items += PlayerMenu.Item("Delay: $delay ms", enabled = false) {}
        items += PlayerMenu.Item("Show earlier (−100 ms)", hint = "G", keepOpen = true) { subDelay(-100); showSubtitles() }
        items += PlayerMenu.Item("Show later (+100 ms)", hint = "H", keepOpen = true) { subDelay(100); showSubtitles() }
        menu.open("subtitles", "Subtitles", items)
    }

    private fun addSubtitleFile(file: File, name: String, select: Boolean) {
        slaveNames += name
        slaveFiles += file
        engine.addSubtitle(file, select)
    }

    /** The subtitle file to translate: the added track that's showing, else the first added one. */
    private fun translateSource(): Pair<File, String>? {
        val real = engine.subtitleTracks().filter { it.id() >= 0 }
        val firstAdded = real.size - slaveNames.size
        val i = real.indexOfFirst { it.id() == engine.subtitleTrack() } - firstAdded
        val pick = if (i in slaveFiles.indices) i else slaveFiles.indices.firstOrNull { !slaveNames[it].contains("→") } ?: slaveFiles.indices.firstOrNull()
        return pick?.let { slaveFiles[it] to slaveNames[it] }
    }

    /** Languages to translate into, most spoken first. */
    internal fun showTranslate() {
        val items = mutableListOf<PlayerMenu.Item>()
        items += PlayerMenu.Item("Back", icon = Icons.BACK, keepOpen = true) { showSubtitles() }
        val source = translateSource()
        if (source == null) {
            items += PlayerMenu.Item("No subtitle file to translate yet", enabled = false) {}
            items += PlayerMenu.Item("Search online (OpenSubtitles)…", icon = Icons.CLOUD_DOWNLOAD, keepOpen = true) { showOnline() }
        } else {
            items += PlayerMenu.Item("From: ${source.second}", enabled = false) {}
            SubtitleTranslator.languages.forEach { (code, name) ->
                items += PlayerMenu.Item(name, hint = code) { translateTo(source, code) }
            }
        }
        menu.open("translate", "Translate subtitles", items)
    }

    private fun translateTo(source: Pair<File, String>, lang: String) {
        menu.close()
        val name = SubtitleTranslator.languageName(lang)
        flash("Translating subtitles to $name…")
        translateJob?.cancel()
        translateJob = ui.launch {
            try {
                val out = SubtitleTranslator.translateFile(source.first, lang, File(AppDirs.data, "cache/subtitles"))
                if (finished) return@launch
                addSubtitleFile(out, "${source.second} → $name", true)
                flash("Subtitles: $name (translated)")
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                flash("Couldn't translate: ${t.message ?: t}")
            }
        }
    }

    private fun subDelay(ms: Long) {
        engine.setSubtitleDelay(engine.subtitleDelay() + ms * 1000)
        flash("Subtitle delay ${engine.subtitleDelay() / 1000} ms")
    }

    /** OpenSubtitles results for this title/episode, preferred language first. */
    private fun showOnline(languageFilter: String? = Settings.subtitleLanguage.ifBlank { "en" }) {
        val results = onlineResults
        if (results == null && onlineJob?.isActive != true) {
            onlineError = null
            val q = OnlineSubtitles.query(response, playable.season, playable.episode)
            onlineJob = ui.launch {
                try {
                    onlineResults = OnlineSubtitles.search(q)
                } catch (t: Throwable) {
                    onlineError = t.message ?: t.toString()
                    onlineResults = null
                }
                if (menu.isVisible && menu.kind == "online") showOnline(languageFilter)
            }
        }
        val items = mutableListOf<PlayerMenu.Item>()
        items += PlayerMenu.Item("Back", icon = Icons.BACK, keepOpen = true) { showSubtitles() }
        when {
            onlineError != null -> {
                items += PlayerMenu.Item("Couldn't search: $onlineError", enabled = false) {}
                items += PlayerMenu.Item("Try again", icon = Icons.REFRESH, keepOpen = true) { onlineError = null; onlineResults = null; showOnline(languageFilter) }
            }
            results == null -> items += PlayerMenu.Item("Searching OpenSubtitles…", enabled = false) {}
            results.isEmpty() -> items += PlayerMenu.Item("No subtitles found for this title", enabled = false) {}
            else -> {
                val languages = results.map { it.language }.distinct().sortedBy { OnlineSubtitles.languageName(it) }
                val shown = results.filter { languageFilter == null || OnlineSubtitles.matches(it.language, languageFilter) }
                if (languageFilter != null) items += PlayerMenu.Item("All languages (${languages.size})", icon = Icons.LANGUAGE, keepOpen = true) { showOnline(null) }
                if (shown.isEmpty()) items += PlayerMenu.Item("None in this language", enabled = false) {}
                val counters = mutableMapOf<String, Int>()
                shown.take(60).forEach { r ->
                    val n = counters.merge(r.language, 1, Int::plus)!!
                    val label = "${r.languageName} #$n"
                    items += PlayerMenu.Item(label, hint = if (r.url in addedSubtitles) "added" else null, active = r.url in addedSubtitles) { addOnline(r, label) }
                }
                if (languageFilter == null) {
                    // Quick filters for the languages on offer.
                    languages.take(12).forEach { code ->
                        items += PlayerMenu.Item("Only ${OnlineSubtitles.languageName(code)}", keepOpen = true) { showOnline(code) }
                    }
                }
            }
        }
        menu.open("online", "Online subtitles", items, searchable = true)
    }

    private fun addOnline(result: OnlineSubtitles.Result, label: String) {
        menu.close()
        flash("Downloading $label…")
        ui.launch {
            try {
                val file = OnlineSubtitles.download(result)
                addedSubtitles += result.url
                addSubtitleFile(file, "$label (online)", true)
                flash("Subtitles: $label")
            } catch (t: Throwable) {
                flash("Couldn't download subtitles: ${t.message ?: t}")
            }
        }
    }

    /** Subtitles the extension found, downloaded with its headers and added as tracks. */
    private fun addExtensionSubtitles() {
        val list = sources.subtitles.filter { it.url !in addedSubtitles }.take(20)
        if (list.isEmpty()) return
        list.forEach { addedSubtitles += it.url }
        val wanted = Settings.subtitleLanguage
        ui.launch {
            for (sub in list) {
                val file = runCatching { downloadSubtitle(sub) }.getOrNull() ?: continue
                if (finished) return@launch
                val select = wanted.isNotBlank() && engine.subtitleTrack() < 0 && OnlineSubtitles.matches(sub.lang, wanted)
                addSubtitleFile(file, sub.lang, select)
            }
        }
    }

    private suspend fun downloadSubtitle(sub: SubtitleFile): File = withContext(Dispatchers.IO) {
        if (sub.url.startsWith("file:")) return@withContext File(URI(sub.url))
        if (sub.url.startsWith("/")) return@withContext File(sub.url)
        val dir = File(AppDirs.data, "cache/subtitles").apply { mkdirs() }
        val ext = sub.url.substringBefore('?').substringAfterLast('.', "srt").take(4).lowercase().takeIf { it in setOf("srt", "vtt", "ass", "ssa", "sub") } ?: "srt"
        val file = File(dir, "x-${sub.url.hashCode().toUInt()}.$ext")
        if (!file.isFile || file.length() == 0L) {
            // Subtitles usually live on the same host as the video, which may want its Referer.
            val headers = sub.headers ?: listOfNotNull(current.referer.takeIf { it.isNotBlank() }?.let { "Referer" to it }).toMap()
            val response = app.get(sub.url, headers = headers, timeout = 20)
            if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code} for ${sub.url}")
            file.writeBytes(response.body.bytes())
        }
        file
    }

    private fun loadSubtitleFile() {
        val file = FileChooser().apply {
            title = "Load subtitles"
            extensionFilters += FileChooser.ExtensionFilter("Subtitles", "*.srt", "*.vtt", "*.ass", "*.ssa", "*.sub", "*.txt")
        }.showOpenDialog(Nav.window.stage) ?: return
        addSubtitleFile(file, file.name, true)
        flash("Subtitles: ${file.name}")
    }

    /** Open the current stream in the user's installed IINA app on macOS. */
    private fun openInIina() {
        val url = runCatching { streamUrl(current) }.getOrElse {
            Toasts.show("Couldn't prepare this stream for IINA: ${it.message ?: it}")
            return
        }
        runCatching {
            ProcessBuilder("/usr/bin/open", "-a", "IINA", url).start()
        }.onSuccess {
            engine.pause()
            menu.close()
            com.lagradost.cloudstream3.linux.Glitch.step("Opened ${current.name} in IINA")
        }.onFailure {
            Toasts.show("Couldn't open IINA. Make sure IINA is installed in Applications.")
        }
    }

    /** Let macOS choose any installed application, not only IINA, for the current proxied stream. */
    private fun openInExternalPlayer() {
        val url = runCatching { streamUrl(current) }.getOrElse {
            Toasts.show("Couldn't prepare this stream for an external player: ${it.message ?: it}")
            return
        }
        ui.launch {
            val appPath = withContext(Dispatchers.IO) {
                runCatching {
                    val process = ProcessBuilder(
                        "/usr/bin/osascript", "-e",
                        "POSIX path of (choose application with prompt \"Choose an external media player\")",
                    ).redirectErrorStream(true).start()
                    val output = process.inputStream.bufferedReader().readText().trim()
                    if (process.waitFor() == 0) output.takeIf { it.isNotBlank() } else null
                }.getOrNull()
            } ?: return@launch // The user cancelled the macOS application picker.
            val opened = withContext(Dispatchers.IO) {
                runCatching {
                    ProcessBuilder("/usr/bin/open", "-a", appPath, url).start().waitFor() == 0
                }.getOrDefault(false)
            }
            if (opened) {
                engine.pause()
                menu.close()
                com.lagradost.cloudstream3.linux.Glitch.step("Opened ${current.name} in external player: ${File(appPath).name}")
            } else {
                Toasts.show("Couldn't open the stream in that application.")
            }
        }
    }

    private fun showSources() {
        val links = sources.ranked()
        val items = links.map { link ->
            val quality = Qualities.getStringByInt(link.quality).ifEmpty { "Auto" }
            val host = runCatching { URI(link.url).host?.removePrefix("www.") }.getOrNull().orEmpty()
            val health = sources.health(link)?.let {
                val seconds = (it.elapsedMs + 500L) / 1000L
                when (it.state) {
                    SourceHealthState.TRYING -> "Trying"
                    SourceHealthState.WORKING -> "Working · ${seconds}s"
                    SourceHealthState.FAILED -> "Failed · ${seconds}s"
                }
            }
            PlayerMenu.Item(link.name, hint = (listOf(quality, link.type.name, host) + listOfNotNull(health))
                .filter { it.isNotBlank() }.joinToString(" · "),
                active = link.url == current.url, enabled = true, muted = link.url in failed) {
                menu.close()
                if (link.url != current.url) switchTo(link)
            }
        }.toMutableList()
        if (!sources.finished) items += PlayerMenu.Item("Still searching for more sources…", enabled = false) {}
        items += PlayerMenu.Item(
            "Play with…",
            hint = "Choose MPV, VLC or another app",
            icon = Icons.PLAY,
        ) {
            showPlayWithMenu()
        }
        menu.open("sources", "Sources (${links.size})", items)
    }

    /** Keep all playback destinations together instead of mixing them into the source list. */
    private fun showPlayWithMenu() {
        val items = mutableListOf(
            PlayerMenu.Item("Back to sources", hint = "Return to the source list") {
                showSources()
            },
            PlayerMenu.Item(
                "MPV",
                hint = if (engine.kind == EngineKind.MPV) "Currently selected" else "Play in the built-in MPV engine",
                active = engine.kind == EngineKind.MPV,
                enabled = Mpv.available,
            ) { useEngine(EngineKind.MPV) },
            PlayerMenu.Item(
                "VLC",
                hint = if (engine.kind == EngineKind.VLC) "Currently selected" else "Play in the built-in VLC engine",
                active = engine.kind == EngineKind.VLC,
                enabled = Vlc.factory != null,
            ) { useEngine(EngineKind.VLC) },
        )
        if (com.lagradost.cloudstream3.linux.Os.isMac) {
            items += PlayerMenu.Item("IINA", hint = "Open in IINA for macOS") {
                openInIina()
            }
            items += PlayerMenu.Item("Another app…", hint = "Choose any installed media player") {
                openInExternalPlayer()
            }
        }
        menu.open("play-with", "Play with…", items)
    }

    // ---------- keys ----------

    override fun handle(e: KeyEvent) {
        if (e.eventType != KeyEvent.KEY_PRESSED) return
        showControls()
        when (e.code) {
            KeyCode.SPACE, KeyCode.K -> togglePause()
            KeyCode.LEFT, KeyCode.J -> skip(if (e.isShiftDown) -60_000 else -10_000)
            KeyCode.RIGHT, KeyCode.L -> skip(if (e.isShiftDown) 60_000 else 10_000)
            KeyCode.UP -> if (menu.isVisible) return else setVolume(volume.value.toInt() + 5)
            KeyCode.DOWN -> if (menu.isVisible) return else setVolume(volume.value.toInt() - 5)
            KeyCode.M -> toggleMute()
            KeyCode.F, KeyCode.F11 -> toggleFullscreen()
            KeyCode.ESCAPE -> if (Nav.window.stage.isFullScreen) Nav.window.stage.isFullScreen = false
            KeyCode.BACK_SPACE -> back()
            KeyCode.S -> showSources()
            KeyCode.C -> showSubtitles()
            KeyCode.A -> showAudio()
            // Z: the Picture menu (zoom, anime enhance, HDR); Shift+Z cycles the zoom; E: anime enhance on/off.
            KeyCode.Z -> if (e.isShiftDown) cycleZoom() else showZoom()
            KeyCode.E -> if (!com.lagradost.cloudstream3.linux.Os.isMac) toggleEnhance()
            KeyCode.N -> playNext()
            KeyCode.G -> subDelay(-100)
            KeyCode.H -> subDelay(100)
            KeyCode.OPEN_BRACKET -> setRate((engine.rate() - 0.25f).coerceAtLeast(0.25f))
            KeyCode.CLOSE_BRACKET -> setRate((engine.rate() + 0.25f).coerceAtMost(2.0f))
            KeyCode.HOME -> seekTo(0)
            in listOf(KeyCode.DIGIT0, KeyCode.DIGIT1, KeyCode.DIGIT2, KeyCode.DIGIT3, KeyCode.DIGIT4, KeyCode.DIGIT5,
                KeyCode.DIGIT6, KeyCode.DIGIT7, KeyCode.DIGIT8, KeyCode.DIGIT9) ->
                if (duration > 0) seekTo(duration * (e.code.ordinal - KeyCode.DIGIT0.ordinal) / 10)
            else -> return
        }
        e.consume()
    }

    // ---------- chrome ----------

    private fun showControls() {
        if (pipStage != null) { showPipChrome(); return }
        if (!controlsVisible) {
            controlsVisible = true
            top.isVisible = true
            bottom.isVisible = true
            scene?.cursor = Cursor.DEFAULT
        }
        scheduleHide()
    }

    private fun scheduleHide() {
        if (pipStage != null) { showPipChrome(); return }
        if (Settings.playerAutoHideControls) hideTimer.playFromStart() else hideTimer.stop()
    }

    private fun hideControls() {
        if (pipStage != null) { hidePipChrome(); return }
        if (!Settings.playerAutoHideControls) return
        if (!playing || menu.isVisible || seek.dragging || bottom.isHover || top.isHover) { scheduleHide(); return }
        controlsVisible = false
        top.isVisible = false
        bottom.isVisible = false
        scene?.cursor = Cursor.NONE
    }

    private fun flash(text: String) {
        osd.text = text
        osd.isVisible = true
        osdTimer.playFromStart()
    }

    private fun iconButton(path: String, tip: String, action: () -> Unit) =
        button(null, path, "player-button") { action(); if (pipStage != null) showPipChrome() else showControls() }.apply {
            tooltip(tip)
            id = "player-" + tip.substringBefore(' ').lowercase()
            isFocusTraversable = false
        }

    private companion object {
        fun format(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }

        /** VLC names tracks "Track 1 - [English]"; show "English" (or "Track 1"). */
        fun cleanTrack(description: String): String {
            val inBrackets = Regex("\\[([^\\]]+)]").find(description)?.groupValues?.get(1)
            val base = description.substringBefore(" - [").trim()
            return when {
                inBrackets != null && base.startsWith("Track") -> inBrackets
                inBrackets != null -> "$base ($inBrackets)"
                else -> description
            }
        }
    }
}

/** The seek bar: click or drag anywhere, with a time preview while hovering. */
class SeekBar(private val onSeek: (Long) -> Unit) : StackPane() {
    private val track = Region().apply { styleClass += "seek-track" }
    private val fill = Region().apply { styleClass += "seek-fill" }
    private val knob = Region().apply { styleClass += "seek-knob" }
    private val preview = label("", "seek-preview").apply { isVisible = false; isManaged = false; isMouseTransparent = true }
    private var time = 0L
    private var length = 0L
    var dragging = false
        private set

    init {
        styleClass += "seek-bar"
        minHeight = 22.0; maxHeight = 22.0
        alignment = Pos.CENTER_LEFT
        fill.isManaged = false; knob.isManaged = false
        children.addAll(track, fill, knob, preview)
        setOnMouseMoved { e ->
            // The control has a generous 22px hit target for clicking, but hover
            // previews belong only to the visible seek line, not the surrounding row.
            val overLine = isOverSeekLine(e.x, e.y)
            if (overLine) {
                if ("seek-line-hover" !in styleClass) styleClass += "seek-line-hover"
                showPreview(e.x)
            } else {
                styleClass.remove("seek-line-hover")
                preview.isVisible = false
            }
        }
        setOnMouseExited {
            styleClass.remove("seek-line-hover")
            preview.isVisible = false
        }
        setOnMousePressed { e -> dragging = true; at(e.x) }
        setOnMouseDragged { e ->
            at(e.x)
            if (isOverSeekLine(e.x, e.y)) {
                if ("seek-line-hover" !in styleClass) styleClass += "seek-line-hover"
                showPreview(e.x)
            } else {
                styleClass.remove("seek-line-hover")
                preview.isVisible = false
            }
        }
        setOnMouseReleased { e ->
            dragging = false
            if (length > 0) onSeek(timeAt(e.x))
        }
    }

    fun set(time: Long, length: Long) {
        this.time = time
        this.length = length
        requestLayout()
    }

    private fun isOverSeekLine(x: Double, y: Double): Boolean =
        x in 0.0..width && kotlin.math.abs(y - height / 2.0) <= 6.0

    private fun timeAt(x: Double) = if (width <= 0 || length <= 0) 0L else (x / width).coerceIn(0.0, 1.0).times(length).toLong()

    private fun at(x: Double) {
        if (length <= 0) return
        time = timeAt(x)
        requestLayout()
    }

    private fun showPreview(x: Double) {
        if (length <= 0) return
        val ms = timeAt(x)
        val s = ms / 1000
        preview.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        preview.isVisible = true
        preview.autosize()
        preview.relocate((x - preview.width / 2).coerceIn(0.0, (width - preview.width).coerceAtLeast(0.0)), -preview.height - 8)
    }

    override fun layoutChildren() {
        super.layoutChildren()
        val fraction = if (length > 0) (time.toDouble() / length).coerceIn(0.0, 1.0) else 0.0
        val h = 5.0
        val y = (height - h) / 2
        fill.resizeRelocate(0.0, y, width * fraction, h)
        knob.resizeRelocate(width * fraction - 7, (height - 14) / 2, 14.0, 14.0)
    }
}

/** Side panel for the player's menus (sources, subtitles, audio, speed, zoom). */
class PlayerMenu : VBox(4.0) {
    data class Item(
        val title: String,
        val hint: String? = null,
        val active: Boolean = false,
        val enabled: Boolean = true,
        val muted: Boolean = false,
        val keepOpen: Boolean = false,
        val icon: String? = null,
        val action: () -> Unit,
    )

    var kind: String? = null
        private set
    var onClosed: (() -> Unit)? = null
    private val heading = label("", "player-menu-title")
    private val rows = VBox(2.0)
    private val scroll = pageScroll(rows).apply { styleClass += "player-menu-scroll" }

    init {
        styleClass += "player-menu"
        maxWidth = 380.0; minWidth = 320.0
        maxHeight = Region.USE_PREF_SIZE
        children.addAll(hbox(8.0, heading, spacer(), button(null, Icons.CLOSE, "player-button", "small") { close() }), scroll)
        StackPane.setMargin(this, javafx.geometry.Insets(0.0, 18.0, 112.0, 0.0))
        setOnMouseClicked { it.consume() }
    }

    fun open(kind: String, title: String, items: List<Item>, searchable: Boolean = false) {
        this.kind = kind
        heading.text = title
        val search = if (searchable) TextField().apply {
            promptText = "Search subtitles by language…"
            styleClass += "search-field"
            textProperty().addListener { _, _, value ->
                val term = value.trim().lowercase()
                rows.children.drop(2).forEach { node ->
                    val matches = term.isBlank() || node.accessibleText.orEmpty().lowercase().contains(term)
                    node.isVisible = matches
                    node.isManaged = matches
                }
            }
        } else null
        rows.children.setAll(listOfNotNull(search) + items.map { row(it) })
        isVisible = true
        // Size to the rows (up to a limit, then scroll) every time the list changes;
        // styles must be applied first or the rows measure too small.
        applyCss()
        scroll.prefViewportHeight = minOf(460.0, rows.prefHeight(340.0))
    }

    fun close() {
        com.lagradost.cloudstream3.linux.KeepAwake.off()
        if (!isVisible) return
        isVisible = false
        kind = null
        onClosed?.invoke()
    }

    private fun row(item: Item): Node {
        val check = icon(if (item.active) Icons.CHECK else (item.icon ?: Icons.CHECK), 18.0).apply {
            opacity = if (item.active || item.icon != null) 1.0 else 0.0
            if (item.active) styleClass += "accent-icon"
        }
        val text = vbox(1.0, label(item.title, "player-menu-item").apply { isWrapText = true; maxWidth = 280.0 })
        item.hint?.let { text.children += label(it, "player-menu-hint") }
        HBox.setHgrow(text, Priority.ALWAYS)
        return hbox(10.0, check, text).apply {
            styleClass += "player-menu-row"
            accessibleText = listOfNotNull(item.title, item.hint).joinToString(" ")
            if (item.active) styleClass += "active"
            if (item.muted) styleClass += "muted"
            if (!item.enabled) styleClass += "disabled" else onClick { item.action() }
        }
    }
}
