package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.linux.Catalogs
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.input.ClipboardContent
import javafx.scene.input.TransferMode
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox

/**
 * Home manager: pick which extension Home shows, or combine several into one feed, and
 * per extension turn catalogs (its home sections) on/off and put them in any order.
 * Edits stay in this dialog until "Save & close", then apply in one go.
 */
class HomeManager(private val focus: MainAPI) : StackPane(), Disposable {
    private val edits = LinkedHashMap<MainAPI, MutableList<Catalogs.Entry>>()
    private val title = label("", "h2")
    private val subtitle = label("", "muted")
    private val body = VBox(14.0)
    private val footer = hbox(10.0).apply { alignment = Pos.CENTER_RIGHT }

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
        showCatalogs(focus)
    }

    private fun entries(api: MainAPI) = edits.getOrPut(api) { Catalogs.all(api).toMutableList() }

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
        footer.children.setAll(button("Back", Icons.BACK, "btn-ghost") { Nav.window.closeOverlay() }, saveButton())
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
        Catalogs.saveAll(edits)
        Nav.window.closeOverlay()
    }

    override fun dispose() = Unit
}
