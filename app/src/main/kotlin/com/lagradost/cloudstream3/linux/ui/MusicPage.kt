package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.KeepAwake
import com.lagradost.cloudstream3.linux.MusicExtractor
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.control.ScrollPane
import javafx.scene.control.TextField
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.image.ImageView
import javafx.scene.control.Slider
import javafx.animation.KeyFrame
import javafx.animation.Timeline
import javafx.util.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Native desktop music search and audio playback, backed by NewPipe Extractor and VLC. */
class MusicPage : StackPane(), Disposable {
    private val searchWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-search").apply { isDaemon = true }
    }
    private val playbackWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-playback").apply { isDaemon = true }
    }
    private val searchGeneration = AtomicInteger()
    private val playGeneration = AtomicInteger()
    private var disposed = false
    private val searchField = TextField().apply {
        promptText = "Search songs, artists and albums"
        styleClass += "music-search-field"
        prefColumnCount = 34
        maxWidth = Double.MAX_VALUE
        setOnAction { search() }
    }
    private val status = Label("Search for music to get started.").apply {
        styleClass += "faint"
        isWrapText = true
    }
    private val results = VBox(8.0)
    private val video = VideoView()
    private val playPause = button(null, Icons.PLAY, "player-button") { togglePlayback() }.apply {
        tooltip("Play / pause")
        isDisable = true
    }
    private val stopButton = button(null, Icons.STOP, "player-button") { stopPlayback() }.apply {
        tooltip("Stop")
        isDisable = true
    }
    private val engineEvents = object : EngineEvents {
        override fun playing() {
            KeepAwake.on()
            updatePlaybackState("Playing", playing = true)
        }
        override fun paused() {
            KeepAwake.off()
            updatePlaybackState("Paused", playing = false)
        }
        override fun buffering(cache: Float) = updateStatus("Buffering ${cache.toInt()}%")
        override fun timeChanged(ms: Long) {
            positionMs = ms.coerceAtLeast(0L)
            Platform.runLater { if (!disposed) renderProgress() }
        }
        override fun lengthChanged(ms: Long) {
            durationMs = ms.coerceAtLeast(0L)
            Platform.runLater { if (!disposed) renderProgress() }
        }
        override fun seekableChanged(seekable: Boolean) {
            Platform.runLater { if (!disposed) seek.isDisable = !seekable || durationMs <= 0L }
        }
        override fun streamAdded(audio: Boolean) = Unit
        override fun finished() {
            KeepAwake.off()
            progressTimer.stop()
            updatePlaybackState("Playback finished", playing = false)
        }
        override fun error() {
            KeepAwake.off()
            progressTimer.stop()
            updatePlaybackState("Audio stream failed", playing = false)
        }
    }
    private var player: PlayerEngine? = null
    private var durationMs = 0L
    private var positionMs = 0L
    private val artwork = ImageView().apply { fitWidth = 56.0; fitHeight = 56.0; isPreserveRatio = false; isSmooth = true }
    private val nowTitle = Label("Nothing playing").apply { styleClass += "music-now-title" }
    private val nowArtist = Label("Choose a track").apply { styleClass += "music-now-artist" }
    private val elapsed = Label("0:00").apply { styleClass += "music-time" }
    private val remaining = Label("0:00").apply { styleClass += "music-time" }
    private val seek = Slider(0.0, 1000.0, 0.0).apply {
        styleClass += "music-seek"
        isDisable = true
        setOnMouseReleased { seekToSlider() }
        valueChangingProperty().addListener { _, was, changing -> if (was && !changing) seekToSlider() }
    }
    private val progressTimer = Timeline(KeyFrame(Duration.millis(500.0), { updateProgress() })).apply {
        cycleCount = Timeline.INDEFINITE
    }

    init {
        styleClass += "music-page"
        video.isVisible = false
        video.isManaged = false
        video.minHeight = 0.0
        video.prefHeight = 0.0
        val searchButton = button("Search", Icons.SEARCH, "btn-primary") { search() }
        val searchRow = HBox(10.0, searchField, searchButton).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(searchField, Priority.ALWAYS)
        }
        val resultsCard = VBox(10.0, Label("Music results"), results).apply {
            styleClass += "card"
            padding = Insets(14.0)
            maxWidth = Double.MAX_VALUE
        }
        val pageContent = VBox(16.0, Label("Music").apply { styleClass += "page-title" }, searchRow, status, resultsCard).apply {
            padding = Insets(22.0, 32.0, 36.0, 32.0)
            maxWidth = Double.MAX_VALUE
        }
        val scroll = ScrollPane(pageContent).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "page-scroll"
        }
        val dock = HBox(18.0,
            StackPane(artwork).apply { styleClass += "music-now-art"; setMinSize(56.0, 56.0); setMaxSize(56.0, 56.0) },
            VBox(4.0, nowTitle, nowArtist).apply { alignment = Pos.CENTER_LEFT; minWidth = 170.0 },
            elapsed, seek, remaining, playPause, stopButton
        ).apply {
            styleClass += "music-player-dock"
            alignment = Pos.CENTER_LEFT
            padding = Insets(14.0, 24.0, 14.0, 24.0)
            minHeight = 92.0
            HBox.setHgrow(seek, Priority.ALWAYS)
        }
        val layout = VBox(scroll, dock).apply { VBox.setVgrow(scroll, Priority.ALWAYS) }
        children.setAll(layout)
    }

    private fun search() {
        val query = searchField.text?.trim().orEmpty()
        if (query.isBlank()) return
        val generation = searchGeneration.incrementAndGet()
        status.text = "Searching…"
        searchWorker.submit {
            try {
                val found = MusicExtractor.search(query)
                Platform.runLater {
                    if (disposed || generation != searchGeneration.get()) return@runLater
                    results.children.setAll(found.map { resultRow(it) })
                    status.text = if (found.isEmpty()) "No results found." else "${found.size} results"
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (disposed || generation != searchGeneration.get()) return@runLater
                    status.text = "Search failed: ${error.message ?: error.javaClass.simpleName}"
                    results.children.clear()
                }
            }
        }
    }

    private fun resultRow(item: MusicExtractor.SearchItem): HBox {
        val cover = ImageView().apply {
            fitWidth = 54.0
            fitHeight = 54.0
            isPreserveRatio = false
            Images.load(this, item.thumbnailUrl, 54.0, 54.0)
        }
        val title = Label(item.title).apply {
            styleClass += "provider-name"
            isWrapText = true
        }
        val details = listOf(item.uploader.takeIf { it.isNotBlank() }, duration(item.durationSeconds))
            .filterNotNull().joinToString(" · ")
        val metadata = Label(details).apply {
            styleClass += "faint"
            isWrapText = true
        }
        val description = VBox(4.0, title, metadata)
        val play = button(null, Icons.PLAY, "player-button") { play(item) }.apply { tooltip("Play audio") }
        val actions = HBox(8.0, play).apply { alignment = Pos.CENTER_RIGHT }
        return HBox(14.0, cover, description, actions).apply {
            styleClass += "music-track-row"
            alignment = Pos.CENTER_LEFT
            padding = Insets(10.0)
            HBox.setHgrow(description, Priority.ALWAYS)
            maxWidth = Double.MAX_VALUE
        }
    }

    private fun play(item: MusicExtractor.SearchItem) {
        if (Vlc.factory == null) {
            status.text = "The built-in VLC player is unavailable."
            return
        }
        val generation = playGeneration.incrementAndGet()
        durationMs = 0L
        positionMs = 0L
        progressTimer.stop()
        playPause.isDisable = true
        stopButton.isDisable = true
        playPause.graphic = icon(Icons.PLAY, 18.0)
        nowTitle.text = item.title
        nowArtist.text = item.uploader
        Images.load(artwork, item.thumbnailUrl, 56.0, 56.0)
        seek.value = 0.0
        seek.isDisable = true
        val previous = player
        player = null
        status.text = "Extracting audio stream…"
        playbackWorker.submit {
            try {
                previous?.let { old ->
                    runCatching { old.stop() }
                    runCatching { old.release() }
                }
                val media = MusicExtractor.resolveAudio(item.url)
                val directUrl = media.url
                Platform.runLater {
                    if (disposed || generation != playGeneration.get()) return@runLater
                    val next = VlcEngine(video, engineEvents)
                    player = next
                    val options = listOf(
                        ":network-caching=1000",
                        ":http-user-agent=${media.headers["User-Agent"].orEmpty()}",
                        ":http-referrer=${media.headers["Referer"].orEmpty()}",
                    )
                    if (next.open(directUrl, options, null, media.headers)) {
                        playPause.isDisable = false
                        stopButton.isDisable = false
                        progressTimer.playFromStart()
                        seek.isDisable = false
                        status.text = "Playing audio: ${item.title}"
                        playPause.graphic = icon(Icons.PAUSE, 18.0)
                    } else {
                        next.release()
                        player = null
                        status.text = "VLC could not start this audio stream."
                    }
                }
            } catch (error: Throwable) {
                Platform.runLater {
                    if (!disposed) status.text = "Playback failed: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    private fun togglePlayback() {
        val active = player ?: return
        if (active.isPlaying) active.pause() else active.play()
    }

    private fun stopPlayback() {
        playGeneration.incrementAndGet()
        progressTimer.stop()
        KeepAwake.off()
        val previous = player
        player = null
        if (previous != null) playbackWorker.submit {
            runCatching { previous.stop() }
            runCatching { previous.release() }
        }
        durationMs = 0L
        positionMs = 0L
        playPause.graphic = icon(Icons.PLAY, 18.0)
        playPause.isDisable = true
        stopButton.isDisable = true
        seek.value = 0.0
        seek.isDisable = true
        elapsed.text = "0:00"
        remaining.text = "0:00"
        status.text = "Stopped"
    }

    private fun seekToSlider() {
        val active = player ?: return
        if (durationMs <= 0L || !active.isSeekable) return
        runCatching { active.setTime((durationMs * seek.value / 1000.0).toLong()) }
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

    private fun renderProgress() {
        if (!seek.isValueChanging) {
            seek.value = if (durationMs > 0L) (positionMs.toDouble() / durationMs * 1000.0).coerceIn(0.0, 1000.0) else 0.0
        }
        elapsed.text = duration(positionMs / 1000L)
        remaining.text = if (durationMs > 0L) "-" + duration((durationMs - positionMs).coerceAtLeast(0L) / 1000L) else "0:00"
        seek.isDisable = durationMs <= 0L || player?.isSeekable != true
    }

    private fun updateStatus(value: String) {
        Platform.runLater { if (!disposed) status.text = value }
    }

    private fun updatePlaybackState(value: String, playing: Boolean) {
        Platform.runLater {
            if (!disposed) {
                status.text = value
                playPause.graphic = icon(if (playing) Icons.PAUSE else Icons.PLAY, 18.0)
            }
        }
    }

    private fun duration(seconds: Long): String {
        if (seconds <= 0) return "Duration unknown"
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
        searchGeneration.incrementAndGet()
        playGeneration.incrementAndGet()
        KeepAwake.off()
        val previous = player
        player = null
        searchWorker.shutdownNow()
        playbackWorker.shutdownNow()
        if (previous != null) Thread({
            runCatching { previous.stop() }
            runCatching { previous.release() }
        }, "music-player-release").apply { isDaemon = true }.start()
    }
}
