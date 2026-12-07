package com.lagradost.cloudstream3.linux

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper

/** What the user watched last for one title; drives Continue Watching and Resume. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchEntry(
    val apiName: String,
    val url: String,
    val name: String,
    val posterUrl: String?,
    val episodeData: String,
    val episodeLabel: String?,
    val position: Double,
    val duration: Double,
    val updatedAt: Long,
) {
    val progress: Double get() = if (duration > 0) (position / duration).coerceIn(0.0, 1.0) else 0.0
    val finished: Boolean get() = progress >= Library.WATCHED_AT
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class Bookmark(
    val apiName: String,
    val url: String,
    val name: String,
    val posterUrl: String?,
    val type: String?,
    val addedAt: Long,
)


@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogEpisode(
    val apiName: String,
    val data: String,
    val season: Int?,
    val episode: Int?,
    val name: String?,
) {
    val key: String get() = if (season != null && episode != null) "S$season:E$episode" else
        name.orEmpty().lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().ifBlank { "DATA:$data" }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeCatalog(
    val title: String,
    val provider: String,
    val episodes: List<CatalogEpisode>,
    val newEpisodeKeys: List<String> = emptyList(),
    val updatedAt: Long,
    val newEpisodeAt: Map<String, Long> = emptyMap(),
)

data class NewEpisodeUpdate(
    val title: String,
    val provider: String,
    val episodes: List<CatalogEpisode>,
    val watchEntry: WatchEntry,
)

data class EpisodeCalendarEntry(
    val title: String,
    val provider: String,
    val episode: CatalogEpisode,
    /** First time this episode was observed in a provider catalogue; zero for inferred next-up entries. */
    val detectedAt: Long,
    val watchEntry: WatchEntry,
    val newlyDetected: Boolean,
)

data class NextEpisodeUpdate(
    val title: String,
    val provider: String,
    val episode: CatalogEpisode?,
    val watchEntry: WatchEntry,
    val continuing: Boolean,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Progress(val position: Double, val duration: Double)

/** History, per-episode progress and bookmarks, persisted as JSON in the app data dir. */
object Library {
    private val prefs get() = Platform.context.getSharedPreferences(Profiles.file("library"), 0)

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Returns a function that unregisters the listener. */
    fun onChange(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** Notify profile-owned library screens after a cloud restore or external merge. */
    fun notifyChanged() {
        stampIndex = null
        listeners.forEach { it() }
    }

    private inline fun <reified T> read(key: String, default: T): T =
        prefs.getString(key, null)?.let { runCatching { mapper.readValue<T>(it) }.getOrNull() } ?: default

    private fun write(key: String, value: Any) {
        prefs.edit().putString(key, mapper.writeValueAsString(value)).apply()
        listeners.forEach { it() }
    }

    fun history(): List<WatchEntry> = read<List<WatchEntry>>("history", emptyList()).sortedByDescending { it.updatedAt }

    /**
     * From here an episode or film counts as watched (its tick, the poster's stamp, gone from Continue Watching),
     * the same watched threshold used by the local library. Playing it again still starts where you stopped (up to 92%, see the player).
     */
    const val WATCHED_AT = 0.8
    const val MIN_CONTINUE_SECONDS = 60.0

    fun continueWatching(): List<WatchEntry> = history().filter { it.position >= MIN_CONTINUE_SECONDS && it.progress < WATCHED_AT }

    fun lastWatched(apiName: String, url: String): WatchEntry? = history().find { it.apiName == apiName && it.url == url }

    fun progress(apiName: String, episodeData: String): Progress? =
        read<Map<String, Progress>>("progress", emptyMap())["$apiName|$episodeData"]

    /** Snapshot of all locally recorded episode progress, keyed by provider and episode data. */
    fun progressSnapshot(): Map<String, Progress> = read("progress", emptyMap())

    @Synchronized
    fun record(entry: WatchEntry) {
        write("history", (listOf(entry) + history().filterNot { it.apiName == entry.apiName && it.url == entry.url }).take(500))
        val progress = read<Map<String, Progress>>("progress", emptyMap()).toMutableMap()
        progress["${entry.apiName}|${entry.episodeData}"] = Progress(entry.position, entry.duration)
        write("progress", progress)
    }

    @Synchronized
    fun removeHistory(apiName: String, url: String) = write("history", history().filterNot { it.apiName == apiName && it.url == url })

    /** Dismiss a show across providers so it stays out of the watch queue. */
    @Synchronized
    fun removeShowFromHistory(title: String) {
        val wanted = normalizedTitle(title)
        write("history", history().filterNot { normalizedTitle(it.name) == wanted })
    }

    fun clearHistory() = write("history", emptyList<WatchEntry>())

    /**
     * Marks episodes (or a film) as watched: each gets a finished progress, and the title's
     * history entry points at the last one, so it leaves Continue Watching and shows as watched.
     */
    @Synchronized
    fun markWatched(apiName: String, url: String, name: String, posterUrl: String?, episodes: List<Pair<String, String?>>) {
        if (episodes.isEmpty()) return
        val progress = read<Map<String, Progress>>("progress", emptyMap()).toMutableMap()
        episodes.forEach { (data, _) ->
            val d = progress["$apiName|$data"]?.duration?.takeIf { it > 0 } ?: 1.0
            progress["$apiName|$data"] = Progress(d, d)
        }
        val (lastData, lastLabel) = episodes.last()
        val d = progress["$apiName|$lastData"]!!.duration
        val entry = WatchEntry(apiName, url, name, posterUrl, lastData, lastLabel, d, d, System.currentTimeMillis())
        prefs.edit()
            .putString("progress", mapper.writeValueAsString(progress))
            .putString("history", mapper.writeValueAsString((listOf(entry) + history().filterNot { it.apiName == apiName && it.url == url }).take(500)))
            .apply()
        listeners.forEach { it() }
    }

    /** The opposite of [markWatched]: forgets the progress of those episodes and the history entry. */
    @Synchronized
    fun markUnwatched(apiName: String, url: String, episodes: List<String>) {
        val progress = read<Map<String, Progress>>("progress", emptyMap()).toMutableMap()
        episodes.forEach { progress.remove("$apiName|$it") }
        prefs.edit()
            .putString("progress", mapper.writeValueAsString(progress))
            .putString("history", mapper.writeValueAsString(history().filterNot { it.apiName == apiName && it.url == url }))
            .apply()
        listeners.forEach { it() }
    }

    /** Marks the episode a Continue Watching entry is on as watched. */
    fun markWatched(e: WatchEntry) = markWatched(e.apiName, e.url, e.name, e.posterUrl, listOf(e.episodeData to e.episodeLabel))

    /**
     * For poster stamps: true when something of this title was finished here (a film, or an episode of a show), with
     * whether that entry had no episode label (a film). Null when nothing was finished. Kept in memory per change.
     */
    fun titleFinished(apiName: String, url: String): Boolean? {
        val index = stampIndex ?: history().filter { it.finished }.associate { e -> "${e.apiName}|${e.url}" to (e.episodeLabel == null) }
            .also { stampIndex = it }
        return index["$apiName|$url"]
    }

    /** Save each provider's episode catalogue and detect later-numbered episodes. */
    @Synchronized
    fun recordEpisodeCatalog(title: String, provider: String, episodes: List<CatalogEpisode>): List<CatalogEpisode> {
        if (episodes.isEmpty()) return emptyList()
        val normalized = normalizedTitle(title)
        if (normalized.isBlank()) return emptyList()
        val catalogs = read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).toMutableMap()
        val key = "$normalized|$provider"
        val previous = catalogs[key]
        // Only compare against this provider's previous snapshot. A first-time provider
        // catalogue is a baseline, not evidence that every episode in it is newly released.
        // Cross-provider comparisons caused entire older seasons to be flagged as "new"
        // whenever the other provider had no matching season in its catalogue.
        val previousMax = previous?.episodes.orEmpty()
            .filter { it.season != null && it.episode != null }
            .groupBy { it.season!! }.mapValues { (_, values) -> values.maxOf { it.episode!! } }
        val currentKeys = episodes.map { it.key }.toSet()
        val newlyAdded = if (previous == null) emptyList() else episodes.filter { ep ->
            val season = ep.season ?: return@filter false
            val number = ep.episode ?: return@filter false
            val knownMax = previousMax[season] ?: return@filter false
            number > knownMax
        }.map { it.key }
        val newKeys = (newlyAdded + previous?.newEpisodeKeys.orEmpty().filter { it in currentKeys }).distinct()
        val updatedAt = System.currentTimeMillis()
        val detectedAt = previous?.newEpisodeAt.orEmpty().filterKeys { it in newKeys }.toMutableMap()
        newlyAdded.forEach { detectedAt.putIfAbsent(it, updatedAt) }
        catalogs[key] = EpisodeCatalog(title, provider, episodes.distinctBy { it.key }, newKeys, updatedAt, detectedAt)
        write("episode_catalogs", catalogs)
        return episodes.distinctBy { it.key }.filter { it.key in newlyAdded }
    }

    fun episodeCatalogsSnapshot(): List<EpisodeCatalog> =
        read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).values.toList()

    /** One queue item per show in History: resume unfinished playback or find its next unwatched episode. */
    fun nextEpisodeUpdates(): List<NextEpisodeUpdate> {
        val catalogs = read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).values
        return history().groupBy { normalizedTitle(it.name) }.values.mapNotNull { entries ->
            val entry = entries.maxByOrNull { it.updatedAt } ?: return@mapNotNull null
            val matchingCatalogs = catalogs.filter { normalizedTitle(it.title) == normalizedTitle(entry.name) }
            val continuing = !entry.finished
            if (continuing) {
                val catalog = matchingCatalogs.firstOrNull { catalog ->
                    catalog.episodes.any { it.apiName.equals(entry.apiName, true) && it.data == entry.episodeData }
                } ?: matchingCatalogs.firstOrNull { it.provider.equals(entry.apiName, true) }
                val episode = catalog?.episodes?.firstOrNull { it.data == entry.episodeData }
                NextEpisodeUpdate(entry.name, catalog?.provider ?: entry.apiName, episode, entry, true)
            } else {
                val catalog = matchingCatalogs.firstOrNull { it.provider.equals(entry.apiName, true) }
                    ?: matchingCatalogs.maxByOrNull { it.episodes.size }
                val episodes = catalog?.episodes.orEmpty().sortedWith(
                    compareBy<CatalogEpisode>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE })
                )
                val currentIndex = episodes.indexOfFirst { it.data == entry.episodeData }
                val next = if (currentIndex >= 0) episodes.drop(currentIndex + 1).firstOrNull { !isWatched(it.apiName, it.data) }
                    else episodes.firstOrNull { !isWatched(it.apiName, it.data) && it.season != null && it.episode != null &&
                        (it.season!! > (entry.episodeLabel?.let { label -> Regex("S(\\d+)", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull() } ?: 0) ||
                         (it.season == (entry.episodeLabel?.let { label -> Regex("S(\\d+)", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull() }) &&
                          it.episode!! > (entry.episodeLabel?.let { label -> Regex("E(\\d+)", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.toIntOrNull() } ?: 0))) }
                // A completed title belongs in the queue only when a genuinely unwatched
                // episode remains. Keeping a null-episode row here made fully watched
                // seasons appear as "Open the show to load its episode list".
                if (next == null) return@mapNotNull null
                NextEpisodeUpdate(entry.name, catalog?.provider ?: entry.apiName, next, entry, false)
            }
        }.sortedByDescending { it.watchEntry.updatedAt }
    }
    /** New episodes discovered in catalogues for shows present in the user's watch history. */
    fun newEpisodeUpdates(): List<NewEpisodeUpdate> {
        val watchedTitles = history().associateBy { normalizedTitle(it.name) }
        return read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).values.mapNotNull { catalog ->
            val entry = watchedTitles[normalizedTitle(catalog.title)] ?: return@mapNotNull null
            val keys = catalog.newEpisodeKeys.toSet()
            val fresh = catalog.episodes.filter { episode ->
                episode.key in keys && !isWatched(episode.apiName, episode.data)
            }.sortedWith(compareBy({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }))
            fresh.takeIf { it.isNotEmpty() }?.let {
                NewEpisodeUpdate(catalog.title, catalog.provider, it, entry)
            }
        }.sortedByDescending { it.watchEntry.updatedAt }
    }

    /** Newly detected releases plus the next unwatched episode for each completed show. */
    fun episodeCalendar(): List<EpisodeCalendarEntry> {
        val catalogs = read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).values
        val watchedTitles = history().associateBy { normalizedTitle(it.name) }
        val discovered = catalogs.flatMap { catalog ->
            val entry = watchedTitles[normalizedTitle(catalog.title)] ?: return@flatMap emptyList()
            catalog.episodes.filter { episode ->
                episode.key in catalog.newEpisodeKeys && !isWatched(episode.apiName, episode.data)
            }.map { episode ->
                EpisodeCalendarEntry(catalog.title, catalog.provider, episode,
                    catalog.newEpisodeAt[episode.key] ?: catalog.updatedAt, entry, true)
            }
        }
        val known = discovered.map { "${it.provider}|${it.episode.data}" }.toSet()
        val next = nextEpisodeUpdates().mapNotNull { update ->
            if (update.continuing) return@mapNotNull null
            val episode = update.episode ?: return@mapNotNull null
            val key = "${update.provider}|${episode.data}"
            if (key in known) return@mapNotNull null
            EpisodeCalendarEntry(update.title, update.provider, episode, 0L, update.watchEntry, false)
        }
        return (discovered + next).distinctBy { "${it.provider}|${it.episode.data}" }
            .sortedWith(compareByDescending<EpisodeCalendarEntry> { it.newlyDetected }
                .thenByDescending { it.detectedAt }.thenBy { it.title.lowercase() })
    }

    fun hasNewEpisodes(title: String): Boolean {
        val normalized = normalizedTitle(title)
        if (normalized.isBlank()) return false
        val catalogs = episodeCatalogs(title)
        val episodes = catalogs.flatMap { it.episodes }
        return catalogs.any { catalog ->
            catalog.newEpisodeKeys.any { key -> episodes.none { it.key == key && isWatched(it.apiName, it.data) } }
        }
    }

    private fun episodeCatalogs(title: String): List<EpisodeCatalog> {
        val normalized = normalizedTitle(title)
        if (normalized.isBlank()) return emptyList()
        return read<Map<String, EpisodeCatalog>>("episode_catalogs", emptyMap()).values
            .filter { normalizedTitle(it.title) == normalized }
    }

    /** Normalize provider titles so the same film/show matches across different extensions. */
    private fun normalizedTitle(value: String): String = value.lowercase()
        .replace(Regex("""\(\d{4}\)"""), " ")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
        .trim().replace(Regex("""\s+"""), " ")

    @Volatile private var titleStampIndex: Map<String, String>? = null

    /**
     * Match a title across extensions whose URLs and provider names differ.
     * The normalized index is built once and invalidated whenever watch history changes,
     * avoiding a full history scan and repeated regex work for every poster on a shelf.
     */
    fun titleStamp(name: String): String? {
        val wanted = normalizedTitle(name)
        if (wanted.isBlank()) return null
        val catalogs = episodeCatalogs(name)
        if (catalogs.isNotEmpty()) {
            val canonical = catalogs.maxByOrNull { it.episodes.size }!!.episodes
            val watchedKeys = catalogs.flatMap { it.episodes }
                .filter { ep -> isWatched(ep.apiName, ep.data) }.map { it.key }.toSet()
            if (canonical.isNotEmpty() && canonical.all { it.key in watchedKeys }) return "WATCHED"
            if (hasNewEpisodes(name)) return "NEW EPISODES"
        }
        val entries = history().filter { normalizedTitle(it.name) == wanted }
        // When an episode catalogue exists, only its complete episode set can mark a series watched.
        if (catalogs.isEmpty() && entries.any { it.episodeLabel == null && it.finished }) return "WATCHED"
        if (entries.any { it.progress >= 0.02 && it.progress < WATCHED_AT }) return "CONTINUE"
        return null
    }

    @Volatile private var stampIndex: Map<String, Boolean>? = null
    init { listeners += { stampIndex = null; titleStampIndex = null } }

    fun isWatched(apiName: String, episodeData: String) =
        progress(apiName, episodeData)?.let { it.duration > 0 && it.position / it.duration >= WATCHED_AT } == true

    fun bookmarks(): List<Bookmark> = read<List<Bookmark>>("bookmarks", emptyList()).sortedByDescending { it.addedAt }

    fun isBookmarked(apiName: String, url: String) = bookmarks().any { it.apiName == apiName && it.url == url }

    @Synchronized
    fun updateBookmarkMetadata(apiName: String, url: String, posterUrl: String?) {
        val current = bookmarks()
        val updated = current.map { bookmark ->
            if (bookmark.apiName == apiName && bookmark.url == url)
                bookmark.copy(posterUrl = posterUrl?.takeIf { it.isNotBlank() } ?: bookmark.posterUrl)
            else bookmark
        }
        if (updated != current) write("bookmarks", updated)
    }

    /** Returns true if the title is now bookmarked. */
    @Synchronized
    fun toggleBookmark(b: Bookmark): Boolean {
        val current = bookmarks()
        val exists = current.any { it.apiName == b.apiName && it.url == b.url }
        write("bookmarks", if (exists) current.filterNot { it.apiName == b.apiName && it.url == b.url } else listOf(b) + current)
        return !exists
    }
}
