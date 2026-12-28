package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.LinkEvent
import com.lagradost.cloudstream3.linux.Playable
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class SourceHealthState { TRYING, WORKING, FAILED }

data class SourceHealth(val state: SourceHealthState, val elapsedMs: Long = 0L)

/**
 * Collects an extension's sources and subtitles. It starts on the loading screen and
 * keeps running during playback, so the player's Sources menu fills up over time.
 */
class SourceCollector(private val api: MainAPI, private val playable: Playable, val refreshed: Boolean = false) {
    /** The sources came from the 20-minute cache (or the search started on the title page). */
    var fromCache = false
        private set
    val links = mutableListOf<ExtractorLink>()
    val subtitles = mutableListOf<SubtitleFile>()
    var finished = false
        private set
    var error: Throwable? = null
        private set
    var lastSource: String? = null
        private set
    private var job: Job? = null
    private val listeners = mutableListOf<() -> Unit>()
    private val healthByUrl = mutableMapOf<String, SourceHealth>()
    private val attemptStartedAt = mutableMapOf<String, Long>()

    fun health(link: ExtractorLink): SourceHealth? = healthByUrl[link.url]

    /** Record a real player attempt; extraction alone does not prove a stream works. */
    fun markAttempt(link: ExtractorLink) {
        attemptStartedAt[link.url] = System.nanoTime()
        healthByUrl[link.url] = SourceHealth(SourceHealthState.TRYING)
        val host = runCatching { java.net.URI(link.url).host?.removePrefix("www.") }.getOrNull() ?: "unknown"
        System.err.println("I/source-health: trying name=${link.name} host=$host")
        notifyListeners()
    }

    fun markWorking(url: String) {
        // Resume/buffering callbacks can emit more than one "playing" event; retain
        // the first successful startup measurement instead of replacing it with 0 ms.
        if (healthByUrl[url]?.state == SourceHealthState.WORKING) return
        val elapsed = attemptStartedAt.remove(url)?.let { ((System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L) } ?: 0L
        healthByUrl[url] = SourceHealth(SourceHealthState.WORKING, elapsed)
        val host = runCatching { java.net.URI(url).host?.removePrefix("www.") }.getOrNull() ?: "unknown"
        System.err.println("I/source-health: working host=$host startupMs=$elapsed")
        notifyListeners()
    }

    fun markFailed(url: String) {
        val elapsed = attemptStartedAt.remove(url)?.let { ((System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L) } ?: 0L
        healthByUrl[url] = SourceHealth(SourceHealthState.FAILED, elapsed)
        val host = runCatching { java.net.URI(url).host?.removePrefix("www.") }.getOrNull() ?: "unknown"
        System.err.println("W/source-health: failed host=$host attemptMs=$elapsed")
        notifyListeners()
    }

    private fun notifyListeners() {
        listeners.toList().forEach { it() }
    }

    fun onUpdate(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    fun start() {
        job?.cancel()
        links.clear(); subtitles.clear(); finished = false; error = null
        healthByUrl.clear(); attemptStartedAt.clear()
        fromCache = Engine.cached(api, playable.data)
        job = ui.launch {
            Engine.links(api, playable.data).collect { event ->
                when (event) {
                    is LinkEvent.Link -> if (links.none { it.url == event.link.url }) {
                        links += event.link
                        lastSource = event.link.source.ifBlank { event.link.name }
                    }
                    is LinkEvent.Subtitle -> if (subtitles.none { it.url == event.subtitle.url }) subtitles += event.subtitle
                    is LinkEvent.Done -> {
                        finished = true
                        error = event.error
                    }
                }
                notifyListeners()
            }
        }
    }

    fun ranked(): List<ExtractorLink> = Engine.rank(links)

    fun cancel() {
        job?.cancel()
        listeners.clear()
    }
}
