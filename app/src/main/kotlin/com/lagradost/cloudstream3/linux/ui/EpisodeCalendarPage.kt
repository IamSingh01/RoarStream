package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.EpisodeCalendarEntry
import com.lagradost.cloudstream3.linux.Library
import javafx.application.Platform
import javafx.scene.Node
import javafx.scene.layout.StackPane
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Lightweight, on-demand view of locally detected and next-up episodes. */
class EpisodeCalendarPage : StackPane(), Refreshable, Disposable {
    private val body = vbox(12.0)
    private val dateFormat = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneId.systemDefault())
    private val unsubscribe: () -> Unit

    init {
        val page = vbox(18.0,
            hbox(12.0,
                button(null, Icons.BACK, "btn-ghost") { Nav.window.back() },
                label("Episode Calendar", "h2"),
                spacer(),
                button("Refresh", Icons.REFRESH, "btn-ghost", "btn-small") { render() }),
            body
        ).pad(22.0, 36.0, 42.0, 36.0)
        children += pageScroll(page)
        unsubscribe = Library.onChange {
            Platform.runLater { if (scene != null) render() }
        }
        render()
    }

    override fun onShow() = render()
    override fun refresh() = render()
    override fun dispose() = unsubscribe()

    private fun render() {
        val entries = Library.episodeCalendar()
        val detected = entries.filter { it.newlyDetected && it.detectedAt > 0 }
        val nextUp = entries.filterNot { it.newlyDetected && it.detectedAt > 0 }
        body.children.setAll(
            section("New episodes", if (detected.isEmpty()) {
                listOf(row("No new episodes detected", "New episodes appear here after you open and refresh a saved series."))
            } else detected.map { episodeRow(it, "Detected ${dateFormat.format(Instant.ofEpochMilli(it.detectedAt))}") }),
            section("Next up", if (nextUp.isEmpty()) {
                listOf(row("Nothing queued", "Your next unwatched episodes will appear here when available."))
            } else nextUp.map { episodeRow(it, "Next unwatched") })
        )
    }

    private fun episodeRow(entry: EpisodeCalendarEntry, date: String): Node {
        val code = listOfNotNull(entry.episode.season?.let { "S$it" }, entry.episode.episode?.let { "E$it" }).joinToString("")
        val subtitle = listOf(code, entry.episode.name.orEmpty(), entry.provider, date)
            .filter { it.isNotBlank() }.joinToString(" · ")
        return hbox(12.0,
            vbox(4.0, label(entry.title, "bold"), label(subtitle, "muted", "small")),
            spacer(),
            button("Open", Icons.OPEN, "btn-ghost", "btn-small") {
                Nav.open(entry.watchEntry.apiName, entry.watchEntry.url, entry.watchEntry.name, entry.watchEntry.posterUrl)
            }
        )
    }

    private fun section(title: String, rows: List<Node>): Node =
        vbox(10.0, label(title.uppercase(), "section-label"), javafx.scene.layout.VBox(8.0, *rows.toTypedArray()).apply {
            styleClass += "card"
            pad(14.0, 18.0)
        })

    private fun row(title: String, detail: String): Node =
        vbox(3.0, label(title, "bold"), label(detail, "muted", "small").apply { isWrapText = true })
}
