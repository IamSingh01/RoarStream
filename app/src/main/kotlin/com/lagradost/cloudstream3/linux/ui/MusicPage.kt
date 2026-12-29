package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.KeepAwake
import com.lagradost.cloudstream3.linux.StreamProxy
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Native desktop music search and audio playback, backed by NewPipe Extractor and VLC. */
class MusicPage : StackPane(), Disposable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "music-extractor").apply { isDaemon = true }
    }
    private val searchGeneration = AtomicInteger()
    private val playGeneration = AtomicInteger()
    private var disposed = false
    private val searchField = TextField().apply {
        promptText = "Search songs, artists and albums"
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
    private val playPause = Button("Play").apply { setOnAction { togglePlayback() } }
    private val stopButton = Button("Stop").apply { setOnAction { stopPlayback() } }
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
        override fun timeChanged(ms: Long) = Unit
        override fun lengthChanged(ms: Long) = Unit
        override fun seekableChanged(seekable: Boolean) = Unit
        override fun streamAdded(audio: Boolean) = Unit
        override fun finished() {
            KeepAwake.off()
            updatePlaybackState("Playback finished", playing = false)
        }
        override fun error() {
            KeepAwake.off()
            updatePlaybackState("VLC could not play this audio stream", playing = false)
        }
    }
    private var player: PlayerEngine? = null

    init {
        styleClass += "music-page"
        video.isVisible = false
        video.isManaged = false
        video.minHeight = 0.0
        video.prefHeight = 0.0
        val searchButton = Button("Search").apply {
            styleClass += "btn-primary"
            setOnAction { search() }
        }
        val searchRow = HBox(10.0, searchField, searchButton).apply {
            alignment = Pos.CENTER_LEFT
            HBox.setHgrow(searchField, Priority.ALWAYS)
        }
        val playerControls = HBox(8.0, playPause, stopButton).apply { alignment = Pos.CENTER_LEFT }
        val playerCard = VBox(10.0, video, playerControls).apply {
            styleClass += "card"
            padding = Insets(14.0)
            maxWidth = Double.MAX_VALUE
        }
        val resultsCard = VBox(10.0, Label("Music results"), results).apply {
            styleClass += "card"
            padding = Insets(14.0)
            maxWidth = Double.MAX_VALUE
        }
        val pageContent = VBox(16.0, Label("Music").apply { styleClass += "page-title" }, searchRow, status, playerCard, resultsCard).apply {
            padding = Insets(22.0, 32.0, 36.0, 32.0)
            maxWidth = Double.MAX_VALUE
        }
        val scroll = ScrollPane(pageContent).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            styleClass += "page-scroll"
        }
        children.setAll(scroll)
    }

    private fun search() {
        val query = searchField.text?.trim().orEmpty()
        if (query.isBlank()) return
        val generation = searchGeneration.incrementAndGet()
        status.text = "Searching…"
        worker.submit {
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
        val play = Button("Play audio").apply { setOnAction { play(item) } }
        val actions = HBox(8.0, play).apply { alignment = Pos.CENTER_RIGHT }
        return HBox(12.0, description, actions).apply {
            styleClass += "provider-card"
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
        val previous = player
        player = null
        status.text = "Extracting audio stream…"
        worker.submit {
            try {
                previous?.let { old ->
                    runCatching { old.stop() }
                    runCatching { old.release() }
                }
                val media = MusicExtractor.resolveAudio(item.url)
                val proxied = StreamProxy.wrap(media.url, media.headers)
                Platform.runLater {
                    if (disposed || generation != playGeneration.get()) return@runLater
                    val next = VlcEngine(video, engineEvents)
                    player = next
                    val options = listOf(
                        ":network-caching=1500",
                        ":http-user-agent=${media.headers["User-Agent"].orEmpty()}",
                        ":http-referrer=${media.headers["Referer"].orEmpty()}",
                    )
                    if (next.open(proxied, options, null, media.headers)) {
                        status.text = "Playing audio: ${item.title}"
                        playPause.text = "Pause"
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
        KeepAwake.off()
        val previous = player
        player = null
        if (previous != null) worker.submit {
            runCatching { previous.stop() }
            runCatching { previous.release() }
        }
        playPause.text = "Play"
        status.text = "Stopped"
    }

    private fun updateStatus(value: String) {
        Platform.runLater { if (!disposed) status.text = value }
    }

    private fun updatePlaybackState(value: String, playing: Boolean) {
        Platform.runLater {
            if (!disposed) {
                status.text = value
                playPause.text = if (playing) "Pause" else "Play"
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
        searchGeneration.incrementAndGet()
        playGeneration.incrementAndGet()
        KeepAwake.off()
        val previous = player
        player = null
        worker.shutdownNow()
        if (previous != null) Thread({
            runCatching { previous.stop() }
            runCatching { previous.release() }
        }, "music-player-release").apply { isDaemon = true }.start()
    }
}
