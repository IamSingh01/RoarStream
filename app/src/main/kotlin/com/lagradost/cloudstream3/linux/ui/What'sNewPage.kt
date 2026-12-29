package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.linux.NextEpisodeUpdate
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.image.ImageView
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.linux.Metadata

/** Continue and next-up episodes for shows in watch history, plus newly detected episodes. */
class WhatsNewPage : StackPane(), Refreshable, Disposable {
    private val body = VBox(22.0)
    private var refreshJob: Job? = null
    private val franchiseNext = linkedMapOf<String, Pair<Metadata.FranchiseMovie, com.lagradost.cloudstream3.SearchResponse?>>()
    private val unsubscribe: () -> Unit

    init {
        children += pageScroll(vbox(22.0,
            vbox(5.0, label("What's New", "h2"), label("Continue watching, next episodes, and the next movie in a series", "muted")),
            body,
        ).pad(24.0, 36.0, 44.0, 36.0))
        // Keep this page's queue in sync even while another page (for example a title
        // details page) is visible. The old scene check could drop the notification
        // while this page was detached, leaving stale cards until it was reopened.
        unsubscribe = Library.onChange { javafx.application.Platform.runLater { render() } }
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

    private suspend fun refreshCatalogues() = coroutineScope {
        synchronized(franchiseNext) { franchiseNext.clear() }
        val entries = Library.history().distinctBy { it.apiName.lowercase() + "|" + it.url }
        entries.map { entry ->
            async(Engine.dispatcher) {
                try {
                    // Existing history can reference a loaded provider hidden by
                    // the current extension display filters. Still refresh its catalogue.
                    val api = Engine.allProviders().firstOrNull { it.name.equals(entry.apiName, ignoreCase = true) }
                        ?: return@async
                    val response = Engine.load(api, entry.url) ?: return@async
                    if (response is MovieLoadResponse && entry.episodeLabel == null && entry.finished) {
                        val info = Metadata.details(response)
                        // Franchise tracking must not depend on poster/artwork/rating settings:
                        // details() intentionally skips TMDB when those display features are off.
                        val movieYear = response.year
                        val movieId = info?.takeIf { it.mediaType == "movie" }?.tmdbId
                            ?: Metadata.searchCandidates(
                                response.name + (movieYear?.let { " $it" } ?: "")
                            ).firstOrNull { candidate ->
                                candidate.mediaType == "movie" &&
                                    (movieYear == null || candidate.year == null || kotlin.math.abs(candidate.year - movieYear) <= 1)
                            }?.id
                        if (movieId != null) {
                            val next = Metadata.nextMovieInCollection(movieId)
                            if (next != null) {
                                val found = Engine.search(next.title).toList().asSequence().flatMap { it.results.asSequence() }
                                    .filterIsInstance<MovieSearchResponse>()
                                    .firstOrNull { result ->
                                        result.name.equals(next.title, true) ||
                                            result.name.replace(Regex("[^A-Za-z0-9]"), "").equals(
                                                next.title.replace(Regex("[^A-Za-z0-9]"), ""), true
                                            )
                                    }
                                synchronized(franchiseNext) { franchiseNext[entry.apiName + "|" + entry.url] = next to found }
                                javafx.application.Platform.runLater { if (scene != null) render() }
                            } else {
                                System.err.println("I/What'sNew: no next TMDB collection movie for ${response.name} (TMDB ${movieId})")
                            }
                        } else {
                            System.err.println("I/What'sNew: could not identify TMDB movie for ${response.name}; check TMDB is enabled and an API key is configured")
                        }
                    }
                    val episodes = when (response) {
                        is TvSeriesLoadResponse -> Engine.playables(response)
                        is AnimeLoadResponse -> Engine.playables(response)
                        else -> emptyList()
                    }
                    if (episodes.isNotEmpty()) {
                        Library.recordEpisodeCatalog(response.name, api.name, episodes.map { episode ->
                            com.lagradost.cloudstream3.linux.CatalogEpisode(api.name, episode.data, episode.season, episode.episode, episode.name)
                        })
                        javafx.application.Platform.runLater { if (scene != null) render() }
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    System.err.println("W/WhatsNew: refresh failed for " + entry.name + " (" + entry.apiName + "): " + t)
                }
            }
        }.awaitAll()
    }
    override fun dispose() {
        refreshJob?.cancel()
        unsubscribe()
    }

    private fun render() {
        val queue = Library.nextEpisodeUpdates()
        val movies = synchronized(franchiseNext) { franchiseNext.values.toList() }
        if (queue.isEmpty() && movies.isEmpty()) {
            body.children.setAll(emptyState(Icons.TV, "Your watchlist is clear",
                "Your in-progress movies and shows will appear here."))
        } else {
            body.children.setAll(
                vbox(16.0,
                    hbox(10.0,
                        vbox(4.0, label("Your Watchlist", "h3"), label("Pick up where you left off or continue with the next episode", "muted", "small")),
                        spacer(),
                        label((queue.size + movies.size).toString() + (if (queue.size + movies.size == 1) " ITEM" else " ITEMS"), "tag"),
                    ),
                    VBox(12.0, *(
                        queue.map { nextCard(it) } +
                        movies.map { (movie, result) -> franchiseCard(movie, result) }
                    ).toTypedArray()),
                )
            )
        }
    }

    private fun franchiseCard(movie: Metadata.FranchiseMovie, result: com.lagradost.cloudstream3.SearchResponse?): Node {
        val image = ImageView()
        Images.load(image, movie.poster, 112.0, 158.0)
        val art = StackPane(image).apply {
            styleClass += "poster-frame"
            setMinSize(112.0, 158.0); setMaxSize(112.0, 158.0)
            roundedClip(this, 12.0)
            if (result != null) onClick { Nav.open(result.apiName, result.url, result.name, result.posterUrl) }
        }
        val year = movie.releaseDate?.take(4).orEmpty()
        val actions = vbox(8.0,
            if (result != null) button("Watch next movie", Icons.PLAY, "btn-primary") {
                Nav.open(result.apiName, result.url, result.name, result.posterUrl)
            } else button("Find movie", Icons.SEARCH, "btn-primary") {
                Toasts.show("No matching provider result found for " + movie.title)
            },
        ).apply { alignment = Pos.CENTER_RIGHT }
        return hbox(20.0, art, vbox(8.0,
            label(movie.title, "h3"),
            label(listOfNotNull(movie.collection, year.takeIf { it.isNotBlank() }).joinToString(" · "), "muted", "small"),
            label("NEXT IN MOVIE SERIES", "tag accent"),
            label(if (result == null) "Next instalment found; search providers to watch it." else "Next instalment in the collection", "muted"),
        ), spacer(), actions).apply {
            alignment = Pos.CENTER_LEFT; styleClass += "card"; maxWidth = Double.MAX_VALUE; pad(18.0)
        }
    }

    private fun nextCard(update: NextEpisodeUpdate): Node {
        val entry = update.watchEntry
        val image = ImageView()
        Images.load(image, entry.posterUrl, 112.0, 158.0)
        val art = StackPane(image).apply {
            styleClass += "poster-frame"
            setMinSize(112.0, 158.0)
            setMaxSize(112.0, 158.0)
            roundedClip(this, 12.0)
            onClick { Nav.open(entry.apiName, entry.url, entry.name, entry.posterUrl) }
            tooltip("Open " + entry.name)
        }
        val episode = update.episode
        val code = episode?.let {
            listOfNotNull(it.season?.let { n -> "S%02d".format(n) }, it.episode?.let { n -> "E%02d".format(n) }).joinToString("")
        }.orEmpty()
        val episodeTitle = episode?.name?.takeIf { it.isNotBlank() }
        val detail = when {
            update.continuing -> entry.episodeLabel ?: code.ifBlank { "Resume where you left off" }
            episode != null -> listOfNotNull(code.takeIf { it.isNotBlank() }, episodeTitle).joinToString(" · ").ifBlank { "Next unwatched episode" }
            else -> "Open the show to load its episode list"
        }
        val actions = vbox(8.0,
            button("Watch", Icons.PLAY, "btn-primary") {
                Nav.open(entry.apiName, entry.url, entry.name, entry.posterUrl)
            },
            button("Mark as watched", Icons.CHECK, "btn-ghost") {
                // Always mark the exact catalogue episode represented by this card.
                // The history entry can lag behind the card (especially for UP NEXT),
                // so using it directly can mark the wrong episode and leave this one visible.
                val target = update.episode
                if (target != null) {
                    val episodeLabel = if (target.season != null && target.episode != null) {
                        "S%02dE%02d".format(target.season, target.episode)
                    } else target.name
                    Library.markCatalogEpisodeWatched(
                        target.apiName,
                        entry.url,
                        entry.name,
                        entry.posterUrl,
                        target,
                    )
                } else {
                    Library.markWatched(entry)
                }
                render()
                Toasts.show("Marked " + (target?.name ?: entry.name) + " as watched")
                // Reload the show's episode list, then rebuild the queue from the
                // newly saved watched state and refreshed catalogue.
                ui.launch { refreshCatalogues() }
            },
            button("Remove from list", Icons.DELETE, "btn-ghost") {
                Library.removeShowFromHistory(entry.name)
                render()
            },
        ).apply { alignment = Pos.CENTER_RIGHT }
        val info = vbox(8.0,
            label(update.title, "h3"),
            label(detail, "bold"),
            label(update.provider, "muted", "small"),
            label(if (update.continuing) "CONTINUE WATCHING" else "UP NEXT", if (update.continuing) "tag accent" else "tag"),
        )
        return hbox(20.0, art, info, spacer(), actions).apply {
            alignment = Pos.CENTER_LEFT
            styleClass += "card"
            maxWidth = Double.MAX_VALUE
            pad(18.0)
        }
    }
}
