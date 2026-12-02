package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.linux.Catalogs
import com.lagradost.cloudstream3.linux.Settings
import javafx.animation.PauseTransition
import javafx.geometry.Pos
import javafx.scene.control.Alert
import javafx.scene.control.ButtonType
import javafx.scene.control.Button
import javafx.scene.control.ContextMenu
import javafx.scene.control.MenuItem
import javafx.animation.FadeTransition
import javafx.animation.ScaleTransition
import javafx.animation.ParallelTransition
import javafx.scene.input.MouseButton
import javafx.scene.input.MouseEvent
import javafx.util.Duration
import javafx.scene.Node
import javafx.scene.input.ClipboardContent
import javafx.scene.input.TransferMode
import javafx.scene.layout.FlowPane
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox

/**
 * Home manager: pick which extension Home shows, or combine several into one feed, and
 * per extension turn catalogs (its home sections) on/off and put them in any order.
 * Edits stay in this dialog until "Save & close", then apply in one go.
 */
class HomeManager(private val providers: List<MainAPI>, focus: MainAPI?) : StackPane(), Disposable {
    private val edits = LinkedHashMap<MainAPI, MutableList<Catalogs.Entry>>()
    private var multiFeed = Catalogs.multiFeed
    private val feed = Catalogs.feedProviders(providers).map { it.name }.toMutableList()
    private var picked: String? = null
    private var typeFilter = 0
    private var providerFolder = 0 // 0 = Default, 1 = NSFW
    private val nsfwProviders = Settings.homeNsfwProviders.toMutableSet()
    private val providerOrder = (Settings.homeProviderOrder + providers.map { it.name }).distinct().toMutableList()
    private val title = label("", "h2")
    private val subtitle = label("", "muted")
    private val body = VBox(14.0)
    private val footer = hbox(10.0).apply { alignment = Pos.CENTER_RIGHT }

    private val types: List<Pair<String, Set<TvType>?>> = listOf(
        "All" to null,
        "Movies" to setOf(TvType.Movie, TvType.AnimeMovie),
        "Series" to setOf(TvType.TvSeries, TvType.AsianDrama, TvType.Cartoon),
        "Anime" to setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA),
        "Docs" to setOf(TvType.Documentary),
        "Live" to setOf(TvType.Live),
    )

    init {
        val scrim = Region().apply { styleClass += "scrim"; onClick { Nav.window.closeOverlay() } }
        val scroll = pageScroll(body).apply {
            maxHeightProperty().bind(Nav.window.heightProperty().multiply(0.66))
            prefViewportHeightProperty().bind(body.heightProperty())
        }
        val sheet = VBox(16.0, vbox(4.0, title, subtitle), scroll, footer).apply {
            styleClass += "sheet"
            pad(26.0, 28.0, 22.0, 28.0)
            maxWidth = 980.0
            maxHeight = Region.USE_PREF_SIZE
            setOnMouseClicked { it.consume() }
        }
        children.addAll(scrim, sheet)
        StackPane.setAlignment(sheet, Pos.CENTER)
        if (focus != null) showCatalogs(focus) else showProviders()
    }

    private fun entries(api: MainAPI) = edits.getOrPut(api) { Catalogs.all(api).toMutableList() }

    // ---------- page 1: providers ----------

    private fun showProviders() {
        title.text = "Home screen"
        subtitle.text = if (multiFeed) "Pick extensions for your feed, in order. Use the tune button to choose each one's catalogs."
            else "Choose the extension Home opens with. Use the tune button to choose its catalogs."
        val feedSwitch = hbox(12.0, vbox(2.0, label("Combine extensions into one feed", "bold"),
            label("Show catalogs from several extensions together on Home", "faint", "small")), spacer(),
            Switch(multiFeed) { multiFeed = it; showProviders() })
        val folders = hbox(8.0,
            button("Default", null, if (providerFolder == 0) "btn-accent" else "btn-ghost") { providerFolder = 0; showProviders() },
            button("NSFW", null, if (providerFolder == 1) "btn-accent" else "btn-ghost") { providerFolder = 1; showProviders() },
        )
        val chips = ChipGroup { typeFilter = it; showProviders() }.apply { setItems(types.map { it.first }, typeFilter) }
        val wanted = types[typeFilter].second
        val ordered = providers.sortedBy { providerOrder.indexOf(it.name).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val shown = ordered.filter { (it.name in nsfwProviders) == (providerFolder == 1) }
            .filter { wanted == null || it.supportedTypes.any { t -> t in wanted } }
        val grid = FlowPane(12.0, 12.0).apply { children.setAll(shown.map { providerCard(it, shown) }) }
        body.children.setAll(listOfNotNull(
            feedSwitch.apply { styleClass += "card-row" },
            if (multiFeed) feedOrder() else null,
            folders,
            if (providerFolder == 0) chips else label("Sources moved here are kept in this NSFW folder.", "muted"),
            if (shown.isEmpty()) label(if (providerFolder == 1) "The NSFW folder is empty. Right-click a source in Default to add it here." else "No sources in this folder.", "muted") else grid,
        ))
        footer.children.setAll(button("Cancel", null, "btn-ghost") { Nav.window.closeOverlay() }, saveButton())
    }

    private fun providerCard(api: MainAPI, visible: List<MainAPI>): Node {
        val all = entries(api)
        val on = all.count { it.enabled }
        val inFeed = api.name in feed
        val active = if (multiFeed) inFeed else api.name == (picked ?: Settings.lastHomeProvider)
        val badge = label(api.name.filter { it.isLetterOrDigit() }.take(2).uppercase(), "provider-badge")
        val text = vbox(2.0,
            label(api.name, "bold").apply { maxWidth = 170.0 },
            label(if (on == all.size) "${all.size} catalogs" else "$on of ${all.size} catalogs", "faint", "small"),
        ).apply { minWidth = 0.0 }
        val position = if (multiFeed && inFeed) label("${feed.indexOf(api.name) + 1}", "feed-number") else null
        val tune = button(null, Icons.TUNE, "btn-ghost", "btn-small") { showCatalogs(api) }.apply {
            tooltip("Customize ${api.name}'s catalogs")
            id = "tune-" + api.name.filter { it.isLetterOrDigit() }
            addEventHandler(javafx.scene.input.MouseEvent.MOUSE_CLICKED) { it.consume() }
        }
        // Keep gesture state outside the click handler so a completed long-press
        // cannot also toggle the provider when the mouse is released.
        var suppressNextClick = false
        val hold = PauseTransition(Duration.seconds(5.0))
        hold.setOnFinished {
            // Do not open a nested modal event loop from the card's mouse handler.
            suppressNextClick = true
            val confirmation = Alert(Alert.AlertType.CONFIRMATION,
                "Add ${api.name} to the NSFW folder?", ButtonType.CANCEL, ButtonType.OK).apply {
                title = "Add to NSFW"
                headerText = "Move source to NSFW?"
            }
            confirmation.setOnHidden {
                val accepted = confirmation.result == ButtonType.OK
                suppressNextClick = false
                if (accepted) {
                    nsfwProviders.add(api.name)
                    providerFolder = 1
                    showProviders()
                }
            }
            confirmation.show()
        }

        val card = hbox(12.0, *listOfNotNull(badge, text, spacer(), position,
            if (providerFolder == 1) button("Remove", null, "btn-ghost", "btn-small") {
                nsfwProviders.remove(api.name)
                showProviders()
            } else null, tune).toTypedArray()).apply {
            styleClass += "provider-card"
            if (active) styleClass += "selected"
            prefWidth = 290.0
            onClick {
                if (suppressNextClick) {
                    suppressNextClick = false
                } else {
                    if (multiFeed) {
                        if (!feed.remove(api.name)) feed += api.name
                    } else {
                        picked = api.name
                    }
                    showProviders()
                }
            }
        }

        // Long-press anywhere on the provider card (except its action buttons).
        // Drag detection cancels the timer, so sorting never triggers the NSFW prompt.
        fun isActionButton(target: Any?): Boolean {
            var node = target as? Node
            while (node != null && node !== card) {
                if (node is Button) return true
                node = node.parent
            }
            return false
        }
        card.addEventHandler(MouseEvent.MOUSE_PRESSED) {
            if (it.button == MouseButton.PRIMARY && !isActionButton(it.target)) {
                hold.playFromStart()
            } else if (it.button == MouseButton.SECONDARY && !isActionButton(it.target)) {
                hold.stop()
                val action = MenuItem(if (providerFolder == 0) "Add to NSFW" else "Move to Default")
                action.setOnAction {
                    if (providerFolder == 0) {
                        nsfwProviders.add(api.name)
                        providerFolder = 1
                    } else {
                        nsfwProviders.remove(api.name)
                        providerFolder = 0
                    }
                    showProviders()
                }
                ContextMenu(action).show(card, it.screenX, it.screenY)
                it.consume()
            }
        }
        card.addEventHandler(MouseEvent.MOUSE_RELEASED) { hold.stop() }
        card.addEventHandler(MouseEvent.DRAG_DETECTED) { e ->
            hold.stop()
            if (!isActionButton(e.target)) {
                card.startDragAndDrop(TransferMode.MOVE)
                    .setContent(ClipboardContent().apply { putString(api.name) })
                e.consume()
            }
        }
        card.setOnDragOver { e ->
            val draggedName = if (e.dragboard.hasString()) e.dragboard.string else null
            if (draggedName != null && draggedName in visible.map { it.name } && draggedName != api.name) {
                e.acceptTransferModes(TransferMode.MOVE)
            }
            e.consume()
        }
        card.setOnDragEntered { if (it.gestureSource != card) card.styleClass += "drop-target" }
        card.setOnDragExited { card.styleClass.remove("drop-target") }
        card.setOnDragDropped { e ->
            val from = e.dragboard.string
            val names = visible.map { it.name }.toMutableList()
            val dropped = from != null && from in names && from != api.name
            if (dropped) {
                val sourceIndex = names.indexOf(from!!)
                if (sourceIndex >= 0) {
                    val moving = names.removeAt(sourceIndex)
                    val target = names.indexOf(api.name).coerceAtLeast(0)
                    names.add(target, moving)
                    val remaining = providerOrder.filterNot { it in names }
                    providerOrder.clear()
                    providerOrder.addAll(names + remaining)
                }
            }
            e.isDropCompleted = dropped
            e.consume()
            if (dropped) {
                showProviders()
                // Give reordered cards a short fade/scale entrance so the change is perceptible.
                body.lookupAll(".provider-card").forEach { node ->
                    node.opacity = 0.72
                    node.scaleX = 0.97
                    node.scaleY = 0.97
                    ParallelTransition(
                        FadeTransition(Duration.millis(180.0), node).apply { toValue = 1.0 },
                        ScaleTransition(Duration.millis(180.0), node).apply { toX = 1.0; toY = 1.0 }
                    ).play()
                }
            }
        }
        return card
    }

    /** The feed's extensions in order, with arrows to move them. */
    private fun feedOrder(): Node {
        if (feed.isEmpty()) return label("Click extensions below to add them to your feed.", "muted")
        val rows = feed.mapIndexed { i, name ->
            hbox(10.0,
                label("${i + 1}", "feed-number"), label(name, "bold"), spacer(),
                button(null, Icons.ARROW_UP, "btn-ghost", "btn-small") { move(feed, i, -1); showProviders() }.apply { isDisable = i == 0 },
                button(null, Icons.ARROW_DOWN, "btn-ghost", "btn-small") { move(feed, i, 1); showProviders() }.apply { isDisable = i == feed.lastIndex },
                button(null, Icons.CLOSE, "btn-ghost", "btn-small") { feed.removeAt(i); showProviders() }.tooltip("Remove from feed"),
            ).apply { styleClass += "catalog-row" }
        }
        return vbox(8.0, label("YOUR FEED", "section-label"), *rows.toTypedArray())
    }

    // ---------- page 2: one provider's catalogs ----------

    private fun showCatalogs(api: MainAPI) {
        val list = entries(api)
        title.text = "Customize ${api.name}"
        subtitle.text = "Turn catalogs on or off, and drag (or use the arrows) to change their order on Home."
        val rows = VBox(8.0)
        fun render() {
            rows.children.setAll(list.mapIndexed { i, entry -> catalogRow(list, i, entry, ::render) })
        }
        render()
        val bulk = hbox(10.0,
            label("${list.size} catalogs", "muted"), spacer(),
            button("All on", null, "btn-ghost", "btn-small") { list.replaceAll { it.copy(enabled = true) }; render() },
            button("All off", null, "btn-ghost", "btn-small") { list.replaceAll { it.copy(enabled = false) }; render() },
            button("Default order", Icons.REFRESH, "btn-ghost", "btn-small") {
                val sorted = list.sortedBy { it.index }
                list.clear(); list.addAll(sorted); render()
            },
        )
        body.children.setAll(
            if (list.isEmpty()) label("${api.name} has no catalogs.", "muted") else bulk,
            rows,
        )
        footer.children.setAll(button("Back", Icons.BACK, "btn-ghost") { showProviders() }, saveButton())
    }

    private fun catalogRow(list: MutableList<Catalogs.Entry>, i: Int, entry: Catalogs.Entry, render: () -> Unit): Node {
        val handle = icon(Icons.DRAG, 18.0).apply { styleClass += "drag-handle" }
        val name = entry.section.name.ifBlank { "Home" }
        val row = hbox(12.0,
            handle,
            label("${i + 1}.", "faint").apply { minWidth = 26.0 },
            label(name, if (entry.enabled) "bold" else "muted"),
            spacer(),
            button(null, Icons.ARROW_UP, "btn-ghost", "btn-small") { move(list, i, -1); render() }.apply { isDisable = i == 0 },
            button(null, Icons.ARROW_DOWN, "btn-ghost", "btn-small") { move(list, i, 1); render() }.apply { isDisable = i == list.lastIndex },
            Switch(entry.enabled) { on -> list[list.indexOf(entry)] = entry.copy(enabled = on); render() },
        ).apply { styleClass += "catalog-row"; if (!entry.enabled) styleClass += "off" }

        // Drag and drop to reorder.
        row.setOnDragDetected { e ->
            row.startDragAndDrop(TransferMode.MOVE).setContent(ClipboardContent().apply { putString(i.toString()) })
            e.consume()
        }
        row.setOnDragOver { e ->
            if (e.dragboard.hasString() && e.gestureSource != row) e.acceptTransferModes(TransferMode.MOVE)
            e.consume()
        }
        row.setOnDragEntered { if (it.gestureSource != row) row.styleClass += "drop-target" }
        row.setOnDragExited { row.styleClass.remove("drop-target") }
        row.setOnDragDropped { e ->
            val from = e.dragboard.string?.toIntOrNull()
            if (from != null && from in list.indices) {
                val moved = list.removeAt(from)
                list.add(i.coerceAtMost(list.size), moved)
                render()
            }
            e.isDropCompleted = from != null
            e.consume()
        }
        return row
    }

    private fun <T> move(list: MutableList<T>, i: Int, by: Int) {
        val j = i + by
        if (j !in list.indices) return
        list[i] = list[j].also { list[j] = list[i] }
    }

    private fun saveButton() = button("Save & close", Icons.CHECK, "btn-accent") {
        picked?.let { Settings.lastHomeProvider = it }
        if (multiFeed && feed.isNotEmpty()) Settings.lastHomeProvider = HomePage.FEED
        Settings.homeNsfwProviders = nsfwProviders
        Settings.homeProviderOrder = providerOrder
        Catalogs.saveAll(edits, multiFeed, feed)
        Nav.window.closeOverlay()
    }

    override fun dispose() = Unit
}
