package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.linux.Catalogs
import com.lagradost.cloudstream3.linux.ContentFilter
import com.lagradost.cloudstream3.linux.Profiles
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.Settings
import com.lagradost.cloudstream3.linux.WebExtensions
import javafx.animation.AnimationTimer
import javafx.animation.PauseTransition
import javafx.animation.TranslateTransition
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.input.MouseEvent
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
import javafx.scene.control.TextField
import javafx.scene.effect.GaussianBlur
import javafx.scene.image.ImageView
import javafx.scene.layout.FlowPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.TreeMap
import javafx.util.Duration

/**
 * Blurred, darkened backdrop. The image is decoded tiny and stretched, which looks like
 * a heavy blur at almost no cost; a light GaussianBlur smooths the upscaling.
 */
fun backdrop(url: String?, headers: Map<String, String>? = null, darkness: Double = 0.55): Node {
    val view = ImageView()
    Images.load(view, url, 96.0, 54.0, headers)
    view.isPreserveRatio = false
    view.effect = GaussianBlur(18.0)
    view.opacity = 1.0 - darkness
    val holder = StackPane(view).apply { isMouseTransparent = true; minWidth = 0.0; minHeight = 0.0 }
    view.fitWidthProperty().bind(holder.widthProperty().add(80))
    view.fitHeightProperty().bind(holder.heightProperty().add(80))
    holder.clip = javafx.scene.shape.Rectangle().apply {
        widthProperty().bind(holder.widthProperty()); heightProperty().bind(holder.heightProperty())
    }
    return holder
}

/**
 * Home: a full-width featured banner under the top bar, then Continue Watching and the
 * catalogs. The active source is restored automatically from the saved Home preference.
 */
class HomePage : StackPane(), Refreshable, TopBarActions {
    /** Active Home source: one extension, the combined feed, or the all-NSFW feed. */
    private data class Source(val key: String, val label: String, val apis: List<MainAPI>, val hasHomePage: Boolean = true)

    private val heroHolder = StackPane().apply { minWidth = 0.0 }
    // Home-only search is rendered inside the hero, so it appears with the featured banner.
    private val homeSearchField = TextField().apply {
        promptText = "Search selected extension…"
        isEditable = true
        isDisable = false
        isMouseTransparent = false
        isFocusTraversable = true
        // Keep JavaFX TextField's native mouse handling so clicks place the caret
        // and allow normal typing/selection; do not replace its pressed handler.
        styleClass += "home-hero-search-field"
        prefWidth = 360.0; minWidth = 300.0; maxWidth = 360.0
        prefHeight = 42.0; minHeight = 42.0; maxHeight = 42.0
        setOnAction { submitHomeSearch() }
    }
    private val homeSearchRow = StackPane(homeSearchField).apply {
        styleClass += "home-hero-search"
        isMouseTransparent = false
        isPickOnBounds = true
        minWidth = 360.0; prefWidth = 360.0; maxWidth = 360.0
        minHeight = 42.0; prefHeight = 42.0; maxHeight = 42.0
        val searchIcon = icon(Icons.SEARCH, 17.0).apply {
            styleClass += "home-hero-search-icon"
            isMouseTransparent = true
        }
        StackPane.setAlignment(searchIcon, Pos.CENTER_LEFT)
        StackPane.setMargin(searchIcon, javafx.geometry.Insets(0.0, 0.0, 0.0, 14.0))
        children += searchIcon
        val clear = Label("×").apply {
            styleClass += "home-hero-search-clear"
            onClick { homeSearchField.clear(); homeSearchField.requestFocus() }
            tooltip("Clear search")
        }
        children += clear
        StackPane.setAlignment(clear, Pos.CENTER_RIGHT)
        StackPane.setMargin(clear, javafx.geometry.Insets(0.0, 13.0, 2.0, 0.0))
    }
    private val body = VBox(34.0).apply { pad(0.0, 40.0, 48.0, 40.0) }
    private val scroll = pageScroll(VBox(heroHolder, body))
    private var savedScrollValue = 0.0
    private var topBarUpdateQueued = false
    private val emptyHeroSpacer = Region().apply { minHeight = TopBar.HEIGHT + 12 }
    private val sections = TreeMap<Int, Node>()
    private var providers: List<MainAPI> = emptyList()
    private var sources: List<Source> = emptyList()
    private var current: Source? = null
    // Provider registry changes can arrive in bursts while dozens of extensions initialise.
    // Prepare the expensive provider snapshot off the JavaFX thread and discard stale passes.
    private var providerRefreshGeneration = 0L
    private var providerRefreshJob: Job? = null

    /** Home search follows the individually selected extension. */
    val searchProvider: String? get() = current?.apis?.singleOrNull()?.name
    private var job: Job? = null
    private var hero: Hero? = null
    // Retain the startup snapshot so the featured banner can be built as soon as
    // the selected extension registers, even if provider loading beats snapshot IO.
    private var startupSnapshot: List<com.lagradost.cloudstream3.linux.HomeCache.SnapshotEntry> = emptyList()
    private var heroIndex = Int.MAX_VALUE
    private var historyShelf: Node? = null
    private var loading = false
    private var offline = false
    private val diagnosticsStartedAt = System.nanoTime()

    /** Startup diagnostics are mirrored to stderr and the persistent app log. */
    private fun homeTrace(event: String) {
        val elapsed = (System.nanoTime() - diagnosticsStartedAt) / 1_000_000
        val line = "I/home-startup: +${elapsed}ms $event"
        System.err.println(line)
        com.lagradost.cloudstream3.linux.Glitch.step(line)
    }

    init {
        children += scroll
        // Keep Home's scroll position when navigation temporarily detaches this page.
        sceneProperty().addListener { _, _, newScene ->
            if (newScene != null) {
                homeTrace("attached to scene")
                javafx.application.Platform.runLater {
                    Nav.window.refreshTopBarActions(this)
                }
            } else {
                homeTrace("detached from scene")
            }
        }
        scroll.sceneProperty().addListener { _, oldScene, newScene ->
            if (newScene == null) {
                savedScrollValue = scroll.vvalue
            } else if (oldScene == null) {
                restoreScrollPosition()
            }
        }
        // Decode the saved Home snapshot away from the JavaFX thread. Large feeds can
        // contain many shelves; parsing them synchronously delayed first paint.
        ui.launch {
            val wanted = Settings.lastHomeProvider
            val snapshotProvider = if (wanted == NSFW_HOME) "__legacy_nsfw_group__" else wanted
            val entries = withContext(Dispatchers.IO) {
                com.lagradost.cloudstream3.linux.HomeCache.snapshot(snapshotProvider)
            }
            // Keep the snapshot even if provider startup won the race. Shelves may be
            // supplied by the live cache flow, but the hero must not depend on that flow
            // emitting a row that happens to match an already-restored shelf.
            startupSnapshot = entries
            // Snapshot IO can finish after provider discovery. Restore into whichever
            // source is active now; restoreSnapshot filters entries to that source.
            if (sections.isEmpty() && entries.isNotEmpty()) restoreSnapshot(entries)
            restoreSnapshotHero(entries)
            homeTrace("snapshot restored entries=${entries.size} shelves=${sections.size} hero=${hero != null}")
        }
        homeTrace("constructed sceneAttached=${scene != null} cachedShelves=${sections.size} savedSource=${Settings.lastHomeProvider ?: "<default>"}")
        // The top bar turns solid once the banner has scrolled away beneath it.
        scroll.vvalueProperty().addListener { _, _, value ->
            savedScrollValue = value.toDouble()
            updateTopBar()
        }
        // Refresh as each extension registers. Waiting for initialLoadComplete made
        // the entire Home screen blank until every installed extension had finished.
        com.lagradost.cloudstream3.linux.WebExtensions.onChange {
            ui.launch { refreshWebExtensionSources() }
        }
        ui.launch {
            PluginManager.version.debounce(300).collect { version ->
                // Extension registration can bump this version several times in a burst.
                // True debounce waits until registration settles before rebuilding Home.
                homeTrace("provider registry settled version=$version")
                refreshProviders()
            }
        }
        ui.launch {
            PluginManager.initialLoadComplete.collect { ready ->
                homeTrace("initial extension/add-on load complete=$ready")
                // The first provider registration can race extension catalog setup.
                // Once every extension and Stremio add-on is ready, retry the saved
                // source automatically only if its first pass produced no shelves.
                if (ready) refreshProviders(force = true)
            }
        }
        // Keep the Home history shelf current even while Home is detached (for example,
        // while a title/player or the full History page is open). The scene guard here
        // dropped valid playback updates, leaving the shelf stale until the next launch.
        Library.onChange { ui.launch { renderContinue() } }
        // Catalog edits rebuild the available sources, but must not discard the user's selection.
        Catalogs.onChange { ui.launch { refreshProviders(force = true, reloadActive = true) } }
        // One bounded discovery retry catches a missed/late provider-registration notification
        // without repeatedly restarting provider network requests.
        ui.launch {
            delay(15_000)
            if (scene != null && current == null && sections.isEmpty()) {
                homeTrace("startup recovery probe: no source selected after 15s; rediscovering providers")
                refreshProviders(force = true)
            }
        }
    }

    private val refreshButton = button("", Icons.REFRESH, "topbar-source") { refresh() }.apply {
        id = "home-refresh"
        tooltip("Refresh Home (⌘R)")
    }

    private fun updateHomeSearchPlaceholder() {
        val extension = current?.apis?.singleOrNull()?.name
        homeSearchField.promptText = if (extension.isNullOrBlank()) {
            "Select an extension to search…"
        } else {
            "Search $extension…"
        }
    }

    private fun submitHomeSearch() {
        val query = homeSearchField.text.trim()
        if (query.isEmpty()) return
        val provider = searchProvider
        if (provider == null) {
            Toasts.show("Select an extension to search within it")
            return
        }
        Nav.window.search(query, provider)
    }

    override fun topBarActions(): List<Node> = listOf(
        refreshButton,
        Region().apply { HBox.setHgrow(this, javafx.scene.layout.Priority.ALWAYS) },
        homeSearchRow,
    )

    /** Reload the selected Home source while keeping the current shelves visible. */
    fun refresh() {
        val active = current
        // ⌘R refreshes the shelves only. Keep the featured slide and its timer/artwork intact.
        if (active != null) select(active, force = true, preserveSnapshot = true, preserveHero = true)
        else refreshProviders(force = true)
    }

    /** Startup recovery without cancelling a Home request that is already in progress. */
    fun ensureStartupReady() {
        if (current == null || (sections.isEmpty() && !loading)) {
            refreshProviders(force = true)
        }
    }

    private fun updateTopBar() {
        if (scene == null) return
        val offset = scroll.vvalue * ((scroll.content as Region).height - scroll.viewportBounds.height).coerceAtLeast(0.0)
        Nav.window.setTopBarSolid(hero == null || offset > heroHolder.height - TopBar.HEIGHT - 40)
    }

    /** Coalesce rapid catalog emissions into one top-bar update per JavaFX pulse. */
    private fun queueTopBarUpdate() {
        if (topBarUpdateQueued) return
        topBarUpdateQueued = true
        javafx.application.Platform.runLater {
            topBarUpdateQueued = false
            updateTopBar()
        }
    }

    override fun onShow() {
        homeTrace("onShow providers=${providers.size} sources=${sources.size} selected=${current?.key} shelves=${sections.size} loading=$loading")
        renderContinue()
        render()
        hero?.resume()
        // Re-rendering Home can change the content height; restore after JavaFX lays it out.
        restoreScrollPosition()
    }

    private fun restoreScrollPosition() {
        javafx.application.Platform.runLater {
            if (scroll.scene != null) {
                scroll.applyCss()
                scroll.layout()
                scroll.vvalue = savedScrollValue
            }
        }
    }

    private fun restoreSnapshot(entries: List<com.lagradost.cloudstream3.linux.HomeCache.SnapshotEntry>) {
        // The snapshot may contain several providers (especially for the combined
        // feed). Never mix unrelated providers into the currently selected source.
        val activeProviders = current?.apis?.mapTo(mutableSetOf()) { it.name } ?: return
        entries.asSequence()
            .filter { it.provider in activeProviders }
            .forEach { entry ->
                entry.response.items.forEachIndexed { index, row ->
                    val filtered = row.copy(list = ContentFilter.filter(row.list))
                    if (filtered.list.isNotEmpty()) sections[entry.order + index] = cachedShelf(entry.provider, filtered)
                }
            }
        if (sections.isNotEmpty()) {
            render()
        }
    }

    /**
     * Build the featured banner directly from the persisted snapshot once its provider
     * is available. This is independent of Engine.home's cache-flow emissions, which
     * may be skipped when a shelf was already restored or arrive after startup races.
     */
    private fun restoreSnapshotHero(entries: List<com.lagradost.cloudstream3.linux.HomeCache.SnapshotEntry> = startupSnapshot) {
        if (hero != null) return
        val active = current ?: return
        val activeProviders = active.apis.associateBy { it.name }
        val candidate = entries.asSequence()
            .filter { it.provider in activeProviders }
            .flatMap { entry ->
                entry.response.items.mapIndexedNotNull { index, row ->
                    val filtered = ContentFilter.filter(row.list)
                    if (filtered.isEmpty()) null
                    else Triple(entry.order + index, entry.provider, row.copy(list = filtered))
                }
            }
            .minByOrNull { it.first }
            ?: return
        val api = activeProviders[candidate.second] ?: return
        hero = Hero(api, candidate.third.list.take(if (Settings.heroSlider) 6 else 1), candidate.third.name)
        heroIndex = candidate.first
        homeTrace("hero restored from startup snapshot provider=${api.name} order=${heroIndex} items=${candidate.third.list.size}")
        render()
    }

    /** Cached cards can render before their extension is registered; resolve clicks lazily. */
    private fun cachedShelf(provider: String, list: com.lagradost.cloudstream3.HomePageList): Node =
        Shelf(list.name, trailing = label(provider, "tag")).apply {
            list.list.forEach { item ->
                add(PosterCard.of(item, Engine.provider(provider), showDownloadInMenu = false) {
                    val api = Engine.provider(provider)
                    if (api != null) Nav.open(api, item)
                    else Toasts.show("$provider is still starting. Try again in a moment.")
                })
            }
        }

    /** Update only custom-website source labels/inventory; do not reload Home shelves. */
    private fun refreshWebExtensionSources() = refreshProviders()

    private fun refreshProviders(force: Boolean = false, reloadActive: Boolean = false) {
        val generation = ++providerRefreshGeneration
        providerRefreshJob?.cancel()
        providerRefreshJob = ui.launch {
            // Registration emits several version changes in a burst. Wait briefly so one
            // provider snapshot serves the whole burst instead of repeatedly sorting 177+ APIs.
            delay(60)
            // Engine.allProviders applies overrides, merges add-ons and custom sites, removes
            // duplicates and sorts the complete registry. Never do that work on JavaFX.
            val all = withContext(Dispatchers.Default) { Engine.allProviders() }
            if (generation != providerRefreshGeneration) return@launch
            applyProviderRefresh(all, force, reloadActive)
        }
    }

    private fun applyProviderRefresh(all: List<MainAPI>, force: Boolean, reloadActive: Boolean) {
        // Provider registration is incremental: resolve the saved source as soon as it
        // appears instead of waiting for every installed extension to finish loading.
        // Keep content filtering separate from provider discovery.
        val fresh = all.filter { it.hasMainPage }
        homeTrace("refreshProviders force=$force found=${all.size} providers (${fresh.size} Home-capable); sample=${all.take(8).joinToString { it.name }}${if (all.size > 8) " +${all.size - 8} more" else ""} saved=${Settings.lastHomeProvider ?: "<default>"} selected=${current?.key}")
        // Only expose the combined feed after all configured providers have restored.
        val configuredFeed = Catalogs.feed
        val feed = Catalogs.feedProviders(fresh).takeIf {
            Catalogs.multiFeed && it.isNotEmpty() && it.size == configuredFeed.size
        }
        val webSites = com.lagradost.cloudstream3.linux.WebExtensions.sites()
        fun sourceLabel(api: MainAPI): String {
            val site = webSites.firstOrNull { it.url.trimEnd('/') == api.mainUrl.trimEnd('/') } ?: return api.name
            return site.dropdownName
        }
        val fresher = listOfNotNull(feed?.let { Source(FEED, "My feed", it) }) +
            all.map { Source(it.name, sourceLabel(it), listOf(it), it.hasMainPage) }
        if (!force && fresher == sources && current != null) return
        val activeKey = current?.key
        providers = fresh
        sources = fresher

        // Keep already-rendered cards visible as extensions register incrementally.
        if (activeKey != null) {
            // A custom webpage can be renamed without changing its URL. Preserve the
            // active source by URL if its display-name-derived key changed.
            val previousSource = current
            val active = sources.firstOrNull { it.key == activeKey } ?: previousSource?.let { previous ->
                sources.firstOrNull { candidate ->
                    candidate.apis.any { nextApi ->
                        previous.apis.any { oldApi ->
                            nextApi.mainUrl.trimEnd('/').equals(oldApi.mainUrl.trimEnd('/'), true)
                        }
                    }
                }
            }
            if (active != null) {
                if (activeKey != active.key) {
                    if (Settings.lastHomeProvider == activeKey) Settings.lastHomeProvider = active.key
                    Settings.homeSourceOrder = Settings.homeSourceOrder.map {
                        if (it == activeKey) active.key else it
                    }.distinct()
                }
                val activeChanged = active != current
                current = active
                updateHomeSearchPlaceholder()
                render()
                // Once startup completes, restart once with the full provider feed.
                if (reloadActive || (force && activeChanged)) {
                    homeTrace("reloading active source after provider/catalog registry settled: ${active.key} providers=${active.apis.size}")
                    select(active, force = true, preserveSnapshot = true)
                } else if (force && sections.isEmpty() && !loading) {
                    homeTrace("retrying selected source after provider registry refresh: ${active.key}")
                    select(active, force = true, preserveSnapshot = true)
                }
                return
            }
        }

        val wanted = Settings.lastHomeProvider
        val preferred = sources.indexOfFirst { it.key == wanted && it.hasHomePage }
        val legacyNsfwPreferred = if (wanted == NSFW_HOME) sources.indexOfFirst { source ->
            source.hasHomePage && source.apis.any { api -> com.lagradost.cloudstream3.TvType.NSFW in api.supportedTypes }
        } else -1

        when {
            preferred >= 0 -> select(sources[preferred], force = true, preserveSnapshot = true)
            legacyNsfwPreferred >= 0 -> select(sources[legacyNsfwPreferred], force = true, preserveSnapshot = true)
            wanted.isNullOrBlank() -> sources.firstOrNull()?.let { select(it, force = true) }
                ?: run {
                    current = null; job?.cancel(); sections.clear(); hero?.stop(); hero = null; loading = false
                    render()
                }
            else -> {
                // A previously selected provider may be temporarily absent while an add-on
                // is restoring, or may have been uninstalled. Never replace that preference
                // with the first alphabetic provider (commonly Cinemeta).
                // Keep the persisted Home snapshot while the saved provider is still loading.
                current = null
                job?.cancel()
                hero?.stop()
                hero = null
                loading = false
                render()
            }
        }
    }

    private fun select(source: Source, force: Boolean = false, preserveSnapshot: Boolean = false, preserveHero: Boolean = false) {
        if (source == current && !force) return
        homeTrace("select source=${source.key} apis=${source.apis.joinToString { it.name }} catalogs=${source.apis.sumOf { Catalogs.enabled(it).size }} force=$force preserveSnapshot=$preserveSnapshot")
        current = source
        updateHomeSearchPlaceholder()
        Settings.lastHomeProvider = source.key
        source.apis.singleOrNull()?.let { api ->
            PluginManager.loaded.values.firstOrNull { plugin -> plugin.providers.any { it === api } }
                ?.data?.internalName?.let { Settings.lastHomePlugin = it }
        }
        job?.cancel()
        if (!preserveSnapshot) sections.clear()
        // If disk IO finished before provider discovery, apply the saved shelves now
        // that the active source is known. This closes both startup race orderings.
        if (sections.isEmpty() && startupSnapshot.isNotEmpty()) restoreSnapshot(startupSnapshot)
        if (!preserveHero) {
            hero?.stop()
            hero = null
            heroIndex = Int.MAX_VALUE
        }
        // If the startup snapshot arrived before this provider, use it immediately.
        // Do not wait for Engine.home to re-emit a cached row to create the hero.
        restoreSnapshotHero()
        loading = true
        offline = false
        render()
        job = ui.launch {
            try {
                // Let JavaFX paint any restored snapshot before provider/network work starts.
                suspendCancellableCoroutine<Unit> { continuation ->
                    val firstPaint = object : AnimationTimer() {
                        private var pulses = 0
                        override fun handle(now: Long) {
                            if (++pulses < 2) return
                            stop()
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                    continuation.invokeOnCancellation { firstPaint.stop() }
                    firstPaint.start()
                }
                homeTrace("first JavaFX paint reached for ${source.key}")

                // Load the selected source before other extensions; its complete feed
                // is the first content RoarStream should present on startup.
                val mixed = source.apis.size > 1
                var receivedRows = 0
                Engine.home(source.apis, forceRefresh = preserveHero).collect { row ->
                    val items = row.list.list
                    if (items.isEmpty()) {
                        homeTrace("empty catalog row provider=${row.api.name} section=${row.list.name}")
                        return@collect
                    }

                    // Hero selection is independent of whether the shelf came from the
                    // persisted snapshot, Engine's cache, or a live provider response.
                    // In particular, never let the duplicate-shelf fast path bypass hero
                    // creation: a fresh cache may suppress network work for 15 minutes.
                    if (!preserveHero && (hero == null || row.order < heroIndex)) {
                        hero?.stop()
                        hero = Hero(row.api, items.take(if (Settings.heroSlider) 6 else 1), row.list.name)
                        heroIndex = row.order
                        homeTrace("hero selected provider=${row.api.name} section=${row.list.name} cached=${row.cached} order=${row.order}")
                        render()
                    }

                    // A matching persisted snapshot is already on screen. Don't replace
                    // those same cards with a second copy of the cache emission (which
                    // causes a visible blink before the fresh network response arrives).
                    if (row.cached && sections.containsKey(row.order)) return@collect

                    receivedRows++
                    if (receivedRows == 1) homeTrace("first catalog row provider=${row.api.name} section=${row.list.name} items=${items.size}")
                    // Keep the Home loader active until every selected catalog has
                    // completed. Shelves still appear progressively as rows arrive.
                    sections[row.order] = shelf(row.copy(list = row.list.copy(list = items)), mixed)
                    render()
                }
                homeTrace("catalog flow completed source=${source.key} rows=$receivedRows shelves=${sections.size}")
                loading = false
                offline = sections.isEmpty() && !com.lagradost.cloudstream3.linux.Network.online()
                render()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                homeTrace("catalog load cancelled source=${source.key}")
                throw cancelled
            } catch (failure: Throwable) {
                homeTrace("catalog load failed source=${source.key}: ${failure.javaClass.simpleName}: ${failure.message}")
                loading = false
                offline = sections.isEmpty() && !com.lagradost.cloudstream3.linux.Network.online()
                render()
            } finally {
            }
        }
    }

    private fun renderContinue() {
        val recent = Library.history()
        historyShelf = if (recent.isEmpty()) null else Shelf(
            "History",
            trailing = label("Clear", "link-button").onClick {
                Library.clearHistory()
                historyShelf = null
                render()
                Toasts.show("Watch history cleared")
            },
        ).apply {
            recent.take(5).forEach { e ->
                val detail = e.episodeLabel ?: if (e.finished) "Watched" else
                    "In progress · ${((e.duration - e.position).coerceAtLeast(0.0) / 60).toInt()} min left"
                add(HistoryCard(e.name, detail, e.posterUrl, e.progress, {
                    Nav.open(e.apiName, e.url, e.name, e.posterUrl)
                }, {
                    Library.removeHistory(e.apiName, e.url)
                    render()
                }, {
                    ui.launch {
                        runCatching {
                            val api = Engine.provider(e.apiName) ?: error("Extension is unavailable")
                            val response = Engine.load(api, e.url) ?: error("Couldn't load this title")
                            val playables = Engine.playables(response)
                            val playable = playables.firstOrNull { it.data == e.episodeData }
                                ?: playables.firstOrNull()
                                ?: error("No playable item found")
                            Playback.open(api, response, playable)
                        }.onFailure { Toasts.show(it.message ?: "Couldn't start playback") }
                    }
                }, listOf(
                    CardAction(if (e.finished) Icons.REFRESH else Icons.CHECK,
                        if (e.finished) "Mark as unwatched" else "Mark as watched") {
                        if (e.finished) {
                            Library.markUnwatched(e.apiName, e.url, listOf(e.episodeData))
                            Toasts.show("Marked ${e.name} as unwatched")
                        } else {
                            Library.markWatched(e)
                            Toasts.show("Marked ${e.name} as watched")
                        }
                        render()
                    },
                    CardAction(Icons.CLOSE, "Remove from History") {
                        Library.removeHistory(e.apiName, e.url)
                        Toasts.show("Removed ${e.name} from History")
                        render()
                    },
                    CardAction(Icons.MORE, "More") { anchor ->
                        Popover.show(anchor, Popover.panel(
                            Popover.row(
                                icon(if (e.finished) Icons.REFRESH else Icons.CHECK, 18.0),
                                if (e.finished) "Mark as unwatched" else "Mark as watched"
                            ) {
                                if (e.finished) {
                                    Library.markUnwatched(e.apiName, e.url, listOf(e.episodeData))
                                    Toasts.show("Marked ${e.name} as unwatched")
                                } else {
                                    Library.markWatched(e)
                                    Toasts.show("Marked ${e.name} as watched")
                                }
                                render()
                            },
                            Popover.row(icon(Icons.CLOSE, 18.0), "Remove from History") {
                                Library.removeHistory(e.apiName, e.url)
                                Toasts.show("Removed ${e.name} from History")
                                render()
                            },
                            Popover.separator(),
                            Popover.row(icon(Icons.INFO, 18.0), "Details") {
                                Nav.open(e.apiName, e.url, e.name, e.posterUrl)
                            },
                            minWidth = 250.0,
                        ))
                    },
                )))
            }
            add(StackPane(Button("Show\nall").apply {
                styleClass += "history-show-all"
                isFocusTraversable = false
                minWidth = 92.0
                minHeight = 160.0
                maxWidth = Double.MAX_VALUE
                maxHeight = Double.MAX_VALUE
                setOnAction { Nav.window.push(HistoryPage()) }
            }).apply {
                alignment = Pos.CENTER
                minWidth = 92.0
                prefWidth = 92.0
                maxWidth = 92.0
                minHeight = 160.0
                prefHeight = 160.0
                maxHeight = 160.0
            })
        }
        render()
    }

    private fun homeLoadingPanel(title: String, detail: String): Node =
        HBox(12.0,
            StackPane(ProgressIndicator().apply {
                setPrefSize(22.0, 22.0)
                minWidth = 22.0
                minHeight = 22.0
            }).apply {
                minWidth = 30.0
                minHeight = 30.0
                alignment = Pos.CENTER
            },
            VBox(4.0,
                label(title, "popover-text"),
                label(detail, "muted", "small")
            ).apply { alignment = Pos.CENTER_LEFT }
        ).apply {
            alignment = Pos.CENTER_LEFT
            padding = javafx.geometry.Insets(14.0, 18.0, 14.0, 18.0)
            maxWidth = Double.MAX_VALUE
            style = "-fx-background-color: rgba(128, 128, 128, 0.075); -fx-background-radius: 12; -fx-border-color: rgba(128, 128, 128, 0.14); -fx-border-radius: 12;"
        }

    private fun render() {
        val nodes = mutableListOf<Node>()
        val ready = PluginManager.initialLoadComplete.value
        val noProviders = providers.isEmpty() && ready && !PluginManager.progress.value.running
        when {
            !ready && current == null && sections.isEmpty() -> nodes += homeLoadingPanel(
                "Preparing your Home",
                "Restoring your selected extension and checking its saved content…"
            )
            noProviders && Profiles.isKids -> nodes += emptyState(Icons.FACE, "Nothing here yet",
                "Ask a grown-up to allow some extensions for this profile (Manage profiles → edit → Allowed extensions).")
            noProviders -> nodes += emptyState(
                Icons.EXTENSION, "No extensions yet",
                "Add a CloudStream repository or a Stremio add-on to fill your home screen. CloudStream repositories for Android work here unchanged.",
                button("Open Extensions", Icons.EXTENSION, "btn-accent") { Nav.window.show(Tab.EXTENSIONS) },
            )
        }
        val h = hero
        if (h != null) {
            // Do not detach/re-attach the same hero on every catalog emission: its
            // controls, focus and visual state should remain stable while Home updates.
            if (heroHolder.children.size != 1 || heroHolder.children.firstOrNull() !== h) {
                heroHolder.children.setAll(h)
            }
            // The first row tucks up into the banner's fade, as on streaming sites.
            VBox.setMargin(body, javafx.geometry.Insets(-86.0, 0.0, 0.0, 0.0))
        } else {
            if (heroHolder.children.size != 1 || heroHolder.children.firstOrNull() !== emptyHeroSpacer) {
                heroHolder.children.setAll(emptyHeroSpacer)
            }
            VBox.setMargin(body, javafx.geometry.Insets.EMPTY)
        }
        historyShelf?.let { nodes += it }
        nodes += sections.values
        // A provider missing during incremental startup is not necessarily unavailable:
        // its extension may simply be later in the restore queue. Only report it missing
        // after PluginManager has finished the complete initial load.
        if (ready && current == null && !Settings.lastHomeProvider.isNullOrBlank() && providers.isNotEmpty()) {
            nodes += emptyState(Icons.EXTENSION, "Your saved Home source isn't available",
                "RoarStream kept your previous selection. Install or enable that extension, or choose another source from the Home source menu.")
        }
        if (current != null && sections.isEmpty()) {
            val all = current?.apis.orEmpty()
            val providerFailure = all.firstNotNullOfOrNull { Engine.homeFailure(it.name) }
            when {
                all.isNotEmpty() && all.all { Catalogs.enabled(it).isEmpty() } ->
                    nodes += emptyState(Icons.TUNE, "All catalogs are hidden",
                        "You turned off every catalog for ${current?.label}.")
                offline -> nodes += offlineState { current?.let { select(it, force = true) } }
                loading -> nodes += homeLoadingPanel(
                    "Loading ${current?.label ?: "selected Home"}",
                    "Showing saved cards first, then updating catalogs…"
                )
                !ready -> nodes += homeLoadingPanel(
                    "Getting Home ready",
                    "Waiting for the selected extension and its catalogs to finish starting…"
                )
                else -> nodes += emptyState(Icons.INFO,
                    if (providerFailure?.contains("Cloudflare browser verification page") == true) "Website blocked by browser verification" else "No Home content returned",
                    providerFailure ?: "${current?.label ?: "The selected extension"} didn't return any cards for its enabled catalogs.")
            }
        } else if (loading) {
            nodes += homeLoadingPanel(
                "Updating ${current?.label ?: "Home"}",
                "Your existing cards stay available while more catalogs load…"
            )
        }
        updateBodyChildren(nodes)
        queueTopBarUpdate()
    }

    /**
     * Reconcile the visible shelves instead of clearing and re-adding every child on
     * each catalog response. Keeping the unchanged prefix and suffix attached avoids
     * needless scene-graph churn and preserves the existing cards while new rows arrive.
     */
    private fun updateBodyChildren(nodes: List<Node>) {
        val children = body.children
        var prefix = 0
        while (prefix < children.size && prefix < nodes.size && children[prefix] === nodes[prefix]) {
            prefix++
        }

        var oldEnd = children.size - 1
        var newEnd = nodes.size - 1
        while (oldEnd >= prefix && newEnd >= prefix && children[oldEnd] === nodes[newEnd]) {
            oldEnd--
            newEnd--
        }

        if (oldEnd < prefix && newEnd < prefix) return
        if (oldEnd >= prefix) children.subList(prefix, oldEnd + 1).clear()
        if (newEnd >= prefix) children.addAll(prefix, nodes.subList(prefix, newEnd + 1))
    }

    private fun shelf(row: Engine.HomeSection, mixed: Boolean): Node {
        val (_, api, section, list) = row
        return Shelf(list.name, onViewAll = { Nav.window.push(GridPage(api, list.name, section, list.list)) },
            trailing = if (mixed) label(api.name, "tag") else null).apply {
            list.list.forEach { item -> add(PosterCard.of(item, api, showDownloadInMenu = false) { Nav.open(api, item) }) }
        }
    }

    companion object {
        const val FEED = "__feed__"
        const val NSFW_HOME = "__nsfw_home__"

        /** Full details for featured titles (backdrop, logo, plot…), kept for the session. */
        private val details = object : LinkedHashMap<String, com.lagradost.cloudstream3.LoadResponse>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, com.lagradost.cloudstream3.LoadResponse>) = size > 40
        }
        /** TMDB etc. for featured titles whose extension lacks artwork. */
        private val extras = java.util.concurrent.ConcurrentHashMap<String, com.lagradost.cloudstream3.linux.Metadata.Info>()
    }

    /**
     * The featured banner across the full width, rotating through the first catalog's top
     * titles every 9 s. Each title's details load in the background for a wide backdrop,
     * logo and plot; until then (or without them) the poster stands in.
     */
    private inner class Hero(private val api: MainAPI, private val items: List<SearchResponse>, private val rowName: String) : StackPane() {
        private var index = 0
        private val slides = StackPane()
        private val dots = hbox(7.0).apply {
            alignment = Pos.CENTER_RIGHT
            isPickOnBounds = false
            maxHeight = Region.USE_PREF_SIZE
            maxWidth = Region.USE_PREF_SIZE
        }
        private val timer = javafx.animation.Timeline(javafx.animation.KeyFrame(javafx.util.Duration.seconds(9.0), {
            // Don't rotate while the user is hovering or interacting with a banner control.
            // This avoids moving Play / More Info underneath the pointer or keyboard focus.
            if (onScreen() && inView() && !isHover && !hasFocusedControl()) show(index + 1)
        })).apply { cycleCount = javafx.animation.Animation.INDEFINITE }

        private fun hasFocusedControl(): Boolean {
            val owner = scene?.focusOwner ?: return false
            return generateSequence(owner) { it.parent }.any { it === this }
        }

        /** Whether some of the banner is visible in the page (not scrolled away). */
        private fun inView(): Boolean {
            val b = localToScene(layoutBounds) ?: return false
            return b.maxY > TopBar.HEIGHT + 20
        }

        /**
         * Before a slide is removed: if it has the keyboard focus (e.g. its Play button was clicked), give the
         * focus to the banner itself. Otherwise JavaFX moves the focus to the next button and the page scrolls
         * to it, which threw the page back to the top every few seconds while scrolling.
         */
        private fun keepFocus() {
            val owner = scene?.focusOwner ?: return
            if (generateSequence(owner) { it.parent }.any { it === slides }) requestFocus()
        }
        private val loads = mutableListOf<Job>()

        init {
            styleClass += "hero-full"
            // Tall, but leave room for the first row to peek in.
            // Leave usable space for the first content row on shorter windows and high display scaling.
            val height = Nav.window.heightProperty().map { (it.toDouble() * 0.74).coerceIn(390.0, 760.0) }
            minHeightProperty().bind(height); prefHeightProperty().bind(height); maxHeightProperty().bind(height)
            minWidth = 0.0
            // A soft mask: the banner itself fades out at the bottom, so it melts into any
            // background (the glass backdrop and wallpapers too, not only plain colours).
            clip = javafx.scene.shape.Rectangle().apply {
                widthProperty().bind(this@Hero.widthProperty()); heightProperty().bind(this@Hero.heightProperty())
                fill = javafx.scene.paint.LinearGradient(0.0, 0.0, 0.0, 1.0, true, javafx.scene.paint.CycleMethod.NO_CYCLE,
                    javafx.scene.paint.Stop(0.0, javafx.scene.paint.Color.BLACK), javafx.scene.paint.Stop(0.78, javafx.scene.paint.Color.BLACK),
                    javafx.scene.paint.Stop(1.0, javafx.scene.paint.Color.TRANSPARENT))
            }
            children += slides
            if (items.size > 1) {
                children += dots
                StackPane.setAlignment(dots, Pos.BOTTOM_RIGHT)
                StackPane.setMargin(dots, javafx.geometry.Insets(0.0, 44.0, 124.0, 0.0))
            }
            slides.children += slide(0)
            renderDots()
            if (items.size > 1) timer.play()
            // Fetch details for the first slides ahead of time.
            items.take(2).forEach { fetch(it) }
        }

        private fun onScreen(): Boolean =
            scene?.window?.isShowing == true && generateSequence(this as Node) { it.parent }.all { it.isVisible }

        private fun fetch(item: SearchResponse) {
            if (synchronized(details) { details[item.url] } != null) return
            loads += ui.launch {
                val r = runCatching { kotlinx.coroutines.withTimeoutOrNull(12_000) { Engine.load(api, item.url) } }.getOrNull() ?: return@launch
                synchronized(details) { details[item.url] = r }
                // Upgrade the slide on screen in place.
                if (items.getOrNull(index)?.url == item.url) { keepFocus(); slides.children.setAll(slide(index)) }
                val m = com.lagradost.cloudstream3.linux.Metadata
                if (m.hasTmdb || m.cinemeta || m.anilist) {
                    runCatching { m.details(r) }.getOrNull()?.let { extras[item.url] = it }
                    if (items.getOrNull(index)?.url == item.url && extras[item.url] != null) { keepFocus(); slides.children.setAll(slide(index)) }
                }
            }
        }

        fun show(i: Int) {
            index = (i + items.size) % items.size
            val next = slide(index).apply { opacity = 0.0 }
            val old = slides.children.lastOrNull()
            slides.children += next
            javafx.animation.FadeTransition(javafx.util.Duration.millis(700.0), next).apply {
                toValue = 1.0
                setOnFinished { old?.let { keepFocus(); slides.children.remove(it) } }
                play()
            }
            renderDots()
            timer.playFromStart()
            items.getOrNull(index + 1)?.let { fetch(it) }
        }

        fun resume() { if (items.size > 1) timer.play() }

        private fun renderDots() {
            dots.children.setAll(items.indices.map { i ->
                Region().apply {
                    styleClass += "hero-dot"
                    if (i == index) styleClass += "active"
                    // Slide indicators are mouse targets, not extra Tab stops; the slide actions stay in the focus order.
                    onClick(false) { if (i != index) show(i) }
                }
            })
        }

        fun stop() {
            timer.stop()
            loads.forEach { it.cancel() }
        }

        private fun slide(i: Int): Node {
            val item = items[i]
            val r = synchronized(details) { details[item.url] }
            val ex = extras[item.url]
            val art = com.lagradost.cloudstream3.linux.Metadata.artwork
            val wide = r?.backgroundPosterUrl ?: ex?.backdrop?.takeIf { art }
            val layers = mutableListOf<Node>()
            if (wide != null) {
                // The backdrop covers the banner (like CSS background-size: cover), anchored top right.
                val view = ImageView()
                Images.load(view, wide, 1600.0, 900.0, r?.posterHeaders?.takeIf { r.backgroundPosterUrl != null })
                val holder = StackPane(view).apply { minWidth = 0.0; minHeight = 0.0; alignment = Pos.TOP_RIGHT; isMouseTransparent = true }
                val cover = javafx.beans.binding.Bindings.createDoubleBinding({
                    maxOf(holder.width, holder.height * 16 / 9)
                }, holder.widthProperty(), holder.heightProperty())
                view.fitWidthProperty().bind(cover)
                view.fitHeightProperty().bind(cover.multiply(9.0 / 16))
                layers += holder
            } else {
                layers += backdrop(item.posterUrl, item.posterHeaders, 0.25)
            }
            layers += Region().apply { styleClass += "hero-shade-left"; isMouseTransparent = true }
            layers += Region().apply { styleClass += "hero-shade-bottom"; isMouseTransparent = true }
            layers += Region().apply { styleClass += "hero-shade-top"; isMouseTransparent = true }

            val title: Node = (r?.logoUrl ?: ex?.logo?.takeIf { art })?.let { logo ->
                val view = ImageView().apply { isPreserveRatio = true; fitWidth = 460.0; fitHeight = 150.0 }
                view.image = javafx.scene.image.Image(logo, 920.0, 300.0, true, true, true)
                StackPane(view).apply { alignment = Pos.BOTTOM_LEFT; maxWidth = 460.0; minHeight = 90.0 }
            } ?: label(r?.name ?: item.name, "hero-big-title").apply { isWrapText = true; maxWidth = 640.0 }
            val type = r?.type ?: item.type
            val episodes = (r as? com.lagradost.cloudstream3.EpisodeResponse)?.let { Engine.playables(r) }
            val seasons = episodes?.mapNotNull { it.season }?.distinct()?.size?.takeIf { it > 0 }
            val meta = hbox(14.0).apply {
                styleClass += "hero-meta-row"
                (r?.year ?: (item as? com.lagradost.cloudstream3.MovieSearchResponse)?.year)?.let { children += label("$it", "hero-meta-item") }
                when {
                    seasons != null && seasons > 1 -> children += label("$seasons Seasons", "hero-meta-item")
                    episodes != null && episodes.size > 1 -> children += label("${episodes.size} Episodes", "hero-meta-item")
                    (r?.duration ?: 0) > 0 -> children += label(r!!.duration!!.let { d -> if (d >= 60) "${d / 60}h ${d % 60}m" else "${d}m" }, "hero-meta-item")
                }
                (r?.contentRating ?: ex?.contentRating)?.takeIf { it.isNotBlank() }?.let { children += label(it, "hero-rating") }
                when {
                    ex?.tmdbVote != null -> children += label("TMDB %.1f".format(ex.tmdbVote), "hero-meta-item")
                    ex?.imdbRating != null -> children += label("IMDb %.1f".format(ex.imdbRating), "hero-meta-item")
                    else -> (r?.score ?: item.score)?.toDouble(10)?.takeIf { it > 0 }?.let { children += label("★ %.1f".format(it), "hero-meta-item") }
                }
                if (children.isEmpty()) type?.let { children += label(typeName(it), "hero-meta-item") }
            }
            val rank = hbox(10.0, icon(Icons.TV, 22.0).apply { styleClass += "text-icon" }, label("#${i + 1} in $rowName", "hero-rank"))
            val plot = (r?.plot?.takeIf { it.isNotBlank() } ?: ex?.overview)?.let { label(it, "hero-plot").apply { isWrapText = true; maxWidth = 560.0; maxHeight = 72.0 } }
            val play = button("Play", Icons.PLAY, "hero-play") { play(item, r) }
            val info = button("More Info", Icons.INFO, "hero-info") { Nav.open(api, item) }
            val text = vbox(14.0, *listOfNotNull(
                title, meta, rank, plot,
                hbox(12.0, play, info).pad(6.0, 0.0, 0.0, 0.0)
            ).toTypedArray()).apply {
                alignment = Pos.BOTTOM_LEFT
                maxWidth = 680.0
                isPickOnBounds = false
            }
            val textLayer = StackPane(text).apply {
                alignment = Pos.BOTTOM_LEFT
                pad(TopBar.HEIGHT + 20, 40.0, 96.0, 40.0)
                isPickOnBounds = false
            }
            // On a short window (or 150% display scaling), keep the title and actions visible
            // by progressively hiding secondary metadata instead of letting the buttons clip.
            fun updateCompactLayout(availableHeight: Double) {
                val compact = availableHeight < 560.0
                val veryCompact = availableHeight < 470.0
                rank.isVisible = !compact
                rank.isManaged = !compact
                plot?.let {
                    it.isVisible = !veryCompact
                    it.isManaged = !veryCompact
                }
                meta.isVisible = !veryCompact
                meta.isManaged = !veryCompact
            }
            heightProperty().addListener { _, _, value -> updateCompactLayout(value.toDouble()) }
            updateCompactLayout(height)
            layers += textLayer
            if (wide == null) {
                // Without a wide picture, the poster stands on the right, as before.
                val poster = ImageView()
                Images.load(poster, item.posterUrl, 230.0, 345.0, item.posterHeaders)
                val frame = StackPane(poster).apply { styleClass += "poster-frame"; setMaxSize(230.0, 345.0) }
                roundedClip(frame, 14.0)
                frame.style = "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.8), 34, 0.2, 0, 10);"
                layers += StackPane(frame).apply { alignment = Pos.CENTER_RIGHT; pad(TopBar.HEIGHT, 72.0, 110.0, 0.0); isPickOnBounds = false }
            }
            return StackPane(*layers.toTypedArray()).apply { minWidth = 0.0 }
        }

        private fun play(item: SearchResponse, r: com.lagradost.cloudstream3.LoadResponse?) {
            val playables = r?.let { Engine.playables(it) }.orEmpty()
            val target = r?.let { playTarget(api.name, item.url, playables) }
            if (r != null && target != null) Playback.open(api, r, target) else Nav.open(api, item)
        }
    }
}

private fun typeName(t: com.lagradost.cloudstream3.TvType) = when (t) {
    com.lagradost.cloudstream3.TvType.TvSeries -> "Series"
    com.lagradost.cloudstream3.TvType.AnimeMovie -> "Anime film"
    com.lagradost.cloudstream3.TvType.AsianDrama -> "Drama"
    else -> t.name
}

/**
 * "View all" for one home section. Pages load by themselves while scrolling (and while the
 * grid doesn't fill the window yet) until the extension has nothing more.
 */
class GridPage(
    private val api: MainAPI,
    title: String,
    private val section: MainPageData,
    first: List<SearchResponse>,
) : StackPane(), Disposable {
    private val grid = FlowPane(18.0, 22.0)
    private var page = 1
    private var loading = false
    private var finished = false
    private val seen = HashSet<String>()
    private val spinner = ProgressIndicator().apply { setPrefSize(22.0, 22.0); setMaxSize(22.0, 22.0) }
    private val status = label("", "muted")
    private val retry = button("Try again", Icons.REFRESH, "btn-ghost") { loadMore() }.apply { isVisible = false; isManaged = false }
    private val footer = hbox(10.0, spinner, status, retry).apply { alignment = Pos.CENTER; minHeight = 44.0 }
    private val scroll: ScrollPane
    private var job: Job? = null

    init {
        val header = hbox(14.0, button(null, Icons.BACK, "btn-ghost") { Nav.window.back() }, label(title, "h2"), label(api.name, "tag"))
        first.forEach { add(it) }
        scroll = pageScroll(vbox(24.0, header, grid, footer).pad(22.0, 36.0, 40.0, 36.0))
        children += scroll
        idle()
        scroll.vvalueProperty().addListener { _, _, _ -> maybeLoad() }
        scroll.viewportBoundsProperty().addListener { _, _, _ -> maybeLoad() }
        grid.heightProperty().addListener { _, _, _ -> maybeLoad() }
    }

    private fun add(item: SearchResponse): Boolean {
        if (!seen.add(item.url)) return false
        grid.children += PosterCard.of(item, api) { Nav.open(api, item) }
        return true
    }

    /** Loads the next page when the bottom is near: the last ~1.5 screens, or no scrolling yet. */
    private fun maybeLoad() {
        if (loading || finished || retry.isVisible || scene == null) return
        val content = (scroll.content as Region).height
        val viewport = scroll.viewportBounds.height
        if (viewport <= 0) return
        val below = (content - viewport) * (1 - scroll.vvalue)
        if (below < viewport * 1.5) javafx.application.Platform.runLater { if (!loading) loadMore() }
    }

    private fun loadMore() {
        if (loading || finished) return
        loading = true
        retry.isVisible = false; retry.isManaged = false
        spinner.isVisible = true; spinner.isManaged = true
        status.text = "Loading more…"
        job = ui.launch {
            val response = runCatching { Engine.homePage(api, section, page + 1) }.getOrNull()
            loading = false
            if (response == null) {
                spinner.isVisible = false; spinner.isManaged = false
                status.text = "Couldn't load more."
                retry.isVisible = true; retry.isManaged = true
                return@launch
            }
            page++
            val added = response.items.flatMap { ContentFilter.filter(it.list) }.count { add(it) }
            // Done when the page was empty, said so, or only repeated what we already have.
            finished = added == 0 || !response.hasNext
            idle()
            if (!finished) maybeLoad()
        }
    }

    private fun idle() {
        spinner.isVisible = false; spinner.isManaged = false
        status.text = if (finished) "That's everything · ${grid.children.size} titles" else ""
    }

    override fun dispose() {
        job?.cancel()
    }
}

/** ✓ mark watched, ✕ remove, ⋯ more: the hover buttons on a Continue Watching card. */
fun continueActions(e: com.lagradost.cloudstream3.linux.WatchEntry): List<CardAction> = listOf(
    CardAction(Icons.CHECK, "Mark as watched") {
        Library.markWatched(e); Toasts.show("Marked ${e.episodeLabel ?: e.name} as watched")
    },
    CardAction(Icons.CLOSE, "Remove from Continue Watching") {
        Library.removeHistory(e.apiName, e.url); Toasts.show("Removed ${e.name} from Continue Watching")
    },
    CardAction(Icons.MORE, "More") { anchor ->
        Popover.show(anchor, Popover.panel(
            Popover.row(icon(Icons.CHECK, 18.0), "Mark as watched") { Library.markWatched(e) },
            Popover.row(icon(Icons.CLOSE, 18.0), "Remove from Continue Watching") { Library.removeHistory(e.apiName, e.url) },
            Popover.separator(),
            Popover.row(icon(Icons.INFO, 18.0), "Details") { Nav.open(e.apiName, e.url, e.name, e.posterUrl) },
        ))
    },
)