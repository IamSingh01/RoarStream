package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.linux.NextEpisodeUpdate
import com.lagradost.cloudstream3.linux.NewEpisodeUpdate
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.image.ImageView
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Continue and next-up episodes for shows in watch history, plus newly detected episodes. */
class WhatsNewPage : StackPane(), Refreshable {
    private val body = VBox(22.0)
    private var refreshJob: Job? = null

    init {
        children += pageScroll(vbox(22.0,
            vbox(5.0, label("What's New", "h2"), label("Continue watching and find the next episodes in your shows", "muted")),
            body,
        ).pad(24.0, 36.0, 44.0, 36.0))
        Library.onChange { javafx.application.Platform.runLater { if (scene != null) render() } }
        sceneProperty().addListener { _, _, scene -> if (scene == null) refreshJob?.cancel() }
        render()
    }

    override fun onShow() {
        render()
        refreshJob?.cancel()
        refreshJob = ui.launch {
            refreshCatalogues()
            while (scene != null) {
                delay(15 * 60 * 1000L)
                if (scene != null) refreshCatalogues()
            }
        }
    }

    private suspend fun refreshCatalogues() {
        val entries = Library.history().distinctBy { it.apiName.lowercase() + "|" + it.url }
        entries.forEach { entry ->
            try {
                val api = Engine.provider(entry.apiName) ?: return@forEach
                val response = Engine.load(api, entry.url) ?: return@forEach
                val episodes = when (response) {
                    is TvSeriesLoadResponse -> Engine.playables(response)
                    is AnimeLoadResponse -> Engine.playables(response)
                    else -> emptyList()
                }
                if (episodes.isNotEmpty()) {
                    Library.recordEpisodeCatalog(response.name, api.name, episodes.map { episode ->
                        com.lagradost.cloudstream3.linux.CatalogEpisode(api.name, episode.data, episode.season, episode.episode, episode.name)
                    })
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                System.err.println("W/WhatsNew: refresh failed for " + entry.name + " (" + entry.apiName + "): " + t)
            }
        }
    }
    private fun render() {
        val next = Library.nextEpisodeUpdates()
        val fresh = Library.newEpisodeUpdates()
        val sections = mutableListOf<Node>()
        if (next.isNotEmpty()) sections += vbox(12.0,
            label("Continue & Up Next", "h3"),
            label("Based on your watch history", "muted", "small"),
            VBox(12.0, *next.map { nextCard(it) }.toTypedArray()),
        )
        if (fresh.isNotEmpty()) sections += vbox(12.0,
            label("Newly Added Episodes", "h3"),
            label("Episodes newly discovered in your providers' catalogues", "muted", "small"),
            VBox(12.0, *fresh.map { updateCard(it) }.toTypedArray()),
        )
        if (sections.isEmpty()) body.children.setAll(emptyState(Icons.TV, "No episodes to show yet",
            "Open a show's details once so RoarStream can save its episode list. Your watch history can then identify the current or next unwatched episode."))
        else body.children.setAll(sections)
    }

    private fun nextCard(update: NextEpisodeUpdate): Node {
        val episode = update.episode
        val image = ImageView()
        Images.load(image, update.watchEntry.posterUrl, 116.0, 164.0)
        val art = StackPane(image).apply {
            styleClass += "poster-frame"
            setMinSize(116.0, 164.0)
            setMaxSize(116.0, 164.0)
            roundedClip(this, 10.0)
        }
        val code = listOfNotNull(episode.season?.let { "S%02d".format(it) }, episode.episode?.let { "E%02d".format(it) }).joinToString("").ifBlank { "Episode" }
        val title = episode.name?.takeIf { it.isNotBlank() } ?: "Episode"
        return hbox(18.0, art, vbox(9.0,
            label(update.title, "h3"),
            label(code + "  ·  " + title, "bold"),
            label(update.provider, "muted", "small"),
            label(if (update.continuing) "CONTINUE" else "UP NEXT", "tag"),
            button(if (update.continuing) "Resume episode" else "Open next episode", Icons.PLAY, "btn-primary") {
                val entry = update.watchEntry
                Nav.open(entry.apiName, entry.url, entry.name, entry.posterUrl)
            },
        )).apply { alignment = Pos.CENTER_LEFT; styleClass += "section"; pad(14.0) }
    }

    private fun updateCard(update: NewEpisodeUpdate): Node {
        val rows = update.episodes.map { episode ->
            hbox(10.0,
                label(buildString { episode.season?.let { append("S%02d".format(it)) }; episode.episode?.let { append("E%02d".format(it)) } }.ifBlank { "Episode" }, "tag"),
                vbox(2.0, label(episode.name?.takeIf { it.isNotBlank() } ?: "New episode", "bold"), label(update.provider, "muted", "small")),
                spacer(), label("NEW", "tag"),
            ).apply { alignment = Pos.CENTER_LEFT; styleClass += "card-row"; pad(9.0, 10.0) }
        }
        return vbox(10.0,
            hbox(12.0,
                vbox(4.0, label(update.title, "h3"), label(update.episodes.size.toString() + " newly discovered episode(s)", "muted", "small")),
                spacer(),
                button("Open show", Icons.INFO, "btn-ghost") { val entry = update.watchEntry; Nav.open(entry.apiName, entry.url, entry.name, entry.posterUrl) },
            ),
            VBox(*rows.toTypedArray()).apply { styleClass += "card"; pad(5.0) },
        ).apply { styleClass += "section" }
    }
}
