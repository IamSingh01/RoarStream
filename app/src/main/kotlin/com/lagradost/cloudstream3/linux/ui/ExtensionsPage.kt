package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.PluginData
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.PluginWrapper
import com.lagradost.cloudstream3.linux.RepositoryData
import com.lagradost.cloudstream3.linux.RepositoryManager
import com.lagradost.cloudstream3.linux.LiveTv
import com.lagradost.cloudstream3.linux.StremioAddons
import com.lagradost.cloudstream3.linux.StremioApi
import com.lagradost.cloudstream3.linux.WebExtensions
import com.lagradost.cloudstream3.linux.statusName
import javafx.animation.Animation
import javafx.animation.Interpolator
import javafx.animation.RotateTransition
import javafx.animation.PauseTransition
import javafx.geometry.Pos
import javafx.geometry.Insets
import javafx.scene.Node
import javafx.scene.control.Alert
import javafx.scene.control.Button
import javafx.scene.control.CheckBox
import javafx.scene.control.ButtonType
import javafx.scene.control.ComboBox
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
import javafx.scene.control.TextField
import javafx.scene.image.ImageView
import javafx.scene.layout.FlowPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.stage.FileChooser
import javafx.stage.Stage
import javafx.stage.Modality
import javafx.scene.Scene
import javafx.animation.ScaleTransition
import javafx.util.Duration
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/** One line in the extension list: something a repository offers, or a side-loaded file. */
data class ExtRow(val wrapper: PluginWrapper?, val installed: PluginData?) {
    val internalName get() = wrapper?.plugin?.internalName ?: installed!!.internalName
    val name get() = wrapper?.plugin?.name ?: installed?.name ?: installed!!.internalName
    val hasUpdate get() = installed != null && wrapper != null && wrapper.plugin.version > installed.version
}

/** Type filter chips, matched against a plugin's tvTypes. */
private val TYPE_FILTERS: List<Pair<String, Set<String>?>> = listOf(
    "All types" to null,
    "Movies" to setOf("Movie", "AnimeMovie", "Documentary"),
    "TV" to setOf("TvSeries", "AsianDrama", "Cartoon", "Documentary"),
    "Anime" to setOf("Anime", "AnimeMovie", "OVA"),
    "Live" to setOf("Live"),
    "Other" to setOf("Torrent", "Music", "AudioBook", "Audio", "Podcast", "CustomMedia", "Others", "NSFW"),
    "NSFW" to setOf("NSFW"),
)

private fun typeName(type: String) = when (type) {
    "TvSeries" -> "TV"
    "AsianDrama" -> "Asian drama"
    "AnimeMovie" -> "Anime movie"
    "AudioBook" -> "Audiobook"
    "CustomMedia" -> "Custom"
    else -> type
}

private fun reconcileNodes(container: VBox, nodes: List<Node>) {
    nodes.forEachIndexed { index, node ->
        val currentIndex = container.children.indexOf(node)
        when {
            currentIndex == index -> Unit
            currentIndex >= 0 -> {
                container.children.removeAt(currentIndex)
                container.children.add(index.coerceAtMost(container.children.size), node)
            }
            index >= container.children.size -> container.children.add(node)
            else -> container.children.add(index, node)
        }
    }
    while (container.children.size > nodes.size) container.children.removeAt(container.children.lastIndex)
}

class ExtensionsPage : StackPane(), Refreshable {
    private val repoField = TextField().apply { promptText = "Repository URL or shortcode (the same ones the Android app uses)" }
    private val repoList = VBox()
    private val repoRowCache = mutableMapOf<String, Pair<String, Node>>()
    private val webpageField = TextField().apply { promptText = "https://example.com" }
    private val webpageStatus = label("Add a site URL and RoarStream will discover its catalogue pages.", "muted")
    private val webpageRows = VBox(6.0)
    private val webpageRowCache = mutableMapOf<String, Pair<String, Node>>()
    private lateinit var addWebpageButton: Button
    private val filterField = TextField().apply { promptText = "Filter extensions" }
    // Filtering rebuilds the visible catalogue; coalesce rapid keystrokes instead of doing that work per character.
    private val filterDebounce = PauseTransition(Duration.millis(120.0)).apply {
        setOnFinished { applyFilter(resetPage = false) }
    }
    // Provider loads can emit many version changes in quick succession. Coalesce UI work.
    private var providerRefreshPending = false
    private val providerRefreshDebounce = PauseTransition(Duration.millis(140.0)).apply {
        setOnFinished {
            if (isVisible && scene != null) {
                providerRefreshPending = false
                applyFilter(resetPage = false, preserveScroll = true)
            } else {
                providerRefreshPending = true
            }
        }
    }
    private val language = ComboBox<String>().apply { items.setAll("All languages"); selectionModel.select(0) }
    private val repoFilter = ComboBox<String>().apply { items.setAll("All repositories"); selectionModel.select(0) }
    private val view = ChipGroup({ selected ->
        if (selected != 0) {
            showAllExtensions = false
            currentPage = 0
        }
        applyFilter(resetPage = false)
    }, animated = true)
    private val types = ChipGroup({ applyFilter(resetPage = false) }, animated = true)
    private var rows: List<ExtRow> = emptyList()
    // Provider count changes on extension/add-on mutations, not on every search keystroke.
    private var loadedProviderCount = 0
    private val grid = FlowPane(14.0, 14.0)
    private lateinit var scroll: ScrollPane
    private var scrollRestoreGeneration = 0L
    // Build extension cards in small batches instead of creating every installed extension
    // as soon as the page opens. Additional batches are added as the user scrolls down.
    private val pageSize = 16
    private var currentPage = 0
    private var showAllExtensions = false
    // Reuse recent card nodes across provider-state updates, but bound retained JavaFX
    // controls so browsing many pages/filters cannot grow this cache for the whole session.
    private val cardCache = object : LinkedHashMap<String, VBox>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VBox>) = size > 180
    }
    // Keep the diagnostic summary from stealing width from the action buttons.
    // The full report remains available in the diagnostics window; this is a one-line header summary.
    private val stats = label("", "muted").apply {
        minWidth = 0.0
        maxWidth = 460.0
        isWrapText = false
        textOverrun = javafx.scene.control.OverrunStyle.ELLIPSIS
    }
    private lateinit var testButton: Button
    private lateinit var updateAllButton: Button
    private lateinit var lastResultsButton: Button
    private lateinit var loadReportButton: Button
    private var lastTestReport: Triple<List<String>, List<String>, List<String>>? = null
    private var testIconRotation: RotateTransition? = null
    private var updateIconRotation: RotateTransition? = null
    private val busy = mutableSetOf<String>()
    private val busyAction = mutableMapOf<String, String>()
    private var available: List<PluginWrapper> = emptyList()
    private var loadingRepos = false
    private var repositoriesLoaded = false
    private var repoFilterUrls: Map<String, String> = emptyMap()
    private var changingRepoFilter = false
    private var resettingFilters = false
    private var refreshGeneration = 0L
    private var repositorySignature = RepositoryManager.getRepositories()
        .map { "${it.url.trimEnd('/')}|${it.name}" }.sorted()

    private fun resetFiltersForRepositoryChange() {
        if (resettingFilters) return
        resettingFilters = true
        try {
            filterDebounce.stop()
            filterField.clear()
            language.value = "All languages"
            language.selectionModel.select("All languages")
            view.select(0, notify = false)
            types.select(0, notify = false)
            cardCache.clear()
        } finally {
            resettingFilters = false
        }
        applyFilter(resetPage = false)
    }

    private fun cardKey(row: ExtRow): String = listOf(
        row.internalName, row.wrapper?.repositoryData?.url.orEmpty(),
        row.wrapper?.plugin?.version?.toString().orEmpty(),
        row.installed?.version?.toString().orEmpty(),
        if (row.installed == null) "available" else "installed",
        busyAction[row.internalName].orEmpty(),
    ).joinToString("\u0000")

    private fun invalidateCards(internalName: String) {
        // Cache keys are composite (internal name + repository + version + state).
        // Match the first key segment rather than trying to remove a card by its bare name.
        cardCache.keys.removeIf { it.substringBefore('\u0000') == internalName }
    }

    init {
        val header = hbox(12.0,
            vbox(4.0, label("Extensions", "h2"), stats),
            spacer(),
            button("Test extensions", Icons.REFRESH, "btn-ghost") { testExtensions() }.also { testButton = it; addPressFeedback(it) },
            button("Load report", Icons.INFO, "btn-ghost") { showLoadReport() }.also { loadReportButton = it; addPressFeedback(it) },
            button("Last results", Icons.CHECK, "btn-ghost") { showLastTestResults() }.also { lastResultsButton = it; it.isDisable = true; addPressFeedback(it) },
            button("Update all", Icons.REFRESH, "btn-ghost") { updateAll() }.also { updateAllButton = it },
            button("Install from file", Icons.FILE, "btn-ghost") { sideload() },
        )
        growWide(repoField)
        val addRow = hbox(10.0, repoField, button("Add repository", Icons.ADD, "btn-accent") { addRepository(repoField.text) })
        repoField.setOnAction { addRepository(repoField.text) }
        val repoCard = vbox(10.0, label("REPOSITORIES", "section-label"), addRow, repoList).apply { styleClass += "card" }

        growWide(webpageField)
        addWebpageButton = button("Add webpage", Icons.ADD, "btn-accent") { addWebpage() }
        webpageField.setOnAction { addWebpage() }
        val webpageCard = vbox(10.0, label("YOUR WEBPAGE EXTENSIONS", "section-label"), label("Custom websites are marked WEB in source dropdowns. Edit the display name and optional tagline below; dropdown labels update as you type.", "muted"), hbox(10.0, webpageField, addWebpageButton), webpageStatus, webpageRows).apply { styleClass += "card" }
        renderWebpages()

        view.setItems(listOf("All", "Installed", "Not installed", "Updates"))
        view.select(1, notify = false)
        types.setItems(TYPE_FILTERS.map { it.first })
        // Keep the current scroll position while filtering as the user types.
        filterField.textProperty().addListener { _, _, _ -> filterDebounce.playFromStart() }
        filterField.setOnAction { filterDebounce.stop(); applyFilter(resetPage = false) }
        language.valueProperty().addListener { _, _, _ -> applyFilter(resetPage = false) }
        repoFilter.valueProperty().addListener { _, old, selected ->
            if (!changingRepoFilter && old != selected) resetFiltersForRepositoryChange()
        }
        growWide(filterField)
        val clearSearch = button("×", null, "btn-ghost", "btn-small") {
            // Clear the query only; leave the repository/language/type tabs untouched.
            // With an empty query the complete list for the selected tabs is restored.
            filterField.clear()
            filterField.requestFocus()
        }.apply {
            tooltip("Clear search")
            isVisible = false
            isManaged = false
            style = "-fx-background-color: transparent; -fx-border-color: transparent; -fx-background-radius: 18; -fx-min-width: 28; -fx-pref-width: 28; -fx-min-height: 28; -fx-pref-height: 28; -fx-font-size: 18px; -fx-padding: 0;"
        }
        filterField.textProperty().addListener { _, _, value ->
            val hasQuery = !value.isNullOrBlank()
            clearSearch.isVisible = hasQuery
            clearSearch.isManaged = hasQuery
        }
        val searchBox = StackPane(filterField, clearSearch).apply {
            alignment = Pos.CENTER_RIGHT
            StackPane.setMargin(clearSearch, Insets(0.0, 7.0, 0.0, 0.0))
        }
        filterField.padding = Insets(0.0, 42.0, 0.0, 12.0)
        growWide(searchBox)
        val filterRow = hbox(10.0, searchBox, repoFilter, language)
        // Keep the All / Installed / Updates tabs on their own full-width row.
        // Putting them at the end of the search row squeezed the search field and
        // made the controls appear displaced on narrower desktop windows.
        val statusRow = hbox(8.0, view).apply { alignment = Pos.CENTER_LEFT }
        // Cards share the row evenly: as many ~300px columns as fit.
        grid.widthProperty().addListener { _, _, _ -> sizeCards() }

        val pageControls = hbox(8.0).apply { alignment = Pos.CENTER }
        val extensions = VBox(18.0, header, repoCard, filterRow, statusRow, types, grid, pageControls)
        val addons = StremioPane()
        val webExtensions = VBox(18.0, header, webpageCard).apply { styleClass += "web-extensions-pane" }
        val body = StackPane(extensions)
        // Three kinds of sources: CloudStream extensions, Stremio add-ons and custom websites.
        val kind = ChipGroup({ i ->
            body.children.setAll(when (i) {
                0 -> extensions
                1 -> addons.also { it.render() }
                else -> webExtensions
            })
        }, animated = true).apply {
            setItems(listOf("CloudStream extensions", "Stremio add-ons", "Web extensions"), 0)
            id = "ext-kind"
        }
        val page = VBox(18.0, kind, body).pad(22.0, 36.0, 32.0, 36.0)
        scroll = pageScroll(page)
        children += scroll
        // Every extension/provider mutation is published through PluginManager.version.
        // Recompute the visible rows on each event so install, uninstall, update, failed-load
        // recovery and provider registration are reflected immediately, even while this page
        // remains open. renderGrid reuses cached cards whose state did not change.
        com.lagradost.cloudstream3.linux.RepositoryManager.onChange {
            // Plugin install/uninstall can also emit repository notifications. Only reload
            // manifests when the repository list itself actually changed.
            val nextSignature = RepositoryManager.getRepositories()
                .map { "${it.url.trimEnd('/')}|${it.name}" }.sorted()
            if (nextSignature != repositorySignature) {
                repositorySignature = nextSignature
                ui.launch { refresh(force = true) }
            }
        }
        ui.launch {
            var lastInstalledState: List<Triple<String, Int, String>>? = null
            var lastProviderState: Map<String, Pair<List<String>, Boolean>> = emptyMap()
            PluginManager.version.collect {
                // Parsing preferences and comparing provider registries can be expensive.
                // Keep it off JavaFX's application thread so native macOS input stays responsive.
                val snapshot = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val installedNow = PluginManager.installed()
                    val installedState = installedNow
                        .map { Triple(it.internalName, it.version, it.filePath) }
                        .sortedBy { it.first }
                    val loadedByName = PluginManager.loaded.values.associateBy {
                        it.data.internalName.lowercase()
                    }
                    val providerState = installedNow.associate { data ->
                        val plugin = loadedByName[data.internalName.lowercase()]
                        data.internalName to (
                            plugin?.providers?.map { it.name }?.sorted().orEmpty() to
                                PluginManager.failures.containsKey(data.internalName)
                        )
                    }
                    Triple(installedNow, installedState, providerState)
                }
                val installedNow = snapshot.first
                val installedState = snapshot.second
                val providerState = snapshot.third
                val installedChanged = lastInstalledState != null && lastInstalledState != installedState
                val changedProviders = (lastProviderState.keys + providerState.keys).filter { key ->
                    lastProviderState[key] != providerState[key]
                }
                // Cache invalidation is cheap; rebuilding JavaFX cards is not. Do not render
                // a hidden Extensions page, and batch rapid provider registrations into one pass.
                changedProviders.forEach(::invalidateCards)
                if (installedChanged || changedProviders.isNotEmpty()) {
                    if (isVisible && scene != null) {
                        providerRefreshDebounce.playFromStart()
                    } else {
                        providerRefreshPending = true
                    }
                }
                lastInstalledState = installedState
                lastProviderState = providerState

                val loadedCount = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    Engine.allProviders().size
                }
                val failures = PluginManager.failures.size
                if (!loadingRepos) {
                    stats.text = "${available.size} available · ${installedNow.size} installed · ${loadedCount} providers loaded" +
                        (failures.takeIf { it > 0 }?.let { " · ${it} failed" } ?: "")
                }
            }
        }
    }

    private fun renderWebpages() {
        val sites = WebExtensions.sites()
        val nodes = sites.map { site ->
            val signature = "${site.name}|${site.tagline}|${site.url}|${site.pages.size}|${site.isNsfw}"
            webpageRowCache[site.url]?.takeIf { it.first == signature }?.second
                ?: run {
                    val nameField = TextField(site.name).apply { promptText = "Website name"; prefColumnCount = 15 }
                    val taglineField = TextField(site.tagline).apply { promptText = "Tagline (optional)"; prefColumnCount = 15 }
                    fun persistDetails() {
                        val updated = WebExtensions.updateDetails(site.url, nameField.text, taglineField.text)
                        if (updated != null) webpageStatus.text = "Updated source label: ${updated.dropdownName}"
                    }
                    // Coalesce typing bursts: rebuilding provider/source menus on every character
                    // caused avoidable work while the user was editing a custom site label.
                    val detailsSave = PauseTransition(Duration.millis(250.0)).apply {
                        setOnFinished { persistDetails() }
                    }
                    nameField.textProperty().addListener { _, _, _ -> detailsSave.playFromStart() }
                    taglineField.textProperty().addListener { _, _, _ -> detailsSave.playFromStart() }
                    nameField.setOnAction { detailsSave.stop(); persistDetails() }
                    taglineField.setOnAction { detailsSave.stop(); persistDetails() }
                    hbox(8.0,
                        label("WEB", "chip"),
                        vbox(4.0, hbox(6.0, nameField, taglineField), label(site.url, "muted")),
                        spacer(),
                        CheckBox("NSFW").apply {
                            isSelected = site.isNsfw
                            setOnAction {
                                val updated = WebExtensions.setNsfw(site.url, isSelected)
                                webpageStatus.text = if (updated?.isNsfw == true) {
                                    "Moved " + site.name + " to the NSFW source list."
                                } else {
                                    "Moved " + site.name + " to the normal source list."
                                }
                                renderWebpages()
                            }
                        },
                        button("Remove", null, "btn-ghost", "btn-small") {
                            WebExtensions.remove(site.url)
                            webpageStatus.text = "Removed " + site.name + "."
                            renderWebpages()
                        }).apply { alignment = Pos.CENTER_LEFT }
                }.also { webpageRowCache[site.url] = signature to it }
        }
        webpageRowCache.keys.retainAll(sites.map { it.url }.toSet())
        reconcileNodes(webpageRows, nodes)
    }

    private fun addWebpage() {
        val url = webpageField.text.trim()
        if (url.isBlank()) { webpageStatus.text = "Enter a webpage URL first."; return }
        addWebpageButton.isDisable = true
        webpageStatus.text = "Discovering catalogue pages…"
        ui.launch {
            try {
                val site = WebExtensions.add(url)
                webpageField.clear()
                webpageStatus.text = "Added " + site.name + " · " + site.pages.size + " catalogue page(s). Available in source dropdowns."
                renderWebpages()
            } catch (failure: Throwable) {
                webpageStatus.text = "Could not add webpage: " + (failure.message ?: failure.javaClass.simpleName)
            } finally { addWebpageButton.isDisable = false }
        }
    }
    private fun cardWidth(): Double {
        val gap = grid.hgap
        val width = grid.width.takeIf { it > 0 } ?: 900.0
        val columns = ((width + gap) / (300.0 + gap)).toInt().coerceAtLeast(1)
        return Math.floor((width - gap * (columns - 1)) / columns) - 0.5
    }

    private fun sizeCards() {
        val w = cardWidth()
        grid.children.forEach { (it as? VBox)?.prefWidth = w }
    }

    private fun growWide(node: Node) = javafx.scene.layout.HBox.setHgrow(node, Priority.ALWAYS)

    // Load the catalogue on first entry only. RepositoryManager.onChange and explicit
    // add/remove actions already trigger forced refreshes; doing another forced refresh
    // on every tab return clears the card cache and makes the whole page flicker.
    override fun onShow() {
        if (providerRefreshPending) {
            providerRefreshPending = false
            applyFilter(resetPage = false, preserveScroll = true)
        }
        if (!repositoriesLoaded && !loadingRepos) refresh(force = false)
    }

    fun refresh(force: Boolean = false) {
        if (loadingRepos && !force) {
            applyFilter(resetPage = false)
            return
        }
        if (repositoriesLoaded && !force) {
            applyFilter(resetPage = false)
            return
        }
        val generation = ++refreshGeneration
        val repos = RepositoryManager.getRepositories()
        repositorySignature = repos.map { "${it.url.trimEnd('/')}|${it.name}" }.sorted()
        val currentRepoUrls = repos.map { it.url.trimEnd('/') }.toSet()
        // Drop only entries belonging to repositories that were actually removed. Keep the
        // remaining catalogue and card nodes visible while the new repository data loads.
        available = available.filter { it.repositoryData.url.trimEnd('/') in currentRepoUrls }
        renderRepos(repos, emptyMap())
        loadingRepos = true
        stats.text = if (repositoriesLoaded) "Refreshing ${repos.size} repositories…" else "Reading ${repos.size} repositories…"
        applyFilter(resetPage = false, preserveScroll = repositoriesLoaded)
        ui.launch {
            val duplicateNames = repos.groupBy { it.name }.filterValues { it.size > 1 }.keys
            val labelsByUrl = repos.associate { repo ->
                repo.url to if (repo.name in duplicateNames) {
                    "${repo.name} — ${repo.url.substringAfter("://").substringBefore("/")}"
                } else repo.name
            }
            if (generation != refreshGeneration) return@launch
            repoFilterUrls = labelsByUrl.entries.associate { it.value to it.key }
            val repositoryOptions = listOf("All repositories") + repos.map { labelsByUrl[it.url] ?: it.name }
            // Read the selection after the network requests finish; users may choose All repositories while loading.
            val selectedRepo = repoFilter.value
            changingRepoFilter = true
            try {
                repoFilter.items.setAll(repositoryOptions)
                val restoredRepo = selectedRepo?.takeIf { it in repositoryOptions } ?: "All repositories"
                repoFilter.selectionModel.clearSelection()
                repoFilter.value = restoredRepo
                repoFilter.selectionModel.select(restoredRepo)
            } finally {
                changingRepoFilter = false
            }

            // Fetch repositories concurrently and publish each result as soon as it arrives.
            // Waiting for associateWith { getRepoPlugins() } hid every available (not-installed)
            // extension until the slowest repository finished, leaving only iconless local rows.
            val perRepo = linkedMapOf<RepositoryData, List<PluginWrapper>?>()
            try {
                kotlinx.coroutines.coroutineScope {
                    val completed = kotlinx.coroutines.channels.Channel<Pair<RepositoryData, List<PluginWrapper>?>>(
                        kotlinx.coroutines.channels.Channel.UNLIMITED
                    )
                    repos.forEach { repo ->
                        launch(Engine.dispatcher) {
                            // One broken or unreachable repository must not cancel the other
                            // repository requests or leave the page permanently in loading state.
                            val result = runCatching { RepositoryManager.getRepoPlugins(repo) }.getOrNull()
                            completed.send(repo to result)
                        }
                    }
                    repeat(repos.size) {
                        val (repo, plugins) = completed.receive()
                        if (generation != refreshGeneration) {
                            completed.close()
                            return@coroutineScope
                        }
                        perRepo[repo] = plugins
                        available = perRepo.values.filterNotNull().flatten()
                        renderRepos(repos, perRepo)

                        val langs = available.mapNotNull { it.plugin.language }
                            .distinct().sortedBy { languageName(it) }
                        val selectedLanguage = language.value
                        val languageOptions = listOf("All languages") + langs.map { "${languageName(it)} ($it)" }
                        language.items.setAll(languageOptions)
                        val restoredLanguage = selectedLanguage?.takeIf { it in languageOptions } ?: "All languages"
                        language.selectionModel.clearSelection()
                        language.selectionModel.select(restoredLanguage)
                        language.value = restoredLanguage

                        // Invalidate only cards supplied by this repository. Clearing the
                        // whole cache here would cancel icon downloads for every earlier result.
                        plugins.orEmpty().forEach { invalidateCards(it.plugin.internalName) }
                        stats.text = "Loaded ${perRepo.size} of ${repos.size} repositories · ${available.size} available"
                        applyFilter(resetPage = false, preserveScroll = true)
                    }
                    completed.close()
                }
            } finally {
                if (generation == refreshGeneration) {
                    loadingRepos = false
                    repositoriesLoaded = true
                    applyFilter(resetPage = false, preserveScroll = true)
                }
            }
        }
    }

    private fun renderRepos(repos: List<RepositoryData>, plugins: Map<RepositoryData, List<PluginWrapper>?>) {
        if (repos.isEmpty()) {
            repoRowCache.clear()
            repoList.children.setAll(label("No repositories yet. Paste a repository link above — any CloudStream repository works.", "muted").apply { isWrapText = true })
            return
        }
        val nodes = repos.map { repo ->
            val list = plugins[repo]
            val count = when {
                repo !in plugins -> "loading…"
                list == null -> "unreachable"
                else -> "${list.size} extensions"
            }
            val pluginSignature = list.orEmpty().joinToString(",") { "${it.plugin.internalName}:${it.plugin.version}" }
            val signature = "${repo.name}|${repo.url}|$count|$pluginSignature"
            repoRowCache[repo.url]?.takeIf { it.first == signature }?.second ?: hbox(12.0,
                vbox(2.0, label(repo.name, "bold"), label(repo.url, "faint", "small")),
                spacer(),
                label(count, if (list == null && repo in plugins) "error-text" else "muted", "small"),
                button("Install all", Icons.DOWNLOAD, "btn-ghost", "btn-small") { installAll(list.orEmpty()) }.apply { isDisable = list.isNullOrEmpty() },
                button(null, Icons.DELETE, "btn-danger", "btn-small") { removeRepository(repo) }.tooltip("Remove repository and its extensions"),
            ).apply { styleClass += "card-row" }.also { repoRowCache[repo.url] = signature to it }
        }
        repoRowCache.keys.retainAll(repos.map { it.url }.toSet())
        nodes.forEachIndexed { index, node ->
            val currentIndex = repoList.children.indexOf(node)
            when {
                currentIndex == index -> Unit
                currentIndex >= 0 -> {
                    repoList.children.removeAt(currentIndex)
                    repoList.children.add(index.coerceAtMost(repoList.children.size), node)
                }
                index >= repoList.children.size -> repoList.children.add(node)
                else -> repoList.children.add(index, node)
            }
        }
        while (repoList.children.size > nodes.size) repoList.children.removeAt(repoList.children.lastIndex)
    }

    /**
     * Grid updates (especially install/uninstall) change the ScrollPane content height.
     * Preserve the user's pixel offset and restore it after JavaFX has laid out the new cards.
     */
    private fun restoreScrollAfterGridUpdate(previousValue: Double, generation: Long) {
        // Let JavaFX complete its normal pulse after the card list changes. Forcing
        // applyCss()/layout() here performs a synchronous full layout in the middle of
        // pagination and install/uninstall updates, which is visible as a flash on macOS.
        // The ScrollPane already preserves its viewport in the common case; only restore
        // the previous value if the content-height change moved it.
        javafx.application.Platform.runLater {
            if (generation != scrollRestoreGeneration || !::scroll.isInitialized) return@runLater
            val target = previousValue.coerceIn(scroll.vmin, scroll.vmax)
            if (kotlin.math.abs(scroll.vvalue - target) > 0.001) {
                scroll.vvalue = target
            }
        }
    }

    private fun applyFilter(resetPage: Boolean = false, preserveScroll: Boolean = false) {
        val previousValue = if (preserveScroll && ::scroll.isInitialized) scroll.vvalue else null
        val restoreGeneration = if (preserveScroll) ++scrollRestoreGeneration else scrollRestoreGeneration
        val installed = PluginManager.installed()
        val byName = installed.associateBy { it.internalName }
        val selectedRepoLabel = repoFilter.value
        val selectedRepoUrl = selectedRepoLabel
            ?.takeUnless { it == "All repositories" }
            ?.let { repoFilterUrls[it] }
        // In a specific repository view, use that repository's copy. In All repositories,
        // prefer the installed origin so Update does not silently switch sources.
        val rows = available
            .groupBy { it.plugin.internalName }
            .values
            .map { mirrors ->
                val local = byName[mirrors.first().plugin.internalName]
                val selected = mirrors.firstOrNull { it.repositoryData.url == selectedRepoUrl }
                    ?: mirrors.firstOrNull { it.repositoryData.url == local?.repositoryUrl }
                    ?: mirrors.first()
                ExtRow(selected, local)
            } +
            installed.filter { local -> available.none { it.plugin.internalName == local.internalName } }.map { ExtRow(null, it) }
        val query = filterField.text.trim().lowercase()
        // Treat the visible "All …" entries as explicit sentinels. ComboBox selection
        // indices can briefly be stale after repository metadata repopulates its items;
        // relying on selectedIndex here accidentally filters the aggregate view.
        // The displayed ComboBox value is authoritative after items are replaced;
        // selectedItem can briefly retain a value from the previous repository.
        val selectedLanguage = language.value ?: language.selectionModel.selectedItem
        val lang = selectedLanguage
            ?.takeUnless { it == "All languages" }
            ?.substringAfterLast('(')?.removeSuffix(")")
        // ComboBox.selectionModel.selectedItem can retain the previous repository while
        // its items are being replaced. The value property is the displayed selection;
        // using selectedItem here made "All repositories" keep filtering by the last repo.
        // "All repositories" is a deliberate aggregate view, never the previously selected URL.
        val repoUrl = selectedRepoUrl
        val typeSet = TYPE_FILTERS.getOrNull(types.selected)?.second
        // Resolve provider types once per extension for this filter pass. Previously
        // each row re-scanned its loaded providers several times (adult count + filtering),
        // multiplying work on every keystroke and every repository refresh.
        val loadedPlugins = PluginManager.loaded
        val typesByExtension = rows.associate { row ->
            val types = row.wrapper?.plugin?.tvTypes?.toSet()
                ?: loadedPlugins[row.internalName]?.providers
                    ?.flatMap { provider -> provider.supportedTypes.map { it.name } }
                    ?.toSet()
                .orEmpty()
            row.internalName to types
        }
        val nsfw = com.lagradost.cloudstream3.linux.ContentFilter.nsfwAllowed
        val hiddenAdult = rows.count { !nsfw && "NSFW" in typesByExtension[it.internalName].orEmpty() }
        this.rows = rows.filter { row ->
            (nsfw || "NSFW" !in typesByExtension[row.internalName].orEmpty()) &&
            (query.isEmpty() || row.name.lowercase().contains(query) || row.wrapper?.plugin?.description.orEmpty().lowercase().contains(query)) &&
                (lang == null || row.wrapper?.plugin?.language == lang) &&
                (repoUrl == null || (row.wrapper?.repositoryData?.url ?: row.installed?.repositoryUrl) == repoUrl) &&
                (typeSet == null || row.wrapper?.plugin?.tvTypes.orEmpty().any { it in typeSet }) &&
                when (view.selected) {
                    1 -> row.installed != null
                    2 -> row.installed == null
                    3 -> row.hasUpdate
                    else -> true
                }
        }.sortedWith(compareBy({ it.installed == null }, { it.name.lowercase() }))
        val pageCount = (this.rows.size + pageSize - 1) / pageSize
        currentPage = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        // Filter and state changes preserve the current viewport; only explicit navigation
        // should ever move the user to the top.
        // Keep existing card nodes while providers register. Recreating ImageViews on every
        // PluginManager.version event cancels their in-flight icon downloads, so icons never
        // finish loading during startup. Install/uninstall/update paths invalidate affected cards.
        renderGrid()
        renderPageControls()
        if (previousValue != null) restoreScrollAfterGridUpdate(previousValue, restoreGeneration)
        val loaded = loadedProviderCount
        if (!loadingRepos) stats.text = "${available.size} available · ${installed.size} installed · $loaded providers loaded" +
            (PluginManager.failures.size.takeIf { it > 0 }?.let { " · $it failed" } ?: "") +
            (if (hiddenAdult > 0) " · $hiddenAdult adult (NSFW) hidden, see Settings → Profiles" else "")
    }

    private fun navigateToPage(page: Int) {
        val pageCount = (rows.size + pageSize - 1) / pageSize
        val target = page.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        if (target == currentPage) return
        val previousValue = if (::scroll.isInitialized) scroll.vvalue else 0.0
        val generation = ++scrollRestoreGeneration
        currentPage = target
        renderGrid()
        renderPageControls()
        restoreScrollAfterGridUpdate(previousValue, generation)
    }

    private fun renderPageControls() {
        val controls = (grid.parent as? VBox)?.children?.lastOrNull() as? HBox ?: return
        val pageNodes = mutableListOf<Node>()
        if (rows.isEmpty()) {
            controls.children.setAll(pageNodes)
            return
        }

        val pageCount = (rows.size + pageSize - 1) / pageSize
        pageNodes += label(
            if (showAllExtensions) "Showing all ${rows.size} extensions" else
                "Page ${currentPage + 1} of $pageCount · ${rows.size} extensions",
            "muted", "small"
        )
        if (!showAllExtensions || view.selected != 0) {
            pageNodes += button("‹", null, "btn-ghost", "btn-small") {
                if (currentPage > 0) navigateToPage(currentPage - 1)
            }.apply { isDisable = currentPage == 0 }
            val first = (currentPage / 7) * 7
            val last = minOf(first + 7, pageCount)
            for (page in first until last) {
                pageNodes += button((page + 1).toString(), null,
                    if (page == currentPage) "btn-accent" else "btn-ghost", "btn-small") {
                    navigateToPage(page)
                }
            }
            pageNodes += button("›", null, "btn-ghost", "btn-small") {
                if (currentPage < pageCount - 1) navigateToPage(currentPage + 1)
            }.apply { isDisable = currentPage >= pageCount - 1 }
        }
        if (view.selected == 0) {
            pageNodes += button(if (showAllExtensions) "Show 30" else "Show all", null, "btn-ghost", "btn-small") {
                val previousValue = if (::scroll.isInitialized) scroll.vvalue else 0.0
                val generation = ++scrollRestoreGeneration
                showAllExtensions = !showAllExtensions
                currentPage = 0
                renderGrid()
                renderPageControls()
                restoreScrollAfterGridUpdate(previousValue, generation)
            }
        }
        // Replace the controls in one list operation rather than clearing and adding
        // each button separately, which causes a visible footer flicker.
        controls.children.setAll(pageNodes)
    }

    /** Render one page of the catalogue; the All tab can optionally show every result. */
    private fun renderGrid() {
        val w = cardWidth()
        val visibleRows = if (view.selected != 0 || !showAllExtensions) {
            rows.drop(currentPage * pageSize).take(pageSize)
        } else rows
        val nodes = visibleRows.map { row ->
            cardCache.getOrPut(cardKey(row)) { card(row) }.apply { prefWidth = w }
        }.toMutableList<Node>()
        if (rows.isEmpty()) nodes += label(
            when {
                available.isEmpty() && loadingRepos -> "Loading extensions from repositories…"
                available.isEmpty() -> "No repository extensions are available. Check repository status above."
                else -> "No extensions match these filters"
            }, "muted"
        )
        if (grid.children.size == nodes.size && grid.children.indices.all { grid.children[it] === nodes[it] }) return
        nodes.forEachIndexed { index, node ->
            val currentIndex = grid.children.indexOf(node)
            when {
                currentIndex == index -> Unit
                currentIndex >= 0 -> {
                    grid.children.removeAt(currentIndex)
                    grid.children.add(index.coerceAtMost(grid.children.size), node)
                }
                index >= grid.children.size -> grid.children.add(node)
                else -> grid.children.add(index, node)
            }
        }
        while (grid.children.size > nodes.size) grid.children.removeAt(grid.children.lastIndex)
    }

    private fun languageName(code: String) =
        Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code }

    fun promptAddRepository(link: String) {
        val alert = Alert(Alert.AlertType.CONFIRMATION, "Add this extension repository?\n\n$link", ButtonType.OK, ButtonType.CANCEL).apply {
            title = "Add repository"
            headerText = null
            dialogPane.stylesheets += ExtensionsPage::class.java.getResource("/ui/theme.css")!!.toExternalForm()
        }
        if (alert.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) addRepository(link)
    }

    private fun addRepository(input: String) {
        if (input.isBlank()) return
        ui.launch {
            try {
                val repo = withContext(Engine.dispatcher) { RepositoryManager.addRepository(input.trim()) }
                repoField.clear()
                Toasts.show("Added ${repo.name}")
                refresh(force = true)
            } catch (t: Throwable) {
                Toasts.show("Couldn't add repository: ${t.message ?: t}", seconds = 7.0)
            }
        }
    }

    private fun removeRepository(repo: RepositoryData) {
        val alert = Alert(Alert.AlertType.CONFIRMATION, "Remove ${repo.name} and uninstall its extensions?", ButtonType.OK, ButtonType.CANCEL).apply {
            headerText = null
            dialogPane.stylesheets += ExtensionsPage::class.java.getResource("/ui/theme.css")!!.toExternalForm()
        }
        if (alert.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return
        RepositoryManager.removeRepository(repo.url)
        available = available.filterNot { it.repositoryData.url == repo.url }
        repoFilter.value = "All repositories"
        refresh(force = true)
    }

    private fun install(wrapper: PluginWrapper) {
        val name = wrapper.plugin.internalName
        if (!busy.add(name)) return
        busyAction[name] = "Installing"
        invalidateCards(name)
        applyFilter(resetPage = false, preserveScroll = true)
        ui.launch {
            try {
                val result = withContext(Engine.dispatcher) { PluginManager.install(wrapper) }
                result.fold(
                    { loaded ->
                        Toasts.show("Installed ${wrapper.plugin.name}" + loaded.providers.takeIf { it.isNotEmpty() }?.let { p -> " · ${p.joinToString { a -> a.name }}" }.orEmpty())
                    },
                    { error -> Toasts.show("${wrapper.plugin.name} failed: ${error.message ?: error}", seconds = 8.0) },
                )
            } catch (t: Throwable) {
                Toasts.show("${wrapper.plugin.name} failed: ${t.message ?: t}", seconds = 8.0)
            } finally {
                busy.remove(name)
                busyAction.remove(name)
                invalidateCards(name)
                // Rebuild the row from the persisted installed records and current repository
                // metadata; don't leave an old Install/Uninstall control on the card.
                applyFilter(preserveScroll = true)
            }
        }
    }

    private fun installAll(list: List<PluginWrapper>) {
        val candidates = list.distinctBy { it.plugin.internalName }.filter { wrapper ->
            wrapper.plugin.status != 0 && PluginManager.installed().none { it.internalName == wrapper.plugin.internalName }
        }
        if (candidates.isEmpty()) { Toasts.show("No installable extensions in this repository"); return }
        ui.launch {
            var installedCount = 0
            for (wrapper in candidates) {
                val name = wrapper.plugin.internalName
                if (!busy.add(name)) continue
                busyAction[name] = "Installing"
                invalidateCards(name)
                applyFilter(resetPage = false, preserveScroll = true)
                try {
                    val result = withContext(Engine.dispatcher) { PluginManager.install(wrapper) }
                    if (result.isSuccess) installedCount++
                    else Toasts.show("${wrapper.plugin.name} failed: ${result.exceptionOrNull()?.message ?: "unknown error"}", seconds = 8.0)
                } catch (t: Throwable) {
                    Toasts.show("${wrapper.plugin.name} failed: ${t.message ?: t}", seconds = 8.0)
                } finally {
                    busy.remove(name)
                    busyAction.remove(name)
                    invalidateCards(name)
                    applyFilter(resetPage = false, preserveScroll = true)
                }
            }
            Toasts.show("Installed $installedCount of ${candidates.size} extensions")
        }
    }

    private fun uninstall(row: ExtRow) {
        val name = row.internalName
        if (!busy.add(name)) return

        // Give immediate, visible feedback before the file operation starts.
        busyAction[name] = "Uninstalling"
        invalidateCards(name)
        stats.text = "Uninstalling ${row.name}…"
        Toasts.show("Uninstalling ${row.name}…")
        applyFilter(resetPage = false, preserveScroll = true)

        ui.launch {
            val result = runCatching {
                withContext(Engine.dispatcher) {
                    PluginManager.uninstall(name)
                }
                check(PluginManager.installed().none { it.internalName == name }) {
                    "${row.name} is still registered as installed"
                }
            }

            // All visible state changes are committed on the JavaFX thread. Do not leave
            // a cached Installed card behind after the persisted plugin record is removed.
            javafx.application.Platform.runLater {
                busy.remove(name)
                busyAction.remove(name)
                invalidateCards(name)
                applyFilter(resetPage = false, preserveScroll = true)
                result.onSuccess {
                    Toasts.show("Uninstalled ${row.name}")
                }.onFailure { error ->
                    Toasts.show("Couldn't uninstall ${row.name}: ${error.message ?: error}", seconds = 8.0)
                }
            }
        }
    }

    private fun startIconRotation(button: Button): RotateTransition? {
        val graphic = button.graphic ?: return null
        return RotateTransition(Duration.millis(850.0), graphic).apply {
            byAngle = 360.0
            cycleCount = Animation.INDEFINITE
            interpolator = Interpolator.LINEAR
            play()
        }
    }


    /** Gives report/test controls the same tactile press feedback as other interactive surfaces. */
    private fun addPressFeedback(button: Button) {
        fun animateTo(scale: Double) {
            ScaleTransition(Duration.millis(85.0), button).apply {
                toX = scale
                toY = scale
                interpolator = Interpolator.EASE_OUT
                play()
            }
        }
        button.addEventHandler(javafx.scene.input.MouseEvent.MOUSE_PRESSED) { event ->
            if (event.button == javafx.scene.input.MouseButton.PRIMARY && !button.isDisabled) animateTo(0.96)
        }
        button.addEventHandler(javafx.scene.input.MouseEvent.MOUSE_RELEASED) {
            animateTo(1.0)
        }
    }

    private fun stopIconRotation(rotation: RotateTransition?) {
        rotation?.stop()
        rotation?.node?.rotate = 0.0
    }

    /**
     * Probe installed CloudStream extensions without changing their installation.
     * A provider is working when its search API completes without throwing/timing out;
     * an empty result is still a valid response from a site.
     */
    private fun showLastTestResults() {
        val report = lastTestReport
        if (report == null) {
            showReportWindow(
                "Extension test results",
                "No test results are available yet",
                "No extension test has been completed in this session."
            ) {
                children.add(label("No test results yet", "h3"))
                children.add(label("Click Test extensions and wait for the test to finish. The results will appear here and can then be copied.", "muted").apply {
                    isWrapText = true
                    maxWidth = 720.0
                })
            }
            return
        }
        showTestResults(report.first, report.second, report.third, "Most recent extension test")
    }
    private fun showLoadReport() {
        val report = PluginManager.loadReport.value
        if (report.isEmpty()) {
            showReportWindow(
                "Extension load diagnostics",
                "No startup load report is available",
                "No extension load report has been captured yet. Restart RoarStream to capture extension startup loading."
            ) {
                children.add(label("No load report available", "h3"))
                children.add(label("Restart RoarStream to capture the startup loading status of installed extensions. Then open this report again.", "muted").apply {
                    isWrapText = true
                    maxWidth = 720.0
                })
            }
            return
        }
        val ordered = report.sortedWith(compareBy< com.lagradost.cloudstream3.linux.ExtensionLoadStatus> {
            when (it.state) { "Failed" -> 0; "Loading" -> 1; "Queued" -> 2; else -> 3 }
        }.thenBy { it.name.lowercase() })
        val loaded = report.count { it.state == "Loaded" }
        val failed = report.count { it.state == "Failed" }
        val loading = report.count { it.state == "Loading" }
        val queued = report.count { it.state == "Queued" }
        val full = buildString {
            appendLine("RoarStream extension load report")
            appendLine("Loaded: $loaded | Failed: $failed | Loading: $loading | Queued: $queued | Total: ${report.size}")
            ordered.forEach { appendLine("${it.name} | ${it.state} | ${it.detail}") }
        }
        val sections = listOf(
            "FAILED" to ordered.filter { it.state == "Failed" },
            "LOADING / QUEUED" to ordered.filter { it.state == "Loading" || it.state == "Queued" },
            "LOADED" to ordered.filter { it.state == "Loaded" },
        )
        showReportWindow("Extension load diagnostics", "Startup registration status · $loaded loaded · $failed failed · $loading loading · $queued queued", full) {
            sections.forEach { (heading, items) ->
                val color = when (heading) { "FAILED" -> "error-text"; "LOADED" -> "good-text"; else -> "accent-text" }
                val panel = VBox(7.0,
                    label("$heading  ·  ${items.size}", "bold").apply { styleClass += color },
                    *(if (items.isEmpty()) arrayOf(label("None", "muted", "small")) else items.map { item ->
                        VBox(3.0,
                            HBox(8.0, label(item.name, "bold"), spacer(), label(item.state.uppercase(),
                                when (item.state) { "Failed" -> "error-text"; "Loaded" -> "good-text"; else -> "accent-text" }, "small")),
                            label(item.detail.ifBlank { "No additional details" }, "muted", "small").apply { isWrapText = true }
                        ).apply { styleClass += "diagnostic-row"; padding = Insets(9.0, 12.0, 9.0, 12.0) }
                    }.toTypedArray())
                ).apply { styleClass += "diagnostic-section" }
                children.add(panel)
            }
        }
    }

    private fun showTestResults(working: List<String>, failed: List<String>, skipped: List<String>, heading: String) {
        val fullReport = buildString {
            appendLine("RoarStream extension diagnostics")
            appendLine(heading)
            appendLine("Passed: ${working.size} | Failed: ${failed.size} | Not applicable: ${skipped.size}")
            listOf("PASSED" to working, "FAILED" to failed, "NOT APPLICABLE" to skipped).forEach { (name, entries) ->
                appendLine()
                appendLine("=== $name (${entries.size}) ===")
                if (entries.isEmpty()) appendLine("None") else entries.forEach { appendLine(it.removePrefix("• ")) }
            }
            appendLine()
            appendLine("Catalog providers are tested with a search request. IPTV sources are force-refreshed and stream URLs are probed. A reachable URL does not guarantee codec or DRM playback.")
        }
        showReportWindow("Extension test results", heading, fullReport) {
            fun section(title: String, entries: List<String>, color: String) {
                val rows = if (entries.isEmpty()) listOf(label("None", "muted", "small")) else entries.map { entry ->
                    label(entry.removePrefix("• "), "small").apply {
                        isWrapText = true
                        maxWidth = 720.0
                        padding = Insets(8.0, 12.0, 8.0, 18.0)
                        styleClass += "diagnostic-row"
                    }
                }
                children.add(VBox(8.0, label("$title  ·  ${entries.size}", "bold").apply { styleClass += color }, *rows.toTypedArray())
                    .apply { styleClass += "diagnostic-section" })
            }
            section("PASSED", working, "good-text")
            section("FAILED", failed, "error-text")
            section("NOT APPLICABLE", skipped, "muted")
            children.add(label("Catalog providers are tested with a search request. IPTV sources are force-refreshed and stream URLs are probed. A reachable URL does not guarantee codec or DRM playback.", "faint", "small").apply { isWrapText = true; maxWidth = 720.0 })
        }
    }

    private fun showReportWindow(title: String, subtitle: String, fullReport: String, buildSections: VBox.() -> Unit) {
        val stage = Stage().apply {
            // The page can be rebuilt while diagnostics are running; only attach an owner
            // when this page is still attached to a live window.
            scene?.window?.let { initOwner(it) }
            initModality(Modality.APPLICATION_MODAL)
            this.title = title
            minWidth = 720.0
            minHeight = 560.0
        }
        val sections = VBox(14.0).apply { buildSections() }
        val copy = Button("Copy report").apply {
            styleClass += "btn-accent"
            setOnAction {
                val content = javafx.scene.input.ClipboardContent().apply { putString(fullReport) }
                val copied = javafx.scene.input.Clipboard.getSystemClipboard().setContent(content)
                if (!copied) {
                    Toasts.show("Couldn't copy report to clipboard")
                    return@setOnAction
                }
                val pulse = ScaleTransition(Duration.millis(110.0), this).apply {
                    fromX = 1.0; fromY = 1.0; toX = 0.94; toY = 0.94; cycleCount = 2; setAutoReverse(true)
                }
                pulse.play()
                text = "Copied ✓"
                Toasts.show("Report copied to clipboard")
            }
        }
        val close = Button("Close").apply {
            styleClass += "btn-ghost"
            setOnAction { stage.close() }
        }
        val header = VBox(5.0,
            label(title, "h2"),
            label(subtitle, "muted", "small")
        )
        val top = HBox(14.0, header, spacer(), copy, close).apply { alignment = Pos.CENTER_LEFT }
        val scroll = ScrollPane(sections).apply {
            isFitToWidth = true
            fitToWidthProperty().set(true)
            styleClass += "diagnostic-scroll"
            prefViewportHeight = 440.0
        }
        val root = VBox(16.0, top, scroll).apply {
            styleClass += "diagnostic-window"
            padding = Insets(24.0)
        }
        stage.scene = Scene(root, 820.0, 680.0).apply {
            stylesheets += ExtensionsPage::class.java.getResource("/ui/theme.css")!!.toExternalForm()
        }
        stage.showAndWait()
    }

    /** Turns a test failure into a plain diagnosis instead of a raw exception dump. */
    private fun classifyTestError(error: Throwable): String {
        val text = (error.message ?: "") + " " + error.javaClass.simpleName
        return when {
            Regex("HTTP 40[13]\\b").containsMatchIn(text) -> "HTTP 40${if ("403" in text) "3 · blocked/needs login" else "1 · needs login"}"
            Regex("HTTP 404\\b|HTTP 410\\b").containsMatchIn(text) -> "dead link · HTTP 404/410"
            Regex("HTTP 5\\d\\d\\b").containsMatchIn(text) -> Regex("HTTP (5\\d\\d)").find(text)?.let { "server error · HTTP ${it.groupValues[1]}" } ?: "server error"
            Regex("timeout|timed out|SocketTimeout", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "timed out"
            Regex("Unable to resolve|UnknownHost|No route|ConnectException|refused", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "unreachable host"
            else -> "${error.javaClass.simpleName}: ${error.message ?: "no details"}"
        }
    }

    private fun testExtensions() {
        val installed = PluginManager.installed()
        val sources = LiveTv.sources().filter { it.enabled }
        if (installed.isEmpty() && sources.isEmpty()) {
            Toasts.show("Nothing installed to test")
            return
        }
        stats.text = "Testing ${installed.size} extensions and ${sources.size} Live TV sources…"
        testButton.isDisable = true
        testIconRotation = startIconRotation(testButton)
        ui.launch {
            try {
                val loadedByName = PluginManager.loaded.values.associateBy { it.data.internalName }
                val providersByName = installed.associate { data ->
                    data.internalName to loadedByName[data.internalName]?.providers.orEmpty()
                }
                val allApis = providersByName.values.flatten().distinct()
                val working = mutableListOf<String>()
                val failed = mutableListOf<String>()
                val skipped = mutableListOf<String>()

                // Record each provider independently; a partially working extension must not hide
                // which of its providers failed.
                val providerResults = java.util.concurrent.ConcurrentHashMap<String, String>()
                val providerComputeMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
                if (allApis.isNotEmpty()) {
                    val startedAt = System.nanoTime()
                    withTimeoutOrNull(90_000) {
                        Engine.search("test", allApis).collect { batch ->
                            val owner = providersByName.entries.firstOrNull { (_, apis) -> apis.any { it === batch.api } }?.key
                            if (owner != null) {
                                val key = "$owner::${batch.api.name}"
                                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                                providerComputeMs[key] = elapsed
                                providerResults[key] = if (batch.error == null) "PASSED · ${elapsed}ms · search responded" else
                                    "FAILED · ${classifyTestError(batch.error)}"
                            }
                        }
                    }
                }
                // Also verify that each provider's Home catalogue really loads (not just that search answers).
                val catalogueResults = java.util.concurrent.ConcurrentHashMap<String, String>()
                if (allApis.isNotEmpty()) {
                    kotlinx.coroutines.withTimeoutOrNull(60_000) {
                        coroutineScope {
                            allApis.map { api ->
                                async(Dispatchers.IO) {
                                    val owner = providersByName.entries.firstOrNull { (_, apis) -> apis.any { it === api } }?.key
                                    if (owner != null) {
                                        val key = "$owner::${api.name}"
                                        val section = runCatching { api.mainPage.firstOrNull() }.getOrNull()
                                        if (section == null) {
                                            catalogueResults[key] = "CATALOGUE FAILED · no Home catalogs defined"
                                        } else {
                                            try {
                                                val page = Engine.homePage(api, section, 1, timeoutMs = 12_000)
                                                val count = page?.items?.sumOf { it.list.size } ?: 0
                                                catalogueResults[key] = if (count > 0) "CATALOGUE OK · $count items" else "CATALOGUE FAILED · returned 0 items"
                                            } catch (error: Throwable) {
                                                catalogueResults[key] = "CATALOGUE FAILED · ${classifyTestError(error)}"
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }
                installed.forEach { data ->
                    val name = data.name ?: data.internalName
                    val loadFailure = PluginManager.failures[data.internalName]
                    val providers = providersByName[data.internalName].orEmpty()
                    when {
                        loadFailure != null -> failed += "• $name — LOAD FAILED: ${loadFailure.javaClass.simpleName}: ${loadFailure.message ?: loadFailure}"
                        loadedByName[data.internalName] == null -> failed += "• $name — not loaded; no active plugin instance"
                        providers.isEmpty() -> skipped += "• $name — loaded, but registered no catalog providers"
                        else -> {
                            providers.forEach { api ->
                                val key = "${data.internalName}::${api.name}"
                                val result = providerResults[key]
                                val catalogue = catalogueResults[key]
                                val parts = listOfNotNull(
                                    result ?: "NO RESULT · provider did not return before the 90-second test limit",
                                    catalogue,
                                )
                                val line = "• $name / ${api.name} — ${parts.joinToString(" | ")}"
                                if (result?.startsWith("PASSED") == true && catalogue?.startsWith("CATALOGUE OK") == true) working += line else failed += line
                            }
                        }
                    }
                }

                // Fastest working providers first so the report can be scanned in priority order.
                working.sortBy { line ->
                    Regex("· (\\d+)ms ·").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE
                }

                // Live TV / IPTV sources are separate from CloudStream catalog extensions.
                // Force-refresh each source, then probe its actual stream URLs (not thumbnails).
                var testedChannels = 0
                var reachableChannels = 0
                sources.forEach { source ->
                    stats.text = "Testing IPTV source: ${source.name}…"
                    val result = LiveTv.testSource(source)
                    if (result.error != null) {
                        failed += "• IPTV / ${source.name} — SOURCE FAILED: ${result.error}"
                    } else if (result.channels.isEmpty()) {
                        failed += "• IPTV / ${source.name} — returned 0 channels"
                    } else {
                        val channels = result.channels
                        testedChannels += channels.count { LiveTv.webPage(it) == null && it.url.startsWith("http") }
                        runCatching { LiveTv.check(channels) }.onFailure { t ->
                            failed += "• IPTV / ${source.name} — channel probe failed: ${t.javaClass.simpleName}: ${t.message ?: "no details"}"
                        }
                        val outcomes = channels.mapNotNull { c ->
                            if (LiveTv.webPage(c) != null || !c.url.startsWith("http")) null
                            else LiveTv.health(c)
                        }
                        val passed = outcomes.count { it?.ok == true }
                        val bad = outcomes.filter { it?.ok == false }
                        reachableChannels += passed
                        val errors = bad.mapNotNull { it?.why }.groupingBy { it }.eachCount()
                            .entries.sortedByDescending { it.value }.take(5)
                            .joinToString("; ") { "${it.key} (${it.value})" }
                        val line = "• IPTV / ${source.name} — ${channels.size} channels listed; $passed/${outcomes.size} stream URLs responded" +
                            (if (errors.isNotBlank()) "; failures: $errors" else "")
                        if (passed > 0 && bad.isEmpty()) working += line else if (outcomes.isEmpty()) skipped += line else failed += line
                    }
                }

                lastTestReport = Triple(working.toList(), failed.toList(), skipped.toList())
                javafx.application.Platform.runLater { lastResultsButton.isDisable = false }
                stats.text = "Diagnostics complete · ${working.size} passed · ${failed.size} failed · ${skipped.size} not applicable · $reachableChannels/$testedChannels IPTV streams reachable"
                javafx.application.Platform.runLater {
                    runCatching {
                        showTestResults(working, failed, skipped,
                            "Diagnostics · ${installed.size} extensions · ${sources.size} IPTV sources · $reachableChannels/$testedChannels streams reachable")
                    }.onFailure { error ->
                        Toasts.show("Tests finished, but results window couldn't open: ${error.message ?: error.javaClass.simpleName}", seconds = 8.0)
                    }
                }
            } catch (t: Throwable) {
                stats.text = "Diagnostics failed: ${t.message ?: t}"
                Toasts.show("Diagnostics failed: ${t.message ?: t}", seconds = 8.0)
            } finally {
                stopIconRotation(testIconRotation)
                testIconRotation = null
                testButton.isDisable = false
            }
        }
    }
    private fun updateAll() {
        if (updateAllButton.isDisable) return
        updateAllButton.isDisable = true
        updateIconRotation = startIconRotation(updateAllButton)
        ui.launch {
            Toasts.show("Checking for updates…")
            try {
                val updated = withContext(Engine.dispatcher) { PluginManager.updateAll() }
                cardCache.clear()
                applyFilter(resetPage = false)
                Toasts.show(if (updated.isEmpty()) "No extensions needed an update" else "Updated ${updated.joinToString()}")
            } catch (t: Throwable) {
                Toasts.show("Update failed: ${t.message ?: t}", seconds = 8.0)
            } finally {
                stopIconRotation(updateIconRotation)
                updateIconRotation = null
                updateAllButton.isDisable = false
            }
        }
    }

    private fun sideload() {
        val file: File = FileChooser().apply {
            title = "Install extension"
            extensionFilters += FileChooser.ExtensionFilter("CloudStream extension", "*.cs3", "*.jar")
        }.showOpenDialog(scene.window) ?: return
        ui.launch {
            val result = withContext(Engine.dispatcher) { PluginManager.sideload(file) }
            result.fold(
                { Toasts.show("Loaded ${it.manifest.name}: ${it.providers.joinToString { p -> p.name }.ifEmpty { "no providers" }}") },
                { Toasts.show("${file.name} failed: ${it.message ?: it}", seconds = 8.0) },
            )
            applyFilter()
        }
    }

    private fun card(row: ExtRow): VBox {
        val p = row.wrapper?.plugin
        val iconView = ImageView()
        Images.load(iconView, p?.iconUrl?.replace("%size%", "96"), 46.0, 46.0)
        val initials = label(row.name.filter { it.isLetterOrDigit() }.take(2).uppercase(), "bold", "muted")
        val iconBox = StackPane(initials, iconView).apply {
            styleClass += "poster-frame"
            setMinSize(46.0, 46.0); setMaxSize(46.0, 46.0)
            roundedClip(this, 12.0)
        }
        val version = (p?.version ?: row.installed?.version)?.let { "v$it" }
        // Keep the originating repository visible even when an installed extension is
        // no longer present in the current repository catalogue.
        fun repositoryLabel(url: String?): String? = url?.let { value ->
            RepositoryManager.getRepositories().firstOrNull { it.url.trimEnd('/') == value.trimEnd('/') }?.name
                ?: value.substringAfter("://").substringBefore("/").takeIf { it.isNotBlank() }
        }
        val installedWrapper = row.installed?.let { installed ->
            available.firstOrNull { it.plugin.internalName.equals(installed.internalName, true) }
        }
        val sourceName = row.wrapper?.repositoryData?.name
            ?: installedWrapper?.repositoryData?.name
            ?: repositoryLabel(row.installed?.repositoryUrl ?: row.wrapper?.repositoryData?.url)
        val source = when {
            row.installed != null && !row.installed.isOnline -> sourceName?.let { "Installed from: $it (local file)" } ?: "Local install · repository unknown"
            row.installed != null -> sourceName?.let { "Repository: $it" } ?: "Repository: unknown"
            else -> sourceName?.let { "Repository: $it" } ?: "Repository: unknown"
        }
        val wrapperRepoUrl = row.wrapper?.repositoryData?.url
        val availableFrom = row.wrapper?.repositoryData?.name
            ?.takeIf { row.installed?.repositoryUrl != null && row.installed.repositoryUrl != wrapperRepoUrl }
            ?.let { "Available in: $it" }
        val meta = listOfNotNull(p?.language?.let { languageName(it) }, version, source, availableFrom)
        val title = vbox(2.0,
            label(row.name, "bold").apply { isWrapText = false },
            label(meta.joinToString(" · "), "faint", "small"),
        ).apply { javafx.scene.layout.HBox.setHgrow(this, Priority.ALWAYS); minWidth = 0.0 }
        val head = hbox(12.0, iconBox, title)

        val card = VBox(10.0, head).apply { styleClass += "ext-card" }
        p?.description?.takeIf { it.isNotBlank() }?.let {
            card.children += label(it, "muted", "small").apply { isWrapText = true; maxHeight = 34.0 }
        }
        val tags = FlowPane(6.0, 6.0)
        p?.tvTypes?.take(4)?.forEach { tags.children += label(typeName(it), "tag") }
        if (p != null && p.status != 1) tags.children += label(statusName(p.status), "tag", "accent")
        if (tags.children.isNotEmpty()) card.children += tags

        val failure = PluginManager.failures[row.internalName]
        failure?.let { card.children += label("Failed to load: ${it.message ?: it}", "error-text", "small").apply { isWrapText = true } }

        val actions = hbox(8.0).apply { alignment = Pos.CENTER_RIGHT }
        when {
            row.internalName in busy -> actions.children += hbox(8.0,
                ProgressIndicator().apply { setPrefSize(18.0, 18.0) },
                label("${busyAction[row.internalName] ?: "Working"}…", "muted"))
            row.installed == null -> {
                actions.children += label("Available", "muted", "small")
                actions.children += spacer()
                actions.children += button("Install", Icons.DOWNLOAD, "btn-accent", "btn-small") { row.wrapper?.let(::install) }
                    .apply {
                        isDisable = p?.status == 0 || row.wrapper == null
                        if (p?.status == 0) tooltip("This repository marks the extension as unavailable")
                    }
            }
            else -> {
                actions.children += label(if (failure == null) "Installed" else "Error", if (failure == null) "good-text" else "error-text", "small")
                actions.children += spacer()
                if (row.hasUpdate) actions.children += button("Update", Icons.REFRESH, "btn-accent", "btn-small") { install(row.wrapper!!) }
                // A failed one (e.g. its file is missing after restoring a backup): download it again in one click.
                if (failure != null && !row.hasUpdate) actions.children += button("Reinstall", Icons.REFRESH, "btn-accent", "btn-small") {
                    val name = row.internalName
                    if (!busy.add(name)) return@button
                    busyAction[name] = "Reinstalling"
                    invalidateCards(name)
                    applyFilter(resetPage = false, preserveScroll = true)
                    ui.launch {
                        try {
                            val r = withContext(Engine.dispatcher) { PluginManager.reinstall(name) }
                            r.onSuccess { Toasts.show("${row.wrapper?.plugin?.name ?: name} works again") }
                                .onFailure { Toasts.show("Couldn't reinstall: ${it.message ?: it}", seconds = 8.0) }
                        } catch (t: Throwable) {
                            Toasts.show("Couldn't reinstall: ${t.message ?: t}", seconds = 8.0)
                        } finally {
                            busy.remove(name)
                            busyAction.remove(name)
                            invalidateCards(name)
                            applyFilter(resetPage = false, preserveScroll = true)
                        }
                    }
                }
                actions.children += button("Uninstall", Icons.DELETE, "btn-danger", "btn-small") { uninstall(row) }
            }
        }
        card.children += spacer()
        card.children += actions
        return card
    }

    private companion object {}
}

/** Installed Stremio add-ons: add by manifest URL, turn on/off, remove. */
class StremioPane : VBox(18.0) {
    private val field = TextField().apply { promptText = "Add-on address: https://…/manifest.json or stremio://…" }
    private val list = VBox(12.0)
    private val status = label("", "muted")
    private val cardCache = mutableMapOf<String, Pair<String, Node>>()

    init {
        javafx.scene.layout.HBox.setHgrow(field, Priority.ALWAYS)
        val install = button("Install add-on", Icons.ADD, "btn-accent") { install(field.text) }
        field.setOnAction { install(field.text) }
        val header = vbox(4.0, label("Stremio add-ons", "h2"), label(
            "Stremio community add-ons work here: their catalogs show on Home, in Search and in the catalog editor, and their " +
                "streams play in the built-in player. Add-ons that only offer torrents aren't supported.", "muted").apply { isWrapText = true; maxWidth = 900.0 })
        val add = vbox(10.0, label("ADD AN ADD-ON", "section-label"), hbox(10.0, field, install), status).apply { styleClass += "card" }
        children.addAll(header, add, list)
        StremioAddons.onChange { javafx.application.Platform.runLater { render() } }
    }

    private fun install(text: String) {
        if (text.isBlank()) return
        status.text = "Installing…"
        status.styleClass.setAll("label", "muted")
        ui.launch {
            try {
                val addon = withContext(Engine.dispatcher) { StremioAddons.install(text) }
                field.clear()
                status.text = "Installed ${addon.manifest.name} ${addon.manifest.version}"
                Toasts.show("${addon.manifest.name} added")
            } catch (t: Throwable) {
                status.text = "Couldn't install: ${t.message ?: t}"
                status.styleClass.setAll("label", "error-text")
            }
        }
    }

    fun render() {
        val addons = StremioAddons.all()
        val nodes = addons.map { addon ->
            val manifest = addon.manifest
            val signature = listOf(manifest.name, manifest.version, manifest.description, manifest.logo,
                manifest.catalogs, manifest.types, manifest.resources, addon.enabled).joinToString("|")
            cardCache[addon.url]?.takeIf { it.first == signature }?.second
                ?: card(addon).also { cardCache[addon.url] = signature to it }
        }.toMutableList<Node>()
        if (addons.none { it.url == StremioAddons.CINEMETA }) {
            val signature = "default-cinemeta"
            nodes += cardCache[StremioAddons.CINEMETA]?.takeIf { it.first == signature }?.second
                ?: hbox(12.0, vbox(2.0, label("Cinemeta", "bold"),
                    label("Stremio's official catalog of films and series: popular, new and featured lists with rich details. Add a streaming add-on to play them.", "faint", "small").apply { isWrapText = true }).apply { HBox.setHgrow(this, Priority.ALWAYS) },
                    button("Add", Icons.ADD, "btn-ghost") { install(StremioAddons.CINEMETA) }).apply { styleClass += "card" }
                    .also { cardCache[StremioAddons.CINEMETA] = signature to it }
        }
        if (addons.isEmpty()) nodes.add(0, label("No add-ons yet. Paste an add-on's manifest address above, or start with Cinemeta below.", "muted"))
        val activeKeys = addons.map { it.url }.toMutableSet()
        if (addons.none { it.url == StremioAddons.CINEMETA }) activeKeys += StremioAddons.CINEMETA
        cardCache.keys.retainAll(activeKeys)
        reconcileNodes(list, nodes)
    }

    private fun card(a: StremioAddons.Addon): Node {
        val m = a.manifest
        val logo = StackPane().apply {
            styleClass += "addon-logo"
            setMinSize(46.0, 46.0); setMaxSize(46.0, 46.0)
            if (m.logo != null) children += ImageView().also { Images.load(it, m.logo, 46.0, 46.0) }
            else children += label(m.name.filter { it.isLetterOrDigit() }.take(2).uppercase(), "bold")
            roundedClip(this, 12.0)
        }
        val catalogs = m.catalogs.count { !it.needsExtra && !LiveTv.isTvType(it.type) }
        val tv = m.catalogs.any { LiveTv.isTvType(it.type) }
        val tags = hbox(6.0, *listOfNotNull(
            if (catalogs > 0) label("$catalogs catalogs", "tag") else null,
            if (tv) label("Live TV channels", "tag", "accent").tooltip("Its TV channels are in Live TV") else null,
            if (m.catalogs.any { it.searchable }) label("Search", "tag") else null,
            if (m.resources.any { it.name == "meta" }) label("Details", "tag") else null,
            if (m.resources.any { it.name == "stream" }) label("Streams", "tag", "accent") else null,
            if (m.resources.any { it.name == "subtitles" }) label("Subtitles", "tag") else null,
            label(m.types.joinToString(" · "), "faint", "small"),
        ).toTypedArray())
        val text = vbox(4.0, hbox(8.0, label(m.name, "bold"), label("v${m.version}", "faint", "small")),
            label(m.description.ifBlank { a.base }, "muted", "small").apply { isWrapText = true; maxHeight = 36.0 }, tags).apply {
            HBox.setHgrow(this, Priority.ALWAYS); minWidth = 0.0
        }
        val api = if (catalogs > 0) Engine.allProviders().firstOrNull { it is StremioApi && it.mainUrl == a.base } else null
        val remove = button(null, Icons.DELETE, "btn-ghost") { StremioAddons.remove(a.url); Toasts.show("${m.name} removed") }.tooltip("Remove")
        val toggle = Switch(a.enabled) { StremioAddons.setEnabled(a.url, it) }
        return hbox(14.0, *listOfNotNull(logo, text, remove, toggle).toTypedArray()).apply {
            styleClass += "card"
            if (!a.enabled) opacity = 0.6
        }
    }
}
