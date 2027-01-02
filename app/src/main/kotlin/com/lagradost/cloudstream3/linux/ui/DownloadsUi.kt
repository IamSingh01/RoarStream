package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.linux.Downloads
import com.lagradost.cloudstream3.linux.Downloads.State
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.OfflineApi
import com.lagradost.cloudstream3.linux.Playable
import javafx.application.Platform
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.Button
import javafx.scene.image.ImageView
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Download buttons for title pages and the Downloads tab of the Library. */
object DownloadsUi {
    /** Runs [update] now and whenever downloads change, while [node] is on screen. */
    fun <T : Node> live(node: T, update: (T) -> Unit): T {
        var off: (() -> Unit)? = null
        var pending = false
        update(node)
        node.sceneProperty().addListener { _, _, scene ->
            off?.invoke(); off = null
            if (scene != null) {
                update(node)
                off = Downloads.onChange {
                    if (pending) return@onChange
                    pending = true
                    Platform.runLater { pending = false; update(node) }
                }
            }
        }
        return node
    }

    private fun transferSize(i: Downloads.Item): String = when {
        i.bytes <= 0 -> ""
        i.total > 0 -> " · ${human(i.bytes)} / ${human(i.total)}"
        else -> " · ${human(i.bytes)} downloaded"
    }

    fun status(i: Downloads.Item): String = when (i.state) {
        State.QUEUED -> "Waiting"
        State.RUNNING -> (if (i.progress >= 0) "${(i.progress * 100).toInt()}%" else if (i.bytes > 0) "Downloading" else "Starting…") +
            transferSize(i) +
            (if (i.speed > 0) " · ${human(i.speed)}/s" else "") + (i.secondsLeft.takeIf { it >= 0 }?.let { " · ${eta(it)} left" } ?: "")
        State.PAUSED -> "Paused" + (if (i.progress > 0) " at ${(i.progress * 100).toInt()}%" else "") + transferSize(i)
        State.DONE -> "Downloaded" + (if (i.total > 0) " · ${human(i.total)}" else "")
        State.FAILED -> "Failed: ${i.error ?: "unknown error"}"
    }

    fun eta(seconds: Long): String = when {
        seconds >= 3600 -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
        seconds >= 60 -> "${seconds / 60} min"
        else -> "$seconds s"
    }

    fun human(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.0f MB".format(bytes / (1L shl 20).toDouble())
        else -> "${bytes / 1024} KB"
    }

    /** "Download" on a movie's page; shows progress and offers pause, resume or delete. */
    fun button(api: MainAPI, r: LoadResponse, p: Playable, label: String = "Download"): Button {
        val b = button(label, Icons.DOWNLOAD, "btn-ghost") {}
        b.setOnAction {
            val item = Downloads.get(api.name, p.data)
            if (item == null) start(api, r, p) else menu(b, item)
        }
        return live(b) { btn ->
            val item = Downloads.get(api.name, p.data)
            btn.text = when (item?.state) {
                null -> label
                State.RUNNING -> "Downloading " + (if (item.progress >= 0) "${(item.progress * 100).toInt()}%" else "…")
                State.QUEUED -> "Download waiting"
                State.PAUSED -> "Download paused"
                State.DONE -> "Downloaded"
                State.FAILED -> "Download failed"
            }
            btn.graphic = icon(if (item?.state == State.DONE) Icons.CHECK else Icons.DOWNLOAD, 18.0)
            btn.styleClass.remove("active"); if (item?.state == State.DONE) btn.styleClass += "active"
        }
    }

    /** A small round download icon for an episode card; the ring fills with progress. */
    fun episodeBadge(api: MainAPI, r: LoadResponse, p: Playable): Node {
        val text = label("", "dl-badge-text")
        val box = javafx.scene.layout.HBox(4.0, icon(Icons.DOWNLOAD, 16.0), text).apply {
            styleClass += "dl-badge"
            alignment = Pos.CENTER
            setMaxSize(javafx.scene.layout.Region.USE_PREF_SIZE, javafx.scene.layout.Region.USE_PREF_SIZE)
        }
        box.setOnMouseClicked { e ->
            e.consume()
            val item = Downloads.get(api.name, p.data)
            if (item == null) start(api, r, p) else menu(box, item)
        }
        return live(box) { b ->
            val item = Downloads.get(api.name, p.data)
            b.styleClass.removeAll("idle", "busy", "done", "failed")
            b.styleClass += when (item?.state) { null -> "idle"; State.DONE -> "done"; State.FAILED -> "failed"; else -> "busy" }
            b.children[0] = icon(if (item?.state == State.DONE) Icons.CHECK else Icons.DOWNLOAD, 16.0)
            text.text = item?.takeIf { it.state == State.RUNNING || it.state == State.PAUSED }?.progress?.takeIf { it >= 0 }?.let { "${(it * 100).toInt()}%" } ?: ""
            text.isVisible = text.text.isNotEmpty(); text.isManaged = text.isVisible
            Tooltip(b, item?.let { status(it) } ?: "Download for offline viewing")
        }
    }

    private fun Tooltip(node: Node, text: String) {
        javafx.scene.control.Tooltip.uninstall(node, null)
        (node.properties["dl-tip"] as? javafx.scene.control.Tooltip)?.let { javafx.scene.control.Tooltip.uninstall(node, it) }
        val tip = javafx.scene.control.Tooltip(text).apply { showDelay = javafx.util.Duration.millis(300.0) }
        node.properties["dl-tip"] = tip
        javafx.scene.control.Tooltip.install(node, tip)
    }

    /** Ask on every download whether to use RoarStream's internal downloader or XDM. */
    fun start(api: MainAPI, r: LoadResponse, p: Playable) {
        Nav.window.showOverlay(DownloadMethodChooser { external ->
            if (external) {
                val managers = ExternalDownloadManager.detect()
                if (managers.isEmpty()) {
                    Toasts.show("No supported external download manager was detected. Install XDM or Hydra, or add aria2c to PATH.")
                } else {
                    Nav.window.showOverlay(DownloadManagerChooser(managers) { manager ->
                        Nav.window.showOverlay(DownloadChooser(api, r, p) { choice, link ->
                            if (link == null) Toasts.show("No downloadable source was found")
                            else ui.launch {
                                val title = Playback.title(r, p, Engine.playables(r).size)
                                runCatching { withContext(Dispatchers.IO) { manager.launch(link, choice, title) } }
                                    .onSuccess { Toasts.show("Download request sent to ${manager.name}: $title") }
                                    .onFailure { Toasts.show("Couldn't send to ${manager.name}: ${it.message ?: it}") }
                            }
                        })
                    })
                }
            } else if (com.lagradost.cloudstream3.linux.Settings.downloadAsk) {
                Nav.window.showOverlay(DownloadChooser(api, r, p) { choice, _ -> begin(api, r, p, choice) })
            } else begin(api, r, p, null)
        })
    }

    private fun begin(api: MainAPI, r: LoadResponse, p: Playable, choice: Downloads.Choice?) {
        Downloads.start(api, r, p, choice)
        Toasts.show("Downloading ${if (Engine.playables(r).size > 1) "${r.name} ${shortCode(p)}" else r.name}", "Downloads" to { LibraryPage.wantDownloads = true; Nav.window.show(Tab.LIBRARY) })
    }

    fun menu(anchor: Node, item: Downloads.Item) {
        val rows = mutableListOf<Node>()
        rows += Popover.row(null, status(item).take(60)) {}
        rows += Popover.separator()
        rows += Popover.row(icon(Icons.SEARCH, 18.0), "Open original source") {
            Nav.open(item.apiName, item.url, item.title, item.poster)
        }
        when (item.state) {
            State.DONE -> rows += Popover.row(icon(Icons.PLAY, 18.0), "Play downloaded copy") { play(item) }
            State.RUNNING, State.QUEUED -> rows += Popover.row(icon(Icons.PAUSE, 18.0), "Pause") { Downloads.pause(item.id) }
            State.PAUSED -> rows += Popover.row(icon(Icons.REFRESH, 18.0), "Resume") { Downloads.resume(item.id) }
            State.FAILED -> rows += Popover.row(icon(Icons.REFRESH, 18.0), "Try again") { Downloads.retry(item.id) }
        }
        rows += Popover.row(icon(Icons.FOLDER, 18.0), "Show in folder") { openFolder() }
        rows += Popover.row(icon(Icons.DELETE, 18.0), if (item.state == State.DONE) "Delete download" else "Cancel and delete") { deleteWithUndo(item) }
        Popover.show(anchor, Popover.panel(*rows.toTypedArray()), alignRight = false)
    }

    /** Deletes a download and offers a few seconds of Undo. */
    fun deleteWithUndo(item: Downloads.Item) {
        val deleted = Downloads.deleteWithUndo(item.id) ?: run { Downloads.delete(item.id); return }
        Toasts.show("Download deleted", "Undo" to { Downloads.restoreDeleted(deleted) }, 8.0)
    }

    fun play(item: Downloads.Item) {
        ui.launch {
            if (item.file == null || !File(item.file).isFile) { Toasts.show("The file is gone: ${item.file ?: ""}"); return@launch }
            val api = OfflineApi(item.apiName)
            val r = api.response(item)
            val p = Engine.playables(r).firstOrNull { it.data == item.data } ?: return@launch
            Playback.open(api, r, p)
        }
    }

    fun openFolder() {
        val dir = Downloads.folder().apply { mkdirs() }
        com.lagradost.cloudstream3.linux.Os.open(dir.absolutePath)
    }

    /** The Library's Downloads tab: active transfers and completed files stay separate. */
    fun page(): Node {
        val list = Downloads.all()
        val head = hbox(12.0, label(Downloads.folder().path, "muted", "small"), spacer(),
            button("Open folder", Icons.FOLDER, "btn-ghost", "btn-small") { openFolder() })
        if (list.isEmpty()) return VBox(18.0, head, emptyState(Icons.DOWNLOAD, "No downloads",
            "Use Download on a movie, or the download icon on an episode, to watch it later without a connection."))

        fun section(title: String, entries: List<Downloads.Item>, empty: String): Node {
            val content = VBox(16.0, label(title, "h2"))
            if (entries.isEmpty()) {
                content.children += label(empty, "muted", "small")
                return content
            }
            val groups = entries.groupBy { it.apiName + "\n" + it.url }.values
            for (g in groups) {
                val first = g.first()
                val poster = ImageView().apply { fitWidth = 72.0; fitHeight = 108.0; isPreserveRatio = false }
                Images.load(poster, first.poster, 72.0, 108.0, null)
                val posterBox = StackPane(poster).apply {
                    styleClass += "poster-frame"
                    setMinSize(72.0, 108.0); setMaxSize(72.0, 108.0); roundedClip(this, 8.0)
                }
                val rows = VBox(8.0)
                g.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 })).forEach { rows.children += row(it) }
                val done = g.filter { it.state == State.DONE }
                val header = hbox(12.0, label(first.title, "h3"), label(first.apiName, "tag"), spacer(),
                    label(if (title == "Downloaded") "${human(done.sumOf { it.total })}" else "${g.size} item(s)", "muted", "small"))
                content.children += hbox(18.0, posterBox,
                    VBox(10.0, header, rows).apply { javafx.scene.layout.HBox.setHgrow(this, javafx.scene.layout.Priority.ALWAYS) }
                ).apply { alignment = Pos.TOP_LEFT }
            }
            return content
        }

        return VBox(28.0, head,
            section("Downloading", list.filter { it.state == State.RUNNING || it.state == State.QUEUED }, "No active downloads."),
            section("Paused", list.filter { it.state == State.PAUSED }, "No paused downloads."),
            section("Failed", list.filter { it.state == State.FAILED }, "No failed downloads."),
            section("Downloaded", list.filter { it.state == State.DONE }, "Completed downloads will appear here.")
        )
    }

    private fun row(item: Downloads.Item): Node {
        val code = listOfNotNull(item.season?.let { "S$it" }, item.episode?.let { "E$it" }).joinToString(" ")
        val title = label(when {
            !item.isEpisode -> "Movie"
            code.isNotEmpty() -> listOfNotNull(code, item.episodeName).joinToString(" · ")
            else -> item.label ?: item.episodeName ?: "Episode"
        }, "bold")
        val stat = label("", "muted", "small")
        val bar = StackPane()
        val actions = hbox(6.0)
        val sourceButton = button("Source", Icons.SEARCH, "btn-ghost", "btn-small") {
            Downloads.get(item.id)?.let { Nav.open(it.apiName, it.url, it.title, it.poster) }
        }.tooltip("Open the original source to download again")
        val playButton = button("Play", Icons.PLAY, "btn-accent", "btn-small") {
            Downloads.get(item.id)?.let { play(it) }
        }
        val toggleButton = button(null, Icons.PAUSE, "btn-ghost", "btn-small") {
            Downloads.get(item.id)?.let {
                when (it.state) {
                    State.RUNNING, State.QUEUED -> Downloads.pause(it.id)
                    State.PAUSED -> Downloads.resume(it.id)
                    State.FAILED -> Downloads.retry(it.id)
                    State.DONE -> Unit
                }
            }
        }
        val deleteButton = button(null, Icons.DELETE, "btn-ghost", "btn-small") {
            Downloads.get(item.id)?.let { deleteWithUndo(it) }
        }
        actions.children.setAll(playButton, toggleButton, sourceButton, deleteButton)
        val row = hbox(14.0, VBox(3.0, title, stat).apply { minWidth = 260.0; maxWidth = 420.0 }, bar, spacer(), actions).apply {
            styleClass.addAll("card-row", "hover-row"); pad(10.0, 12.0)
        }
        return live(row) {
            val i = Downloads.get(item.id)
            if (i == null) {
                row.isVisible = false
                row.isManaged = false
                return@live
            }
            stat.text = status(i)
            stat.styleClass.remove("bad"); if (i.state == State.FAILED) stat.styleClass += "bad"
            bar.children.setAll(if (i.state != State.DONE && i.progress >= 0) progressBar(i.progress, 200.0) else javafx.scene.layout.Region())
            playButton.isVisible = i.state == State.DONE
            playButton.isManaged = playButton.isVisible
            toggleButton.isVisible = i.state != State.DONE
            toggleButton.isManaged = toggleButton.isVisible
            toggleButton.graphic = icon(
                when (i.state) { State.RUNNING, State.QUEUED -> Icons.PAUSE; State.PAUSED, State.FAILED -> Icons.REFRESH; State.DONE -> Icons.PLAY },
                18.0
            )
            toggleButton.tooltip(when (i.state) {
                State.RUNNING, State.QUEUED -> "Pause"
                State.PAUSED -> "Resume"
                State.FAILED -> "Try again"
                State.DONE -> "Play"
            })
            deleteButton.tooltip(if (i.state == State.DONE) "Delete download" else "Cancel and delete")
        }
    }
}

/** Lists only external download tools detected with a supported macOS command-line handoff. */
class DownloadManagerChooser(
    managers: List<ExternalDownloadManager>,
    private val onChoose: (ExternalDownloadManager) -> Unit,
) : StackPane() {
    init {
        val scrim = javafx.scene.layout.Region().apply {
            styleClass += "scrim"
            onClick { Nav.window.closeOverlay() }
        }
        val rows = managers.map { manager ->
            button("Download externally with ${manager.name}", Icons.DOWNLOAD, "btn-ghost") {
                Nav.window.closeOverlay()
                onChoose(manager)
            }.apply { maxWidth = Double.MAX_VALUE }
        }
        val sheet = VBox(16.0,
            hbox(14.0, label("Choose download manager", "h2"), spacer(),
                button(null, Icons.CLOSE, "btn-ghost") { Nav.window.closeOverlay() }),
            label("Detected on this Mac", "muted"),
            *rows.toTypedArray(),
        ).apply {
            styleClass += "sheet"
            pad(24.0, 26.0, 24.0, 26.0)
            maxWidth = 520.0
            maxHeight = javafx.scene.layout.Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
    }
}

/** Shown for every new download so the user chooses the destination explicitly. */
class DownloadMethodChooser(private val onChoose: (external: Boolean) -> Unit) : StackPane() {
    init {
        val scrim = javafx.scene.layout.Region().apply {
            styleClass += "scrim"
            onClick { Nav.window.closeOverlay() }
        }
        val sheet = VBox(16.0,
            hbox(14.0, label("Choose download method", "h2"), spacer(),
                button(null, Icons.CLOSE, "btn-ghost") { Nav.window.closeOverlay() }),
            label("Where would you like to download this media?", "muted"),
            button("Download", Icons.DOWNLOAD, "btn-primary") {
                Nav.window.closeOverlay()
                onChoose(false)
            }.apply { maxWidth = Double.MAX_VALUE },
            button("Download externally", Icons.DOWNLOAD, "btn-ghost") {
                Nav.window.closeOverlay()
                onChoose(true)
            }.apply { maxWidth = Double.MAX_VALUE },
        ).apply {
            styleClass += "sheet"
            pad(24.0, 26.0, 24.0, 26.0)
            maxWidth = 520.0
            maxHeight = javafx.scene.layout.Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
    }
}

/**
 * "Download": which source, then which quality inside it (stream sources hold several). "Best (automatic)" is
 * first. Shown over the page; Settings → Storage → "Ask which source and quality" turns it off.
 */
class DownloadChooser(
    private val api: MainAPI,
    private val response: LoadResponse,
    private val playable: Playable,
    private val onPick: (Downloads.Choice?, com.lagradost.cloudstream3.utils.ExtractorLink?) -> Unit,
) : StackPane(), Disposable {
    private val sources = SourceCollector(api, playable)
    private val list = VBox(8.0)
    private val status = javafx.scene.layout.HBox(10.0)
    private val heading = label("Download", "h2")
    private var picking: com.lagradost.cloudstream3.utils.ExtractorLink? = null
    private val probed = mutableSetOf<String>()
    private val sourceDetails = mutableMapOf<String, String>()

    init {
        val scrim = javafx.scene.layout.Region().apply { styleClass += "scrim"; onClick { close() } }
        val total = Engine.playables(response).size
        val header = hbox(14.0,
            vbox(4.0, heading, label(Playback.title(response, playable, total), "muted").apply { maxWidth = 600.0 }),
            spacer(),
            button(null, Icons.CLOSE, "btn-ghost") { close() }.tooltip("Close"),
        )
        val scroll = pageScroll(list).apply {
            maxHeightProperty().bind(Nav.window.heightProperty().multiply(0.62))
            prefViewportHeightProperty().bind(list.heightProperty())
        }
        val sheet = VBox(16.0, header, status, scroll).apply {
            styleClass += "sheet"
            pad(24.0, 26.0, 24.0, 26.0)
            maxWidth = 780.0
            maxHeight = javafx.scene.layout.Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
        sources.onUpdate { if (picking == null) renderSources() }
        sources.start()
        renderSources()
    }

    private fun usable() = sources.ranked().filter {
        it.source != OfflineApi.SOURCE && (it.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO || it.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8)
    }

    private fun renderSources() {
        heading.text = "Download: choose a source"
        val links = usable()
        probeSourceDetails(links)
        status.children.setAll(listOfNotNull(
            if (!sources.finished) javafx.scene.control.ProgressIndicator().apply { setPrefSize(18.0, 18.0) } else null,
            label(when {
                !sources.finished && links.isEmpty() -> "Looking for sources…"
                !sources.finished -> "${links.size} source(s) so far, still searching…"
                links.isEmpty() -> "No source here can be saved (only streams like DASH or torrents)"
                else -> "${links.size} source(s) · downloads use ${com.lagradost.cloudstream3.linux.Settings.downloadConnections} connections at once"
            }, "muted"),
        ))
        val rows = mutableListOf<Node>()
        val bestLink = links.firstOrNull()
        val bestDetails = bestLink?.let { sourceDetails[it.url] }
        rows += row("Best (automatic)", bestDetails ?: "The best source at your preferred quality", "AUTO", best = true) { pick(null, bestLink) }
        links.forEach { link ->
            val q = com.lagradost.cloudstream3.utils.Qualities.getStringByInt(link.quality).ifEmpty { "AUTO" }
            val host = runCatching { java.net.URI(link.url).host }.getOrNull()?.removePrefix("www.") ?: ""
            val stream = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 || link.url.substringBefore('?').endsWith(".m3u8")
            val details = sourceDetails[link.url] ?: if (stream) "HLS stream · checking available resolutions…" else "File · checking size…"
            rows += row(link.name, listOf(details, host).filter { it.isNotBlank() }.joinToString("  ·  "), q, best = false) {
                if (stream) qualities(link) else pick(Downloads.Choice(link.name, link.source), link)
            }
        }
        list.children.setAll(rows)
    }

    /** Probe size and available HLS heights off the JavaFX thread; update rows as results arrive. */
    private fun probeSourceDetails(links: List<com.lagradost.cloudstream3.utils.ExtractorLink>) {
        links.forEach { link ->
            if (!probed.add(link.url)) return@forEach
            ui.launch {
                val stream = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 ||
                    link.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                val detail = if (stream) {
                    val heights = Downloads.qualities(link)
                    if (heights.isNotEmpty()) "HLS · " + heights.joinToString(" / ") { it.toString() + "p" }
                    else "HLS · resolution unavailable"
                } else {
                    val size = Downloads.fileSize(link)
                    val quality = com.lagradost.cloudstream3.utils.Qualities.getStringByInt(link.quality)
                        .takeIf { it.isNotBlank() && it != "AUTO" }
                    listOfNotNull(size?.let { DownloadsUi.human(it) } ?: "Size unavailable", quality).joinToString(" · ")
                }
                sourceDetails[link.url] = detail
                if (picking == null) renderSources()
            }
        }
    }
    /** A stream source: its qualities (from its playlist), best first. */
    private fun qualities(link: com.lagradost.cloudstream3.utils.ExtractorLink) {
        picking = link
        heading.text = "Download: choose a quality"
        status.children.setAll(javafx.scene.control.ProgressIndicator().apply { setPrefSize(18.0, 18.0) }, label("Reading ${link.name}'s qualities…", "muted"))
        list.children.clear()
        ui.launch {
            val heights = Downloads.qualities(link)
            if (heights.size <= 1) { pick(Downloads.Choice(link.name, link.source, heights.firstOrNull() ?: 0), link); return@launch }
            status.children.setAll(label("${link.name} · ${heights.size} qualities", "muted"))
            list.children.setAll(heights.map { h ->
                row("${h}p", if (h == heights.first()) "Best in this source" else "Smaller file", "${h}p", best = h == heights.first()) {
                    pick(Downloads.Choice(link.name, link.source, h), link)
                }
            } + row("Back to sources", null, "↩", best = false) { picking = null; renderSources() })
        }
    }

    private fun row(title: String, sub: String?, pill: String, best: Boolean, onClick: () -> Unit): Node {
        val text = vbox(3.0, label(title, "bold"), label(sub ?: "", "faint", "small").apply { isVisible = sub != null; isManaged = sub != null })
        return hbox(14.0, label(pill, "quality-pill"), text, spacer(), icon(Icons.DOWNLOAD, 20.0).apply { styleClass += "accent-icon" }).apply {
            styleClass += "source-row"
            if (best) styleClass += "best"
            onClick { onClick() }
        }
    }

    private fun pick(choice: Downloads.Choice?, link: com.lagradost.cloudstream3.utils.ExtractorLink?) {
        close()
        onPick(choice, link)
    }

    private fun close() {
        sources.cancel()
        Nav.window.closeOverlay()
    }

    override fun dispose() { sources.cancel() }
}

/** "Download these" (a season): one quality for all of them, or the best. */
class DownloadQualityChooser(private val count: Int, private val onPick: (Int) -> Unit) : StackPane() {
    init {
        val scrim = javafx.scene.layout.Region().apply { styleClass += "scrim"; onClick { Nav.window.closeOverlay() } }
        val rows = listOf(0 to "Best (your preferred quality)", 1080 to "1080p", 720 to "720p", 480 to "480p", 360 to "360p").map { (h, name) ->
            hbox(14.0, label(if (h == 0) "AUTO" else "${h}p", "quality-pill"), label(name, "bold"), spacer(), icon(Icons.DOWNLOAD, 20.0).apply { styleClass += "accent-icon" }).apply {
                styleClass += "source-row"
                if (h == 0) styleClass += "best"
                onClick { Nav.window.closeOverlay(); onPick(h) }
            }
        }
        val sheet = VBox(16.0,
            hbox(14.0, vbox(4.0, label("Download $count episode(s)", "h2"), label("Highest quality to save (each episode gets the best source up to it)", "muted")), spacer(),
                button(null, Icons.CLOSE, "btn-ghost") { Nav.window.closeOverlay() }),
            VBox(8.0, *rows.toTypedArray()),
        ).apply {
            styleClass += "sheet"
            pad(24.0, 26.0, 24.0, 26.0)
            maxWidth = 620.0
            maxHeight = javafx.scene.layout.Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
    }
}
