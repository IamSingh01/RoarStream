package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.MainAPI
import javafx.animation.FadeTransition
import javafx.animation.Interpolator
import javafx.animation.KeyFrame
import javafx.animation.KeyValue
import javafx.animation.PauseTransition
import javafx.animation.ScaleTransition
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.beans.property.SimpleBooleanProperty
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.image.ImageView
import javafx.scene.input.ScrollEvent
import javafx.scene.layout.HBox
import javafx.scene.layout.Pane
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.shape.Rectangle
import javafx.util.Duration
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

const val POSTER_W = 152.0
const val POSTER_H = 228.0

// Poster metadata can fan out across every Home shelf at once. Keep that work bounded.
private val posterMetadataPermits = Semaphore(3)

fun roundedClip(node: Region, radius: Double) {
    val clip = Rectangle()
    clip.arcWidth = radius * 2
    clip.arcHeight = radius * 2
    clip.widthProperty().bind(node.widthProperty())
    clip.heightProperty().bind(node.heightProperty())
    node.clip = clip
}

fun qualityText(q: SearchQuality?): String? = when (q) {
    null -> null
    SearchQuality.FourK -> "4K"
    SearchQuality.BlueRay -> "BluRay"
    SearchQuality.HdCam -> "HDCAM"
    SearchQuality.CamRip -> "CAMRIP"
    SearchQuality.WebRip -> "WEB"
    else -> q.name.uppercase()
}

/** Gentle grow on hover, like the Android TV / desktop media centers. */
fun Node.hoverGrow(scale: Double = 1.02) {
    val grow = ScaleTransition(Duration.millis(100.0), this).apply { toX = scale; toY = scale; interpolator = Interpolator.EASE_OUT }
    val shrink = ScaleTransition(Duration.millis(100.0), this).apply { toX = 1.0; toY = 1.0; interpolator = Interpolator.EASE_OUT }
    setOnMouseEntered { shrink.stop(); grow.playFromStart() }
    setOnMouseExited { grow.stop(); shrink.playFromStart() }
}

/** Poster with rounded corners, quality/score badges and an optional progress bar. */
class PosterCard(
    title: String,
    posterUrl: String?,
    headers: Map<String, String>? = null,
    topLeft: String? = null,
    topRight: String? = null,
    progress: Double? = null,
    stamp: String? = null,
    width: Double = POSTER_W,
    height: Double = POSTER_H,
    /** Looks up a score (TMDB/AniList) once the card is on screen; shown at the bottom left. */
    rating: (suspend () -> String?)? = null,
    api: MainAPI? = null,
    private val menuItem: SearchResponse? = null,
    private val menuAction: ((Node) -> Unit)? = null,
    private val showDownloadInMenu: Boolean = false,
    onOpen: () -> Unit,
) : VBox() {
    init {
        styleClass += "poster-card"
        // Cards participate directly in keyboard focus so Back can restore the exact title.
        isFocusTraversable = true
        maxWidth = width
        prefWidth = width
        val image = ImageView()
        Images.load(image, posterUrl, width, height, headers)
        val frame = StackPane(image).apply {
            styleClass += "poster-frame"
            setMinSize(width, height)
            setMaxSize(width, height)
            if (posterUrl.isNullOrBlank()) children += label(title.take(40), "muted", "small").apply {
                isWrapText = true; maxWidth = width - 20; alignment = Pos.CENTER
            }
            topLeft?.let { children += label(it, "badge").also { b -> StackPane.setAlignment(b, Pos.TOP_LEFT); StackPane.setMargin(b, javafx.geometry.Insets(8.0)) } }
            topRight?.let { children += label(it, "badge", "accent").also { b -> StackPane.setAlignment(b, Pos.TOP_RIGHT); StackPane.setMargin(b, javafx.geometry.Insets(if (api == null) 8.0 else 44.0, 8.0, 8.0, 8.0)) } }
            stamp?.let { text ->
                children += Label(text).apply {
                    style = when (text) {
                        "WATCHED" -> "-fx-background-color: rgba(25,150,75,0.92); -fx-text-fill: white; -fx-font-weight: 900; -fx-font-size: 10px; -fx-padding: 4 7; -fx-background-radius: 5;"
                        "NEW EPISODES" -> "-fx-background-color: rgba(220,125,25,0.94); -fx-text-fill: white; -fx-font-weight: 900; -fx-font-size: 9px; -fx-padding: 4 6; -fx-background-radius: 5;"
                        else -> "-fx-background-color: rgba(61,123,253,0.92); -fx-text-fill: white; -fx-font-weight: 900; -fx-font-size: 10px; -fx-padding: 4 7; -fx-background-radius: 5;"
                    }
                    isMouseTransparent = true
                    StackPane.setAlignment(this, Pos.BOTTOM_RIGHT)
                    StackPane.setMargin(this, javafx.geometry.Insets(8.0))
                }
            }
            if (progress != null && progress > 0) children += progressBar(progress, width).also { StackPane.setAlignment(it, Pos.BOTTOM_LEFT) }
            if (rating != null) {
                val badge = label("", "tmdb-badge").apply {
                    isVisible = false
                    StackPane.setAlignment(this, Pos.BOTTOM_LEFT); StackPane.setMargin(this, javafx.geometry.Insets(8.0))
                }
                children += badge
                var started = false
                sceneProperty().addListener { _, _, scene ->
                    if (scene == null || started) return@addListener
                    started = true
                    ui.launch { posterMetadataPermits.withPermit { rating()?.let { badge.text = it; badge.isVisible = true } } }
                }
            }
            children += Region().apply { styleClass += "poster-ring"; setMinSize(width, height) }
        }
        roundedClip(frame, 10.0)
        val menuHandler: ((Node) -> Unit)? = menuAction ?: api?.let { provider ->
            { anchor -> menuItem?.let { showPosterCardMenu(anchor, provider, it, onOpen, showDownloadInMenu) } }
        }
        menuHandler?.let { handler ->
            frame.children += cardMenuButton(handler)
                .also { StackPane.setAlignment(it, Pos.TOP_RIGHT); StackPane.setMargin(it, javafx.geometry.Insets(8.0)) }
        }
        val name = label(title, "poster-title").apply {
            isWrapText = true
            maxWidth = width
            maxHeight = 34.0
        }
        children.addAll(frame, name)
        // Give the card keyboard focus when the pointer opens it, so Back can return
        // the cursor to this exact card instead of the hero/top of the page.
        setOnMousePressed { event ->
            if (event.button == javafx.scene.input.MouseButton.PRIMARY) requestFocus()
        }
        onClick(onOpen)
    }

    companion object {
        fun of(item: SearchResponse, api: MainAPI? = null, showDownloadInMenu: Boolean = true, onOpen: () -> Unit) = PosterCard(
            item.name, item.posterUrl, item.posterHeaders,
            topLeft = item.score?.toDouble(10)?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
            topRight = qualityText(item.quality),
            stamp = com.lagradost.cloudstream3.linux.Library.titleStamp(item.name),
            rating = if (com.lagradost.cloudstream3.linux.Metadata.posterRatings &&
                (com.lagradost.cloudstream3.linux.Metadata.hasTmdb || com.lagradost.cloudstream3.linux.Metadata.anilist)) {
                { com.lagradost.cloudstream3.linux.Metadata.posterRating(item) }
            } else null,
            api = api,
            menuItem = item,
            showDownloadInMenu = showDownloadInMenu,
            onOpen = onOpen,
        )
    }
}

fun progressBar(value: Double, width: Double, height: Double = 4.0): Node {
    val track = Region().apply { styleClass += "progress-track"; setMinSize(width, height); setMaxSize(width, height) }
    val fill = Region().apply {
        styleClass += "progress-fill"
        val w = (width * value.coerceIn(0.0, 1.0)).coerceAtLeast(3.0)
        setMinSize(w, height); setMaxSize(w, height)
    }
    return StackPane(track, fill).apply { alignment = Pos.CENTER_LEFT; setMaxSize(width, height) }
}


/** Consistent, isolated three-dot menu used by poster cards across Home, Search and shelves. */
fun cardMenuButton(action: (Node) -> Unit): Button = Button().apply {
    styleClass += "card-menu-button"
    graphic = icon(Icons.MORE, 18.0)
    tooltip("More options")
    isFocusTraversable = false
    setOnAction { action(this) }
    setOnMouseClicked { it.consume() }
}

private fun showPosterCardMenu(anchor: Node, api: MainAPI, item: SearchResponse, onOpen: () -> Unit, showDownload: Boolean) =
    showTitleCardMenu(anchor, api, item.url, item.name, item.posterUrl, onOpen, showDownload)

fun showTitleCardMenu(anchor: Node, api: MainAPI, url: String, name: String, posterUrl: String?, onOpen: () -> Unit, showDownload: Boolean = true) {
    val downloads = com.lagradost.cloudstream3.linux.Downloads.all()
        .filter { it.apiName == api.name && it.url == url }
    val active = downloads.filter {
        it.state == com.lagradost.cloudstream3.linux.Downloads.State.RUNNING ||
            it.state == com.lagradost.cloudstream3.linux.Downloads.State.QUEUED ||
            it.state == com.lagradost.cloudstream3.linux.Downloads.State.PAUSED
    }
    val done = downloads.firstOrNull { it.state == com.lagradost.cloudstream3.linux.Downloads.State.DONE }
    val failed = downloads.firstOrNull { it.state == com.lagradost.cloudstream3.linux.Downloads.State.FAILED }
    val watched = com.lagradost.cloudstream3.linux.Library.titleStamp(name) == "WATCHED"
    val rows = mutableListOf<Node>()
    rows += Popover.row(icon(Icons.OPEN, 18.0), "Open") { onOpen() }
    rows += Popover.row(icon(if (watched) Icons.REFRESH else Icons.CHECK, 18.0),
        if (watched) "Mark as unwatched" else "Mark as watched") {
        ui.launch {
            val response = runCatching { com.lagradost.cloudstream3.linux.Engine.load(api, url) }.getOrNull()
            val playables = response?.let { com.lagradost.cloudstream3.linux.Engine.playables(it) }.orEmpty()
            if (response == null || playables.isEmpty()) Toasts.show("Couldn't load this title to update its watched status")
            else if (watched) {
                com.lagradost.cloudstream3.linux.Library.markUnwatched(api.name, url, playables.map { it.data })
                Toasts.show("Marked as unwatched")
            } else {
                com.lagradost.cloudstream3.linux.Library.markWatched(api.name, url, response.name,
                    response.posterUrl ?: posterUrl,
                    playables.map { it.data to (if (playables.size > 1) it.label else null) })
                Toasts.show("Marked as watched")
            }
        }
    }
    if (showDownload) {
        rows += Popover.separator()
        when {
            active.isNotEmpty() -> rows += Popover.row(icon(Icons.CLOSE, 18.0), "Cancel download") {
                active.forEach { com.lagradost.cloudstream3.linux.Downloads.delete(it.id) }
                Toasts.show("Cancelled ${active.size} download(s)")
            }
            done != null -> {
                rows += Popover.row(icon(Icons.PLAY, 18.0), "Play downloaded copy") { DownloadsUi.play(done) }
                rows += Popover.row(icon(Icons.DELETE, 18.0), "Delete download") { com.lagradost.cloudstream3.linux.Downloads.delete(done.id) }
            }
            failed != null -> rows += Popover.row(icon(Icons.REFRESH, 18.0), "Retry download") {
                com.lagradost.cloudstream3.linux.Downloads.delete(failed.id)
                ui.launch {
                    val response = runCatching { com.lagradost.cloudstream3.linux.Engine.load(api, url) }.getOrNull()
                    val playable = response?.let { com.lagradost.cloudstream3.linux.Engine.playables(it).firstOrNull() }
                    if (response != null && playable != null) DownloadsUi.start(api, response, playable)
                    else Toasts.show("Couldn't prepare this download")
                }
            }
            else -> rows += Popover.row(icon(Icons.DOWNLOAD, 18.0), "Download") {
                ui.launch {
                    val response = runCatching { com.lagradost.cloudstream3.linux.Engine.load(api, url) }.getOrNull()
                    val playables = response?.let { com.lagradost.cloudstream3.linux.Engine.playables(it) }.orEmpty()
                    when {
                        response == null || playables.isEmpty() -> Toasts.show("No downloadable item was found")
                        playables.size > 1 -> Nav.open(api.name, url, name, posterUrl)
                        else -> DownloadsUi.start(api, response, playables.first())
                    }
                }
            }
        }
    }
    Popover.show(anchor, Popover.panel(*rows.toTypedArray(), minWidth = 160.0))
}

/** A small round button shown on a card when hovered. */
data class CardAction(val icon: String, val tooltip: String, val action: (javafx.scene.Node) -> Unit)

/** 16:9 card with a title overlay, for Continue Watching; [actions] appear at the top right on hover. */
/** Compact, landscape card for the unified watch history shelf. */
class HistoryCard(
    title: String, subtitle: String?, imageUrl: String?, progress: Double?,
    onOpen: () -> Unit, onRemove: () -> Unit, onPlay: () -> Unit,
    actions: List<CardAction> = emptyList(),
) : StackPane() {
    init {
        val w = 320.0
        val h = 160.0
        styleClass += "poster-card"
        setMinSize(w, h); setMaxSize(w, h)
        val image = ImageView()
        Images.load(image, imageUrl, w, h)
        image.isPreserveRatio = false
        val shade = Region().apply {
            style = "-fx-background-color: linear-gradient(to bottom, rgba(0,0,0,0.05), rgba(0,0,0,0.82));"
        }
        val text = vbox(2.0,
            label(title, "wide-title").apply { maxWidth = w - 24 },
            label(subtitle, "wide-sub").apply { maxWidth = w - 24; isVisible = !subtitle.isNullOrBlank() },
        ).apply { alignment = Pos.BOTTOM_LEFT; pad(0.0, 12.0, 12.0, 12.0) }
        val frame = StackPane(image, shade, text).apply {
            styleClass += "poster-frame"
            setMinSize(w, h); setMaxSize(w, h)
        }
        if (progress != null) frame.children += progressBar(progress, w)
            .also { StackPane.setAlignment(it, Pos.BOTTOM_LEFT) }
        roundedClip(frame, 10.0)
        children += frame
        // Reuse the same three compact hover actions used by My List > Continue Watching.
        val actionButtons = HBox(6.0).apply {
            maxWidth = Region.USE_PREF_SIZE
            maxHeight = Region.USE_PREF_SIZE
            opacity = 0.0
            StackPane.setAlignment(this, Pos.TOP_RIGHT)
            StackPane.setMargin(this, javafx.geometry.Insets(8.0, 8.0, 0.0, 8.0))
            actions.forEach { action ->
                children += StackPane(icon(action.icon, 16.0)).apply {
                    styleClass += "card-action"
                    tooltip(action.tooltip)
                    setOnMouseClicked { event -> event.consume(); action.action(this) }
                }
            }
        }
        if (actions.isNotEmpty()) frame.children += actionButtons
        val playIcon = icon(Icons.PLAY, 32.0).apply {
            styleClass += "history-play-icon"
            translateX = 2.0
        }
        val play = StackPane(playIcon).apply {
            style = "-fx-background-color: rgba(105,110,125,0.62); -fx-background-radius: 50%; " +
                "-fx-border-color: rgba(255,255,255,0.52); -fx-border-radius: 50%; -fx-border-width: 1.0; " +
                "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.38), 10, 0.18, 0, 2);"
            setMinSize(72.0, 72.0); setMaxSize(72.0, 72.0)
            StackPane.setAlignment(this, Pos.CENTER)
            opacity = 0.0
            isMouseTransparent = true
            tooltip("Play")
            setOnMousePressed { event ->
                if (event.button == javafx.scene.input.MouseButton.PRIMARY) {
                    event.consume()
                    onPlay()
                }
            }
        }
        children += play
        setOnMouseEntered {
            play.opacity = 1.0; play.isMouseTransparent = false
            FadeTransition(Duration.millis(150.0), actionButtons).apply { toValue = 1.0 }.play()
        }
        setOnMouseExited {
            play.opacity = 0.0; play.isMouseTransparent = true
            FadeTransition(Duration.millis(150.0), actionButtons).apply { toValue = 0.0 }.play()
        }
        frame.hoverGrow(1.02)
        onClick(onOpen)
    }
}

class WideCard(
    title: String, subtitle: String?, imageUrl: String?, progress: Double?,
    actions: List<CardAction> = emptyList(), onOpen: () -> Unit,
) : StackPane() {
    init {
        val w = 300.0
        val h = 169.0
        styleClass += "poster-card"
        setMinSize(w, h); setMaxSize(w, h)
        val image = ImageView()
        Images.load(image, imageUrl, w, h)
        val shade = Region().apply {
            style = "-fx-background-color: linear-gradient(to bottom, transparent 35%, rgba(0,0,0,0.92) 100%);"
        }
        val text = vbox(2.0,
            label(title, "wide-title").apply { maxWidth = w - 28 },
            label(subtitle, "wide-sub").apply { maxWidth = w - 28; isVisible = !subtitle.isNullOrBlank() },
        ).apply { alignment = Pos.BOTTOM_LEFT; pad(0.0, 14.0, 16.0, 14.0) }
        val play = StackPane(icon(Icons.PLAY, 22.0)).apply {
            style = "-fx-background-color: rgba(0,0,0,0.55); -fx-background-radius: 999; -fx-border-color: rgba(255,255,255,0.6); -fx-border-radius: 999;"
            setMaxSize(52.0, 52.0)
            opacity = 0.0
            (children[0] as Region).style += "-fx-background-color: white;"
        }
        val frame = StackPane(image, shade, text, play).apply { styleClass += "poster-frame"; setMinSize(w, h); setMaxSize(w, h) }
        if (progress != null) frame.children += progressBar(progress, w).also { StackPane.setAlignment(it, Pos.BOTTOM_LEFT) }
        frame.children += Region().apply { styleClass += "poster-ring" }
        roundedClip(frame, 12.0)
        children += frame
        frame.hoverGrow(1.03)
        val buttons = HBox(6.0).apply {
            maxWidth = Region.USE_PREF_SIZE; maxHeight = Region.USE_PREF_SIZE
            opacity = 0.0
            StackPane.setAlignment(this, Pos.TOP_RIGHT); StackPane.setMargin(this, javafx.geometry.Insets(8.0, 8.0, 0.0, 8.0))
            actions.forEach { a ->
                children += StackPane(icon(a.icon, 16.0)).apply {
                    styleClass += "card-action"
                    tooltip(a.tooltip)
                    setOnMouseClicked { it.consume(); a.action(this) }
                }
            }
        }
        if (actions.isNotEmpty()) frame.children += buttons
        setOnMouseEntered {
            FadeTransition(Duration.millis(150.0), play).apply { toValue = 1.0 }.play()
            FadeTransition(Duration.millis(150.0), buttons).apply { toValue = 1.0 }.play()
        }
        setOnMouseExited {
            FadeTransition(Duration.millis(150.0), play).apply { toValue = 0.0 }.play()
            FadeTransition(Duration.millis(150.0), buttons).apply { toValue = 0.0 }.play()
        }
        onClick(onOpen)
    }
}

/**
 * A titled horizontal row. Mouse-wheel scrolling passes through to the page, while
 * trackpad horizontal swipes, shift+wheel and the arrow buttons move the row.
 */
class Shelf(title: String, private val onViewAll: (() -> Unit)? = null, trailing: Node? = null, private val viewAllLabel: String = "View all") : VBox(12.0) {
    val row = HBox(14.0).apply { alignment = Pos.TOP_LEFT }
    // The viewport is as tall as its row (measured, not bound: a binding lags one layout pass,
    // which left rows squashed when their cards arrived after the first layout).
    private val viewport = object : Pane(row) {
        override fun computeMinHeight(width: Double) = row.prefHeight(-1.0)
        override fun computePrefHeight(width: Double) = row.prefHeight(-1.0)
    }
    private var target = 0.0
    private var animation: Timeline? = null
    // Horizontal offset remembered per shelf so returning from a details page or
    // switching tabs lands back at the same card in the row.
    private val positionKey = title.trim().lowercase()

    init {
        val header = HBox(10.0, label(title, "shelf-title"), spacer()).apply { styleClass += "shelf-header" }
        trailing?.let { header.children += it }
        onViewAll?.let { header.children += label(viewAllLabel, "link-button").onClick(it) }
        val clip = Rectangle()
        clip.widthProperty().bind(viewport.widthProperty())
        clip.heightProperty().bind(viewport.heightProperty().add(30))
        clip.y = -14.0
        viewport.clip = clip

        val left = arrow(Icons.CHEVRON_LEFT) { scrollBy(-1) }
        val right = arrow(Icons.CHEVRON_RIGHT) { scrollBy(1) }
        val stack = StackPane(viewport, left, right)
        StackPane.setAlignment(left, Pos.CENTER_LEFT)
        StackPane.setAlignment(right, Pos.CENTER_RIGHT)
        left.opacity = 0.0
        right.opacity = 0.0
        stack.setOnMouseEntered { updateArrows(left, right, show = true) }
        stack.setOnMouseExited { left.opacity = 0.0; right.opacity = 0.0 }
        row.translateXProperty().addListener { _, _, _ -> if (stack.isHover) updateArrows(left, right, true) }

        viewport.addEventFilter(ScrollEvent.SCROLL) { e ->
            val dx = if (e.isShiftDown) e.deltaY else e.deltaX
            if (dx == 0.0) return@addEventFilter
            // Trackpads emit many small momentum events. Apply them directly instead of
            // restarting an animation for every event, which makes every shelf stutter.
            target = (target + dx * 2.5).coerceIn(-maxOffset(), 0.0)
            animation?.stop()
            animation = null
            row.translateX = target
            positions[positionKey] = target
            e.consume()
        }
        positions[positionKey]?.let { saved ->
            fun restore() = Platform.runLater {
                Platform.runLater {
                    target = saved.coerceIn(-maxOffset(), 0.0)
                    row.translateX = target
                }
            }
            if (scene != null) restore() else sceneProperty().addListener { _, _, sc -> if (sc != null) restore() }
        }
        children.addAll(header, stack)
    }

    companion object {
        private val positions = java.util.concurrent.ConcurrentHashMap<String, Double>()
    }

    private fun updateArrows(left: Node, right: Node, show: Boolean) {
        left.opacity = if (show && row.translateX < -1) 1.0 else 0.0
        right.opacity = if (show && row.translateX > -(maxOffset() - 1)) 1.0 else 0.0
    }

    private fun maxOffset() = (row.width - viewport.width).coerceAtLeast(0.0)

    private fun arrow(path: String, action: () -> Unit) = Button().apply {
        styleClass += "shelf-arrow"
        graphic = icon(path, 22.0)
        setOnAction { action() }
    }

    private fun scrollBy(direction: Int) = move(target - direction * viewport.width * 0.8)

    private fun move(to: Double) {
        target = to.coerceIn(-maxOffset(), 0.0)
        positions[positionKey] = target
        animation?.stop()
        animation = Timeline(KeyFrame(Duration.millis(260.0), KeyValue(row.translateXProperty(), target, Interpolator.EASE_OUT))).apply { play() }
    }

    fun add(node: Node) {
        row.children += node
    }
}

/** Shimmer-free placeholder shown while a row loads. */
fun skeletonShelf(): Node {
    val row = HBox(14.0)
    repeat(8) { row.children += Region().apply { styleClass += "skeleton"; setMinSize(POSTER_W, POSTER_H) } }
    val title = Region().apply { styleClass += "skeleton"; setMinSize(180.0, 20.0); setMaxSize(180.0, 20.0) }
    return VBox(14.0, title, row).apply {
        val pulse = Timeline(
            KeyFrame(Duration.ZERO, KeyValue(opacityProperty(), 0.45)),
            KeyFrame(Duration.millis(800.0), KeyValue(opacityProperty(), 0.9)),
        )
        pulse.isAutoReverse = true
        pulse.cycleCount = Timeline.INDEFINITE
        pulse.play()
        sceneProperty().addListener { _, _, s -> if (s == null) pulse.stop() }
    }
}

/** Single-selection row of pill chips, optionally with the shared animated selection glider. */
class ChipGroup(private val onSelect: (Int) -> Unit, private val animated: Boolean = false) : HBox(8.0) {
    private val chips = mutableListOf<Label>()
    private val glider = Rectangle().apply {
        styleClass += "chip-glider"
        arcWidth = 22.0
        arcHeight = 22.0
        isManaged = false
        isMouseTransparent = true
        isVisible = false
    }
    private var glideTimeline: Timeline? = null
    var selected = -1
        private set

    init {
        alignment = Pos.CENTER_LEFT
        if (animated) children += glider
    }

    fun setItems(items: List<String>, select: Int = 0) {
        chips.clear()
        children.clear()
        if (animated) children += glider
        items.forEachIndexed { i, text ->
            // Never shrink a chip into "S…": rows of chips scroll or wrap instead.
            val chip = label(text, "chip").apply {
                if (animated) styleClass += "animated-chip"
                minWidth = Region.USE_PREF_SIZE
            }.onClick { select(i) }
            chips += chip
            children += chip
        }
        if (items.isNotEmpty()) select(select.coerceIn(0, items.lastIndex), notify = false)
    }

    fun select(index: Int, notify: Boolean = true) {
        if (index !in chips.indices) return
        chips.getOrNull(selected)?.styleClass?.remove("selected")
        selected = index
        chips[index].styleClass += "selected"
        if (animated) Platform.runLater { glideTo(index) }
        if (notify) onSelect(index)
    }

    private fun glideTo(index: Int) {
        val node = chips.getOrNull(index) ?: return
        applyCss()
        layout()
        val targetX = node.layoutX
        val targetWidth = node.boundsInParent.width.coerceAtLeast(1.0)
        val targetHeight = node.boundsInParent.height.coerceAtLeast(1.0)
        glideTimeline?.stop()
        glider.layoutY = (height - targetHeight) / 2.0
        if (!glider.isVisible) {
            glider.translateX = targetX
            glider.width = targetWidth
            glider.height = targetHeight
            glider.isVisible = true
        } else {
            glideTimeline = Timeline(
                KeyFrame(Duration.ZERO,
                    KeyValue(glider.translateXProperty(), glider.translateX),
                    KeyValue(glider.widthProperty(), glider.width)),
                KeyFrame(Duration.millis(310.0),
                    KeyValue(glider.translateXProperty(), targetX, Interpolator.EASE_BOTH),
                    KeyValue(glider.widthProperty(), targetWidth, Interpolator.EASE_BOTH))
            ).apply { playFromStart() }
        }
    }
}

/** iOS-style switch bound to a boolean. */
class Switch(initial: Boolean, onChange: (Boolean) -> Unit) : StackPane() {
    val on = SimpleBooleanProperty(initial)

    init {
        styleClass += "switch"
        val knob = Region().apply { styleClass += "switch-knob"; setMaxSize(18.0, 18.0); setMinSize(18.0, 18.0) }
        children += knob
        fun render(animated: Boolean) {
            styleClass.remove("on")
            if (on.get()) styleClass += "on"
            val x = if (on.get()) 10.0 else -10.0
            if (animated) animate(knob.translateXProperty(), x, 150.0) else knob.translateX = x
        }
        render(false)
        onClick {
            on.set(!on.get())
            render(true)
            onChange(on.get())
        }
    }
}

fun emptyState(iconPath: String, title: String, message: String, action: Node? = null): Node =
    VBox(12.0, icon(iconPath, 56.0), label(title, "h3"), label(message, "muted").apply { isWrapText = true; maxWidth = 420.0; alignment = Pos.CENTER }).apply {
        styleClass += "empty-state"
        alignment = Pos.CENTER
        pad(60.0)
        action?.let { children += it }
    }

/**
 * No internet: the logo, breathing, Try again,
 * and the way to the downloads, which still play.
 */
fun offlineState(onRetry: () -> Unit): Node {
    // The logo, breathing slowly.
    val goat = Logo(110.0).apply {
        javafx.animation.FadeTransition(javafx.util.Duration.millis(1400.0), this).apply {
            fromValue = 1.0; toValue = 0.55; isAutoReverse = true; cycleCount = javafx.animation.Animation.INDEFINITE; play()
        }
    }
    return VBox(12.0, goat, label("You're offline", "h3"),
        label("Stream Goat can't reach the internet. Check your Wi-Fi or cable, then try again. Downloaded titles still play.", "muted")
            .apply { isWrapText = true; maxWidth = 440.0; alignment = Pos.CENTER; textAlignment = javafx.scene.text.TextAlignment.CENTER },
        hbox(10.0,
            button("Try again", Icons.REFRESH, "btn-accent") { onRetry() },
            button("Downloads", Icons.DOWNLOAD, "btn-ghost") { LibraryPage.wantDownloads = true; Nav.window.show(Tab.LIBRARY) },
        ).apply { alignment = Pos.CENTER },
    ).apply {
        styleClass += "empty-state"
        alignment = Pos.CENTER
        pad(40.0)
    }
}

/** Bottom-center notifications. */
object Toasts {
    lateinit var host: VBox

    fun show(message: String, action: Pair<String, () -> Unit>? = null, seconds: Double = 4.0) {
        com.lagradost.cloudstream3.linux.Glitch.step("Message: $message")
        if (!::host.isInitialized) return
        val box = hbox(14.0, label(message).apply { isWrapText = true; maxWidth = 520.0 }).apply {
            styleClass += "toast"
            maxWidth = javafx.scene.layout.Region.USE_PREF_SIZE
        }
        action?.let { (text, run) -> box.children += label(text, "link-button").onClick { run(); host.children.remove(box) } }
        box.opacity = 0.0
        host.children += box
        FadeTransition(Duration.millis(180.0), box).apply { toValue = 1.0 }.play()
        PauseTransition(Duration.seconds(seconds)).apply {
            setOnFinished {
                FadeTransition(Duration.millis(250.0), box).apply { toValue = 0.0; setOnFinished { host.children.remove(box) } }.play()
            }
        }.play()
    }
}
