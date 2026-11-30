package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.linux.ContentFilter
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.GlobalSearchSourceSelection
import com.lagradost.cloudstream3.linux.SearchPageResult
import com.lagradost.cloudstream3.linux.ViewAllSearchSession
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.SearchHistory
import javafx.animation.PauseTransition
import javafx.geometry.Pos
import javafx.scene.control.ComboBox
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.TextField
import javafx.scene.layout.FlowPane
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.util.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Searches every provider in parallel; each provider's row appears the moment it answers. */
class SearchPage : StackPane(), Refreshable {
    internal val field = TextField().apply {
        id = "search-query-field"
        styleClass.setAll("text-field", "search-field")
        promptText = "Search movies, series, anime…"
    }
    internal val extensionSelector = ComboBox<String>().apply {
        id = "search-extension-selector"
        styleClass += "source-selector"
        promptText = "All extensions"
        prefWidth = 190.0
        minWidth = 170.0
        setOnAction {
            if (!changingExtension) {
                selectedExtensionId = extensionOptions.getOrNull(selectionModel.selectedIndex - 1)?.id
                sourceSelection.selectProvider(null)
                refreshSourceOptions()
                promptText()
                run()
            }
        }
    }
    internal val sourceSelector = ComboBox<String>().apply {
        id = "search-source-selector"
        styleClass += "source-selector"
        promptText = "All sources"
        prefWidth = 220.0
        minWidth = 190.0
        setOnAction {
            if (!changingSource) {
                sourceSelection.selectIndex(selectionModel.selectedIndex)
                promptText()
                run()
            }
        }
    }
    private data class ExtensionChoice(val id: String, val name: String, val providers: List<MainAPI>)
    private var apis: List<MainAPI> = emptyList()
    private var extensionOptions: List<ExtensionChoice> = emptyList()
    private var selectedExtensionId: String? = null
    private var changingExtension = false
    private val sourceSelection = GlobalSearchSourceSelection<MainAPI>(emptyList()) { it.name }
    private val status = hbox(10.0)
    private val results = VBox(30.0)
    private var job: Job? = null
    // Suggestions drop down while typing (like the official app); Enter or a pick runs the search.
    private val suggestBox = VBox(2.0).apply { styleClass += "suggest-box"; isVisible = false; isManaged = false; maxWidth = 760.0 }
    private var suggestJob: Job? = null
    private var highlighted = -1
    private var suggestions: List<String> = emptyList()
    private val debounce = PauseTransition(Duration.millis(220.0)).apply { setOnFinished { suggest() } }
    private var lastQuery = ""
    private var picking = false
    private var changingSource = false

    private companion object {
        const val ALL_EXTENSIONS = "All extensions"
    }

    init {
        val searchIcon = icon(Icons.SEARCH, 20.0).apply { styleClass += "faint-icon" }
        val clearButton = button(null, Icons.CLOSE, "btn-ghost", "btn-small") {
            field.clear()
            field.requestFocus()
        }.apply {
            id = "search-clear-button"
            isVisible = false
            isManaged = false
            tooltip("Clear search")
        }
        val fieldBox = StackPane(field, searchIcon, clearButton).apply { maxWidth = 760.0 }
        StackPane.setAlignment(searchIcon, Pos.CENTER_LEFT)
        StackPane.setMargin(searchIcon, javafx.geometry.Insets(0.0, 0.0, 0.0, 16.0))
        StackPane.setAlignment(clearButton, Pos.CENTER_RIGHT)
        StackPane.setMargin(clearButton, javafx.geometry.Insets(0.0, 8.0, 0.0, 0.0))
        field.textProperty().addListener { _, _, value ->
            val query = value?.trim().orEmpty()
            clearButton.isVisible = query.isNotEmpty()
            clearButton.isManaged = clearButton.isVisible
            if (query.isEmpty()) {
                // Clearing the field exits search mode immediately instead of leaving
                // stale results or an in-flight provider search on screen.
                debounce.stop()
                suggestJob?.cancel()
                hideSuggestions()
                job?.cancel()
                job = null
                lastQuery = ""
                status.children.clear()
                showRecent()
            } else if (!picking) {
                debounce.playFromStart()
            }
        }
        field.setOnAction {
            debounce.stop()
            val pick = suggestions.getOrNull(highlighted)
            hideSuggestions()
            if (pick != null) pickSuggestion(pick) else run()
        }
        field.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED) { e ->
            when (e.code) {
                javafx.scene.input.KeyCode.DOWN -> if (suggestBox.isVisible) { highlight(highlighted + 1); e.consume() }
                javafx.scene.input.KeyCode.UP -> if (suggestBox.isVisible) { highlight(highlighted - 1); e.consume() }
                javafx.scene.input.KeyCode.ESCAPE -> if (suggestBox.isVisible) { hideSuggestions(); e.consume() }
                else -> Unit
            }
        }
        field.focusedProperty().addListener { _, _, f -> if (!f) PauseTransition(Duration.millis(150.0)).apply { setOnFinished { hideSuggestions() } }.play() }
        val top = vbox(12.0,
            label("Search", "h2"),
            hbox(12.0, fieldBox, extensionSelector, sourceSelector),
            suggestBox,
            status,
        )
        children += pageScroll(vbox(26.0, top, results).pad(22.0, 36.0, 40.0, 36.0))
        ui.launch { PluginManager.version.collect { refreshProviders() } }
    }

    fun focusField() {
        field.requestFocus()
        field.selectAll()
    }

    /** Stable JavaFX controls exposed for headless integration tests; not part of end-user navigation. */
    internal fun automationSourceSelector(): ComboBox<String> = sourceSelector
    internal fun automationExtensionSelector(): ComboBox<String> = extensionSelector
    internal fun automationSearchField(): TextField = field
    internal fun automationRefreshProviders() = refreshProviders()

    /** Search only [provider] (Home's Search button), or every extension (null). Runs again if there's a search. */
    fun scopeTo(provider: String?) {
        val owner = provider?.let { name -> extensionOptions.firstOrNull { option -> option.providers.any { it.name == name } } }
        selectedExtensionId = owner?.id
        changingExtension = true
        extensionSelector.items.setAll(listOf(ALL_EXTENSIONS) + extensionOptions.map { it.name })
        extensionSelector.selectionModel.select(owner?.let { extensionOptions.indexOf(it) + 1 } ?: 0)
        changingExtension = false
        sourceSelection.selectProvider(null)
        refreshSourceOptions()
        sourceSelection.selectProvider(provider)
        changingSource = true
        sourceSelector.selectionModel.select(sourceSelection.options.indexOf(sourceSelection.selectedName ?: GlobalSearchSourceSelection.ALL_SOURCES))
        changingSource = false
        promptText()
        if (field.text.trim().length >= 2 && lastQuery.isNotEmpty()) run()
        javafx.application.Platform.runLater { focusField() }
    }

    private fun promptText() {
        val scoped = selectedExtensionId?.let { id -> extensionOptions.firstOrNull { it.id == id } }
        val one = sourceSelection.selectedName
        field.promptText = when {
            one != null -> "Search in $one…"
            scoped != null -> "Search in ${scoped.name}…"
            else -> "Search movies, series, anime…"
        }
    }

    private fun selectedProviders(): List<MainAPI> =
        selectedExtensionId?.let { id ->
            // A selected parent extension can search only its own registered providers.
            // An extension with no providers stays empty; never fall back to other extensions.
            extensionOptions.firstOrNull { it.id == id }?.providers.orEmpty()
        } ?: apis

    private fun refreshSourceOptions() {
        sourceSelection.refresh(selectedProviders())
        val names = sourceSelection.options
        changingSource = true
        sourceSelector.items.setAll(names)
        sourceSelector.selectionModel.select(
            names.indexOf(sourceSelection.selectedName ?: GlobalSearchSourceSelection.ALL_SOURCES).coerceAtLeast(0)
        )
        changingSource = false
    }

    override fun onShow() {
        if (results.children.isEmpty() && field.text.isBlank()) showRecent()
        javafx.application.Platform.runLater { field.requestFocus() }
    }

    /** Recent searches (this profile's), one click to search again; the welcome text when there are none. */
    private fun showRecent() {
        val recent = SearchHistory.all()
        if (recent.isEmpty()) {
            results.children.setAll(emptyState(Icons.SEARCH, "Find something to watch", "Results stream in from every installed extension as each one answers. Press / anywhere to search."))
            return
        }
        results.children.setAll(vbox(6.0,
            hbox(12.0, label("Recent searches", "h3"), spacer(), button("Clear", null, "btn-ghost", "btn-small") { SearchHistory.clear(); showRecent() }),
            *recent.map { q ->
                hbox(12.0, icon(Icons.SEARCH, 16.0).apply { styleClass += "faint-icon" }, label(q, "suggest-text"), spacer(),
                    button(null, Icons.CLOSE, "btn-ghost", "btn-small") { SearchHistory.remove(q); showRecent() }.tooltip("Remove")).apply {
                    styleClass += "suggest-row"
                    maxWidth = 760.0
                    onClick { field.text = q; run(q) }
                }
            }.toTypedArray(),
        ))
    }

    private fun suggest() {
        val q = field.text.trim()
        suggestJob?.cancel()
        if (q.length < 2 || q == lastQuery) { hideSuggestions(); return }
        suggestJob = ui.launch {
            val list = com.lagradost.cloudstream3.linux.Metadata.suggestions(q)
            if (field.text.trim() != q) return@launch
            suggestions = list
            highlighted = -1
            suggestBox.children.setAll(list.mapIndexed { i, text ->
                hbox(12.0, icon(Icons.SEARCH, 16.0).apply { styleClass += "faint-icon" }, label(text, "suggest-text")).apply {
                    styleClass += "suggest-row"
                    onClick { pickSuggestion(text) }
                    setOnMouseEntered { highlight(i) }
                }
            })
            suggestBox.isVisible = list.isNotEmpty(); suggestBox.isManaged = suggestBox.isVisible
        }
    }

    private fun highlight(i: Int) {
        if (suggestions.isEmpty()) return
        highlighted = i.coerceIn(0, suggestions.lastIndex)
        suggestBox.children.forEachIndexed { k, n -> n.styleClass.remove("on"); if (k == highlighted) n.styleClass += "on" }
    }

    private fun hideSuggestions() {
        suggestJob?.cancel()
        suggestBox.isVisible = false; suggestBox.isManaged = false
        suggestions = emptyList(); highlighted = -1
    }

    private fun pickSuggestion(text: String) {
        picking = true
        field.text = text
        field.positionCaret(text.length)
        picking = false
        hideSuggestions()
        run(text)
    }

    private fun refreshProviders() {
        apis = Engine.providers()
        // The parent selector is sourced from installed-extension records, never from
        // providers. Resolve each installed extension to its loaded plugin by internalName,
        // then attach only providers registered by that plugin's own file.
        val loadedByInternalName = PluginManager.loaded.values.associateBy { it.data.internalName }
        extensionOptions = PluginManager.installed()
            .map { data ->
                val plugin = loadedByInternalName[data.internalName]
                val ownProviders = plugin?.let { loaded ->
                    apis.filter { provider -> provider.sourcePlugin == loaded.instance.filename }
                }.orEmpty()
                ExtensionChoice(
                    data.internalName,
                    data.name?.takeIf { it.isNotBlank() }
                        ?: plugin?.manifest?.name?.takeIf { it.isNotBlank() }
                        ?: data.internalName,
                    ownProviders,
                )
            }
            .sortedBy { it.name.lowercase() }
        if (selectedExtensionId != null && extensionOptions.none { it.id == selectedExtensionId }) {
            selectedExtensionId = null
            sourceSelection.selectProvider(null)
        }
        changingExtension = true
        val extensionNames = listOf(ALL_EXTENSIONS) + extensionOptions.map { it.name }
        extensionSelector.items.setAll(extensionNames)
        extensionSelector.selectionModel.select(
            extensionOptions.indexOfFirst { it.id == selectedExtensionId }.let { if (it < 0) 0 else it + 1 }
        )
        changingExtension = false
        refreshSourceOptions()
        promptText()
    }

    /** Test seam for creating the provider-backed View All screen with deterministic page results. */
    internal fun automationViewAllForTest(
        firstPage: List<com.lagradost.cloudstream3.SearchResponse> = emptyList(),
        fetchPage: suspend (Int) -> SearchPageResult<com.lagradost.cloudstream3.SearchResponse> = {
            SearchPageResult(emptyList(), hasNext = false)
        },
        firstHasNext: Boolean = true,
    ): SearchResultsPage = SearchResultsPage.forAutomation(firstPage, firstHasNext, fetchPage)

    fun run(query: String = field.text.trim()) {
        if (query.length < 2) return
        if (field.text.trim() != query) field.text = query
        val targets = sourceSelection.targets()
        if (targets.isEmpty()) {
            results.children.setAll(emptyState(Icons.EXTENSION, "No extensions installed", "Install extensions from a repository first.",
                button("Open Extensions", Icons.EXTENSION, "btn-accent") { Nav.window.show(Tab.EXTENSIONS) }))
            return
        }
        lastQuery = query
        SearchHistory.add(query)
        job?.cancel()
        results.children.clear()
        var answered = 0
        var found = 0
        val empty = mutableListOf<String>()
        fun updateStatus() {
            val done = answered == targets.size
            status.children.setAll(listOfNotNull(
                if (!done) ProgressIndicator().apply { setPrefSize(16.0, 16.0) } else null,
                label(
                    if (done) "$found result(s) from ${targets.size - empty.size} of ${targets.size} provider(s)" +
                        (if (empty.isNotEmpty()) " · nothing from ${empty.joinToString()}" else "")
                    else "Searching ${targets.size} provider(s)… $answered answered, $found result(s)",
                    "muted",
                ).apply { isWrapText = true },
            ))
        }
        updateStatus()
        job = ui.launch {
            Engine.search(query, targets).collect { batch ->
                answered++
                if (batch.results.isEmpty()) {
                    empty += batch.api.name
                } else {
                    found += batch.results.size
                    results.children += Shelf(
                        batch.api.name,
                        onViewAll = { Nav.window.push(SearchResultsPage(batch.api, query, batch.results, batch.hasNext)) },
                        trailing = label("${batch.results.size}", "tag"),
                    ).apply {
                        batch.results.forEach { item -> add(PosterCard.of(item) { Nav.open(batch.api, item) }) }
                    }
                }
                updateStatus()
            }
            if (found == 0) results.children.setAll(
                if (!com.lagradost.cloudstream3.linux.Network.online()) offlineState { run(query) }
                else emptyState(Icons.SEARCH, "No results for \"$query\"", "Try a different spelling, or check that the extensions' sites are reachable (Settings → DNS)."))
        }
    }
}
 
/** Full, provider-paginated search results for one provider. */
internal class SearchResultsPage private constructor(
    private val api: MainAPI?,
    private val query: String,
    firstPage: List<com.lagradost.cloudstream3.SearchResponse>,
    firstHasNext: Boolean,
    fetchPage: suspend (Int) -> SearchPageResult<com.lagradost.cloudstream3.SearchResponse>,
) : StackPane(), Disposable {
    private val grid = FlowPane(18.0, 22.0)
    private val renderedUrls = HashSet<String>()
    private val session = ViewAllSearchSession(
        firstPage = firstPage,
        firstHasNext = firstHasNext,
        keyOf = { it.url },
        fetchPage = fetchPage,
    )
    constructor(
        api: MainAPI,
        query: String,
        firstPage: List<com.lagradost.cloudstream3.SearchResponse>,
        firstHasNext: Boolean,
    ) : this(api, query, firstPage, firstHasNext, { nextPage ->
        val response = api.search(query, nextPage) ?: error("Provider returned no search response")
        SearchPageResult(ContentFilter.filter(response.items), response.hasNext)
    })

    companion object {
        internal fun forAutomation(
            firstPage: List<com.lagradost.cloudstream3.SearchResponse>,
            firstHasNext: Boolean,
            fetchPage: suspend (Int) -> SearchPageResult<com.lagradost.cloudstream3.SearchResponse>,
        ) = SearchResultsPage(null, "automation", firstPage, firstHasNext, fetchPage)
    }

    private var job: Job? = null
    private val spinner = ProgressIndicator().apply { setPrefSize(22.0, 22.0); setMaxSize(22.0, 22.0) }
    private val status = label("", "muted")
    private val retry = button("Try again", Icons.REFRESH, "btn-ghost") { loadMore() }.apply {
        id = "view-all-retry"
        isVisible = false
        isManaged = false
    }
    private val footer = hbox(10.0, spinner, status, retry).apply { alignment = Pos.CENTER; minHeight = 44.0 }
    private val scroll: javafx.scene.control.ScrollPane

    /** Stable controls and actions for real JavaFX UI automation. */
    internal fun automationRetryButton() = retry
    internal fun automationStatusLabel() = status
    internal fun automationResultCount() = grid.children.size
    internal fun automationHasNext() = session.hasNext
    internal fun automationLoadNext() = loadMore()

    init {
        firstPage.forEach { add(it) }
        val header = hbox(14.0,
            button(null, Icons.BACK, "btn-ghost") { Nav.window.back() },
            label(query, "h2"),
            label(api?.name ?: "Test provider", "tag"),
        )
        scroll = pageScroll(vbox(24.0, header, grid, footer).pad(22.0, 36.0, 40.0, 36.0))
        children += scroll
        idle()
        if (session.hasNext) javafx.application.Platform.runLater { loadMore() }
    }

    private fun add(item: com.lagradost.cloudstream3.SearchResponse) {
        if (renderedUrls.add(item.url)) grid.children += PosterCard.of(item) { api?.let { Nav.open(it, item) } }
    }

    internal fun loadMore() {
        if (!session.hasNext) return
        retry.isVisible = false
        retry.isManaged = false
        spinner.isVisible = true
        spinner.isManaged = true
        status.text = "Loading more from ${api?.name ?: "Test provider"}…"
        job = ui.launch {
            val loaded = try {
                withTimeout(api?.searchTimeoutMs ?: 45_000L) { session.loadNext() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (!loaded) {
                spinner.isVisible = false
                spinner.isManaged = false
                status.text = "Couldn't load more results."
                retry.isVisible = session.hasNext
                retry.isManaged = retry.isVisible
                return@launch
            }
            session.items.forEach { add(it) }
            idle()
            if (session.hasNext) loadMore()
        }
    }

    private fun idle() {
        spinner.isVisible = false
        spinner.isManaged = false
        status.text = if (!session.hasNext) {
            "That's everything · ${grid.children.size} titles"
        } else ""
    }

    override fun dispose() {
        job?.cancel()
    }
}
