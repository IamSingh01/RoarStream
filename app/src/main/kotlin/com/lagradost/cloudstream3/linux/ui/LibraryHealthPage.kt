package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Library
import javafx.scene.layout.StackPane

/** Lightweight, on-demand library health summary; no recursive disk/cache scans. */
class LibraryHealthPage : StackPane(), Refreshable, Disposable {
    private val body = vbox(14.0)

    init {
        val page = vbox(18.0,
            hbox(12.0,
                button(null, Icons.BACK, "btn-ghost") { Nav.window.back() },
                label("Library Health", "h2"),
                spacer(),
                button("Refresh", Icons.REFRESH, "btn-ghost", "btn-small") { render() }),
            body
        ).pad(22.0, 36.0, 42.0, 36.0)
        children += pageScroll(page)
        render()
    }

    override fun onShow() = render()
    override fun dispose() = Unit

    private fun render() {
        val history = Library.history()
        val bookmarks = Library.bookmarks()
        val catalogs = Library.episodeCatalogsSnapshot()
        val unfinished = history.count { !it.finished }
        val finished = history.count { it.finished }
        val catalogEpisodes = catalogs.sumOf { it.episodes.size }
        val staleCatalogs = catalogs.count { it.episodes.isEmpty() }
        body.children.setAll(
            label("QUICK OVERVIEW", "section-label"),
            hbox(12.0,
                metric("Watch history", history.size.toString()),
                metric("Unfinished", unfinished.toString()),
                metric("Finished", finished.toString())
            ),
            hbox(12.0,
                metric("Bookmarks", bookmarks.size.toString()),
                metric("Saved catalogs", catalogs.size.toString()),
                metric("Catalog episodes", catalogEpisodes.toString())
            ),
            label("CHECKS", "section-label"),
            vbox(8.0,
                checkRow("Watch history", if (history.isEmpty()) "No watch history recorded yet" else "${history.size} saved titles"),
                checkRow("Bookmarks", if (bookmarks.isEmpty()) "No bookmarks saved" else "${bookmarks.size} saved titles"),
                checkRow("Episode catalogs", if (catalogs.isEmpty()) "No episode catalogs cached yet" else "${catalogs.size} provider catalogs available"),
                checkRow("Empty catalogs", if (staleCatalogs == 0) "No empty catalogs" else "$staleCatalogs empty catalogs")
            ).apply { styleClass += "card"; pad(14.0, 18.0) },
            label("This check is intentionally lightweight. It reads the local library index only; it does not scan download folders, rebuild caches, or make provider requests.", "muted", "small").apply { isWrapText = true }
        )
    }

    private fun metric(name: String, value: String) = vbox(6.0,
        label(value, "h2"),
        label(name, "muted", "small")
    ).apply { styleClass += "card"; pad(14.0, 16.0); maxWidth = Double.MAX_VALUE; StackPane.setAlignment(this, javafx.geometry.Pos.CENTER_LEFT) }

    private fun checkRow(name: String, result: String) = vbox(3.0,
        label(name, "bold"),
        label(result, "muted", "small")
    )
}
