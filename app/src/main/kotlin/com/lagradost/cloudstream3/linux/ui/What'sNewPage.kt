package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.NewEpisodeUpdate
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox

/** Newly added, still-unwatched episodes from shows the user has started. */
class WhatsNewPage : StackPane(), Refreshable {
    private val body = VBox(16.0)

    init {
        children += pageScroll(vbox(
            22.0,
            vbox(5.0,
                label("What's New", "h2"),
                label("New episodes from shows you're watching", "muted"),
            ),
            body,
        ).pad(22.0, 36.0, 40.0, 36.0))
        Library.onChange { javafx.application.Platform.runLater { if (scene != null) render() } }
        render()
    }

    override fun onShow() = render()

    private fun render() {
        val updates = Library.newEpisodeUpdates()
        if (updates.isEmpty()) {
            body.children.setAll(emptyState(
                Icons.TV,
                "You're all caught up",
                "New episodes from shows you've opened will appear here when their catalogues are updated.",
            ))
            return
        }

        body.children.setAll(updates.map { update -> updateCard(update) })
    }

    private fun updateCard(update: NewEpisodeUpdate): Node {
        val episodeRows = update.episodes.map { episode ->
            hbox(10.0,
                label(buildString {
                    episode.season?.let { append("S%02d".format(it)) }
                    episode.episode?.let { append("E%02d".format(it)) }
                }.ifBlank { "Episode" }, "tag"),
                vbox(2.0,
                    label(episode.name?.takeIf { it.isNotBlank() } ?: "New episode", "bold"),
                    label(update.provider, "muted", "small"),
                ),
                spacer(),
                label("NEW", "new-badge"),
            ).apply {
                alignment = Pos.CENTER_LEFT
                styleClass += "card-row"
                pad(9.0, 10.0)
            }
        }

        return vbox(12.0,
            hbox(12.0,
                vbox(4.0,
                    label(update.title, "h3"),
                    label("${update.episodes.size} new episode${if (update.episodes.size == 1) "" else "s"}", "muted", "small"),
                ),
                spacer(),
                button("Open show", Icons.INFO, "btn-ghost") {
                    val entry = update.watchEntry
                    Nav.open(entry.apiName, entry.url, entry.name, entry.posterUrl)
                },
            ),
            VBox(*episodeRows.toTypedArray()).apply {
                styleClass += "card"
                pad(5.0)
            },
        ).apply {
            styleClass += "section"
        }
    }
}
