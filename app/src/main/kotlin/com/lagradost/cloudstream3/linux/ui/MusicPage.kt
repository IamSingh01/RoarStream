package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.KeepAwake
import com.lagradost.cloudstream3.linux.MusicExtractor
import com.lagradost.cloudstream3.linux.MusicHistory
import com.lagradost.cloudstream3.linux.MusicLibrary
import com.lagradost.cloudstream3.linux.MusicRecommendationEngine
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Cursor
import javafx.scene.Node
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.MouseButton
import javafx.scene.control.TextInputControl
import javafx.scene.control.Label
import javafx.scene.control.Button
import javafx.scene.control.ContentDisplay
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
import javafx.scene.control.Slider
import javafx.scene.control.TextField
import javafx.scene.control.Alert
import javafx.scene.control.ButtonType
import javafx.scene.control.ChoiceDialog
import javafx.scene.control.TextInputDialog
import javafx.scene.image.ImageView
import javafx.scene.canvas.Canvas
import javafx.scene.paint.Color
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.shape.Rectangle
import javafx.scene.shape.Circle
import javafx.animation.KeyFrame
import javafx.animation.Interpolator
import javafx.animation.KeyValue
import javafx.animation.Timeline
import javafx.util.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import uk.co.caprica.vlcj.player.base.Equalizer


private data class MusicRecommendationSnapshot(
    val personalised: List<MusicExtractor.SearchItem>,
    val artistMix: List<MusicExtractor.SearchItem>,
    val trending: List<MusicExtractor.SearchItem>,
    val fresh: List<MusicExtractor.SearchItem>,
    val seedUrl: String?,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Keeps the last successful shelves visible while the next refresh runs. */
private object MusicRecommendationCache {
    @Volatile var snapshot: MusicRecommendationSnapshot? = null
}

/** Native desktop music experience with NewPipe search and VLC audio playback. */
class MusicPage : StackPane(), Disposable {
    private val searchWorker = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "music-search").apply { isDaemon = true }
    }
    private val playbackWorker = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "music-playback").apply { isDaemon = true }
    }
    private val prefetchWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-audio-prefetch").apply { isDaemon = true }
    }
    private val warmWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-warm").apply { isDaemon = true }
    }
    private val recommendationWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-recommendations").apply { isDaemon = true }
    }
    private val recommendationRefreshTimeline = Timeline(
        KeyFrame(Duration.millis(5 * 60_000.0), {
            if (!disposed && isVisible) loadRecommendations()
        }),
    ).apply { cycleCount = Timeline.INDEFINITE }
    private val queueRecommendationWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-queue-recommendations").apply { isDaemon = true }
    }
    private val offlineDownloadWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-offline-download").apply { isDaemon = true }
    }
    private val lyricsWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-lyrics").apply { isDaemon = true }
    }
    private val lyricsGeneration = AtomicInteger()
    private var sectionTransition: Timeline? = null
    private val lyricsTimedRows = mutableListOf<Pair<Long, Label>>()
    private var activeLyricIndex = -1
    private val lyricsRows = VBox(12.0).apply {
        alignment = Pos.CENTER
        // Give the first and last lyric lines enough breathing room to sit at
        // the same visual centre as the active line during auto-scroll.
        padding = Insets(150.0, 14.0, 150.0, 14.0)
    }
    private val lyricsStatus = Label("Lyrics appear here as the song plays").apply { styleClass += "music-lyrics-status" }
    private val lyricsScrollTimeline = Timeline()
    private val lyricsScroll = ScrollPane(lyricsRows).apply {
        isFitToWidth = true
        hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
        vbarPolicy = ScrollPane.ScrollBarPolicy.AS_NEEDED
        styleClass += "music-lyrics-scroll"
        minHeight = 200.0
        prefViewportHeight = 360.0
        maxHeight = Double.MAX_VALUE
        minWidth = 0.0
        VBox.setVgrow(this, Priority.ALWAYS)
    }
    private val lyricsPanel = VBox(10.0, lyricsStatus, lyricsScroll).apply {
        styleClass += "music-lyrics-panel"
        alignment = Pos.CENTER
        maxWidth = Double.MAX_VALUE
        minWidth = 0.0
        VBox.setVgrow(lyricsScroll, Priority.ALWAYS)
        isVisible = false
        isManaged = false
    }
    private val searchGeneration = AtomicInteger()
    private val playGeneration = AtomicInteger()
    private val recommendationGeneration = AtomicInteger()
    private val queueGeneration = AtomicInteger()
    private val queueRecommendationLoading = AtomicBoolean(false)
    private val queue = mutableListOf<MusicExtractor.SearchItem>().apply { addAll(MusicLibrary.savedQueue()) }
    private val shuffleHistory = mutableListOf<Int>()
    private var queueIndex = -1
    private var currentItem: MusicExtractor.SearchItem? = null
    private val recentTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val spaceRecentTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val spaceShortcutCards = HBox(14.0)
    private val recommendationTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val exploreRecommendationTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val homeArtistMixTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val homeTrendingTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val homeFreshTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val exploreTrendingTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }
    private val exploreFreshTracks = HBox(14.0).apply { styleClass += "music-recommendation-row" }

    private val exploreRecentTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val historyTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val libraryTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val downloadedTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val playlistRows = VBox(10.0)
    private val playlistTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val playlistDetail = VBox(14.0).apply { isVisible = false; isManaged = false }
    private val playlistTitleLabel = Label("Choose a playlist").apply { styleClass += "music-section-title" }
    private var selectedPlaylistId: String? = null
    private val queueTracks = VBox(8.0).apply { styleClass += "music-queue-list" }
    private val sidebarQueueTracks = VBox(8.0)
    private val sidebarArtwork = ImageView().apply { fitWidth = 188.0; fitHeight = 188.0; isPreserveRatio = false; isSmooth = true }
    private val navNowArtwork = ImageView().apply { fitWidth = 42.0; fitHeight = 42.0; isPreserveRatio = false; isSmooth = true }
    private val artistTracks = VBox(2.0).apply { styleClass += "music-track-list" }
    private val artistAlbumCollections = HBox(12.0)
    private val artistRelatedCollections = HBox(12.0)
    private val hiddenTrackRows = VBox(2.0).apply { styleClass += "music-track-list" }
    private val blockedArtistRows = VBox(2.0).apply { styleClass += "music-track-list" }
    private var artistTitleLabel: Label? = null
    private var artistAvatarView: ImageView? = null
    private var artistBlockButton: Button? = null
    private var activeArtist = ""
    private val artistGeneration = AtomicInteger()
    private val offlineDownloads = ConcurrentHashMap.newKeySet<String>()
    private lateinit var queueTabButton: Button
    private val tabContent = StackPane()
    private var activeSection = "discover"
    private var historySortMode = "Recently played"
    private var shuffleEnabled = false
    private var repeatMode = 0 // 0 = off, 1 = all, 2 = one
    private var sleepTimer: Timeline? = null
    private var stopAfterCurrent = false
    private var volumePercent = 75
    private var activeEqualizer: Equalizer? = null
    private var playbackSpeed = MusicLibrary.playbackSpeed()
    private var fullLikeButton: Button? = null
    private var dockLikeButton: Button? = null
    private var fullShuffleButton: Button? = null
    private var fullRepeatButton: Button? = null
    private var fullSleepTimerButton: Button? = null
    private var dockSleepTimerButton: Button? = null
    private var dockSpeedButton: Button? = null
    private var dockVolumeSlider: Slider? = null
    private var dockSpeedValueLabel: Label? = null
    private var fullSpeedValueLabel: Label? = null
    private var fullSpeedButton: Button? = null
    private var sectionSelector: ((String) -> Unit)? = null
    private var queueToggleSelector: (() -> Unit)? = null
    private var sectionBeforeQueue = "discover"
    private var disposed = false

    private val searchField = TextField().apply {
        promptText = "What do you want to listen to?"
        styleClass += "music-search-field"
        prefColumnCount = 32
        minWidth = 220.0
        prefWidth = 520.0
        maxWidth = Double.MAX_VALUE
        setOnAction { search() }
    }
    private val status = Label("Ready when you are").apply {
        styleClass += "music-status"
        isWrapText = true
    }
    private val loadingIndicator = ProgressIndicator().apply {
        styleClass += "music-loading-indicator"
        setMinSize(17.0, 17.0)
        setPrefSize(17.0, 17.0)
        setMaxSize(17.0, 17.0)
        isVisible = false
        isManaged = false
    }
    private val statusLine = HBox(9.0, loadingIndicator, status).apply {
        alignment = Pos.CENTER_LEFT
        padding = Insets(5.0, 34.0, 5.0, 34.0)
        isVisible = false
        isManaged = false
    }
    private val resultCount = Label().apply { styleClass += "music-result-count" }
    private val playerStatus = Label().apply { styleClass += "music-player-status" }
    private val playerQuality = Label("").apply { styleClass += "music-player-quality"; isVisible = false; isManaged = false }
    private val playerLoading = ProgressIndicator().apply {
        styleClass += "music-player-loading"
        setMinSize(15.0, 15.0); setPrefSize(15.0, 15.0); setMaxSize(15.0, 15.0)
        isVisible = false; isManaged = false
    }
    private val playerStatusLine = HBox(playerStatus).apply {
        alignment = Pos.CENTER
        isVisible = false; isManaged = false
    }
    private val results = VBox(2.0).apply { styleClass += "music-track-list" }
    private val searchArtistCollections = HBox(12.0)
    private val searchAlbumCollections = HBox(12.0)
    private val searchPlaylistCollections = HBox(12.0)
    private var searchArtistsSection: VBox? = null
    private var searchAlbumsSection: VBox? = null
    private var searchPlaylistsSection: VBox? = null
    private var searchFilters: ChipGroup? = null
    private var searchFilter = "all"
    private var searchHasArtists = false
    private var searchHasAlbums = false
    private var searchHasPlaylists = false
    private val video = VideoView()
    private val playPause = button(null, Icons.PLAY, "music-control-main") { togglePlayback() }.apply {
        tooltip("Play / pause")
        isDisable = true
        setMinSize(40.0, 40.0)
        setPrefSize(40.0, 40.0)
        setMaxSize(40.0, 40.0)
        alignment = Pos.CENTER
        padding = Insets(0.0)
        contentDisplay = ContentDisplay.GRAPHIC_ONLY
        graphicTextGap = 0.0
        graphic = playerButtonGraphic(Icons.PLAY)
    }
    private val previousButton = button(null, Icons.SKIP_PREVIOUS, "music-control-secondary") { previousTrack() }.apply {
        tooltip("Previous track")
        isDisable = true
        setMinSize(36.0, 36.0)
        setPrefSize(36.0, 36.0)
        setMaxSize(36.0, 36.0)
        alignment = Pos.CENTER
        padding = Insets(0.0)
    }
    private val nextButton = button(null, Icons.SKIP_NEXT, "music-control-secondary") { nextTrack() }.apply {
        tooltip("Next track")
        isDisable = true
        setMinSize(36.0, 36.0)
        setPrefSize(36.0, 36.0)
        setMaxSize(36.0, 36.0)
        alignment = Pos.CENTER
        padding = Insets(0.0)
    }
    /**
     * Bind callbacks to the playback request that created the VLC engine.
     * VLC can deliver delayed events after stop/release; stale events must never
     * advance or overwrite the newly selected track.
     */
    private fun engineEventsFor(generation: Int) = object : EngineEvents {
        private fun isCurrent() = !disposed && generation == playGeneration.get() && player != null

        override fun playing() {
            if (!isCurrent()) return
            releasePreviousAfterTransition(generation)
            KeepAwake.on()
            updatePlaybackState("Playing", playing = true)
        }
        override fun paused() {
            if (!isCurrent()) return
            KeepAwake.off()
            updatePlaybackState("Paused", playing = false)
        }
        override fun buffering(cache: Float) {
            if (isCurrent()) updateStatus("Buffering ${cache.toInt()}%")
        }
        override fun timeChanged(ms: Long) {
            if (!isCurrent()) return
            positionMs = ms.coerceAtLeast(0L)
            Platform.runLater {
                if (isCurrent()) renderProgress()
            }
        }
        override fun lengthChanged(ms: Long) {
            if (!isCurrent()) return
            durationMs = ms.coerceAtLeast(0L)
            Platform.runLater {
                if (isCurrent()) renderProgress()
            }
        }
        override fun seekableChanged(seekable: Boolean) {
            if (!isCurrent()) return
            Platform.runLater {
                if (isCurrent()) seek.isDisable = !seekable || durationMs <= 0L
            }
        }
        override fun streamAdded(audio: Boolean) = Unit
        override fun finished() {
            if (!isCurrent()) return
            KeepAwake.off()
            progressTimer.stop()
            updatePlaybackState("Finished", playing = false)
            Platform.runLater {
                if (isCurrent()) advanceQueue()
            }
        }
        override fun error() {
            if (!isCurrent()) return
            System.err.println("W/music-playback: VLC media error for '${currentItem?.title ?: "unknown track"}'; trying another format or refreshing the stream")
            retryNextAudioFormat(generation)
        }
    }

    @Volatile private var player: PlayerEngine? = null
    @Volatile private var activeMediaCandidates: List<MusicExtractor.ResolvedMedia> = emptyList()
    @Volatile private var activeMediaIndex = 0
    private val audioFallbackPending = AtomicBoolean(false)
    @Volatile private var audioRefreshAttempted = false
    private var durationMs = 0L
    private var positionMs = 0L

    private data class PlaybackSnapshot(
        val player: PlayerEngine?,
        val item: MusicExtractor.SearchItem?,
        val queue: List<MusicExtractor.SearchItem>,
        val queueIndex: Int,
        val generation: Int,
        val durationMs: Long,
        val positionMs: Long,
        val mediaCandidates: List<MusicExtractor.ResolvedMedia>,
        val mediaIndex: Int,
        val audioRefreshAttempted: Boolean,
        val qualityText: String,
        val wasPlaying: Boolean,
    )

    @Volatile private var transitionSnapshot: PlaybackSnapshot? = null

    private val fullElapsed = Label("0:00").apply {
        styleClass += "music-time"
        minWidth = 64.0; prefWidth = 64.0; maxWidth = 64.0
    }
    private val fullRemaining = Label("0:00").apply {
        styleClass += "music-time"
        minWidth = 64.0; prefWidth = 64.0; maxWidth = 64.0
    }
    private val fullSeek = Slider(0.0, 1000.0, 0.0).apply {
        styleClass += "music-seek"
        isDisable = true
        var lastScrub = 0L
        setOnMouseDragged {
            val now = System.currentTimeMillis()
            if (now - lastScrub >= 120) { lastScrub = now; seekToSlider(this) }
        }
        setOnMouseReleased { seekToSlider(this) }
        valueChangingProperty().addListener { _, was, changing -> if (was && !changing) seekToSlider(this) }
    }
    private val fullPlayPause = button(null, Icons.PLAY, "music-control-main") { togglePlayback() }.apply {
        tooltip("Play / pause")
        isDisable = true
        setMinSize(48.0, 48.0); setPrefSize(48.0, 48.0); setMaxSize(48.0, 48.0)
        alignment = Pos.CENTER
        padding = Insets(0.0)
        contentDisplay = ContentDisplay.GRAPHIC_ONLY
        graphicTextGap = 0.0
        graphic = playerButtonGraphic(Icons.PLAY)
    }
    private var shuffleControl: Button? = null
    private var repeatControl: Button? = null
    private val fullArtwork = ImageView().apply {
        fitWidth = 390.0
        fitHeight = 390.0
        isPreserveRatio = true
        isSmooth = true
        isCache = true
    }
    private val artwork = ImageView().apply {
        fitWidth = 54.0
        fitHeight = 54.0
        isPreserveRatio = true
        isSmooth = true
        isCache = true
    }
    private val waveCanvases = mutableListOf<Pair<Canvas, Slider>>()
    private var wavePhase = 0.0
    private val waveTimeline = Timeline(KeyFrame(Duration.millis(45.0), {
        wavePhase += 0.18
        waveCanvases.forEach { (canvas, slider) -> drawWave(canvas, slider) }
    })).apply { cycleCount = Timeline.INDEFINITE }
    private val nowTitle = Label("Nothing playing").apply {
        styleClass += "music-now-title"
        maxWidth = 220.0
    }
    private val nowArtist = Label("Choose a track to start").apply {
        styleClass += "music-now-artist"
        maxWidth = 220.0
    }
    private val elapsed = Label("0:00").apply {
        styleClass += "music-time"
        minWidth = 64.0; prefWidth = 64.0; maxWidth = 64.0
    }
    private val remaining = Label("0:00").apply {
        styleClass += "music-time"
        minWidth = 64.0; prefWidth = 64.0; maxWidth = 64.0
    }
    private val seek = Slider(0.0, 1000.0, 0.0).apply {
        styleClass += "music-seek"
        isDisable = true
        var lastScrub = 0L
        setOnMouseDragged {
            val now = System.currentTimeMillis()
            if (now - lastScrub >= 120) { lastScrub = now; seekToSlider() }
        }
        setOnMouseReleased { seekToSlider() }
        valueChangingProperty().addListener { _, was, changing -> if (was && !changing) seekToSlider() }
    }
    private val progressTimer = Timeline(KeyFrame(Duration.millis(500.0), { updateProgress() })).apply {
        cycleCount = Timeline.INDEFINITE
    }
    private val visualizerBars = List(4) {
        Region().apply {
            styleClass += "music-visualizer-bar"
            minWidth = 3.0
            prefWidth = 3.0
            maxWidth = 3.0
            minHeight = 4.0
            prefHeight = 15.0
            maxHeight = 15.0
            scaleY = 0.22
        }
    }
    private val visualizer = HBox(3.0, *visualizerBars.toTypedArray()).apply {
        alignment = Pos.CENTER
        minWidth = 21.0
        prefWidth = 21.0
        maxWidth = 21.0
    }
    private val visualizerTimeline = Timeline(
        KeyFrame(Duration.ZERO, *visualizerBars.mapIndexed { i, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.25, 0.75, 0.4, 0.9)[i])
        }.toTypedArray()),
        KeyFrame(Duration.millis(260.0), *visualizerBars.mapIndexed { i, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.95, 0.35, 0.8, 0.3)[i])
        }.toTypedArray()),
        KeyFrame(Duration.millis(520.0), *visualizerBars.mapIndexed { i, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.4, 0.9, 0.25, 0.7)[i])
        }.toTypedArray()),
    ).apply {
        cycleCount = Timeline.INDEFINITE
        setAutoReverse(true)
    }

    // Compact "Let the music take over" equalizer beside the Music brand.
    // It stays visible and pauses in-place whenever playback pauses or stops.
    private val musicBrandBars = HBox(2.5).apply {
        styleClass += "music-brand-equalizer"
        alignment = Pos.CENTER
        children.addAll(List(5) { index ->
            Region().apply {
                styleClass += "music-brand-equalizer-bar"
                minWidth = 3.0
                prefWidth = 3.0
                maxWidth = 3.0
                minHeight = listOf(7.0, 13.0, 10.0, 16.0, 8.0)[index]
                prefHeight = minHeight
                maxHeight = minHeight
                scaleY = listOf(0.55, 0.82, 0.68, 0.95, 0.60)[index]
            }
        })
    }
    private val musicBrandAnimationTimeline = Timeline(
        KeyFrame(Duration.ZERO, *musicBrandBars.children.mapIndexed { index, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.55, 0.82, 0.68, 0.95, 0.60)[index])
        }.toTypedArray()),
        KeyFrame(Duration.millis(380.0), *musicBrandBars.children.mapIndexed { index, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.95, 0.42, 0.88, 0.52, 0.82)[index])
        }.toTypedArray()),
        KeyFrame(Duration.millis(760.0), *musicBrandBars.children.mapIndexed { index, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.38, 0.92, 0.48, 0.98, 0.44)[index])
        }.toTypedArray()),
        KeyFrame(Duration.millis(1140.0), *musicBrandBars.children.mapIndexed { index, bar ->
            KeyValue(bar.scaleYProperty(), listOf(0.72, 0.58, 0.96, 0.40, 0.90)[index])
        }.toTypedArray()),
    ).apply {
        cycleCount = Timeline.INDEFINITE
        setAutoReverse(true)
    }
    private var homeExploreButton: Button? = null
    private val heroWaveCanvas = javafx.scene.canvas.Canvas(300.0, 96.0)
    private var heroWavePhase = 0.0

    /** Crisp canvas equalizer: mirrored rounded bars with an accent gradient, smooth wave motion. */
    private fun drawHeroWave() {
        val gc = heroWaveCanvas.graphicsContext2D
        val w = heroWaveCanvas.width
        val h = heroWaveCanvas.height
        gc.clearRect(0.0, 0.0, w, h)
        val base = runCatching { javafx.scene.paint.Color.web(Theme.accent) }.getOrDefault(javafx.scene.paint.Color.web("#3b82f6"))
        val count = 17
        val barW = 6.0
        val gap = 7.0
        val total = count * barW + (count - 1) * gap
        val startX = (w - total) / 2.0
        val mid = count / 2
        val t = heroWavePhase
        for (i in 0 until count) {
            val d = kotlin.math.abs(i - mid) / mid.toDouble()
            val wave1 = kotlin.math.sin(t * 2.1 + i * 0.55) * 0.5 + 0.5
            val wave2 = kotlin.math.sin(t * 1.25 - i * 0.32 + 1.1) * 0.5 + 0.5
            val energy = (0.30 + 0.70 * (wave1 * wave2 * 1.35 + 0.12)).coerceIn(0.16, 1.0)
            val barH = (h * (0.86 - d * 0.46) * energy).coerceAtLeast(7.0)
            val x = startX + i * (barW + gap)
            val y = (h - barH) / 2.0
            val hue = ((i - mid) * 2.2) % 360.0
            val bottom = base.deriveColor(hue, 1.0, 1.0, 1.0)
            val top = base.deriveColor(hue, 0.85, 1.35, 1.0)
            gc.fill = javafx.scene.paint.LinearGradient(0.0, 0.0, 0.0, 1.0, false,
                javafx.scene.paint.CycleMethod.NO_CYCLE,
                javafx.scene.paint.Stop(0.0, top), javafx.scene.paint.Stop(1.0, bottom))
            gc.fillRoundRect(x, y, barW, barH, barW, barW)
        }
    }
    private val heroVisualizerTimeline = Timeline(
        KeyFrame(Duration.millis(45.0), {
            heroWavePhase += 0.11
            drawHeroWave()
        }),
    ).apply { cycleCount = Timeline.INDEFINITE }

    init {
        styleClass += "music-page"
        addEventFilter(KeyEvent.KEY_PRESSED) { event -> handleMusicShortcut(event) }
        // Tactile symbol morph: every music button's icon pops, turns and settles on press.
        addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED) { e ->
            if (e.button == javafx.scene.input.MouseButton.PRIMARY) {
                val btn = generateSequence(e.target as? Node) { it.parent }
                    .takeWhile { it !== this }
                    .filterIsInstance<javafx.scene.control.Button>()
                    .firstOrNull()
                val g = btn?.graphic
                if (g != null) {
                    val tl = Timeline(
                        KeyFrame(Duration.millis(0.0), KeyValue(g.scaleXProperty(), 1.0), KeyValue(g.scaleYProperty(), 1.0), KeyValue(g.rotateProperty(), 0.0)),
                        KeyFrame(Duration.millis(80.0), KeyValue(g.scaleXProperty(), 0.76), KeyValue(g.scaleYProperty(), 0.76), KeyValue(g.rotateProperty(), 16.0)),
                        KeyFrame(Duration.millis(200.0), KeyValue(g.scaleXProperty(), 1.0), KeyValue(g.scaleYProperty(), 1.0), KeyValue(g.rotateProperty(), 0.0)),
                    )
                    tl.play()
                }
            }
        }
        video.isVisible = false
        video.isManaged = false
        video.minHeight = 0.0
        video.prefHeight = 0.0

        val searchButton = button(null, Icons.SEARCH, "music-search-button") { search() }.apply {
            tooltip("Search songs, artists and albums")
            setMinSize(46.0, 46.0)
            setPrefSize(46.0, 46.0)
            setMaxSize(46.0, 46.0)
            alignment = Pos.CENTER
            padding = Insets(0.0)
        }
        searchButton.text = ""
        val searchBox = HBox(12.0, searchField, searchButton).apply {
            styleClass += "music-search-box"
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(searchField, Priority.ALWAYS)
            maxWidth = 700.0
            minWidth = 320.0
            minHeight = 58.0
            prefHeight = 58.0
        }
        val topBar = HBox(16.0,
            Label("Your music").apply { styleClass += "music-page-heading" },
            Region(),
            searchBox,
        ).apply {
            alignment = Pos.CENTER_LEFT
            padding = Insets(10.0, 28.0, 14.0, 28.0)
            HBox.setHgrow(children[1], Priority.ALWAYS)
        }

        val heroExplore = button("Explore new music", null, "music-hero-action") {
            sectionSelector?.invoke("explore")
        }.also { homeExploreButton = it }
        val heroEqualizer = StackPane(heroWaveCanvas).apply {
            alignment = Pos.CENTER
            styleClass += "music-hero-equalizer"
            minWidth = 300.0; prefWidth = 300.0; maxWidth = 300.0
            minHeight = 96.0; prefHeight = 96.0
        }
        val heroCopy = VBox(12.0,
            Label("ROAR MUSIC  ·  MADE FOR YOUR MOMENT").apply { styleClass += "music-hero-kicker" },
            Label("A little more you in every song.").apply {
                styleClass += "music-hero-headline"
                isWrapText = true
                maxWidth = 560.0
            },
            Label("Fresh discoveries, familiar favourites and everything in between.")
                .apply { styleClass += "music-hero-subtitle"; isWrapText = true },
            heroExplore,
        ).apply { alignment = Pos.CENTER_LEFT; maxWidth = 600.0 }
        val heroMark = VBox(10.0,
            heroEqualizer,
            Label("DISCOVER  ·  LISTEN  ·  REPEAT").apply { styleClass += "music-hero-tagline" },
        ).apply { alignment = Pos.CENTER; styleClass += "music-hero-mark" }
        val homeHero = javafx.scene.layout.HBox(26.0, heroCopy, spacer(), heroMark).apply {
            alignment = Pos.CENTER_LEFT
            styleClass += "music-hero-banner"
            maxWidth = Double.MAX_VALUE
            padding = Insets(26.0, 30.0, 26.0, 30.0)
            minHeight = 190.0
        }

        val resultsHeading = HBox(12.0,
            Label("Search results").apply { styleClass += "music-section-title" },
            resultCount,
        ).apply { alignment = Pos.CENTER_LEFT }

        fun recommendationShelf(tracks: HBox, height: Double = 224.0) = ScrollPane(tracks).apply {
            isFitToHeight = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-discover-shelf"
            prefViewportHeight = height
            maxHeight = height
        }
        val homeMadeForYouShelf = recommendationShelf(recommendationTracks)
        val exploreMadeForYouShelf = recommendationShelf(exploreRecommendationTracks)
        val homeArtistMixShelf = recommendationShelf(homeArtistMixTracks)
        val homeTrendingShelf = recommendationShelf(homeTrendingTracks)
        val homeFreshShelf = recommendationShelf(homeFreshTracks)
        val exploreTrendingShelf = recommendationShelf(exploreTrendingTracks)
        val exploreFreshShelf = recommendationShelf(exploreFreshTracks)
        fun shelfHeading(title: String, subtitle: String) = HBox(12.0,
            Label(title).apply { styleClass += "music-section-title" },
            Label(subtitle).apply { styleClass += "music-result-count" },
        ).apply { alignment = Pos.CENTER_LEFT }

        val discoverView = VBox(20.0,
            homeHero,
            shelfHeading("Made for you", "Built from your listening"),
            homeMadeForYouShelf,
            shelfHeading("Because you listened", "More from artists you follow"),
            homeArtistMixShelf,
            shelfHeading("Trending now", "Popular across YouTube Music"),
            homeTrendingShelf,
            shelfHeading("Fresh finds", "New music to explore"),
            homeFreshShelf,
            shelfHeading("Recently played", "Pick up where you left off"),
            recentTracks,
        ).apply { styleClass.addAll("music-home-view", "music-section-page") }
        fun exploreSearch(query: String) {
            searchField.text = query
            search()
        }
        fun exploreChip(label: String, query: String) =
            button(label, null, "music-mode-button") { exploreSearch(query) }
        fun exploreChipRow(vararg chips: Button) = ScrollPane(HBox(9.0, *chips).apply {
            alignment = Pos.CENTER_LEFT
        }).apply {
            isFitToHeight = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-chip-shelf"
            prefHeight = 46.0
            maxHeight = 46.0
        }
        val exploreView = VBox(20.0,
            VBox(6.0,
                Label("EXPLORE").apply { styleClass += "music-eyebrow" },
                Label("Find your next favourite.").apply { styleClass += "music-hero-title" },
                Label("Browse new releases, charts, genres and moods.").apply { styleClass += "music-hero-subtitle" },
            ).apply { styleClass += "music-explore-intro" },
            VBox(12.0,
                Label("Genres").apply { styleClass += "music-section-title" },
                exploreChipRow(exploreChip("Pop", "pop hits"), exploreChip("Hip-Hop", "hip hop hits"),
                    exploreChip("Rock", "rock classics"), exploreChip("Electronic", "electronic dance music"),
                    exploreChip("R&B", "R&B soul hits"), exploreChip("Indie", "indie music"),
                    exploreChip("Punjabi", "Punjabi hit songs"), exploreChip("Bollywood", "Bollywood hits"),
                    exploreChip("Arabic", "Arabic pop hits"), exploreChip("K-Pop", "K-pop hits"),
                    exploreChip("Sufi", "Sufi songs"), exploreChip("Lo-fi", "lofi beats")),
            ),
            VBox(12.0,
                Label("Moods & moments").apply { styleClass += "music-section-title" },
                exploreChipRow(exploreChip("Chill", "chill relaxing music"), exploreChip("Feel good", "feel good songs"),
                    exploreChip("Focus", "focus instrumental music"), exploreChip("Workout", "workout energy music"),
                    exploreChip("Party", "party anthems"), exploreChip("Romance", "romantic songs"),
                    exploreChip("Throwbacks", "2000s throwback hits"), exploreChip("Late night", "late night chill music")),
            ),
            VBox(10.0, shelfHeading("Trending music", "What listeners are finding now"), exploreTrendingShelf),
            VBox(10.0, shelfHeading("Fresh finds", "Recently released tracks"), exploreFreshShelf),
            VBox(10.0, shelfHeading("Picked for you", "Personalised from your listening"), exploreMadeForYouShelf),
            VBox(10.0, Label("Recently played").apply { styleClass += "music-section-title" }, exploreRecentTracks),
        ).apply { styleClass.addAll("music-explore-view", "music-section-page") }
        fun collectionShelf(items: HBox) = ScrollPane(items).apply {
            isFitToHeight = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-discover-shelf"
            prefViewportHeight = 88.0
            maxHeight = 88.0
        }
        val searchArtistShelf = collectionShelf(searchArtistCollections)
        val searchAlbumShelf = collectionShelf(searchAlbumCollections)
        val searchPlaylistShelf = collectionShelf(searchPlaylistCollections)
        val searchArtistsSection = VBox(8.0,
            Label("Artists").apply { styleClass += "music-section-title" }, searchArtistShelf,
        ).apply { isVisible = false; isManaged = false }
        val searchAlbumsSection = VBox(8.0,
            Label("Albums").apply { styleClass += "music-section-title" }, searchAlbumShelf,
        ).apply { isVisible = false; isManaged = false }
        val searchPlaylistsSection = VBox(8.0,
            Label("Playlists").apply { styleClass += "music-section-title" }, searchPlaylistShelf,
        ).apply { isVisible = false; isManaged = false }
        this.searchArtistsSection = searchArtistsSection
        this.searchAlbumsSection = searchAlbumsSection
        this.searchPlaylistsSection = searchPlaylistsSection
        fun pageIntro(kicker: String, title: String, copy: String) = VBox(6.0,
            Label(kicker.uppercase()).apply { styleClass += "music-eyebrow" },
            Label(title).apply { styleClass += "music-page-intro-title"; isWrapText = true },
            Label(copy).apply { styleClass += "music-page-intro-copy"; isWrapText = true },
        ).apply { styleClass += "music-page-intro" }
        val searchFilterRow = ChipGroup({ i ->
            searchFilter = listOf("all", "songs", "artists", "albums", "playlists")[i]
            applySearchFilter()
        }, animated = true).apply {
            setItems(listOf("All", "Songs", "Artists", "Albums", "Playlists"))
            select(0, notify = false)
            isVisible = false
            isManaged = false
        }.also { searchFilters = it }
        val searchView = VBox(22.0,
            pageIntro("Search", "Find the sound you're looking for.", "Search tracks, artists, albums and playlists."),
            resultsHeading, searchFilterRow, results, searchArtistsSection, searchAlbumsSection, searchPlaylistsSection,
        ).apply { styleClass += "music-section-page" }
        val historyHeading = HBox(12.0,
            Label("Listening history").apply { styleClass += "music-section-title" },
            Region(),
            button("Clear history", null, "music-clear-history") {
                MusicHistory.clear()
                renderHistory()
                renderRecent()
                loadRecommendations()
            },
        ).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(children[1], Priority.ALWAYS)
        }
        val recentSort = button("Recently played", null, "music-tab-active") { }
        val mostPlayedSort = button("Most played", null, "music-tab") { }
        val alphabeticalSort = button("A–Z", null, "music-tab") { }
        fun sortHistory(mode: String) {
            historySortMode = mode
            listOf(recentSort, mostPlayedSort, alphabeticalSort).forEach {
                it.styleClass.remove("music-tab-active")
                if (!it.styleClass.contains("music-tab")) it.styleClass.add("music-tab")
            }
            val selected = when (mode) {
                "Most played" -> mostPlayedSort
                "A–Z" -> alphabeticalSort
                else -> recentSort
            }
            selected.styleClass.remove("music-tab")
            if (!selected.styleClass.contains("music-tab-active")) selected.styleClass.add("music-tab-active")
            renderHistory()
        }
        recentSort.setOnAction { sortHistory("Recently played") }
        mostPlayedSort.setOnAction { sortHistory("Most played") }
        alphabeticalSort.setOnAction { sortHistory("A–Z") }
        val sortBar = HBox(7.0, recentSort, mostPlayedSort, alphabeticalSort).apply {
            alignment = Pos.CENTER_LEFT
        }
        val historyView = VBox(18.0,
            pageIntro("Your listening", "Your history, all in one place.", "Revisit tracks you've played in Roar Music."),
            historyHeading, sortBar, historyTracks,
        ).apply { styleClass += "music-section-page" }
        val spaceHeading = VBox(7.0,
            Label("YOUR SPACE").apply { styleClass += "music-eyebrow" },
            Label("Your music, your way").apply { styleClass += "music-space-title" },
            Label("Everything you save, play and come back to.").apply { styleClass += "music-brand-sub" },
        ).apply {
            styleClass += "music-space-header"
            padding = Insets(22.0, 24.0, 22.0, 24.0)
        }
        val spaceActions = HBox(10.0,
            button("Play liked songs", Icons.PLAY, "music-space-primary") {
                val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
                if (liked.isEmpty()) Toasts.show("Like a song to start your collection")
                else play(liked.first(), liked)
            },
            button("Shuffle", Icons.SHUFFLE, "music-mode-button") {
                val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
                if (liked.isEmpty()) Toasts.show("Your liked songs are empty")
                else {
                    val shuffled = liked.shuffled()
                    play(shuffled.first(), shuffled)
                }
            },
            button("Playlists", null, "music-mode-button") { sectionSelector?.invoke("playlists") },
            button("History", null, "music-mode-button") { sectionSelector?.invoke("history") },
        ).apply { alignment = Pos.CENTER_LEFT }
        val libraryHeading = HBox(12.0,
            Label("Liked songs").apply { styleClass += "music-library-heading" },
            Label("Your saved tracks").apply { styleClass += "music-result-count" },
        ).apply { alignment = Pos.CENTER_LEFT }
        val spaceShortcutsShelf = ScrollPane(spaceShortcutCards).apply {
            isFitToHeight = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-discover-shelf"
            prefViewportHeight = 154.0
            maxHeight = 154.0
        }
        val libraryView = VBox(22.0,
            spaceHeading,
            Label("Jump back in").apply { styleClass += "music-section-title" },
            spaceShortcutsShelf,
            spaceActions,
            libraryHeading,
            libraryTracks,
            Label("Recently played").apply { styleClass += "music-library-heading" },
            spaceRecentTracks,
            HBox(12.0,
                Label("Available offline").apply { styleClass += "music-library-heading" },
                Region(),
                button("Open queue", null, "music-mode-button") { queueToggleSelector?.invoke() },
            ).apply { alignment = Pos.CENTER_LEFT; HBox.setHgrow(children[1], Priority.ALWAYS) },
            downloadedTracks,
        ).apply { styleClass += "music-space-view" }
        val playlistsHeading = HBox(12.0,
            Label("Your playlists").apply { styleClass += "music-section-title" },
            Region(),
            button("+ New playlist", null, "music-mode-button") { createPlaylistDialog() },
        ).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(children[1], Priority.ALWAYS)
        }
        val playlistDetailHeader = HBox(10.0,
            button("← All playlists", null, "music-mode-button") {
                selectedPlaylistId = null
                renderPlaylists()
            },
            playlistTitleLabel,
            Region(),
            button("Shuffle", null, "music-mode-button") { playSelectedPlaylist(shuffle = true) },
            button("Play all", null, "music-mode-button") { playSelectedPlaylist() },
            button("Rename", null, "music-mode-button") { renameSelectedPlaylistDialog() },
            button("Delete", null, "music-clear-history") { deleteSelectedPlaylist() },
        ).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(children[2], Priority.ALWAYS)
        }
        playlistDetail.children.setAll(playlistDetailHeader, playlistTracks)
        val playlistsView = VBox(20.0,
            pageIntro("Collections", "Playlists for every version of you.", "Create a collection, keep favourites together and press play."),
            playlistsHeading, playlistRows, playlistDetail,
        ).apply { styleClass += "music-section-page" }
        val queueHeading = HBox(12.0,
            Label("Up next").apply { styleClass += "music-section-title" },
            Label("Songs in your listening queue").apply { styleClass += "music-result-count" },
            Region(),
            button("Clear queue", null, "music-clear-history") { clearQueue() },
        ).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(children[2], Priority.ALWAYS)
        }
        val queueView = VBox(18.0,
            pageIntro("Listening next", "Your queue.", "Reorder what plays next, remove tracks or jump straight to a song."),
            queueHeading, queueTracks,
        ).apply { styleClass += "music-section-page" }
        val sidebarNowTitle = Label("").apply { styleClass += "music-sidebar-now-title"; textProperty().bind(nowTitle.textProperty()); isWrapText = true }
        val sidebarNowArtist = Label("").apply { styleClass += "music-sidebar-now-artist"; textProperty().bind(nowArtist.textProperty()); isWrapText = true }
        val sidebarNowPlaying = VBox(12.0,
            Label("NOW PLAYING").apply { styleClass += "music-nav-heading" },
            StackPane(sidebarArtwork).apply {
                styleClass += "music-sidebar-art-frame"
                minWidth = 188.0; prefWidth = 188.0; maxWidth = 188.0
                minHeight = 188.0; prefHeight = 188.0; maxHeight = 188.0
            },
            sidebarNowTitle, sidebarNowArtist,
            button("Open full player", null, "music-sidebar-player-action") { sectionSelector?.invoke("now-playing") },
        ).apply { styleClass += "music-sidebar-now-card"; padding = Insets(14.0) }
        val sidebarQueueScroll = ScrollPane(sidebarQueueTracks).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.AS_NEEDED
            prefViewportHeight = 250.0
            maxHeight = 250.0
            styleClass += "music-sidebar-queue-scroll"
        }
        val sidebarQueueExpand = button(null, "M3 5h18v2H3V5zm0 6h18v2H3v-2zm0 6h12v2H3v-2z", "music-sidebar-link") { queueToggleSelector?.invoke() }.apply {
            tooltip("View full queue")
            setMinSize(32.0, 32.0); setPrefSize(32.0, 32.0); setMaxSize(32.0, 32.0)
        }
        val sidebarQueueHeading = HBox(8.0,
            Label("UP NEXT").apply { styleClass += "music-nav-heading" }, Region(),
            sidebarQueueExpand,
        ).apply { alignment = Pos.CENTER_LEFT; HBox.setHgrow(children[1], Priority.ALWAYS) }
        val rightRail = VBox(18.0, sidebarNowPlaying,
            VBox(8.0, sidebarQueueHeading, sidebarQueueScroll).apply { styleClass += "music-sidebar-queue-card"; padding = Insets(12.0) },
        ).apply { styleClass += "music-right-rail"; minWidth = 240.0; prefWidth = 240.0; maxWidth = 240.0 }
        val artistTitle = Label("Artist").apply { styleClass += "music-artist-hero-title" }
        artistTitleLabel = artistTitle
        val artistAvatar = ImageView().apply {
            fitWidth = 136.0
            fitHeight = 136.0
            isPreserveRatio = false
            clip = Circle(68.0, 68.0, 68.0)
        }
        artistAvatarView = artistAvatar
        val artistHero = HBox(22.0,
            StackPane(artistAvatar).apply {
                minWidth = 136.0; minHeight = 136.0
                maxWidth = 136.0; maxHeight = 136.0
                styleClass += "music-artist-avatar-frame"
            },
            VBox(9.0,
                Label("ARTIST").apply { styleClass += "music-artist-eyebrow" },
                artistTitle,
                Label("Your music, all in one place").apply { styleClass += "music-artist-description" },
            ).apply { alignment = Pos.CENTER_LEFT },
        ).apply {
            alignment = Pos.CENTER_LEFT
            styleClass += "music-artist-hero"
            padding = Insets(24.0)
            minHeight = 188.0
        }
        val artistBlock = button("Blacklist artist", null, "music-mode-button", "music-block-button") { toggleArtistBlock(activeArtist) }
        artistBlockButton = artistBlock
        fun artistCollectionShelf(items: HBox) = ScrollPane(items).apply {
            isFitToHeight = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            vbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-discover-shelf"
            prefViewportHeight = 142.0
            maxHeight = 142.0
        }
        val artistAlbumsShelf = artistCollectionShelf(artistAlbumCollections)
        val artistRelatedShelf = artistCollectionShelf(artistRelatedCollections)
        val artistView = VBox(22.0,
            HBox(12.0,
                button("← Back", null, "music-mode-button") { sectionSelector?.invoke("search") },
                Region(),
                button("Start artist radio", Icons.PLAY, "music-space-primary") { startArtistRadio(activeArtist) },
                artistBlock,
            ).apply { alignment = Pos.CENTER_LEFT; HBox.setHgrow(children[1], Priority.ALWAYS) },
            artistHero,
            VBox(9.0,
                Label("Top songs").apply { styleClass += "music-library-heading" },
                artistTracks,
            ),
            VBox(9.0,
                Label("Albums & singles").apply { styleClass += "music-library-heading" },
                artistAlbumsShelf,
            ),
            VBox(9.0,
                Label("Similar artists").apply { styleClass += "music-library-heading" },
                artistRelatedShelf,
            ),
        ).apply { styleClass += "music-section-page" }
        val filtersView = VBox(18.0,
            pageIntro("Personal controls", "Tune your music space.", "Manage hidden tracks and artists you've chosen to block."),
            Label("Hidden songs & blocked artists").apply { styleClass += "music-section-title" },
            Label("Hidden songs").apply { styleClass += "music-library-heading" },
            hiddenTrackRows,
            Label("Blocked artists").apply { styleClass += "music-library-heading" },
            blockedArtistRows,
        ).apply { styleClass += "music-section-page" }
        val nowPlayingView = HBox(28.0).apply {
            styleClass += "music-now-playing-view"
            alignment = Pos.TOP_CENTER
            padding = Insets(28.0)
            val art = StackPane(fullArtwork).apply {
                styleClass += "music-full-art"
                minWidth = 200.0; prefWidth = 300.0; maxWidth = 340.0
                minHeight = 200.0; prefHeight = 300.0; maxHeight = 340.0
                clip = Rectangle(300.0, 300.0).apply { arcWidth = 24.0; arcHeight = 24.0 }
            }
            val trackDetails = VBox(15.0).apply {
                alignment = Pos.TOP_CENTER
                minWidth = 0.0
                prefWidth = 500.0
                maxWidth = Double.MAX_VALUE
                children.addAll(
                    Label("NOW PLAYING").apply { styleClass += "music-eyebrow" },
                    VBox(6.0,
                        Label("").apply { styleClass += "music-full-title"; textProperty().bind(nowTitle.textProperty()); isWrapText = true },
                        Label("").apply { styleClass += "music-full-artist"; textProperty().bind(nowArtist.textProperty()) },
                    ),
                    HBox(10.0,
                        button(null, Icons.HEART_OUTLINE, "music-like-button music-full-like music-icon-action") {
                            currentItem?.let { toggleLiked(it) }
                        }.also { fullLikeButton = it }.apply { tooltip("Save to library") },
                        button(null, "M12 8v4l3 2m6-2a9 9 0 1 1-18 0 9 9 0 0 1 18 0z", "music-speed-button music-icon-action") {
                            fullSpeedButton?.let { showPlaybackSpeedMenu(it) }
                        }.also { fullSpeedButton = it }.apply {
                            tooltip("Playback speed")
                            graphic = speedGraphic(playbackRateLabel(playbackSpeed)) { fullSpeedValueLabel = it }
                            contentDisplay = ContentDisplay.GRAPHIC_ONLY
                            minWidth = 48.0; prefWidth = 48.0; maxWidth = 48.0
                            minHeight = 46.0; prefHeight = 46.0; maxHeight = 46.0
                            alignment = Pos.CENTER
                        },
                        button(null, Icons.SHUFFLE, "music-mode-icon music-icon-action") {
                            toggleShuffle()
                        }.also { fullShuffleButton = it }.apply { tooltip("Shuffle") },
                        button(null, Icons.REPEAT, "music-mode-icon music-icon-action") {
                            cycleRepeat()
                        }.also { fullRepeatButton = it }.apply { tooltip("Repeat") },
                        button(null, "M12 3a9 9 0 1 0 9 9h-2a7 7 0 1 1-7-7V3zm1-1v8l5 3 1-1.7-4-2.3V2h-2z", "music-mode-icon music-icon-action") {
                            fullSleepTimerButton?.let { showSleepTimerDialog(it) }
                        }.also { fullSleepTimerButton = it }.apply { tooltip("Sleep timer off") },
                        button(null, "M3 5h18v2H3V5zm0 6h18v2H3v-2zm0 6h12v2H3v-2z", "music-mode-icon music-icon-action") {
                            queueToggleSelector?.invoke()
                        }.apply { tooltip("Open queue") },
                    ).apply { alignment = Pos.CENTER },
                    HBox(10.0, fullElapsed, waveSeekControl(fullSeek, 420.0), fullRemaining).apply {
                        alignment = Pos.CENTER
                        maxWidth = Double.MAX_VALUE
                        fullElapsed.minWidth = 48.0; fullElapsed.prefWidth = 48.0
                        fullRemaining.minWidth = 54.0; fullRemaining.prefWidth = 54.0
                        HBox.setHgrow(children[1], Priority.ALWAYS)
                    },
                    HBox(22.0,
                        button(null, Icons.SKIP_PREVIOUS, "music-control-secondary") { previousTrack() }.apply {
                            setMinSize(48.0, 48.0); setPrefSize(48.0, 48.0); setMaxSize(48.0, 48.0)
                        },
                        fullPlayPause,
                        button(null, Icons.SKIP_NEXT, "music-control-secondary") { nextTrack() }.apply {
                            setMinSize(48.0, 48.0); setPrefSize(48.0, 48.0); setMaxSize(48.0, 48.0)
                        },
                    ).apply { alignment = Pos.CENTER },
                )
            }
            val lyricsHeader = HBox(12.0,
                VBox(3.0,
                    Label("LYRICS").apply { styleClass += "music-eyebrow" },
                    Label("Sing along").apply { styleClass += "music-lyrics-heading" },
                ),
                Region(),
                button(null, Icons.SEARCH, "music-mode-icon music-icon-action") {
                    searchLyricsManually()
                }.apply { tooltip("Search lyrics by title") },
                button(null, "M20 11a8 8 0 0 0-14.9-3H2l4-4 4 4H7.4A6 6 0 1 1 6 13H4a8 8 0 1 0 16-2z", "music-mode-icon music-icon-action") {
                    currentItem?.let { loadSyncedLyrics(it, forceRefresh = true) }
                }.apply { tooltip("Refresh lyrics") },
            ).apply {
                alignment = Pos.CENTER_LEFT
                HBox.setHgrow(children[1], Priority.ALWAYS)
            }
            lyricsPanel.apply {
                isVisible = true
                isManaged = true
                maxWidth = Double.MAX_VALUE
                minWidth = 0.0
                minHeight = 210.0
                prefHeight = 340.0
                maxHeight = Double.MAX_VALUE
                VBox.setVgrow(this, Priority.ALWAYS)
            }
            val rightColumn = VBox(16.0, trackDetails, lyricsHeader, lyricsPanel).apply {
                alignment = Pos.TOP_CENTER
                minWidth = 300.0
                prefWidth = 560.0
                maxWidth = Double.MAX_VALUE
                VBox.setVgrow(lyricsPanel, Priority.ALWAYS)
                HBox.setHgrow(this, Priority.ALWAYS)
            }
            children.addAll(art, rightColumn)
            widthProperty().addListener { _, _, width ->
                if (width.toDouble() <= 0.0) return@addListener
                val innerWidth = (width.toDouble() - 56.0 - 28.0).coerceAtLeast(500.0)
                val artSize = (innerWidth * 0.34).coerceIn(200.0, 340.0)
                art.minWidth = artSize; art.prefWidth = artSize; art.maxWidth = artSize
                art.minHeight = artSize; art.prefHeight = artSize; art.maxHeight = artSize
                fullArtwork.fitWidth = artSize
                fullArtwork.fitHeight = artSize
                art.clip = Rectangle(artSize, artSize).apply { arcWidth = 24.0; arcHeight = 24.0 }
                rightColumn.prefWidth = (innerWidth - artSize).coerceAtLeast(300.0)
            }
        }

        val discoverTab = button("Home", "M3 10.5 12 3l9 7.5V21h-6v-6H9v6H3z", "music-tab-active") { }
        val searchTab = button("Explore", Icons.SEARCH, "music-tab") { }
        val libraryTab = button("Your Space", Icons.HEART_OUTLINE, "music-tab") { }
        val playlistsTab = button("Playlists", "M4 5h16v2H4zm0 5h16v2H4zm0 5h11v2H4z", "music-tab") { }
        val historyTab = button("History", "M12 4a8 8 0 1 1-7.45 5.1H2l4-4 4 4H7a6 6 0 1 0 5-3V4zm-1 3h2v5l3 2-1 1.7-4-2.7z", "music-tab") { }
        val navNowTitle = Label("").apply {
            textProperty().bind(nowTitle.textProperty())
            styleClass += "music-nav-now-title"
            maxWidth = 132.0
        }
        val navNowArtist = Label("").apply {
            textProperty().bind(nowArtist.textProperty())
            styleClass += "music-nav-now-artist"
            maxWidth = 132.0
        }
        val nowPlayingTab = button("Now Playing", Icons.PLAY, "music-tab music-tab-now-playing") { }.apply {
            text = ""
            graphic = HBox(10.0, navNowArtwork, VBox(4.0, navNowTitle, navNowArtist)).apply {
                alignment = Pos.CENTER_LEFT
            }
            contentDisplay = ContentDisplay.GRAPHIC_ONLY
            alignment = Pos.CENTER_LEFT
            padding = Insets(8.0)
            minHeight = 60.0; prefHeight = 60.0; maxHeight = 60.0
            tooltip("Open the current track")
        }
        queueTabButton = button("Queue (0)", "M3 5h18v2H3V5zm0 6h18v2H3v-2zm0 6h12v2H3v-2z", "music-tab") { }
        val filtersTab = button("Filters", "M3 5h18M6 12h12M10 19h4", "music-tab") { }
        val navBar = VBox(9.0).apply {
            styleClass += "music-nav-rail"
            minWidth = 226.0
            prefWidth = 226.0
            maxWidth = 226.0
            padding = Insets(14.0, 12.0, 12.0, 16.0)
            val brand = HBox(10.0,
                Logo(38.0),
                VBox(3.0,
                    Label("ROAR MUSIC").apply { styleClass += "music-top-brand" },
                    Label("LISTEN YOUR WAY").apply { styleClass += "music-top-tagline" },
                ),
                musicBrandBars,
            ).apply { alignment = Pos.CENTER_LEFT }
            val browseLabel = Label("BROWSE").apply { styleClass += "music-nav-heading" }
            val spaceLabel = Label("YOUR SPACE").apply { styleClass += "music-nav-heading" }
            val spacer = Region()
            children.addAll(
                brand,
                browseLabel, discoverTab, searchTab,
                spaceLabel, libraryTab, playlistsTab, historyTab, queueTabButton, filtersTab,
                spacer, nowPlayingTab,
                Label("MADE FOR YOUR EARS").apply { styleClass += "music-sidebar-footnote"; isWrapText = true },
            )
            VBox.setVgrow(spacer, Priority.ALWAYS)
        }
        // The full navigation (branding, browse, library, filters and now playing) is
        // shown in place without its own scroll region, so every item is always visible.
        val navScroll = StackPane(navBar).apply {
            styleClass += "music-nav-scroll"
            alignment = Pos.TOP_LEFT
            minWidth = 226.0
            prefWidth = 226.0
            maxWidth = 226.0
            minHeight = 0.0
        }
        lateinit var scroll: ScrollPane
        lateinit var pageContent: HBox
        var dockRow: HBox? = null
        fun selectSection(section: String) {
            if (section != "queue") sectionBeforeQueue = section
            activeSection = section
            // Only animate the hero equalizer while a hero-bearing section is actually open.
            if (section == "discover" || section == "explore") {
                if (player?.isPlaying == true) heroVisualizerTimeline.play()
            } else {
                heroVisualizerTimeline.pause()
            }
            dockRow?.let {
                it.isVisible = section != "now-playing"
                it.isManaged = section != "now-playing"
            }
            sidebarNowPlaying.isVisible = section != "now-playing"
            sidebarNowPlaying.isManaged = section != "now-playing"
            // The expanded player is designed to occupy the available viewport, not a
            // vertically scrolling document. Other Music sections retain normal scrolling.
            // Keep the content at its natural size. The expanded player must not be
            // squeezed to fit a short viewport; allow scrolling when the window is small.
            scroll.isFitToHeight = false
            scroll.vbarPolicy = ScrollPane.ScrollBarPolicy.AS_NEEDED
            pageContent.padding = Insets(0.0)
            topBar.padding = Insets(6.0, 18.0, 4.0, 18.0)
            tabContent.children.setAll(when (section) {
                "search" -> searchView
                "explore" -> exploreView
                "library" -> libraryView.also { renderLibrary() }
                "playlists" -> playlistsView.also { renderPlaylists() }
                "history" -> historyView
                "queue" -> queueView.also { renderQueue() }
                "artist" -> artistView
                "filters" -> filtersView.also { renderFilters() }
                "now-playing" -> nowPlayingView
                else -> discoverView
            })
            // A restrained expressive entrance keeps navigation feeling responsive
            // without delaying section changes or touching playback state.
            sectionTransition?.stop()
            tabContent.opacity = 0.0
            tabContent.translateY = 9.0
            sectionTransition = Timeline(
                KeyFrame(Duration.ZERO,
                    KeyValue(tabContent.opacityProperty(), 0.0),
                    KeyValue(tabContent.translateYProperty(), 9.0),
                ),
                KeyFrame(Duration.millis(150.0),
                    KeyValue(tabContent.opacityProperty(), 1.0, Interpolator.EASE_OUT),
                    KeyValue(tabContent.translateYProperty(), 0.0, Interpolator.EASE_OUT),
                ),
            ).apply { playFromStart() }
            Platform.runLater { if (section == activeSection) scroll.vvalue = 0.0 }
            listOf(discoverTab, searchTab, libraryTab, playlistsTab, historyTab, nowPlayingTab, queueTabButton, filtersTab).forEach {
                it.styleClass.remove("music-tab-active")
                if (!it.styleClass.contains("music-tab")) it.styleClass.add("music-tab")
            }
            val selected = when (section) { "search", "explore", "artist" -> searchTab; "library" -> libraryTab; "playlists" -> playlistsTab; "history" -> historyTab; "now-playing" -> nowPlayingTab; "queue" -> queueTabButton; "filters" -> filtersTab; else -> discoverTab }
            selected.styleClass.remove("music-tab")
            if (!selected.styleClass.contains("music-tab-active")) selected.styleClass.add("music-tab-active")
        }
        sectionSelector = ::selectSection
        queueToggleSelector = { selectSection(if (activeSection == "queue") sectionBeforeQueue else "queue") }
        discoverTab.setOnAction { selectSection("discover") }
        searchTab.setOnAction { selectSection("explore") }
        libraryTab.setOnAction { selectSection("library") }
        playlistsTab.setOnAction { selectSection("playlists") }
        historyTab.setOnAction { selectSection("history") }
        nowPlayingTab.setOnAction { selectSection("now-playing") }
        queueTabButton.setOnAction { queueToggleSelector?.invoke() }
        sidebarQueueExpand.setOnAction { queueToggleSelector?.invoke() }
        filtersTab.setOnAction { selectSection("filters") }
        tabContent.children.setAll(discoverView)
        val contentColumn = VBox(20.0, statusLine, tabContent).apply {
            minWidth = 0.0
            padding = Insets(0.0, 0.0, 30.0, 0.0)
            VBox.setVgrow(tabContent, Priority.ALWAYS)
            maxWidth = Double.MAX_VALUE
        }
        // Keep Home / Explore / Library navigation stationary. Only the active
        // section's content scrolls, so the rail never disappears while browsing.
        scroll = ScrollPane(contentColumn).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "music-scroll"
            minHeight = 0.0
            HBox.setHgrow(this, Priority.ALWAYS)
        }
        pageContent = HBox(0.0, navScroll, scroll).apply {
            padding = Insets(0.0)
            minHeight = 0.0
            maxWidth = Double.MAX_VALUE
            alignment = Pos.TOP_LEFT
            HBox.setHgrow(scroll, Priority.ALWAYS)
        }
        rightRail.isVisible = false
        rightRail.isManaged = false
        renderHistory()
        renderRecent()
        renderLibrary()
        renderPlaylists()
        renderQueue()
        loadRecommendations()

        val artistLine = HBox(9.0, nowArtist, visualizer).apply {
            alignment = Pos.CENTER_LEFT
        }
        val artworkFrame = StackPane(artwork).apply {
            styleClass += "music-now-art"
            alignment = Pos.CENTER
            setMinSize(54.0, 54.0)
            setPrefSize(54.0, 54.0)
            setMaxSize(54.0, 54.0)
        }
        val playerInfo = HBox(12.0,
            artworkFrame,
            VBox(5.0, nowTitle, artistLine).apply {
                alignment = Pos.CENTER_LEFT
                maxWidth = Double.MAX_VALUE
                HBox.setHgrow(this, Priority.ALWAYS)
            },
        ).apply {
            alignment = Pos.CENTER_LEFT
            minWidth = 170.0
            prefWidth = 210.0
            maxWidth = 250.0
        }

        val shuffleButton = button(null, Icons.SHUFFLE, "music-mode-icon") { toggleShuffle() }.apply {
            tooltip("Shuffle queue"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        val repeatButton = button(null, Icons.REPEAT, "music-mode-icon") { cycleRepeat() }.apply {
            tooltip("Repeat: off"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        shuffleControl = shuffleButton
        repeatControl = repeatButton
        val sleepButton = button(null, "M12 3a9 9 0 1 0 9 9h-2a7 7 0 1 1-7-7V3zm1-1v8l5 3 1-1.7-4-2.3V2h-2z", "music-mode-icon") { dockSleepTimerButton?.let { showSleepTimerDialog(it) } }.apply {
            tooltip("Sleep timer · Off"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        dockSleepTimerButton = sleepButton
        val queueButton = button(null, "M3 5h18v2H3V5zm0 6h18v2H3v-2zm0 6h12v2H3v-2z", "music-mode-icon") { queueToggleSelector?.invoke() }.apply {
            tooltip("Toggle queue"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        val dockLike = button(null, Icons.HEART_OUTLINE, "music-like-button music-mode-icon") {
            currentItem?.let { toggleLiked(it) }
        }.apply {
            tooltip("Save to library")
            setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        dockLikeButton = dockLike
        val speedButton = button(null, "M12 8v4l3 2m6-2a9 9 0 1 1-18 0 9 9 0 0 1 18 0z", "music-mode-icon music-speed-button") {
            dockSpeedButton?.let { showPlaybackSpeedMenu(it) }
        }.apply {
            tooltip("Playback speed")
            graphic = speedGraphic(playbackRateLabel(playbackSpeed)) { dockSpeedValueLabel = it }
            contentDisplay = ContentDisplay.GRAPHIC_ONLY
            setMinSize(48.0, 34.0); setPrefSize(48.0, 34.0); setMaxSize(48.0, 34.0)
        }
        dockSpeedButton = speedButton
        val controls = HBox(9.0, dockLike, shuffleButton, previousButton, playPause, nextButton, repeatButton).apply {
            alignment = Pos.CENTER
            minHeight = 42.0
        }
        val volumeSlider = Slider(0.0, 100.0, volumePercent.toDouble()).apply {
            styleClass += "music-volume"
            minWidth = 78.0; prefWidth = 92.0; maxWidth = 105.0
            tooltip("Volume")
            valueProperty().addListener { _, _, value ->
                volumePercent = value.toInt()
                player?.setVolume(volumePercent)
            }
        }
        dockVolumeSlider = volumeSlider
        val timeline = HBox(12.0, elapsed, waveSeekControl(seek, 360.0), remaining).apply {
            alignment = Pos.CENTER
            elapsed.minWidth = 44.0; elapsed.prefWidth = 44.0
            remaining.minWidth = 50.0; remaining.prefWidth = 50.0
            HBox.setHgrow(children[1], Priority.ALWAYS)
        }
        val playerCenter = VBox(7.0, controls, timeline).apply {
            alignment = Pos.CENTER
            maxWidth = Double.MAX_VALUE
            HBox.setHgrow(this, Priority.ALWAYS)
        }
        val playerBalance = HBox(9.0, speedButton, queueButton, sleepButton, volumeSlider).apply {
            minWidth = 266.0
            prefWidth = 318.0
            maxWidth = 340.0
            alignment = Pos.CENTER_RIGHT
        }
        val playerDock = HBox(24.0, playerInfo, playerCenter, playerBalance).apply {
            styleClass += "music-player-dock"
            alignment = Pos.CENTER
            padding = Insets(12.0, 28.0, 12.0, 28.0)
            minHeight = 92.0
            prefHeight = 92.0
            maxHeight = 92.0
            minWidth = 0.0
            prefWidth = 1080.0
            maxWidth = 1080.0
            isVisible = true
            isManaged = true
            HBox.setHgrow(playerCenter, Priority.ALWAYS)
        }

        playerInfo.setOnMouseClicked { selectSection("now-playing") }
        playerInfo.cursor = Cursor.HAND
        // Keep the mini-player centred inside the usable content area, to the
        // right of the navigation rail. It must never sit over the Filters tab.
        fun setDockSpacerWidth(spacer: Region, width: Double) {
            val safeWidth = width.coerceAtLeast(0.0)
            spacer.minWidth = safeWidth
            spacer.prefWidth = safeWidth
            spacer.maxWidth = safeWidth
        }
        val dockLeftSpacer = Region()
        val dockRightSpacer = Region()
        dockRow = HBox(0.0, dockLeftSpacer, playerDock, dockRightSpacer).apply {
            minWidth = 0.0
            alignment = Pos.CENTER
        }
        fun updateDockCentering() {
            val available = ((dockRow?.width ?: 0.0) - navScroll.width).coerceAtLeast(760.0)
            val dockWidth = available.coerceAtMost(1080.0)
            playerDock.minWidth = dockWidth
            playerDock.prefWidth = dockWidth
            playerDock.maxWidth = dockWidth
            val spare = (available - dockWidth).coerceAtLeast(0.0) / 2.0
            setDockSpacerWidth(dockLeftSpacer, navScroll.width + spare)
            setDockSpacerWidth(dockRightSpacer, spare)
        }
        dockRow?.widthProperty()?.addListener { _, _, _ -> updateDockCentering() }
        navScroll.widthProperty().addListener { _, _, _ -> updateDockCentering() }
        // Insets belong to the outer layout so the top bar and dock never touch
        // the screen edges when the native title bar is hidden.
        val layout = VBox(7.0, topBar, pageContent, dockRow!!).apply {
            padding = Insets(0.0, 0.0, 0.0, 0.0)
            minHeight = 0.0
            VBox.setVgrow(pageContent, Priority.ALWAYS)
        }
        updateDockCentering()
        topBar.minHeight = 76.0
        topBar.prefHeight = 76.0
        topBar.maxHeight = 76.0
        playerDock.minHeight = 92.0
        playerDock.prefHeight = 92.0
        playerDock.maxHeight = 92.0
        children.setAll(layout)
        recommendationRefreshTimeline.play()
        updateHomeExploreButton()
        javafx.application.Platform.runLater { drawHeroWave() }
        Theme.onChange { updateHomeExploreButton(); drawHeroWave() }

        // Rehydrate the last listening context without silently starting audio.
        // The mini-player is immediately useful after relaunch; Play resolves a
        // fresh stream URL instead of trying to reuse an expired one.
        MusicHistory.all().firstOrNull()?.asSearchItem()?.takeIf { MusicLibrary.isVisible(it) }?.let { lastPlayed ->
            currentItem = lastPlayed
            queueIndex = queue.indexOfFirst { it.url == lastPlayed.url }
            if (queueIndex < 0) {
                queue.add(0, lastPlayed)
                queueIndex = 0
            }
            nowTitle.text = lastPlayed.title
            nowArtist.text = lastPlayed.uploader
            playerQuality.text = "Last played"
            fullLikeButton?.graphic = icon(if (MusicLibrary.contains(lastPlayed.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 20.0)
            dockLikeButton?.graphic = icon(if (MusicLibrary.contains(lastPlayed.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 18.0)
            Images.load(artwork, lastPlayed.thumbnailUrl, 62.0, 62.0)
            Images.load(fullArtwork, lastPlayed.thumbnailUrl, 800.0, 800.0)
            Images.load(sidebarArtwork, lastPlayed.thumbnailUrl, 188.0, 188.0)
            Images.load(navNowArtwork, lastPlayed.thumbnailUrl, 42.0, 42.0)
            playPause.isDisable = false
            fullPlayPause.isDisable = false
            previousButton.isDisable = false
            nextButton.isDisable = false
            renderQueue()
            loadSyncedLyrics(lastPlayed)
        }
    }

    private fun search() {
        val query = searchField.text?.trim().orEmpty()
        if (query.length < 2) {
            status.text = "Type at least two characters to search."
            return
        }
        val generation = searchGeneration.incrementAndGet()
        sectionSelector?.invoke("search")
        showLoading("Searching YouTube Music…")
        results.children.clear()
        searchArtistCollections.children.clear()
        searchAlbumCollections.children.clear()
        searchPlaylistCollections.children.clear()
        listOf(searchArtistsSection, searchAlbumsSection, searchPlaylistsSection).forEach {
            it?.isVisible = false
            it?.isManaged = false
        }
        resultCount.text = ""
        searchWorker.submit {
            try {
                if (disposed || generation != searchGeneration.get()) return@submit
                val found = MusicExtractor.search(query).filter { MusicLibrary.isVisible(it) }
                val artists = runCatching { MusicExtractor.searchCollections(query, MusicExtractor.CollectionKind.ARTIST) }.getOrDefault(emptyList())
                val albums = runCatching { MusicExtractor.searchCollections(query, MusicExtractor.CollectionKind.ALBUM) }.getOrDefault(emptyList())
                val playlists = runCatching { MusicExtractor.searchCollections(query, MusicExtractor.CollectionKind.PLAYLIST) }.getOrDefault(emptyList())
                Platform.runLater {
                    if (disposed || generation != searchGeneration.get()) return@runLater
                    if (found.isEmpty()) results.children.setAll(emptySearchState())
                    else {
                        results.children.setAll(found.mapIndexed { index, item -> resultRow(index + 1, item, found) })
                        prefetchItems(found.take(3))
                    }
                    searchArtistCollections.children.setAll(artists.take(10).map { collectionCard(it) })
                    searchAlbumCollections.children.setAll(albums.take(10).map { collectionCard(it) })
                    searchPlaylistCollections.children.setAll(playlists.take(10).map { collectionCard(it) })
                    searchHasArtists = artists.isNotEmpty()
                    searchHasAlbums = albums.isNotEmpty()
                    searchHasPlaylists = playlists.isNotEmpty()
                    searchFilters?.let { it.isVisible = true; it.isManaged = true }
                    applySearchFilter()
                    resultCount.text = "${found.size} songs · ${artists.size} artists · ${albums.size} albums · ${playlists.size} playlists"
                    hideLoading(if (found.isEmpty() && artists.isEmpty() && albums.isEmpty() && playlists.isEmpty()) "No results found. Try another search." else " ")
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (disposed || generation != searchGeneration.get()) return@runLater
                    hideLoading("Search failed: ${error.message ?: error.javaClass.simpleName}")
                    results.children.clear()
                    resultCount.text = ""
                }
            }
        }
    }
 
    /** Shows only the result kind chosen in the Songs / Artists / Albums / Playlists filter. */
    private fun applySearchFilter() {
        val kind = searchFilter
        val showSongs = kind == "all" || kind == "songs"
        results.isVisible = showSongs; results.isManaged = showSongs
        searchArtistsSection?.let {
            val show = searchHasArtists && (kind == "all" || kind == "artists")
            it.isVisible = show; it.isManaged = show
        }
        searchAlbumsSection?.let {
            val show = searchHasAlbums && (kind == "all" || kind == "albums")
            it.isVisible = show; it.isManaged = show
        }
        searchPlaylistsSection?.let {
            val show = searchHasPlaylists && (kind == "all" || kind == "playlists")
            it.isVisible = show; it.isManaged = show
        }
    }

    private fun renderHistory() {
        val entries = MusicHistory.all().filter { MusicLibrary.isVisible(it.asSearchItem()) }
        val sorted = when (historySortMode) {
            "Most played" -> entries.sortedWith(compareByDescending<MusicHistory.Entry> { it.playCount }.thenByDescending { it.lastPlayed })
            "A–Z" -> entries.sortedBy { it.title.lowercase() }
            else -> entries
        }
        historyTracks.children.setAll(
            if (sorted.isEmpty()) listOf(musicEmpty("No listening history yet", "Songs you play will appear here."))
            else sorted.mapIndexed { index, entry -> resultRow(index + 1, entry.asSearchItem(), sorted.map { it.asSearchItem() }) },
        )
    }

    private fun renderPlaylists() {
        renderSpaceShortcuts()
        val all = MusicLibrary.playlists()
        val active = selectedPlaylistId?.let { id -> all.firstOrNull { it.id == id } }
        playlistRows.isVisible = active == null
        playlistRows.isManaged = active == null
        playlistDetail.isVisible = active != null
        playlistDetail.isManaged = active != null
        if (active != null) {
            playlistTitleLabel.text = active.name
            playlistTracks.children.setAll(
                if (active.tracks.isEmpty()) listOf(musicEmpty("This playlist is empty", "Add songs from search, Explore or recommendations using a track's three-dot menu."))
                else active.tracks.mapIndexed { index, item -> resultRow(index + 1, item, active.tracks, active.id) },
            )
        } else {
            playlistRows.children.setAll(
                if (all.isEmpty()) listOf(musicEmpty("Create your first playlist", "Build collections for every mood, moment or genre."))
                else all.map { playlist ->
                    val cover = ImageView().apply {
                        fitWidth = 82.0; fitHeight = 82.0; isPreserveRatio = false; isSmooth = true
                        playlist.tracks.firstOrNull()?.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { Images.load(this, it, 82.0, 82.0) }
                    }
                    val details = VBox(5.0,
                        Label(playlist.name).apply { styleClass += "music-track-title" },
                        Label("${playlist.tracks.size} songs").apply { styleClass += "music-track-artist" },
                    ).apply { HBox.setHgrow(this, Priority.ALWAYS) }
                    HBox(12.0, cover, details,
                        button("Open", null, "music-mode-button") { selectedPlaylistId = playlist.id; renderPlaylists() },
                        button("Play", null, "music-mode-button") { playPlaylist(playlist.id) },
                    ).apply {
                        styleClass += "music-playlist-row"
                        alignment = Pos.CENTER_LEFT
                        padding = Insets(10.0, 14.0, 10.0, 14.0)
                    }
                },
            )
        }
    }

    private fun createPlaylistDialog(initialTrack: MusicExtractor.SearchItem? = null) {
        val name = TextInputDialog().apply {
            title = "New playlist"
            headerText = "Create a music playlist"
            contentText = "Playlist name:"
        }.showAndWait().orElse("").trim()
        if (name.isBlank()) return
        val playlist = MusicLibrary.createPlaylist(name)
        if (playlist == null) {
            Toasts.show("A playlist with that name already exists")
            return
        }
        selectedPlaylistId = playlist.id
        initialTrack?.let { MusicLibrary.addToPlaylist(playlist.id, it) }
        renderPlaylists()
        Toasts.show(if (initialTrack == null) "Playlist created · ${playlist.name}" else "Created playlist and added song")
    }

    private fun renameSelectedPlaylistDialog() {
        val playlist = selectedPlaylistId?.let { id -> MusicLibrary.playlists().firstOrNull { it.id == id } } ?: return
        val name = TextInputDialog(playlist.name).apply {
            title = "Rename playlist"
            headerText = "Choose a new playlist name"
            contentText = "Playlist name:"
        }.showAndWait().orElse("").trim()
        if (name.isBlank()) return
        if (!MusicLibrary.renamePlaylist(playlist.id, name)) {
            Toasts.show("That playlist name is already in use")
            return
        }
        renderPlaylists()
        Toasts.show("Playlist renamed")
    }

    private fun deleteSelectedPlaylist() {
        val playlist = selectedPlaylistId?.let { id -> MusicLibrary.playlists().firstOrNull { it.id == id } } ?: return
        val confirmed = Alert(Alert.AlertType.CONFIRMATION).apply {
            title = "Delete playlist"
            headerText = "Delete ${playlist.name}?"
            contentText = "This removes the playlist and its saved list of songs. It won't delete your liked songs or listening history."
        }.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK
        if (!confirmed) return
        MusicLibrary.deletePlaylist(playlist.id)
        selectedPlaylistId = null
        renderPlaylists()
        Toasts.show("Playlist deleted")
    }

    private fun playPlaylist(id: String, shuffle: Boolean = false) {
        val playlist = MusicLibrary.playlists().firstOrNull { it.id == id } ?: return
        val tracks = playlist.tracks.filter { MusicLibrary.isVisible(it) }
        if (tracks.isEmpty()) {
            Toasts.show("This playlist has no playable songs")
            return
        }
        val playbackOrder = if (shuffle) tracks.shuffled() else tracks
        play(playbackOrder.first(), playbackOrder)
    }

    private fun playSelectedPlaylist(shuffle: Boolean = false) {
        selectedPlaylistId?.let { playPlaylist(it, shuffle) }
    }

    private fun spaceShortcut(
        title: String,
        subtitle: String,
        thumbnailUrl: String,
        fallbackIcon: String,
        action: () -> Unit,
    ): VBox {
        val art = StackPane().apply {
            styleClass += "music-space-shortcut-art"
            minWidth = 86.0; prefWidth = 86.0; maxWidth = 86.0
            minHeight = 86.0; prefHeight = 86.0; maxHeight = 86.0
        }
        if (thumbnailUrl.isNotBlank()) {
            val image = ImageView().apply {
                fitWidth = 86.0; fitHeight = 86.0
                isPreserveRatio = false; isSmooth = true; isCache = true
            }
            Images.load(image, thumbnailUrl, 172.0, 172.0)
            art.children.add(image)
        } else {
            art.children.add(icon(fallbackIcon, 28.0))
        }
        return VBox(8.0,
            art,
            Label(title).apply { styleClass += "music-space-shortcut-title"; maxWidth = 176.0; isWrapText = false },
            Label(subtitle).apply { styleClass += "music-space-shortcut-subtitle"; maxWidth = 176.0 },
        ).apply {
            styleClass += "music-space-shortcut"
            minWidth = 176.0; prefWidth = 176.0; maxWidth = 176.0
            cursor = Cursor.HAND
            setOnMouseClicked { action() }
        }
    }

    private fun renderSpaceShortcuts() {
        val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
        val recent = MusicHistory.all().filter { MusicLibrary.isVisible(it.asSearchItem()) }
        val playlists = MusicLibrary.playlists()
        val offline = MusicLibrary.downloaded()
        spaceShortcutCards.children.setAll(
            spaceShortcut("Liked songs", "${liked.size} saved tracks", liked.firstOrNull()?.thumbnailUrl.orEmpty(), Icons.HEART_FILLED) {
                if (liked.isNotEmpty()) play(liked.first(), liked) else Toasts.show("Like a song to start your collection")
            },
            spaceShortcut("Recently played", "${recent.size} tracks in history", recent.firstOrNull()?.thumbnailUrl.orEmpty(), Icons.PLAY) {
                if (recent.isNotEmpty()) play(recent.first().asSearchItem(), recent.map { it.asSearchItem() })
                else sectionSelector?.invoke("history")
            },
            spaceShortcut("Playlists", "${playlists.size} collections", playlists.firstOrNull()?.tracks?.firstOrNull()?.thumbnailUrl.orEmpty(), Icons.HEART_OUTLINE) {
                sectionSelector?.invoke("playlists")
            },
            spaceShortcut("Downloads", "${offline.size} available offline", offline.firstOrNull()?.thumbnailUrl.orEmpty(), Icons.DOWNLOAD) {
                if (offline.isNotEmpty()) play(offline.first(), offline) else Toasts.show("No offline music yet")
            },
        )
    }

    private fun renderLibrary() {
        renderSpaceShortcuts()
        val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
        libraryTracks.children.setAll(
            if (liked.isEmpty()) listOf(musicEmpty("Your library is waiting", "Tap the heart beside a track to save it here."))
            else liked.mapIndexed { index, item -> resultRow(index + 1, item, liked) },
        )
        val offline = MusicLibrary.downloaded()
        downloadedTracks.children.setAll(
            if (offline.isEmpty()) listOf(musicEmpty("No offline music yet", "Open a song's menu and choose Download for offline listening."))
            else offline.mapIndexed { index, item -> resultRow(index + 1, item, offline) },
        )
    }

    private fun toggleLiked(item: MusicExtractor.SearchItem, sourceButton: Button? = null) {
        val added = MusicLibrary.toggle(item)
        sourceButton?.let { animateLiquidHeart(it, added, 18.0) }
        if (currentItem?.url == item.url) {
            fullLikeButton?.let { animateLiquidHeart(it, added, 20.0) }
            dockLikeButton?.let { animateLiquidHeart(it, added, 18.0) }
        }
        renderLibrary()
        loadRecommendations()
        Toasts.show(if (added) "Saved to your library" else "Removed from your library")
    }

    /** A quick glassy pulse with an expanding, fading rim when a track is liked. */
    private fun animateLiquidHeart(button: Button, liked: Boolean, iconSize: Double) {
        val heart = icon(if (liked) Icons.HEART_FILLED else Icons.HEART_OUTLINE, iconSize)
        if (!liked) {
            button.graphic = heart
            button.scaleX = 1.0
            button.scaleY = 1.0
            return
        }
        val rim = Circle(iconSize * 0.46).apply {
            fill = Color.TRANSPARENT
            stroke = Color.web("#ff78a5")
            strokeWidth = 1.5
            opacity = 0.0
            isMouseTransparent = true
        }
        button.graphic = StackPane(rim, heart).apply {
            alignment = Pos.CENTER
            minWidth = 30.0; prefWidth = 30.0; maxWidth = 30.0
            minHeight = 30.0; prefHeight = 30.0; maxHeight = 30.0
        }
        heart.scaleX = 0.62
        heart.scaleY = 0.62
        rim.scaleX = 0.35
        rim.scaleY = 0.35
        val pulse = Timeline(
            KeyFrame(Duration.ZERO,
                KeyValue(heart.scaleXProperty(), 0.62),
                KeyValue(heart.scaleYProperty(), 0.62),
                KeyValue(rim.scaleXProperty(), 0.35),
                KeyValue(rim.scaleYProperty(), 0.35),
                KeyValue(rim.opacityProperty(), 0.72),
            ),
            KeyFrame(Duration.millis(125.0),
                KeyValue(heart.scaleXProperty(), 1.28),
                KeyValue(heart.scaleYProperty(), 1.28),
                KeyValue(rim.scaleXProperty(), 1.25),
                KeyValue(rim.scaleYProperty(), 1.25),
                KeyValue(rim.opacityProperty(), 0.38),
            ),
            KeyFrame(Duration.millis(245.0),
                KeyValue(heart.scaleXProperty(), 0.94),
                KeyValue(heart.scaleYProperty(), 0.94),
                KeyValue(rim.scaleXProperty(), 1.8),
                KeyValue(rim.scaleYProperty(), 1.8),
                KeyValue(rim.opacityProperty(), 0.0),
            ),
            KeyFrame(Duration.millis(360.0),
                KeyValue(heart.scaleXProperty(), 1.0),
                KeyValue(heart.scaleYProperty(), 1.0),
            ),
        )
        pulse.playFromStart()
    }

    /** Keeps the hero's Explore button readable on bright and dark accent colours alike. */
    private fun updateHomeExploreButton() {
        val b = homeExploreButton ?: return
        val c = runCatching { javafx.scene.paint.Color.web(Theme.accent) }.getOrNull() ?: return
        val luma = 0.299 * c.red + 0.587 * c.green + 0.114 * c.blue
        val ink = if (luma > 0.6) "#101014" else "#ffffff"
        b.style = "-fx-background-color: ${Theme.accent}; -fx-text-fill: $ink; -fx-font-weight: 700;"
    }

    private fun renderRecent() {
        val entries = MusicHistory.all().filter { MusicLibrary.isVisible(it.asSearchItem()) }.take(6)
        val items = entries.map { it.asSearchItem() }
        recentTracks.children.setAll(
            if (entries.isEmpty()) listOf(musicEmpty("Nothing played yet", "Start a song and your recent tracks will show here."))
            else items.mapIndexed { index, item -> resultRow(index + 1, item, items) },
        )
        // JavaFX nodes can have only one parent. Build separate rows for Explore
        // instead of reusing the Home container's children.
        exploreRecentTracks.children.setAll(
            if (entries.isEmpty()) listOf(musicEmpty("Nothing played yet", "Start a song and your recent tracks will show here."))
            else items.mapIndexed { index, item -> resultRow(index + 1, item, items) },
        )
        spaceRecentTracks.children.setAll(
            if (entries.isEmpty()) listOf(musicEmpty("Your listening starts here", "Play something and it will be waiting here next time."))
            else items.mapIndexed { index, item -> resultRow(index + 1, item, items) },
        )
        renderSpaceShortcuts()
    }

    private fun musicEmpty(title: String, subtitle: String): VBox = VBox(8.0,
        Label(title).apply { styleClass += "music-empty-title" },
        Label(subtitle).apply { styleClass += "music-empty-copy" },
    ).apply {
        styleClass += "music-empty-state"
        alignment = Pos.CENTER_LEFT
        padding = Insets(20.0, 18.0, 20.0, 18.0)
    }

    private fun loadRecommendations() {
        val history = MusicHistory.all()
        val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
        val seed = currentItem ?: history.firstOrNull()?.asSearchItem() ?: liked.firstOrNull()
        val seeds = (listOfNotNull(currentItem) + history.take(4).map { it.asSearchItem() } + liked.take(2))
            .distinctBy { it.url }.take(3)
        val artists = (MusicHistory.topArtists(4) + liked.take(5).map { it.uploader })
            .map { it.trim() }
            .filter { it.isNotBlank() && !MusicLibrary.isArtistBlocked(it) }
            .distinctBy { it.lowercase() }
            .take(2)
        val generation = recommendationGeneration.incrementAndGet()

        fun renderSnapshot(snapshot: MusicRecommendationSnapshot) {
            fun renderCards(row: HBox, items: List<MusicExtractor.SearchItem>, emptyTitle: String, emptyCopy: String) {
                row.children.setAll(
                    if (items.isEmpty()) listOf(musicEmpty(emptyTitle, emptyCopy))
                    else items.take(10).map { recommendationCard(it) },
                )
                // Warm the first two picks so the top card starts near-instantly.
                if (row === recommendationTracks) items.take(2).forEach(::warm)
            }
            renderCards(recommendationTracks, snapshot.personalised.take(10),
                "Your mix is taking shape", "Play or like a few tracks to build recommendations around your taste.")
            renderCards(exploreRecommendationTracks, snapshot.personalised.drop(8).ifEmpty { snapshot.personalised }.take(10),
                "Nothing picked yet", "Your personalised discoveries will appear here.")
            renderCards(homeArtistMixTracks, snapshot.artistMix,
                "Your artist mix is warming up", "Play a few songs and we'll find more from artists you enjoy.")
            renderCards(homeTrendingTracks, snapshot.trending,
                "Charts are unavailable", "Try again later or search for a track.")
            renderCards(homeFreshTracks, snapshot.fresh,
                "No fresh releases found", "Explore a genre or search for a new release.")
            renderCards(exploreTrendingTracks, snapshot.trending,
                "Charts are unavailable", "Try again later or search for a track.")
            renderCards(exploreFreshTracks, snapshot.fresh,
                "No fresh releases found", "Explore a genre or search for a new release.")
        }

        // Stale-while-revalidate: show the last good shelves immediately, then refresh
        // in the background. MusicExtractor also keeps short-lived query/related caches.
        val cached = MusicRecommendationCache.snapshot
        if (cached != null) {
            renderSnapshot(cached)
        } else {
            listOf(
                recommendationTracks, exploreRecommendationTracks, homeArtistMixTracks,
                homeTrendingTracks, homeFreshTracks, exploreTrendingTracks, exploreFreshTracks,
            ).forEach { row -> row.children.setAll(List(5) { recommendationSkeletonCard() }) }
        }
        if (cached != null && cached.seedUrl == seed?.url && System.currentTimeMillis() - cached.updatedAt < 3 * 60_000L) return

        recommendationWorker.submit {
            try {
                if (disposed || generation != recommendationGeneration.get()) return@submit

                // Keep the first paint quick: one related feed, two artist lookups,
                // and the two discovery shelves run concurrently instead of serially.
                val relatedFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                    seeds.firstOrNull()?.let { item ->
                        runCatching { MusicExtractor.relatedTracks(item.url) }.getOrDefault(emptyList())
                            .filter { MusicLibrary.isVisible(it) }
                            .map { MusicRecommendationEngine.Candidate(it, 100) }
                    }.orEmpty()
                }
                val artistFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                    artists.flatMap { artist ->
                        runCatching { MusicExtractor.search("$artist songs", includeSecondPage = false) }.getOrDefault(emptyList())
                            .filter { MusicLibrary.isVisible(it) }
                    }.distinctBy { it.url }
                }
                val trendingFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                    runCatching { MusicExtractor.search("trending songs", includeSecondPage = false) }.getOrDefault(emptyList())
                        .filter { MusicLibrary.isVisible(it) }
                }
                val freshFuture = java.util.concurrent.CompletableFuture.supplyAsync {
                    runCatching { MusicExtractor.search("new music releases", includeSecondPage = false) }.getOrDefault(emptyList())
                        .filter { MusicLibrary.isVisible(it) }
                }

                val related = relatedFuture.join()
                val artistTracksFound = artistFuture.join()
                val trending = trendingFuture.join()
                val fresh = freshFuture.join()
                if (disposed || generation != recommendationGeneration.get()) return@submit

                val pool = buildList {
                    addAll(related)
                    artistTracksFound.forEach { add(MusicRecommendationEngine.Candidate(it, 82)) }
                    trending.forEach { add(MusicRecommendationEngine.Candidate(it, 66)) }
                    fresh.forEach { add(MusicRecommendationEngine.Candidate(it, 72)) }
                }.filter { candidate ->
                    val duration = candidate.item.durationSeconds
                    duration == 0L || duration in 45L..1800L
                }
                val ranked = MusicRecommendationEngine.rank(
                    candidates = pool,
                    history = history,
                    liked = liked,
                    seed = seed,
                    blockedArtists = MusicLibrary.blockedArtists(),
                    limit = 24,
                ).filter { MusicLibrary.isVisible(it) }

                val artistMix = artistTracksFound
                    .filter { item -> ranked.any { it.url == item.url } || item.url !in history.take(12).map { it.url }.toSet() }
                    .take(12)
                val snapshot = MusicRecommendationSnapshot(
                    personalised = ranked,
                    artistMix = artistMix,
                    trending = trending.distinctBy { it.url }.take(12),
                    fresh = fresh.distinctBy { it.url }.take(12),
                    seedUrl = seed?.url,
                )
                MusicRecommendationCache.snapshot = snapshot

                Platform.runLater {
                    if (disposed || generation != recommendationGeneration.get()) return@runLater
                    renderSnapshot(snapshot)
                    prefetchItems(ranked.take(2))
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (!disposed && generation == recommendationGeneration.get() && cached == null) {
                        val message = error.message?.take(100)?.takeIf { it.isNotBlank() }
                            ?: "Check your connection or search for a song directly."
                        listOf(
                            recommendationTracks, exploreRecommendationTracks, homeArtistMixTracks,
                            homeTrendingTracks, homeFreshTracks, exploreTrendingTracks, exploreFreshTracks,
                        ).forEach { it.children.setAll(musicEmpty("Music discovery is unavailable", message)) }
                    }
                }
            }
        }
    }

    private fun recommendationSkeletonCard(coverSize: Double = 144.0): VBox {
        val cardWidth = coverSize + 20.0
        val cover = Region().apply {
            styleClass += "music-card-skeleton"
            minWidth = coverSize
            prefWidth = coverSize
            maxWidth = coverSize
            minHeight = coverSize
            prefHeight = coverSize
            maxHeight = coverSize
        }
        val title = Region().apply {
            styleClass += "music-card-skeleton-line"
            minWidth = 126.0
            prefWidth = 126.0
            minHeight = 10.0
            maxHeight = 10.0
        }
        val artist = Region().apply {
            styleClass += "music-card-skeleton-line"
            minWidth = 88.0
            prefWidth = 88.0
            minHeight = 8.0
            maxHeight = 8.0
        }
        return VBox(9.0, cover, title, artist).apply {
            minWidth = cardWidth
            prefWidth = cardWidth
            maxWidth = cardWidth
            styleClass += "music-recommendation-card"
        }
    }

    private fun recommendationCard(item: MusicExtractor.SearchItem, coverSize: Double = 144.0): VBox {
        val cardWidth = coverSize + 20.0
        val corner = (coverSize * 0.14).coerceAtLeast(18.0)
        val coverImage = ImageView().apply {
            fitWidth = coverSize
            fitHeight = coverSize
            isPreserveRatio = false
            isSmooth = true
            clip = Rectangle(coverSize, coverSize).apply { arcWidth = corner; arcHeight = corner }
            Images.load(this, item.thumbnailUrl, coverSize, coverSize)
        }
        val cover = StackPane(coverImage).apply {
            styleClass += "music-recommendation-cover"
            minWidth = coverSize
            prefWidth = coverSize
            maxWidth = coverSize
            minHeight = coverSize
            prefHeight = coverSize
            maxHeight = coverSize
            clip = Rectangle(coverSize, coverSize).apply { arcWidth = corner; arcHeight = corner }
        }
        val playButton = button(null, Icons.PLAY, "music-card-play") { play(item) }.apply {
            tooltip("Play recommended track")
            setMinSize(34.0, 34.0)
            setPrefSize(34.0, 34.0)
            setMaxSize(34.0, 34.0)
            alignment = Pos.CENTER
            padding = Insets(0.0)
            graphic = icon(Icons.PLAY, 15.0)
        }
        val addQueueButton = button(null, Icons.ADD, "music-queue-add") { addToQueue(item) }.apply {
            tooltip("Add to queue")
            setMinSize(34.0, 34.0)
            setPrefSize(34.0, 34.0)
            setMaxSize(34.0, 34.0)
            alignment = Pos.CENTER
            padding = Insets(0.0)
            graphic = icon(Icons.ADD, 16.0)
        }
        val coverActions = HBox(7.0, addQueueButton, playButton).apply {
            alignment = Pos.CENTER_RIGHT
            maxWidth = 75.0
            maxHeight = 34.0
        }
        cover.children.add(coverActions)
        StackPane.setAlignment(coverActions, Pos.BOTTOM_RIGHT)
        val title = Label(item.title).apply {
            styleClass += "music-card-title"
            maxWidth = coverSize
            isWrapText = true
            maxHeight = 34.0
        }
        val artist = Label(item.uploader.ifBlank { "Unknown artist" }).apply {
            styleClass += "music-card-artist"
            maxWidth = coverSize
            isWrapText = false
            cursor = Cursor.HAND
            setOnMouseClicked { event -> event.consume(); openArtist(item.uploader) }
        }
        val more = cardMenuButton { anchor -> showMusicTrackMenu(anchor, item) }
        cover.children += more
        StackPane.setAlignment(more, Pos.TOP_RIGHT)
        StackPane.setMargin(more, Insets(7.0))
        return VBox(8.0, cover, title, artist).apply {
            minWidth = cardWidth
            prefWidth = cardWidth
            maxWidth = cardWidth
            styleClass += "music-recommendation-card"
            cursor = Cursor.HAND
            setOnMouseEntered { warm(item) }
            // The whole recommendation card plays the track. Keep nested controls
            // independent so queue, more-menu and artist actions still work.
            addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED) { event ->
                if (event.button == MouseButton.PRIMARY) {
                    var target = event.pickResult?.intersectedNode ?: (event.target as? Node)
                    var handledByChildControl = false
                    while (target != null && target !== this) {
                        if (target is Button || target === artist) {
                            handledByChildControl = true
                            break
                        }
                        target = target.parent
                    }
                    if (!handledByChildControl) {
                        event.consume()
                        play(item)
                    }
                }
            }
        }
    }

    private fun collectionCard(item: MusicExtractor.CollectionItem): VBox {
        val cover = ImageView().apply {
            fitWidth = 64.0
            fitHeight = 64.0
            isPreserveRatio = false
            isSmooth = true
            isCache = true
        }
        if (item.thumbnailUrl.isNotBlank()) Images.load(cover, item.thumbnailUrl, 160.0, 160.0)
        val subtitle = when (item.kind) {
            MusicExtractor.CollectionKind.ARTIST -> "Artist"
            MusicExtractor.CollectionKind.ALBUM -> listOfNotNull("Album", item.creator.takeIf { it.isNotBlank() }).joinToString(" · ")
            MusicExtractor.CollectionKind.PLAYLIST -> listOfNotNull("Playlist", item.creator.takeIf { it.isNotBlank() }).joinToString(" · ")
        }
        return VBox(7.0,
            StackPane(cover).apply {
                styleClass += "music-collection-cover"
                setMinSize(64.0, 64.0); setPrefSize(64.0, 64.0); setMaxSize(64.0, 64.0)
            },
            Label(item.title).apply { styleClass += "music-card-title"; maxWidth = 142.0; isWrapText = false; textOverrun = javafx.scene.control.OverrunStyle.ELLIPSIS },
            Label(subtitle).apply { styleClass += "music-card-artist"; maxWidth = 142.0 },
        ).apply {
            styleClass += "music-collection-card"
            minWidth = 150.0; prefWidth = 150.0; maxWidth = 150.0
            alignment = Pos.CENTER_LEFT
            cursor = Cursor.HAND
            setOnMouseClicked { openCollection(item) }
        }
    }

    private fun openCollection(item: MusicExtractor.CollectionItem) {
        if (item.kind == MusicExtractor.CollectionKind.ARTIST) {
            openArtist(item.title)
            return
        }
        activeArtist = item.title
        artistTitleLabel?.text = item.title
        artistAvatarView?.let { view ->
            view.image = null
            if (item.thumbnailUrl.isNotBlank()) Images.load(view, item.thumbnailUrl, 136.0, 136.0)
        }
        artistBlockButton?.isVisible = false
        artistBlockButton?.isManaged = false
        sectionSelector?.invoke("artist")
        val generation = artistGeneration.incrementAndGet()
        artistTracks.children.setAll(musicEmpty("Loading ${item.kind.name.lowercase()}…", "Fetching the tracks from YouTube Music."))
        searchWorker.submit {
            val tracks = runCatching { MusicExtractor.collectionTracks(item) }
                .getOrDefault(emptyList())
                .filter { MusicLibrary.isVisible(it) }
            Platform.runLater {
                if (disposed || generation != artistGeneration.get() || activeArtist != item.title) return@runLater
                artistTracks.children.setAll(
                    if (tracks.isEmpty()) listOf(musicEmpty("No tracks available", "This collection may be private, unavailable or temporarily blocked."))
                    else tracks.mapIndexed { index, track -> resultRow(index + 1, track, tracks) },
                )
            }
        }
    }

    private fun emptySearchState(): VBox = VBox(10.0,
        icon(Icons.SEARCH, 30.0).apply { styleClass += "music-empty-icon" },
        Label("No tracks found").apply { styleClass += "music-empty-title" },
        Label("Try another song or artist.").apply { styleClass += "music-empty-copy" },
    ).apply {
        styleClass += "music-empty-state"
        alignment = Pos.CENTER
        padding = Insets(44.0, 24.0, 44.0, 24.0)
    }

    private fun resultRow(number: Int, item: MusicExtractor.SearchItem, queueItems: List<MusicExtractor.SearchItem>? = null, playlistId: String? = null): HBox {
        val index = Label(number.toString()).apply { styleClass += "music-track-number" }
        val cover = ImageView().apply {
            fitWidth = 48.0
            fitHeight = 48.0
            isPreserveRatio = false
            isSmooth = true
            Images.load(this, item.thumbnailUrl, 48.0, 48.0)
        }
        val title = Label(item.title).apply {
            styleClass += "music-track-title"
            isWrapText = false
            maxWidth = Double.MAX_VALUE
        }
        val details = Label(item.uploader.ifBlank { "Unknown artist" }).apply {
            styleClass += "music-track-artist"
            isWrapText = false
            cursor = Cursor.HAND
            setOnMouseClicked { event -> event.consume(); openArtist(item.uploader) }
        }
        val text = VBox(5.0, title, details).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(this, Priority.ALWAYS)
        }
        val length = Label(if (item.durationSeconds > 0) duration(item.durationSeconds) else "—")
            .apply { styleClass += "music-track-duration" }
        lateinit var like: Button
        like = button(null, null, "music-like-button") { toggleLiked(item, like) }.apply {
            graphic = icon(if (MusicLibrary.contains(item.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 18.0)
            tooltip(if (MusicLibrary.contains(item.url)) "Remove from library" else "Save to library")
            setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
        }
        val addQueue = button(null, Icons.ADD, "music-queue-add") { addToQueue(item) }.apply {
            tooltip("Add to queue")
            setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
            alignment = Pos.CENTER; padding = Insets(0.0)
        }
        val play = button(null, Icons.PLAY, "music-row-play") { play(item, queueItems) }.apply {
            tooltip("Play ${item.title}")
            setMinSize(36.0, 36.0)
            setPrefSize(36.0, 36.0)
            setMaxSize(36.0, 36.0)
            alignment = Pos.CENTER
            padding = Insets(0.0)
        }
        val more = cardMenuButton { anchor -> showMusicTrackMenu(anchor, item) }.apply {
            setMinSize(32.0, 32.0); setPrefSize(32.0, 32.0); setMaxSize(32.0, 32.0)
        }
        val movePlaylistUp = playlistId?.let { id ->
            button("↑", null, "music-queue-move") {
                MusicLibrary.movePlaylistTrack(id, number - 1, number - 2)
                renderPlaylists()
            }.apply {
                tooltip("Move up")
                isDisable = number <= 1
                setMinSize(28.0, 28.0); setPrefSize(28.0, 28.0); setMaxSize(28.0, 28.0)
            }
        }
        val movePlaylistDown = playlistId?.let { id ->
            button("↓", null, "music-queue-move") {
                MusicLibrary.movePlaylistTrack(id, number - 1, number)
                renderPlaylists()
            }.apply {
                tooltip("Move down")
                isDisable = number >= (queueItems?.size ?: number)
                setMinSize(28.0, 28.0); setPrefSize(28.0, 28.0); setMaxSize(28.0, 28.0)
            }
        }
        val removeFromPlaylist = playlistId?.let { id ->
            button(null, Icons.CLOSE, "music-queue-remove") {
                MusicLibrary.removeFromPlaylist(id, item.url)
                renderPlaylists()
            }.apply {
                tooltip("Remove from playlist")
                setMinSize(32.0, 32.0); setPrefSize(32.0, 32.0); setMaxSize(32.0, 32.0)
            }
        }
        return HBox(12.0, index, cover, text, length, like, addQueue, play, more).apply {
            listOfNotNull(movePlaylistUp, movePlaylistDown, removeFromPlaylist).forEach { children.add(it) }
            styleClass += "music-track-row"
            alignment = Pos.CENTER_LEFT
            padding = Insets(8.0, 14.0, 8.0, 14.0)
            setOnMouseEntered { warm(item) }
            minHeight = 68.0
            maxWidth = Double.MAX_VALUE
            cursor = Cursor.HAND
            isFocusTraversable = true
            setOnMouseClicked { event ->
                if (event.button == MouseButton.PRIMARY) {
                    var target = event.target as? Node
                    var clickedActionButton = false
                    while (target != null && target !== this) {
                        if (target is Button) {
                            clickedActionButton = true
                            break
                        }
                        target = target.parent
                    }
                    if (!clickedActionButton) play(item, queueItems)
                }
            }
            setOnKeyPressed { event ->
                if (event.target === this && (event.code == KeyCode.ENTER || event.code == KeyCode.SPACE)) {
                    play(item, queueItems)
                    event.consume()
                }
            }
        }
    }


    private fun showMusicTrackMenu(anchor: Node, item: MusicExtractor.SearchItem) {
        val artist = item.uploader.trim()
        val rows = mutableListOf<Node>()
        rows += Popover.row(icon(Icons.DELETE, 18.0), "Hide song") { hideTrack(item) }
        rows += Popover.row(icon(Icons.PLAY, 18.0), "Play next") { playNext(item) }
        val playlists = MusicLibrary.playlists()
        if (playlists.isEmpty()) {
            rows += Popover.row(icon(Icons.ADD, 18.0), "Create playlist") { createPlaylistDialog(item) }
        } else {
            playlists.forEach { playlist ->
                rows += Popover.row(icon(Icons.ADD, 18.0), "Add to ${playlist.name}") {
                    val added = MusicLibrary.addToPlaylist(playlist.id, item)
                    Toasts.show(if (added) "Added to ${playlist.name}" else "Already in ${playlist.name}")
                    if (selectedPlaylistId == playlist.id) renderPlaylists()
                }
            }
        }
        if (MusicLibrary.isDownloaded(item.url)) {
            rows += Popover.row(icon(Icons.DELETE, 18.0), "Remove offline download") {
                MusicLibrary.removeDownloaded(item.url)
                renderLibrary()
                Toasts.show("Removed offline copy")
            }
        } else {
            rows += Popover.row(icon(Icons.ADD, 18.0), "Download for offline") {
                if (!offlineDownloads.add(item.url)) {
                    Toasts.show("Download already in progress")
                } else {
                    Toasts.show("Downloading · ${item.title}")
                    offlineDownloadWorker.submit {
                        val result = runCatching { MusicExtractor.downloadOffline(item.url) }
                        Platform.runLater {
                            offlineDownloads.remove(item.url)
                            if (disposed) return@runLater
                            result.onSuccess {
                                MusicLibrary.markDownloaded(item)
                                renderLibrary()
                                Toasts.show("Available offline · ${item.title}")
                            }.onFailure { error ->
                                Toasts.show("Download failed · ${error.message ?: "Please try again"}")
                            }
                        }
                    }
                }
            }
        }
        if (artist.isNotBlank()) {
            rows += Popover.row(icon(Icons.PEOPLE, 18.0), "View artist") { openArtist(artist) }
            val blocked = MusicLibrary.isArtistBlocked(artist)
            rows += Popover.row(icon(Icons.LOCK, 18.0),
                if (blocked) "Unblock artist" else "Blacklist artist") { toggleArtistBlock(artist) }
        }
        Popover.show(anchor, Popover.panel(*rows.toTypedArray(), minWidth = 190.0))
    }

    private fun hideTrack(item: MusicExtractor.SearchItem) {
        MusicLibrary.hide(item)
        removeFilteredQueueItems { it.url == item.url || (it.title.trim().equals(item.title.trim(), true) && it.uploader.trim().equals(item.uploader.trim(), true)) }
        refreshMusicViews()
        Toasts.show("Hidden · ${item.title}")
    }

    private fun blockArtist(artist: String) {
        if (artist.isBlank()) return
        MusicLibrary.blockArtist(artist)
        removeFilteredQueueItems { it.uploader.equals(artist, ignoreCase = true) }
        Toasts.show("Blocked artist · $artist")
    }

    private fun updateArtistBlockButton(artist: String) {
        val button = artistBlockButton ?: return
        val blocked = MusicLibrary.isArtistBlocked(artist)
        button.text = if (blocked) "Unblock artist" else "Blacklist artist"
        button.styleClass.removeAll("is-block", "is-unblock")
        button.styleClass += if (blocked) "is-unblock" else "is-block"
    }

    private fun toggleArtistBlock(artist: String) {
        if (artist.isBlank()) return
        if (MusicLibrary.isArtistBlocked(artist)) {
            MusicLibrary.unblockArtist(artist)
            Toasts.show("Unblocked artist · $artist")
        } else {
            blockArtist(artist)
        }
        refreshMusicViews()
        updateArtistBlockButton(artist)
    }

    private fun openArtist(artist: String) {
        val name = artist.trim()
        if (name.isBlank()) return
        activeArtist = name
        artistTitleLabel?.text = name
        artistAvatarView?.image = null
        artistAlbumCollections.children.clear()
        artistRelatedCollections.children.clear()
        artistBlockButton?.isVisible = true
        artistBlockButton?.isManaged = true
        updateArtistBlockButton(name)
        sectionSelector?.invoke("artist")
        val generation = artistGeneration.incrementAndGet()
        if (MusicLibrary.isArtistBlocked(name)) {
            artistTracks.children.setAll(musicEmpty("Artist is blocked", "Unblock this artist to show their songs again."))
            artistAlbumCollections.children.clear()
            artistRelatedCollections.children.clear()
            return
        }
        artistTracks.children.setAll(musicEmpty("Loading songs…", "Finding tracks by $name"))
        artistAlbumCollections.children.setAll(musicEmpty("Loading albums…", "Finding releases by $name"))
        artistRelatedCollections.children.setAll(musicEmpty("Finding similar artists…", "Building an artist radio"))
        searchWorker.submit {
            try {
                val tracks = MusicExtractor.search("$name songs").filter { MusicLibrary.isVisible(it) }
                val albums = runCatching {
                    MusicExtractor.searchCollections(name, MusicExtractor.CollectionKind.ALBUM)
                }.getOrDefault(emptyList())
                val similarArtists = runCatching {
                    MusicExtractor.searchCollections("$name similar artists", MusicExtractor.CollectionKind.ARTIST)
                }.getOrDefault(emptyList())
                    .filterNot { it.title.equals(name, true) }
                    .distinctBy { it.url }
                    .take(10)
                val artistProfile = runCatching {
                    MusicExtractor.searchCollections(name, MusicExtractor.CollectionKind.ARTIST)
                }.getOrDefault(emptyList()).firstOrNull { it.title.equals(name, ignoreCase = true) }
                val avatar = listOfNotNull(
                    artistProfile?.thumbnailUrl?.takeIf(String::isNotBlank),
                    albums.firstOrNull { it.title.contains(name, ignoreCase = true) }?.thumbnailUrl?.takeIf(String::isNotBlank),
                    similarArtists.firstOrNull()?.thumbnailUrl?.takeIf(String::isNotBlank),
                    tracks.firstNotNullOfOrNull { it.uploaderAvatarUrl.takeIf(String::isNotBlank) },
                ).firstOrNull()
                Platform.runLater {
                    if (disposed || generation != artistGeneration.get() || activeArtist != name) return@runLater
                    if (!avatar.isNullOrBlank()) artistAvatarView?.let { Images.load(it, avatar, 136.0, 136.0) }
                    artistTracks.children.setAll(
                        if (tracks.isEmpty()) listOf(musicEmpty("No songs found", "Try opening this artist from another track result."))
                        else tracks.mapIndexed { index, track -> resultRow(index + 1, track, tracks) },
                    )
                    artistAlbumCollections.children.setAll(
                        if (albums.isEmpty()) listOf(musicEmpty("No albums found", "YouTube Music did not return album results for this artist."))
                        else albums.map { collectionCard(it) },
                    )
                    artistRelatedCollections.children.setAll(
                        if (similarArtists.isEmpty()) listOf(musicEmpty("No similar artists found", "Try exploring related tracks from the artist's songs."))
                        else similarArtists.map { collectionCard(it) },
                    )
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (!disposed && generation == artistGeneration.get()) {
                        artistTracks.children.setAll(musicEmpty("Couldn't load artist", error.message ?: "Please try again."))
                        artistAlbumCollections.children.clear()
                        artistRelatedCollections.children.clear()
                    }
                }
            }
        }
    }

    private fun startArtistRadio(artist: String) {
        val name = artist.trim()
        if (name.isBlank() || MusicLibrary.isArtistBlocked(name)) return
        val generation = artistGeneration.get()
        Toasts.show("Building a radio for $name…")
        searchWorker.submit {
            try {
                val base = MusicExtractor.search("$name songs")
                    .filter { MusicLibrary.isVisible(it) }
                val related = base.take(5).flatMap { track ->
                    runCatching { MusicExtractor.relatedTracks(track.url) }.getOrDefault(emptyList())
                }.filter { MusicLibrary.isVisible(it) }
                val ranked = MusicRecommendationEngine.rank(
                    candidates = buildList {
                        base.forEach { add(MusicRecommendationEngine.Candidate(it, 100)) }
                        related.forEach { add(MusicRecommendationEngine.Candidate(it, 86)) }
                    },
                    history = MusicHistory.all(),
                    liked = MusicLibrary.liked(),
                    seed = base.firstOrNull(),
                    blockedArtists = MusicLibrary.blockedArtists(),
                    limit = 40,
                ).filter { MusicLibrary.isVisible(it) }.distinctBy { it.url }
                Platform.runLater {
                    if (disposed || generation != artistGeneration.get() || activeArtist != name) return@runLater
                    if (ranked.isEmpty()) Toasts.show("Couldn't build a radio for $name")
                    else play(ranked.first(), ranked)
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (!disposed && generation == artistGeneration.get()) {
                        Toasts.show("Artist radio unavailable · ${error.message ?: "try again"}")
                    }
                }
            }
        }
    }

    private fun removeFilteredQueueItems(matches: (MusicExtractor.SearchItem) -> Boolean) {
        val playingUrl = currentItem?.url
        for (index in queue.indices.reversed()) {
            if (queue[index].url != playingUrl && matches(queue[index])) {
                queue.removeAt(index)
                if (index < queueIndex) queueIndex--
            }
        }
        queueIndex = if (queue.isEmpty()) -1 else if (queueIndex >= 0) queueIndex.coerceAtMost(queue.lastIndex) else -1
        renderQueue()
    }

    private fun refreshMusicViews() {
        renderHistory()
        renderRecent()
        renderLibrary()
        renderPlaylists()
        renderQueue()
        renderFilters()
        loadRecommendations()
        if (activeSection == "search") search()
        if (activeSection == "artist") openArtist(activeArtist)
    }

    private fun renderFilters() {
        val hidden = MusicLibrary.hiddenTracks()
        hiddenTrackRows.children.setAll(
            if (hidden.isEmpty()) listOf(musicEmpty("No hidden songs", "Songs you hide from a three-dot menu appear here."))
            else hidden.map { item ->
                HBox(10.0,
                    VBox(3.0,
                        Label(item.title).apply { styleClass += "music-track-title" },
                        Label(item.uploader).apply { styleClass += "music-track-artist" },
                    ).apply { HBox.setHgrow(this, Priority.ALWAYS) },
                    button("Restore", null, "music-mode-button") {
                        MusicLibrary.unhide(item.url)
                        refreshMusicViews()
                        Toasts.show("Restored · ${item.title}")
                    },
                ).apply { alignment = Pos.CENTER_LEFT; padding = Insets(8.0, 12.0, 8.0, 12.0) }
            },
        )
        val blocked = MusicLibrary.blockedArtists()
        blockedArtistRows.children.setAll(
            if (blocked.isEmpty()) listOf(musicEmpty("No blocked artists", "Artists you blacklist appear here."))
            else blocked.map { artist ->
                HBox(10.0,
                    Label(artist).apply { styleClass += "music-track-title"; HBox.setHgrow(this, Priority.ALWAYS) },
                    button("Unblock", null, "music-mode-button") {
                        MusicLibrary.unblockArtist(artist)
                        refreshMusicViews()
                        Toasts.show("Unblocked artist · $artist")
                    },
                ).apply { alignment = Pos.CENTER_LEFT; padding = Insets(8.0, 12.0, 8.0, 12.0) }
            },
        )
    }

    private fun play(item: MusicExtractor.SearchItem, queueItems: List<MusicExtractor.SearchItem>? = null) {
        // Blocked artists and hidden songs must never start playing: skip to the next
        // playable track in the queue instead of getting stuck on a toast.
        if (!MusicLibrary.isVisible(item)) {
            val source = queueItems ?: queue
            val idx = source.indexOfFirst { it.url == item.url }
            val nextVisible = if (idx >= 0) source.drop(idx + 1).firstOrNull { MusicLibrary.isVisible(it) } else null
            if (nextVisible != null) {
                Toasts.show("Skipped a hidden/blocked track")
                play(nextVisible, queueItems)
            } else {
                Toasts.show("Blocked or hidden — nothing playable")
            }
            return
        }
        queueGeneration.incrementAndGet()
        if (Vlc.factory == null) {
            status.text = "The built-in VLC player is unavailable."
            return
        }
        val pendingTransition = transitionSnapshot
        if (pendingTransition != null) {
            // A rapid second selection supersedes the in-flight engine, but keep the
            // original player snapshot alive so a failed switch can roll back safely.
            player?.takeIf { it !== pendingTransition.player }?.let { superseded ->
                playbackWorker.submit {
                    runCatching { superseded.stop() }
                    runCatching { superseded.release() }
                }
            }
        }
        val snapshot = pendingTransition ?: PlaybackSnapshot(
            player = player,
            item = currentItem,
            queue = queue.toList(),
            queueIndex = queueIndex,
            generation = playGeneration.get(),
            durationMs = durationMs,
            positionMs = positionMs,
            mediaCandidates = activeMediaCandidates,
            mediaIndex = activeMediaIndex,
            audioRefreshAttempted = audioRefreshAttempted,
            qualityText = playerQuality.text,
            wasPlaying = player?.isPlaying == true,
        )
        transitionSnapshot = snapshot
        val generation = playGeneration.incrementAndGet()
        if (queueItems != null) {
            val nextQueue = queueItems.filter { MusicLibrary.isVisible(it) }.distinctBy { it.url }
            if (queue.map { it.url } != nextQueue.map { it.url }) shuffleHistory.clear()
            queue.clear()
            queue.addAll(nextQueue)
            queueIndex = queue.indexOfFirst { it.url == item.url }.takeIf { it >= 0 } ?: 0
            if (queue.none { it.url == item.url }) queue.add(0, item)
        } else {
            // A one-tap play starts the selected track but keeps the saved/upcoming
            // listening queue behind it. Recommendation cards must not collapse
            // playback into a one-song session.
            val previousQueue = queue.toList()
            val selectedIndex = previousQueue.indexOfFirst { it.url == item.url }
            val upcoming = if (selectedIndex >= 0) {
                previousQueue.drop(selectedIndex + 1)
            } else {
                previousQueue.drop((queueIndex + 1).coerceAtLeast(0))
            }
            queue.clear()
            queue.add(item)
            queue.addAll(upcoming.filter { MusicLibrary.isVisible(it) && it.url != item.url })
            queueIndex = 0
            shuffleHistory.clear()
        }
        currentItem = item
        audioRefreshAttempted = false
        renderQueue()
        // Prepare upcoming tracks immediately, alongside the selected track startup.
        prefetchUpcomingTracks()
        // Show the track's known length immediately instead of 0:00 until VLC reports
        // the media duration; the real value replaces this once playback starts.
        durationMs = item.durationSeconds.takeIf { it > 0L }?.times(1000L) ?: 0L
        positionMs = 0L
        progressTimer.stop()
        playPause.isDisable = true
        fullPlayPause.isDisable = true
        previousButton.isDisable = true
        nextButton.isDisable = true
        setPlayerButtonLoading(false, false)
        playerQuality.text = "Audio · preparing"
        nowTitle.text = item.title
        nowArtist.text = item.uploader
        loadSyncedLyrics(item)
        fullLikeButton?.graphic = icon(if (MusicLibrary.contains(item.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 20.0)
        dockLikeButton?.graphic = icon(if (MusicLibrary.contains(item.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 18.0)
        Images.load(artwork, item.thumbnailUrl, 62.0, 62.0)
        Images.load(fullArtwork, item.thumbnailUrl, 800.0, 800.0)
        Images.load(sidebarArtwork, item.thumbnailUrl, 188.0, 188.0)
        Images.load(navNowArtwork, item.thumbnailUrl, 42.0, 42.0)
        seek.value = 0.0
        seek.isDisable = true
        player = null
        showPlayerLoading("Preparing ${item.title}…")
        playbackWorker.submit {
            try {
                if (disposed || generation != playGeneration.get()) return@submit
                // Keep the previous song audible while NewPipe resolves the next stream.
                // Only release it once the next media is ready to hand to VLC.
                System.err.println("I/music-playback: resolving audio for '${item.title}'")
                val offline = MusicExtractor.offlineFile(item.url)
                val prefetched = if (offline == null) MusicExtractor.getPrefetchedAudio(item.url) else null
                val media = if (offline == null) prefetched?.media ?: MusicExtractor.resolveAudio(item.url) else null
                val mediaCandidates = media?.let { listOf(it.copy(fallbacks = emptyList())) + it.fallbacks }.orEmpty()
                when {
                    offline != null -> System.err.println("I/music-playback: playing offline copy for '${item.title}'")
                    prefetched != null -> System.err.println("I/music-playback: using prebuffered local audio for '${item.title}'")
                    else -> System.err.println("I/music-playback: audio URL resolved for '${item.title}' (${media?.averageBitrateKbps ?: 0} kbps)")
                }
                if (disposed || generation != playGeneration.get()) return@submit
                val directUrl = offline?.toURI()?.toString() ?: prefetched?.file?.toURI()?.toString() ?: media!!.url
                Platform.runLater {
                    if (disposed || generation != playGeneration.get()) return@runLater
                    activeMediaCandidates = mediaCandidates
                    activeMediaIndex = 0
                    audioFallbackPending.set(false)
                    val next = VlcEngine(video, engineEventsFor(generation))
                    player = next
                    if (activeEqualizer == null) {
                        val savedPreset = MusicLibrary.equalizerPreset()
                        if (savedPreset != "Off") {
                            activeEqualizer = runCatching { Vlc.factory?.equalizer()?.newEqualizer(savedPreset) }.getOrNull()
                        }
                    }
                    runCatching { next.setVolume(volumePercent) }
                    val options = buildList {
                        if (prefetched == null && offline == null) {
                            add(":network-caching=1000")
                            media?.proxyAddress?.let { add(":http-proxy=$it") }
                        }
                    }
                    val requestHeaders = if (prefetched == null && offline == null) media?.headers.orEmpty() else emptyMap()
                    if (next.open(directUrl, options, null, requestHeaders)) {
                        runCatching { next.setVolume(volumePercent) }
                        runCatching { next.setEqualizer(activeEqualizer) }
                        runCatching { next.setRate(playbackSpeed) }
                        MusicHistory.record(item)
                        renderHistory()
                        renderRecent()
                        loadRecommendations()
                        if (activeSection == "discover" || activeSection == "explore") loadRecommendations()
                        playPause.isDisable = false
                        fullPlayPause.isDisable = false
                        previousButton.isDisable = false
                        nextButton.isDisable = false
                        progressTimer.playFromStart()
                        seek.isDisable = false
                        playerQuality.text = when { offline != null -> "Offline audio"; (media?.averageBitrateKbps ?: 0) > 0 -> "Audio · ${media!!.averageBitrateKbps} kbps"; else -> "Audio quality · unknown" }
                        showPlayerLoading(if (offline != null || prefetched != null) "Starting audio…" else "Starting playback…")
                        prefetchQueueRecommendations()
                    } else {
                        System.err.println("W/music-playback: VLC rejected the first audio format for '${item.title}'")
                        next.release()
                        player = null
                        retryNextAudioFormat(generation)
                    }
                }
            } catch (error: Throwable) {
                System.err.println("E/music-playback: failed '${item.title}': ${error.javaClass.name}: ${error.message}")
                error.printStackTrace(System.err)
                Platform.runLater {
                    if (!disposed && generation == playGeneration.get()) {
                        val detail = error.message ?: error.javaClass.simpleName
                        val blockedByYoutube = detail.contains("blocked", true) ||
                            detail.contains("not a bot", true) ||
                            detail.contains("confirm you're not", true)
                        val message = if (blockedByYoutube) {
                            "YouTube blocked this network's IP. Add an HTTP proxy in Settings → Network & DNS → YouTube proxy, or connect a VPN, then retry."
                        } else "Couldn't switch tracks: $detail"
                        rollbackPlaybackTransition(generation, message)
                    }
                }
            }
        }
    }

    private fun releasePreviousAfterTransition(generation: Int) {
        if (disposed || generation != playGeneration.get()) return
        val snapshot = transitionSnapshot ?: return
        transitionSnapshot = null
        snapshot.player?.takeIf { it !== player }?.let { old ->
            playbackWorker.submit {
                runCatching { old.stop() }
                runCatching { old.release() }
            }
        }
    }

    /** Restore the still-playing song if the requested replacement cannot be opened. */
    private fun rollbackPlaybackTransition(generation: Int, message: String) {
        if (disposed || generation != playGeneration.get()) return
        val snapshot = transitionSnapshot
        transitionSnapshot = null
        if (snapshot == null) {
            player = null
            audioFallbackPending.set(false)
            KeepAwake.off()
            progressTimer.stop()
            hidePlayerLoading(message)
            playPause.isDisable = true
            fullPlayPause.isDisable = true
            previousButton.isDisable = false
            nextButton.isDisable = false
            setPlayerButtonLoading(false, false)
            return
        }
        playGeneration.compareAndSet(generation, snapshot.generation)
        player = snapshot.player
        currentItem = snapshot?.item
        queue.clear()
        queue.addAll(snapshot?.queue.orEmpty())
        queueIndex = snapshot?.queueIndex ?: -1
        durationMs = snapshot?.durationMs ?: 0L
        positionMs = snapshot?.positionMs ?: 0L
        activeMediaCandidates = snapshot?.mediaCandidates.orEmpty()
        activeMediaIndex = snapshot?.mediaIndex ?: 0
        audioRefreshAttempted = snapshot?.audioRefreshAttempted ?: false
        audioFallbackPending.set(false)
        renderQueue()
        if (currentItem != null) {
            nowTitle.text = currentItem?.title.orEmpty()
            nowArtist.text = currentItem?.uploader.orEmpty()
            fullLikeButton?.graphic = icon(if (MusicLibrary.contains(currentItem!!.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 20.0)
            dockLikeButton?.graphic = icon(if (MusicLibrary.contains(currentItem!!.url)) Icons.HEART_FILLED else Icons.HEART_OUTLINE, 18.0)
            Images.load(artwork, currentItem!!.thumbnailUrl, 62.0, 62.0)
            Images.load(fullArtwork, currentItem!!.thumbnailUrl, 800.0, 800.0)
            Images.load(sidebarArtwork, currentItem!!.thumbnailUrl, 188.0, 188.0)
            Images.load(navNowArtwork, currentItem!!.thumbnailUrl, 42.0, 42.0)
        } else {
            nowTitle.text = "Nothing playing"
            nowArtist.text = "Choose a track to start"
        }
        playerQuality.text = snapshot?.qualityText ?: "Audio unavailable"
        val restored = snapshot?.player != null
        val restoredPlaying = snapshot?.player?.isPlaying == true
        playPause.isDisable = !restored
        fullPlayPause.isDisable = !restored
        previousButton.isDisable = !restored
        nextButton.isDisable = !restored
        setPlayerButtonLoading(false, restoredPlaying)
        fullPlayPause.graphic = playerButtonGraphic(if (restoredPlaying) Icons.PAUSE else Icons.PLAY)
        if (restored) {
            progressTimer.playFromStart()
            seek.isDisable = snapshot?.player?.isSeekable != true || durationMs <= 0L
            renderProgress()
        } else {
            progressTimer.stop()
            seek.isDisable = true
        }
        if (restoredPlaying) {
            KeepAwake.on()
            visualizerTimeline.play()
            waveTimeline.play()
            musicBrandAnimationTimeline.play()
            heroVisualizerTimeline.play()
        } else {
            KeepAwake.off()
            visualizerTimeline.stop()
            waveTimeline.stop()
            musicBrandAnimationTimeline.pause()
            heroVisualizerTimeline.pause()
        }
        hidePlayerLoading(message)
    }

    /** Retry VLC with the next extractor-provided audio rendition after a media error. */
    private fun retryNextAudioFormat(generation: Int) {
        if (disposed || generation != playGeneration.get()) return
        if (!audioFallbackPending.compareAndSet(false, true)) return
        val nextIndex = activeMediaIndex + 1
        if (nextIndex !in activeMediaCandidates.indices) {
            if (!audioRefreshAttempted) {
                audioRefreshAttempted = true
                val item = currentItem
                if (item != null) {
                    System.err.println("I/music-playback: all extracted formats failed; refreshing YouTube stream metadata for '${item.title}'")
                    playbackWorker.submit {
                        try {
                            val refreshed = MusicExtractor.resolveAudio(item.url, forceRefresh = true)
                            val candidates = java.util.ArrayList<MusicExtractor.ResolvedMedia>()
                            candidates.add(
                                MusicExtractor.ResolvedMedia(
                                    url = refreshed.url,
                                    headers = refreshed.headers,
                                    averageBitrateKbps = refreshed.averageBitrateKbps,
                                    proxyAddress = refreshed.proxyAddress,
                                    fallbacks = java.util.Collections.emptyList<MusicExtractor.ResolvedMedia>(),
                                )
                            )
                            candidates.addAll(refreshed.fallbacks)
                            Platform.runLater {
                                audioFallbackPending.set(false)
                                if (disposed || generation != playGeneration.get()) return@runLater
                                val previous = player
                                player = null
                                runCatching { previous?.release() }
                                activeMediaCandidates = candidates
                                activeMediaIndex = -1
                                System.err.println("I/music-playback: refreshed stream metadata; retrying with ${candidates.size} candidate(s)")
                                retryNextAudioFormat(generation)
                            }
                        } catch (error: Throwable) {
                            System.err.println("E/music-playback: stream refresh failed for '${item.title}': ${error.javaClass.simpleName}: ${error.message}")
                            Platform.runLater {
                                audioFallbackPending.set(false)
                                if (disposed || generation != playGeneration.get()) return@runLater
                                rollbackPlaybackTransition(generation, "This track is currently unavailable from YouTube. Try again later.")
                            }
                        }
                    }
                    return
                }
            }
            audioFallbackPending.set(false)
            Platform.runLater {
                if (!disposed && generation == playGeneration.get()) {
                    rollbackPlaybackTransition(generation, "This track is currently unavailable from YouTube. Try again later.")
                }
            }
            return
        }
        Platform.runLater {
            audioFallbackPending.set(false)
            if (disposed || generation != playGeneration.get()) return@runLater
            val item = currentItem ?: return@runLater
            val media = activeMediaCandidates[nextIndex]
            activeMediaIndex = nextIndex
            val previous = player
            player = null
            runCatching { previous?.release() }
            System.err.println("I/music-playback: retrying '${item.title}' with alternate audio format ${nextIndex + 1}/${activeMediaCandidates.size} (${media.averageBitrateKbps} kbps)")
            val next = VlcEngine(video, engineEventsFor(generation))
            player = next
            runCatching { next.setVolume(volumePercent) }
            val options = buildList {
                add(":network-caching=1000")
                media.proxyAddress?.let { add(":http-proxy=$it") }
            }
            if (next.open(media.url, options, positionMs.takeIf { it > 0L }, media.headers)) {
                progressTimer.playFromStart()
                playerQuality.text = if (media.averageBitrateKbps > 0) "Audio · ${media.averageBitrateKbps} kbps" else "Audio quality · unknown"
                showPlayerLoading("Trying alternate audio format…")
            } else {
                next.release()
                player = null
                retryNextAudioFormat(generation)
            }
        }
    }

    /** Pause music when a movie or episode starts playing in the video player. */
    fun pauseForVideo() {
        val active = player ?: return
        if (active.isPlaying) {
            runCatching { active.pause() }
            visualizerTimeline.stop()
            waveTimeline.stop()
            heroVisualizerTimeline.pause()
        }
    }

    private fun togglePlayback() {
        val active = player
        if (active == null) {
            // On app launch the mini-player represents the last played track.
            // Resolve a fresh stream when the user presses Play.
            currentItem?.let { item ->
                val restoredQueue = queue.toList().ifEmpty { listOf(item) }
                play(item, restoredQueue)
            }
            return
        }
        if (active.isPlaying) active.pause() else active.play()
    }

    private fun previousTrack() {
        if (shuffleEnabled && shuffleHistory.isNotEmpty()) {
            val previousIndex = shuffleHistory.removeAt(shuffleHistory.lastIndex)
            if (previousIndex in queue.indices) { playQueueIndex(previousIndex, remember = false); return }
        }
        if (queueIndex > 0) {
            playQueueIndex(queueIndex - 1)
            return
        }
        val active = player
        if (active != null && active.isSeekable) {
            runCatching { active.setTime(0L) }
        } else {
            currentItem?.let { play(it, queue.toList()) }
        }
    }

    private fun nextTrack() {
        advanceQueue()
    }

    private fun playQueueIndex(index: Int, remember: Boolean = true) {
        val item = queue.getOrNull(index) ?: return
        if (remember && shuffleEnabled && queueIndex in queue.indices && queueIndex != index) {
            shuffleHistory.add(queueIndex)
        }
        play(item, queue.toList())
    }

    private fun advanceQueue() {
        if (disposed) return
        if (stopAfterCurrent) {
            stopAfterCurrent = false
            sleepTimerStep = -1
            updateSleepTimerLabels("Off")
            updateSleepTimerIconState()
            KeepAwake.off()
            progressTimer.stop()
            updatePlaybackState("Sleep timer finished", playing = false)
            Toasts.show("Sleep timer finished")
            return
        }
        if (repeatMode == 2 && queueIndex in queue.indices) {
            playQueueIndex(queueIndex)
            return
        }
        if (shuffleEnabled && queue.size > 1) {
            val candidates = queue.indices.filter { it != queueIndex }
            if (candidates.isNotEmpty()) { playQueueIndex(candidates.random()); return }
        }
        if (queueIndex + 1 < queue.size) {
            playQueueIndex(queueIndex + 1)
            return
        }
        if (repeatMode == 1 && queue.isNotEmpty()) {
            playQueueIndex(0)
            return
        }
        loadNextRecommendations()
    }

    private fun toggleShuffle() {
        shuffleEnabled = !shuffleEnabled
        shuffleHistory.clear()
        if (shuffleEnabled) shuffleControl?.styleClass?.add("music-mode-active")
        else shuffleControl?.styleClass?.remove("music-mode-active")
        if (shuffleEnabled) fullShuffleButton?.styleClass?.add("music-mode-active")
        else fullShuffleButton?.styleClass?.remove("music-mode-active")
        fullShuffleButton?.tooltip(if (shuffleEnabled) "Shuffle on" else "Shuffle off")
    }

    private fun showEqualizerDialog() {
        // Native preset discovery can touch libVLC; never do that work on the JavaFX thread.
        playbackWorker.submit {
            val presets = runCatching { Vlc.factory?.equalizer()?.presets().orEmpty() }.getOrDefault(emptyList())
            Platform.runLater {
                if (disposed) return@runLater
                val options = listOf("Off") + presets
                val current = MusicLibrary.equalizerPreset().takeIf { it in options } ?: "Off"
                val selected = ChoiceDialog(current, options).apply {
                    title = "Sound"
                    headerText = "Shape the sound to your taste"
                    contentText = "Equalizer preset:"
                }.showAndWait().orElse(null) ?: return@runLater
                applyEqualizerPreset(selected)
            }
        }
    }
    private fun applyEqualizerPreset(preset: String) {
        val equalizer = if (preset == "Off") null else
            runCatching { Vlc.factory?.equalizer()?.newEqualizer(preset) }.getOrNull()
        if (preset != "Off" && equalizer == null) {
            Toasts.show("This equalizer preset is unavailable")
            return
        }
        activeEqualizer = equalizer
        runCatching { player?.setEqualizer(equalizer) }
        MusicLibrary.saveEqualizerPreset(preset)
        Toasts.show(if (preset == "Off") "Equalizer off" else "Sound · " + preset)
    }
    private var equalizerPresets: List<String> = listOf("Off")
    private var equalizerPresetIndex = 0
    private var sleepTimerStep = -1
    private val playbackRates = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    private fun playbackRateLabel(rate: Float): String =
        (if (rate % 1f == 0f) rate.toInt().toString() else rate.toString()) + "x"

    private fun showPlaybackSpeedMenu(anchor: Button) {
        val menu = javafx.scene.control.ContextMenu().apply { styleClass += "music-compact-menu" }
        playbackRates.forEach { rate ->
            val label = playbackRateLabel(rate)
            val item = javafx.scene.control.MenuItem(
                if (kotlin.math.abs(rate - playbackSpeed) < 0.01f) "✓  $label" else label
            )
            item.setOnAction {
                playbackSpeed = rate
                MusicLibrary.savePlaybackSpeed(rate)
                runCatching { player?.setRate(rate) }
                fullPlayerSpeedLabel()
            }
            menu.items += item
        }
        menu.show(anchor, javafx.geometry.Side.TOP, 0.0, 5.0)
    }

    private fun speedGraphic(value: String, capture: (Label) -> Unit): javafx.scene.layout.HBox {
        val valueLabel = Label(value).apply {
            styleClass += "music-speed-value"
            style = "-fx-text-fill: -cs-text; -fx-font-weight: 600; -fx-padding: 0 0 0 1;"
        }
        capture(valueLabel)
        val clock = icon("M12 8v4l3 2m6-2a9 9 0 1 1-18 0 9 9 0 0 1 18 0z", 16.0).apply {
            styleClass += "music-speed-icon"
            // Paint the clock explicitly so neither the dock nor the full player can
            // inherit a transparent fill from a later theme override.
            style = style + " -fx-background-color: -cs-text;"
        }
        return javafx.scene.layout.HBox(5.0, clock, valueLabel).apply {
            alignment = Pos.CENTER_LEFT
            minWidth = 34.0; prefWidth = 34.0
            minHeight = 18.0; prefHeight = 18.0
            isPickOnBounds = false
        }
    }

    private fun fullPlayerSpeedLabel() {
        val label = playbackRateLabel(playbackSpeed)
        val tooltip = "Playback speed · $label"
        dockSpeedValueLabel?.text = label
        fullSpeedValueLabel?.text = label
        dockSpeedButton?.tooltip(tooltip)
        fullSpeedButton?.tooltip(tooltip)
    }

    private fun cycleEqualizerPreset() {
        if (equalizerPresets.size > 1) {
            equalizerPresetIndex = (equalizerPresetIndex + 1) % equalizerPresets.size
            applyEqualizerPreset(equalizerPresets[equalizerPresetIndex])
            return
        }
        playbackWorker.submit {
            val presets = (listOf("Off") + runCatching { Vlc.factory?.equalizer()?.presets().orEmpty() }.getOrDefault(emptyList())).distinct()
            Platform.runLater {
                if (disposed) return@runLater
                equalizerPresets = presets
                equalizerPresetIndex = presets.indexOf(MusicLibrary.equalizerPreset()).takeIf { it >= 0 } ?: 0
                equalizerPresetIndex = (equalizerPresetIndex + 1) % equalizerPresets.size
                applyEqualizerPreset(equalizerPresets[equalizerPresetIndex])
            }
        }
    }

    private fun showSleepTimerDialog(anchor: Button? = null) {
        val options = listOf("Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes", "End of current song")
        val menu = javafx.scene.control.ContextMenu().apply { styleClass += "music-compact-menu" }
        options.forEach { option ->
            val selected = when (option) {
                "Off" -> sleepTimer == null && !stopAfterCurrent
                "End of current song" -> stopAfterCurrent
                else -> sleepTimer != null && sleepTimerStep == option.substringBefore(" ").toIntOrNull()
            }
            val item = javafx.scene.control.MenuItem(if (selected) "✓  $option" else option)
            item.setOnAction { applySleepTimerOption(option) }
            menu.items += item
        }
        val target = anchor ?: dockSleepTimerButton ?: fullSleepTimerButton ?: return
        menu.show(target, javafx.geometry.Side.TOP, 0.0, 5.0)
    }

    private fun applySleepTimerOption(option: String) {
        sleepTimer?.stop()
        sleepTimer = null
        stopAfterCurrent = false
        sleepTimerStep = -1
        when (option) {
            "15 minutes", "30 minutes", "45 minutes", "60 minutes" -> {
                val minutes = option.substringBefore(" ").toInt()
                sleepTimerStep = minutes
                sleepTimer = Timeline(KeyFrame(Duration.minutes(minutes.toDouble()), {
                    sleepTimer = null
                    stopAfterCurrent = false
                    sleepTimerStep = -1
                    updateSleepTimerLabels("Off")
                    updateSleepTimerIconState()
                    player?.pause()
                    KeepAwake.off()
                    progressTimer.stop()
                    updatePlaybackState("Sleep timer finished", playing = false)
                    Toasts.show("Sleep timer finished · playback stopped")
                })).apply { cycleCount = 1; play() }
                updateSleepTimerLabels("In $minutes minutes")
                Toasts.show("Sleep timer set · $minutes minutes")
            }
            "End of current song" -> {
                stopAfterCurrent = true
                updateSleepTimerLabels("At the end of this song")
                Toasts.show("Playback will stop at the end of this song")
            }
            else -> {
                updateSleepTimerLabels("Off")
                Toasts.show("Sleep timer turned off")
            }
        }
        updateSleepTimerIconState()
    }

    private fun updateSleepTimerLabels(label: String) {
        val tooltip = "Sleep timer · ${label}"
        fullSleepTimerButton?.tooltip(tooltip)
        dockSleepTimerButton?.tooltip(tooltip)
    }

    private fun updateSleepTimerIconState() {
        val active = sleepTimer != null || stopAfterCurrent
        listOfNotNull(fullSleepTimerButton, dockSleepTimerButton).forEach { button ->
            if (active) button.styleClass.add("music-mode-active") else button.styleClass.remove("music-mode-active")
        }
    }

    private fun handleMusicShortcut(event: KeyEvent) {
        if (disposed || !isVisible || currentItem == null) return
        val focus = scene?.focusOwner
        if (focus is TextInputControl || focus is Slider) return
        if (focus is Button && event.code in setOf(KeyCode.SPACE, KeyCode.ENTER)) return
        when (event.code) {
            KeyCode.SPACE, KeyCode.K -> togglePlayback()
            KeyCode.LEFT -> {
                val target = (positionMs - 5_000L).coerceAtLeast(0L)
                if (player?.isSeekable == true) runCatching { player?.setTime(target) }
            }
            KeyCode.RIGHT -> {
                val target = (positionMs + 5_000L).let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
                if (player?.isSeekable == true) runCatching { player?.setTime(target) }
            }
            KeyCode.UP -> {
                volumePercent = (volumePercent + 5).coerceAtMost(100)
                runCatching { player?.setVolume(volumePercent) }
                dockVolumeSlider?.value = volumePercent.toDouble()
            }
            KeyCode.DOWN -> {
                volumePercent = (volumePercent - 5).coerceAtLeast(0)
                runCatching { player?.setVolume(volumePercent) }
                dockVolumeSlider?.value = volumePercent.toDouble()
            }
            KeyCode.N -> nextTrack()
            KeyCode.P -> previousTrack()
            else -> return
        }
        event.consume()
    }

    private fun cycleRepeat() {
        repeatMode = (repeatMode + 1) % 3
        val label = when (repeatMode) { 1 -> "Repeat all"; 2 -> "Repeat one"; else -> "Repeat off" }
        if (repeatMode == 0) repeatControl?.styleClass?.remove("music-mode-active")
        else repeatControl?.styleClass?.add("music-mode-active")
        repeatControl?.tooltip(label)
        if (repeatMode == 0) fullRepeatButton?.styleClass?.remove("music-mode-active")
        else fullRepeatButton?.styleClass?.add("music-mode-active")
        fullRepeatButton?.tooltip(label)
    }

    private fun moveQueue(from: Int, to: Int) {
        if (from !in queue.indices || to !in queue.indices) return
        val moved = queue.removeAt(from)
        queue.add(to, moved)
        shuffleHistory.clear()
        when {
            queueIndex == from -> queueIndex = to
            from < queueIndex && to >= queueIndex -> queueIndex--
            from > queueIndex && to <= queueIndex -> queueIndex++
        }
        renderQueue()
    }

    private fun loadNextRecommendations() {
        val item = currentItem ?: return
        val generation = queueGeneration.incrementAndGet()
        val excludedUrls = (queue.map { it.url } + MusicHistory.all().take(18).map { it.url }).toHashSet()
        showPlayerLoading("Finding songs like this…")
        queueRecommendationWorker.submit {
            try {
                val nextTracks = findRelevantQueueTracks(item, excludedUrls, 8)
                Platform.runLater {
                    if (disposed || generation != queueGeneration.get()) return@runLater
                    if (nextTracks.isEmpty()) {
                        hidePlayerLoading("No closely related tracks found. Add songs manually to continue.")
                        nextButton.isDisable = true
                        return@runLater
                    }
                    queue.addAll(nextTracks)
                    renderQueue()
                    playQueueIndex(queueIndex + 1)
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (!disposed && generation == queueGeneration.get()) {
                        hidePlayerLoading("Couldn't load related tracks: ${error.message ?: "connection issue"}")
                        nextButton.isDisable = true
                    }
                }
            }
        }
    }

    /**
     * Blend the active track's related feed with artists the listener repeatedly
     * plays and tracks they have explicitly liked. The ranker still applies
     * recency penalties, artist diversity and block/hidden filters, so this is a
     * taste-led radio queue rather than a generic chart appended to playback.
     */
    private fun findRelevantQueueTracks(
        playing: MusicExtractor.SearchItem,
        excludedUrls: Set<String>,
        limit: Int,
    ): List<MusicExtractor.SearchItem> {
        if (limit <= 0) return emptyList()
        val history = MusicHistory.all()
        val liked = MusicLibrary.liked().filter { MusicLibrary.isVisible(it) }
        val likedArtists = liked.groupBy { it.uploader.trim() }
            .entries.sortedByDescending { it.value.size }
            .map { it.key }
        val preferredArtists = (MusicHistory.topArtists(5) + likedArtists + playing.uploader)
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.equals("Unknown artist", true) }
            .distinct()
            .take(4)

        val candidates = mutableListOf<MusicRecommendationEngine.Candidate>()
        runCatching { MusicExtractor.relatedTracks(playing.url) }.getOrDefault(emptyList())
            .filterNot { it.url in excludedUrls }
            .filter { MusicLibrary.isVisible(it) }
            .forEach { candidates += MusicRecommendationEngine.Candidate(it, 100) }

        liked.filterNot { it.url in excludedUrls }
            .forEach { candidates += MusicRecommendationEngine.Candidate(it, 94) }

        preferredArtists.forEachIndexed { index, artist ->
            runCatching { MusicExtractor.search("$artist songs", includeSecondPage = false) }
                .getOrDefault(emptyList())
                .filterNot { it.url in excludedUrls }
                .filter { MusicLibrary.isVisible(it) }
                .forEach { candidates += MusicRecommendationEngine.Candidate(it, 88 - index * 3) }
        }

        return MusicRecommendationEngine.rank(
            candidates = candidates,
            history = history,
            liked = liked,
            seed = playing,
            blockedArtists = MusicLibrary.blockedArtists(),
            limit = limit,
        ).filter { it.url !in excludedUrls && MusicLibrary.isVisible(it) }
            .distinctBy { it.url }
    }

    /**
     * Resolve several upcoming queue entries while the current track is playing.
     * NewPipe returns short-lived direct media URLs, so keep this window small and
     * refresh it as the queue advances instead of resolving only at the last moment.
     */
    /** Resolve a track's audio URL in the background so Play starts without the NewPipe delay. */
    private fun warm(item: MusicExtractor.SearchItem) {
        if (disposed) return
        warmWorker.submit { runCatching { MusicExtractor.warmAudio(item.url) } }
    }

    private fun prefetchItems(items: List<MusicExtractor.SearchItem>) {
        if (disposed) return
        items.filter { MusicLibrary.isVisible(it) }.distinctBy { it.url }.forEach { item ->
            prefetchWorker.submit {
                if (!disposed) {
                    runCatching { MusicExtractor.prefetchAudio(item.url) }
                        .onFailure { error ->
                            System.err.println("W/music-playback: audio prebuffer failed for '${item.title}': ${error.message}")
                        }
                }
            }
        }
    }

    private fun prefetchUpcomingTracks() {
        // Keep two upcoming tracks downloaded locally for continuous queue playback.
        prefetchItems(queue.drop(queueIndex + 1).take(1))
    }

    /** Keep the queue populated before the current song ends, not after it ends. */
    private fun prefetchQueueRecommendations() {
        if (disposed || queueIndex !in queue.indices || queue.size - queueIndex > 3) return
        if (!queueRecommendationLoading.compareAndSet(false, true)) return
        val generation = queueGeneration.get()
        val playing = currentItem ?: run { queueRecommendationLoading.set(false); return }
        val alreadyQueued = queue.mapTo(HashSet()) { it.url }
        queueRecommendationWorker.submit {
            val found = mutableListOf<MusicExtractor.SearchItem>()
            try {
                val excludedUrls = (alreadyQueued + MusicHistory.all().take(18).map { it.url }).toHashSet()
                if (!disposed && generation == queueGeneration.get()) {
                    found += findRelevantQueueTracks(playing, excludedUrls, 6)
                }
            } finally {
                Platform.runLater {
                    queueRecommendationLoading.set(false)
                    if (disposed || generation != queueGeneration.get() || currentItem?.url != playing.url) return@runLater
                    val additions = found.distinctBy { it.url }.filterNot { candidate -> queue.any { it.url == candidate.url } }.take(6)
                    if (additions.isNotEmpty()) {
                        queue.addAll(additions)
                        renderQueue()
                        prefetchUpcomingTracks()
                    }
                }
            }
        }
    }

    private fun playNext(item: MusicExtractor.SearchItem) {
        if (!MusicLibrary.isVisible(item)) {
            Toasts.show("Blocked or hidden — not adding ${item.title}")
            return
        }
        if (currentItem == null || queueIndex !in queue.indices) {
            play(item)
            return
        }
        if (item.url == currentItem?.url) return
        queueGeneration.incrementAndGet()
        val existing = queue.indexOfFirst { it.url == item.url }
        if (existing >= 0) {
            queue.removeAt(existing)
            if (existing < queueIndex) queueIndex--
        }
        queue.add((queueIndex + 1).coerceAtMost(queue.size), item)
        shuffleHistory.clear()
        renderQueue()
        prefetchUpcomingTracks()
        Toasts.show("Playing next · ${item.title}")
    }

    private fun addToQueue(item: MusicExtractor.SearchItem) {
        if (!MusicLibrary.isVisible(item)) {
            Toasts.show("Blocked or hidden — not added to the queue")
            return
        }
        if (queue.any { it.url == item.url }) {
            Toasts.show("Already in your queue")
            return
        }
        queueGeneration.incrementAndGet()
        val insertAt = if (queueIndex >= 0) (queueIndex + 1).coerceAtMost(queue.size) else queue.size
        queue.add(insertAt, item)
        renderQueue()
        prefetchUpcomingTracks()
        Toasts.show("Added to queue · ${item.title}")
    }

    private fun removeFromQueue(index: Int) {
        if (index !in queue.indices) return
        queueGeneration.incrementAndGet()
        queue.removeAt(index)
        shuffleHistory.clear()
        when {
            index == queueIndex -> queueIndex = -1
            index < queueIndex -> queueIndex--
        }
        renderQueue()
    }

    private fun clearQueue() {
        queueGeneration.incrementAndGet()
        val playing = currentItem?.takeIf { player != null }
        queue.clear()
        shuffleHistory.clear()
        if (playing != null) {
            queue += playing
            queueIndex = 0
        } else {
            queueIndex = -1
        }
        renderQueue()
        status.text = if (playing != null) "Queue cleared · current track kept" else "Queue cleared"
    }

    private fun renderSidebarQueue() {
        val upcoming = queue.drop((queueIndex + 1).coerceAtLeast(0)).take(5)
        sidebarQueueTracks.children.setAll(
            if (upcoming.isEmpty()) listOf(Label("Nothing queued yet").apply { styleClass += "music-sidebar-empty" })
            else upcoming.map { item ->
                val cover = ImageView().apply {
                    fitWidth = 36.0; fitHeight = 36.0; isPreserveRatio = false; isSmooth = true
                    Images.load(this, item.thumbnailUrl, 36.0, 36.0)
                }
                HBox(8.0, cover, VBox(3.0,
                    Label(item.title).apply { styleClass += "music-sidebar-queue-title"; isWrapText = false; maxWidth = 142.0 },
                    Label(item.uploader.ifBlank { "Unknown artist" }).apply { styleClass += "music-sidebar-queue-artist" },
                )).apply {
                    alignment = Pos.CENTER_LEFT
                    styleClass += "music-sidebar-queue-row"
                    cursor = Cursor.HAND
                    setOnMouseClicked { queue.indexOfFirst { queued -> queued.url == item.url }.takeIf { it >= 0 }?.let { playQueueIndex(it) } }
                }
            },
        )
    }
    private fun renderQueue() {
        MusicLibrary.saveQueue(queue)
        queueTabButton.text = "Queue (${queue.size})"
        renderSidebarQueue()
        if (queue.isEmpty()) {
            queueTracks.children.setAll(musicEmpty("Your queue is empty", "Use the + button on any song to add it here."))
            return
        }
        val queueRows = queue.mapIndexed { index, item ->
            val cover = ImageView().apply {
                fitWidth = 44.0; fitHeight = 44.0; isPreserveRatio = false; isSmooth = true
                Images.load(this, item.thumbnailUrl, 44.0, 44.0)
            }
            val details = VBox(4.0,
                Label(item.title).apply { styleClass += "music-track-title"; isWrapText = false },
                Label(item.uploader.ifBlank { "Unknown artist" }).apply { styleClass += "music-track-artist" },
                Label(if (index == queueIndex) "NOW PLAYING" else if (index > queueIndex) "UP NEXT" else "QUEUED").apply {
                    styleClass += if (index == queueIndex) "music-queue-current" else "music-queue-meta"
                },
            ).apply { HBox.setHgrow(this, Priority.ALWAYS); maxWidth = Double.MAX_VALUE }
            val playItem = button(null, Icons.PLAY, "music-row-play") { playQueueIndex(index) }.apply {
                tooltip("Play this track"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
            }
            val moveUp = button("↑", null, "music-queue-move") { moveQueue(index, index - 1) }.apply {
                tooltip("Move up"); isDisable = index == 0; setMinSize(30.0, 30.0); setPrefSize(30.0, 30.0); setMaxSize(30.0, 30.0)
            }
            val moveDown = button("↓", null, "music-queue-move") { moveQueue(index, index + 1) }.apply {
                tooltip("Move down"); isDisable = index == queue.lastIndex; setMinSize(30.0, 30.0); setPrefSize(30.0, 30.0); setMaxSize(30.0, 30.0)
            }
            val more = cardMenuButton { anchor -> showMusicTrackMenu(anchor, item) }.apply {
                setMinSize(32.0, 32.0); setPrefSize(32.0, 32.0); setMaxSize(32.0, 32.0)
            }
            val remove = button(null, Icons.CLOSE, "music-queue-remove") { removeFromQueue(index) }.apply {
                tooltip("Remove from queue"); setMinSize(34.0, 34.0); setPrefSize(34.0, 34.0); setMaxSize(34.0, 34.0)
            }
            HBox(10.0, Label("⋮⋮").apply { styleClass += "music-queue-grip" }, cover, details, moveUp, moveDown, playItem, more, remove).apply {
                styleClass += "music-queue-row"; alignment = Pos.CENTER_LEFT
                padding = Insets(9.0, 13.0, 9.0, 13.0); maxWidth = Double.MAX_VALUE
            }
        }
        // Drag a row up or down to reorder the queue; buttons inside the row stay clickable.
        queueRows.forEachIndexed { idx, row ->
            var origin = -1
            row.setOnMousePressed { e ->
                if (e.button == javafx.scene.input.MouseButton.PRIMARY &&
                    generateSequence(e.target as? javafx.scene.Node) { it.parent }.takeWhile { it !== row }.none { it is Button }) {
                    origin = idx
                }
            }
            row.setOnMouseReleased { e ->
                if (origin >= 0) {
                    val y = e.sceneY
                    val target = queueRows.indexOfFirst { other ->
                        val b = other.localToScene(other.boundsInLocal)
                        y in b.minY..b.maxY
                    }
                    if (target >= 0 && target != origin) moveQueue(origin, target)
                }
                origin = -1
            }
        }
        queueTracks.children.setAll(queueRows)
    }

    private fun seekToSlider(source: Slider = seek) {
        val active = player ?: return
        if (durationMs <= 0L || !active.isSeekable) return
        runCatching { active.setTime((durationMs * source.value / 1000.0).toLong()) }
    }

    private fun updateProgress() {
        val active = player ?: return
        runCatching {
            val value = active.time()
            if (value >= 0L) {
                positionMs = value
                Platform.runLater { if (!disposed) renderProgress() }
            }
        }
    }

    private fun waveSeekControl(slider: Slider, preferredWidth: Double): StackPane {
        slider.styleClass += "music-wave-slider"
        val canvas = Canvas(320.0, 20.0).apply {
            isMouseTransparent = true
            widthProperty().bind(slider.widthProperty())
        }
        waveCanvases += canvas to slider
        slider.valueProperty().addListener { _, _, _ -> drawWave(canvas, slider) }
        slider.widthProperty().addListener { _, _, _ -> drawWave(canvas, slider) }
        val control = StackPane(canvas, slider).apply {
            alignment = Pos.CENTER
            minWidth = 0.0
            prefWidth = preferredWidth
            maxWidth = preferredWidth
            minHeight = 24.0
            prefHeight = 24.0
            maxHeight = 24.0
            slider.minWidth = 0.0
            slider.prefWidth = preferredWidth
            slider.maxWidth = Double.MAX_VALUE
            slider.maxHeight = 24.0
            Platform.runLater { drawWave(canvas, slider) }
        }
        var lastScrubAt = 0L
        fun scrubAt(x: Double) {
            val w = control.width
            if (w <= 0.0 || durationMs <= 0L || player?.isSeekable != true) return
            val now = System.currentTimeMillis()
            if (now - lastScrubAt < 70) return
            lastScrubAt = now
            slider.value = (x / w).coerceIn(0.0, 1.0) * 1000.0
            seekToSlider(slider)
        }
        control.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED) { e ->
            if (e.button == javafx.scene.input.MouseButton.PRIMARY) { scrubAt(e.x); e.consume() }
        }
        control.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_DRAGGED) { e ->
            if (e.isPrimaryButtonDown) { scrubAt(e.x); e.consume() }
        }
        control.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_RELEASED) { e ->
            if (e.button == javafx.scene.input.MouseButton.PRIMARY) { scrubAt(e.x); e.consume() }
        }
        return control
    }

    private fun drawWave(canvas: Canvas, slider: Slider) {
        val width = canvas.width
        val height = canvas.height
        if (width <= 0.0 || height <= 0.0) return
        val gc = canvas.graphicsContext2D
        gc.clearRect(0.0, 0.0, width, height)
        val progress = (slider.value / 1000.0).coerceIn(0.0, 1.0)
        val center = height / 2.0
        // Follow the active accent colour instead of sampling the thumb's painted
        // background (which is null until CSS layout runs and fell back to muddy grey).
        val playedColor = runCatching { Color.web(Theme.accent) }.getOrDefault(Color.web("#3b82f6"))
        val pendingColor = playedColor.deriveColor(0.0, 0.72, 0.86, 0.32)
        var x = 1.0
        while (x < width - 1.0) {
            val shape = kotlin.math.abs(
                kotlin.math.sin(x * 0.137 + wavePhase * 0.22 + 0.4) * 0.62 +
                kotlin.math.sin(x * 0.047 - wavePhase * 0.11 + 1.7) * 0.28 +
                kotlin.math.sin(x * 0.311 + wavePhase * 0.07 + 0.9) * 0.10
            )
            val swell = 0.55 + 0.45 * kotlin.math.abs(kotlin.math.sin(x * 0.009 + 0.8))
            val barHeight = (2.5 + shape * swell * (height * 0.78)).coerceAtMost(height - 2.0)
            gc.fill = if (x / width <= progress) playedColor else pendingColor
            gc.fillRoundRect(x, center - barHeight / 2.0, 2.2, barHeight, 2.2, 2.2)
            x += 4.0
        }
    }

    private fun renderProgress() {
        val progress = if (durationMs > 0L) (positionMs.toDouble() / durationMs * 1000.0).coerceIn(0.0, 1000.0) else 0.0
        if (!seek.isValueChanging) seek.value = progress
        if (!fullSeek.isValueChanging) fullSeek.value = progress
        fullSeek.isDisable = durationMs <= 0L || player?.isSeekable != true
        updateActiveLyric(positionMs)
        elapsed.text = duration(positionMs / 1000L)
        remaining.text = if (durationMs > 0L) "−" + duration((durationMs - positionMs).coerceAtLeast(0L) / 1000L) else "0:00"
        fullElapsed.text = elapsed.text
        fullRemaining.text = remaining.text
        seek.isDisable = durationMs <= 0L || player?.isSeekable != true
    }


    private fun searchLyricsManually() {
        val item = currentItem ?: return
        val query = TextInputDialog(item.title).apply {
            title = "Find lyrics"
            headerText = "Search lyrics for ${item.uploader}"
            contentText = "Song title:"
        }.showAndWait().orElse("").trim()
        if (query.isNotBlank()) loadSyncedLyrics(item, forceRefresh = true, queryOverride = query)
    }

    private fun loadSyncedLyrics(
        item: MusicExtractor.SearchItem,
        forceRefresh: Boolean = false,
        queryOverride: String? = null,
    ) {
        val request = lyricsGeneration.incrementAndGet()
        lyricsTimedRows.clear()
        activeLyricIndex = -1
        lyricsRows.children.clear()
        lyricsStatus.text = "Finding lyrics…"
        lyricsStatus.isManaged = true
        lyricsStatus.isVisible = true
        lyricsWorker.submit {
            val lines = runCatching { MusicExtractor.syncedLyrics(item, forceRefresh, queryOverride) }.getOrDefault(emptyList())
            Platform.runLater {
                if (disposed || request != lyricsGeneration.get() || currentItem?.url != item.url) return@runLater
                lyricsRows.children.clear()
                lyricsTimedRows.clear()
                activeLyricIndex = -1
                if (lines.isEmpty()) {
                    lyricsStatus.text = "No matching lyrics found. Try refreshing, or search the track title in Explore."
                    lyricsStatus.isManaged = true
                    lyricsStatus.isVisible = true
                    return@runLater
                }
                val hasTimedLyrics = lines.any { it.timeMs >= 0L }
                lyricsStatus.text = if (hasTimedLyrics) "" else "Plain lyrics · not synced to playback"
                lyricsStatus.isManaged = !hasTimedLyrics
                lyricsStatus.isVisible = !hasTimedLyrics
                lines.forEach { line ->
                    val label = Label(line.text).apply {
                        styleClass += "music-lyric-line"
                        isWrapText = true
                        maxWidth = 640.0
                    }
                    lyricsTimedRows.add(line.timeMs to label)
                    lyricsRows.children.add(label)
                }
                Platform.runLater { updateActiveLyric(positionMs) }
            }
        }
    }

    private fun updateActiveLyric(position: Long) {
        if (lyricsTimedRows.isEmpty() || lyricsTimedRows.first().first < 0L) return
        var low = 0
        var high = lyricsTimedRows.lastIndex
        var found = -1
        while (low <= high) {
            val middle = (low + high) ushr 1
            if (lyricsTimedRows[middle].first <= position) {
                found = middle
                low = middle + 1
            } else high = middle - 1
        }
        if (found == activeLyricIndex) return
        activeLyricIndex = found
        lyricsTimedRows.forEachIndexed { index, (_, label) ->
            label.styleClass.remove("music-lyric-active")
            if (index == found) label.styleClass.add("music-lyric-active")
        }
        if (found >= 0 && lyricsPanel.isVisible && activeSection == "now-playing") {
            Platform.runLater {
                if (disposed || !lyricsPanel.isVisible || activeSection != "now-playing" || found !in lyricsTimedRows.indices) return@runLater
                lyricsScroll.applyCss()
                lyricsScroll.layout()
                lyricsRows.applyCss()
                lyricsRows.layout()
                val label = lyricsTimedRows[found].second
                val viewportHeight = lyricsScroll.viewportBounds.height
                val contentHeight = lyricsRows.layoutBounds.height
                val maxScroll = (contentHeight - viewportHeight).coerceAtLeast(1.0)
                val target = ((label.layoutY + label.height / 2.0 - viewportHeight / 2.0) / maxScroll)
                    .coerceIn(0.0, 1.0)
                lyricsScrollTimeline.stop()
                lyricsScrollTimeline.keyFrames.setAll(
                    KeyFrame(Duration.millis(260.0), KeyValue(lyricsScroll.vvalueProperty(), target))
                )
                lyricsScrollTimeline.playFromStart()
            }
        }
    }

    private fun showLoading(message: String) {
        status.text = message
        statusLine.isManaged = true
        statusLine.isVisible = true
        loadingIndicator.isManaged = true
        loadingIndicator.isVisible = true
    }

    private fun hideLoading(message: String = " ") {
        loadingIndicator.isVisible = false
        loadingIndicator.isManaged = false
        status.text = message
        val keepMessage = message.isNotBlank() && message != " "
        statusLine.isVisible = keepMessage
        statusLine.isManaged = keepMessage
    }

    private fun playerButtonGraphic(iconName: String): StackPane {
        return StackPane(icon(iconName, 19.0)).apply {
            alignment = Pos.CENTER
            setMinSize(24.0, 24.0)
            setPrefSize(24.0, 24.0)
            setMaxSize(24.0, 24.0)
        }
    }

    private fun setPlayerButtonLoading(loading: Boolean, playing: Boolean = player?.isPlaying == true) {
        if (loading) {
            playerLoading.isManaged = true
            playerLoading.isVisible = true
            playPause.graphic = StackPane(playerLoading).apply {
                alignment = Pos.CENTER
                setMinSize(24.0, 24.0)
                setPrefSize(24.0, 24.0)
                setMaxSize(24.0, 24.0)
            }
        } else {
            playerLoading.isVisible = false
            playerLoading.isManaged = false
            playPause.graphic = playerButtonGraphic(if (playing) Icons.PAUSE else Icons.PLAY)
        }
    }

    private fun showPlayerLoading(message: String) {
        playerStatus.text = message
        playerStatusLine.isManaged = true; playerStatusLine.isVisible = true
        setPlayerButtonLoading(true)
    }

    private fun hidePlayerLoading(message: String = "") {
        setPlayerButtonLoading(false)
        playerStatus.text = message
        val keep = message.isNotBlank()
        playerStatusLine.isVisible = keep; playerStatusLine.isManaged = keep
    }

    private fun updateStatus(value: String) {
        // Keep buffering feedback in the dock, outside the scrolling player content.
        val bufferingPercent = Regex("""Buffering\s+(\d+)%""")
            .find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
        Platform.runLater {
            if (disposed) return@runLater
            if (bufferingPercent != null && bufferingPercent >= 100) {
                playerStatus.text = ""
                playerStatusLine.isManaged = false
                playerStatusLine.isVisible = false
                return@runLater
            }
            playerStatus.text = value
            playerStatusLine.isManaged = true
            playerStatusLine.isVisible = true
        }
    }

    private fun updatePlaybackState(value: String, playing: Boolean) {
        Platform.runLater {
            if (!disposed) {
                hidePlayerLoading(if (value == "Playing" || value == "Paused") "" else value)
                setPlayerButtonLoading(false, playing)
                fullPlayPause.graphic = playerButtonGraphic(if (playing) Icons.PAUSE else Icons.PLAY)
                fullPlayPause.isDisable = false
                if (playing) {
                    progressTimer.playFromStart()
                    visualizerTimeline.play()
                    waveTimeline.play()
                    musicBrandAnimationTimeline.play()
                    heroVisualizerTimeline.play()
                        } else {
                    visualizerTimeline.stop()
                    waveTimeline.stop()
                    visualizerBars.forEach { it.scaleY = 0.22 }
                    musicBrandAnimationTimeline.pause()
                    heroVisualizerTimeline.pause()
                        }
            }
        }
    }

    private fun duration(seconds: Long): String {
        if (seconds <= 0) return "0:00"
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val remainder = seconds % 60
        return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:${remainder.toString().padStart(2, '0')}"
        else "$minutes:${remainder.toString().padStart(2, '0')}"
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        progressTimer.stop()
        sleepTimer?.stop()
        sleepTimer = null
        visualizerTimeline.stop()
        waveTimeline.stop()
        musicBrandAnimationTimeline.stop()
        heroVisualizerTimeline.stop()
        sectionTransition?.stop()
        sectionTransition = null
        lyricsScrollTimeline.stop()
        recommendationRefreshTimeline.stop()
        searchGeneration.incrementAndGet()
        playGeneration.incrementAndGet()
        KeepAwake.off()
        val previous = player
        val transitionPrevious = transitionSnapshot?.player
        transitionSnapshot = null
        player = null
        searchWorker.shutdownNow()
        playbackWorker.shutdownNow()
        recommendationGeneration.incrementAndGet()
        queueGeneration.incrementAndGet()
        recommendationWorker.shutdownNow()
        queueRecommendationWorker.shutdownNow()
        offlineDownloadWorker.shutdownNow()
        lyricsGeneration.incrementAndGet()
        lyricsWorker.shutdownNow()
        prefetchWorker.shutdownNow()
        warmWorker.shutdownNow()
        listOfNotNull(previous, transitionPrevious).distinct().forEach { engine ->
            Thread({
                runCatching { engine.stop() }
                runCatching { engine.release() }
            }, "music-player-release").apply { isDaemon = true }.start()
        }
    }
}