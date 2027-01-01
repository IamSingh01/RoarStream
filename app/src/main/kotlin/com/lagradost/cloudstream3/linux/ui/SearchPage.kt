package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.linux.ContentFilter
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.SearchRelevance
import com.lagradost.cloudstream3.linux.GlobalSearchSourceSelection
import com.lagradost.cloudstream3.linux.SearchPageResult
import com.lagradost.cloudstream3.linux.ViewAllSearchSession
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.SearchHistory
import javafx.animation.PauseTransition
import javafx.application.Platform
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.ComboBox
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
import javafx.scene.control.TextField
import javafx.scene.layout.FlowPane
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.util.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    internal val sourceSelector = ComboBox<String>().apply {
        id = "search-source-selector"
        styleClass += "source-selector"
        promptText = "All sources"
        prefWidth = 220.0
        minWidth = 190.0
        cellFactory = javafx.util.Callback {
            object : javafx.scene.control.ListCell<String>() {
                override fun updateItem(item: String?, empty: Boolean) {
                    super.updateItem(item, empty)
                    if (empty || item == null) {
                        text = null
                        graphic = null
                        style = ""
                        isDisable = false
                    } else if (item != NSFW_SCOPE && com.lagradost.cloudstream3.linux.WebExtensions.isCustomProvider(item)) {
                        text = null
                        graphic = hbox(7.0, label(item, "popover-text"), label("WEB", "provider-badge", "small-badge").apply { style = "-fx-background-color: #0e7490; -fx-text-fill: #ecfeff; -fx-font-size: 10px; -fx-font-weight: bold; -fx-background-radius: 5; -fx-padding: 3 7 3 7; -fx-border-color: #22d3ee; -fx-border-radius: 5; -fx-border-width: 1;" })
                        style = ""
                        isDisable = false
                    } else {
                        text = if (item == NSFW_SCOPE) "🔞 NSFW providers" else item
                        graphic = if (item != NSFW_SCOPE && isNsfwProvider(item)) {
                            javafx.scene.layout.Region().apply {
                                minWidth = 18.0
                                prefWidth = 18.0
                                maxWidth = 18.0
                            }
                        } else null
                        isDisable = false
                        style = if (item == NSFW_SCOPE) "-fx-font-weight: bold; -fx-text-fill: #f472b6;" else ""
                    }
                }
            }
        }
        buttonCell = object : javafx.scene.control.ListCell<String>() {
            override fun updateItem(item: String?, empty: Boolean) {
                super.updateItem(item, empty)
                if (empty || item == null) {
                    text = null
                    graphic = null
                    style = ""
                } else if (item != NSFW_SCOPE && com.lagradost.cloudstream3.linux.WebExtensions.isCustomProvider(item)) {
                    text = null
                    graphic = hbox(7.0, label(item, "popover-text"), label("WEB", "provider-badge", "small-badge").apply { style = "-fx-background-color: #0e7490; -fx-text-fill: #ecfeff; -fx-font-size: 10px; -fx-font-weight: bold; -fx-background-radius: 5; -fx-padding: 3 7 3 7; -fx-border-color: #22d3ee; -fx-border-radius: 5; -fx-border-width: 1;" })
                    style = ""
                } else {
                    text = if (item == NSFW_SCOPE) "🔞 NSFW providers" else item
                    graphic = null
                    style = if (item == NSFW_SCOPE) "-fx-font-weight: bold; -fx-text-fill: #f472b6;" else ""
                }
            }
        }
        setOnAction {
            if (!changingSource) {
                val selected = selectionModel.selectedItem
                if (selected == NSFW_SCOPE) {
                    userSelectedProvider = NSFW_SCOPE
                } else {
                    sourceSelection.selectProvider(selected?.takeUnless { it == GlobalSearchSourceSelection.ALL_SOURCES })
                    userSelectedProvider = sourceSelection.selectedName
                }
                pendingProviderScope = false
                promptText()
                run()
            }
        }
    }
    private var apis: List<MainAPI> = emptyList()
    private val sourceSelection = GlobalSearchSourceSelection<MainAPI>(emptyList()) { it.name }
    private val status = hbox(10.0)
    private val results = VBox(30.0).apply {
        maxWidth = Double.MAX_VALUE
        alignment = Pos.TOP_LEFT
    }
    private lateinit var searchScroll: ScrollPane
    private var savedScrollValue = 0.0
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
    // Keep the user's explicit dropdown choice separate from temporary Home hero scoping.
    private var userSelectedProvider: String? = null
    private var pendingHomeQuery: String? = null
    private var pendingProviderScope = false

    companion object {
        /** Special scope shared with Home's separate NSFW source. */
        const val NSFW_SCOPE = "__nsfw_all__"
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
        val fieldBox = StackPane(field, searchIcon, clearButton).apply {
            styleClass += "global-search-input-wrap"
            maxWidth = 680.0
            minWidth = 280.0
            javafx.scene.layout.HBox.setHgrow(this, javafx.scene.layout.Priority.ALWAYS)
        }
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
        val searchHeading = vbox(5.0,
            label("Discover something to watch", "h1").apply { styleClass += "global-search-title" },
            label("Search across your installed extensions", "muted").apply { styleClass += "global-search-subtitle" },
        )
        val controls = hbox(12.0, fieldBox, sourceSelector).apply {
            styleClass += "global-search-controls"
            alignment = Pos.CENTER_LEFT
            maxWidth = 920.0
        }
        val top = vbox(18.0,
            searchHeading,
            controls,
            suggestBox,
            status,
        ).apply {
            styleClass += "global-search-header"
            maxWidth = Double.MAX_VALUE
        }
        val content = vbox(34.0, top, results).apply {
            styleClass += "global-search-content"
            maxWidth = Double.MAX_VALUE
            alignment = Pos.TOP_LEFT
        }
        styleClass += "global-search-page"
        searchScroll = pageScroll(content.pad(34.0, 40.0, 48.0, 40.0)).apply {
            // Capture the position before this cached page is detached, then restore it
            // after JavaFX reattaches and lays out the page.
            sceneProperty().addListener { _, oldScene, newScene ->
                if (newScene == null) {
                    savedScrollValue = vvalue
                } else if (oldScene == null) {
                    Platform.runLater {
                        if (scene != null) {
                            applyCss()
                            layout()
                            vvalue = savedScrollValue
                        }
                    }
                }
            }
        }
        children += searchScroll
        com.lagradost.cloudstream3.linux.WebExtensions.onChange {
            ui.launch { refreshProviders() }
        }
        ui.launch { PluginManager.version.collect { refreshProviders() } }
    }

    fun focusField() {
        field.requestFocus()
        field.selectAll()
    }

    /** Stable JavaFX controls exposed for headless integration tests; not part of end-user navigation. */
    internal fun automationSourceSelector(): ComboBox<String> = sourceSelector
    internal fun automationSearchField(): TextField = field
    internal fun automationRefreshProviders() = refreshProviders()

    /** Search only [provider] (Home's Search button), or every extension (null). Runs again if there's a search. */
    fun scopeTo(provider: String?, rerun: Boolean = true) {
        userSelectedProvider = provider
        pendingProviderScope = true
        sourceSelection.selectProvider(provider?.takeUnless { it == NSFW_SCOPE })

        // Set the actual ComboBox item, not only the selection model's filtered index.
        // Home's selected source can be an installed provider omitted from the global
        // (profile-filtered) source list. In that case the old index was -1, leaving
        // the visible dropdown on "All sources" even though the request was scoped.
        val names = dropdownOptions().toMutableList()
        if (provider != null && provider !in names &&
            Engine.allProviders().any { it.name == provider }) {
            names.add(provider)
        }
        changingSource = true
        sourceSelector.items.setAll(names)
        val visibleSelection = provider ?: GlobalSearchSourceSelection.ALL_SOURCES
        sourceSelector.selectionModel.select(visibleSelection)
        changingSource = false
        promptText()
        if (rerun && field.text.trim().length >= 2 && lastQuery.isNotEmpty()) run()
        javafx.application.Platform.runLater { focusField() }
    }

    /** Restore the user's dropdown choice when opening Search from the navbar. */
    fun prepareNavbarSearch() {
        // Navbar search always starts global; Home keeps its own selected extension.
        pendingHomeQuery = null
        job?.cancel()
        job = null
        debounce.stop()
        hideSuggestions()
        field.clear()
        lastQuery = ""
        scopeTo(null, rerun = false)
        showRecent()
    }

    private fun promptText() {
        val selectedName = if (userSelectedProvider == NSFW_SCOPE) NSFW_SCOPE
            else if (pendingProviderScope) userSelectedProvider else sourceSelection.selectedName
        field.promptText = when {
            selectedName == NSFW_SCOPE -> "Search NSFW sources…"
            !selectedName.isNullOrBlank() -> "Search in ${selectedName}…"
            else -> "Search movies, series, anime…"
        }
    }

    override fun onShow() {
        if (results.children.isEmpty() && field.text.isBlank()) showRecent()
        // Do not steal focus when returning from a media page.
        Platform.runLater {
            if (searchScroll.scene != null) {
                searchScroll.applyCss()
                searchScroll.layout()
                searchScroll.vvalue = savedScrollValue
            }
        }
    }

    /** Recent searches (this profile's), one click to search again; the welcome text when there are none. */
    private fun showRecent() {
        val recent = SearchHistory.all()
        if (recent.isEmpty()) {
            results.children.setAll(
                emptyState(
                    Icons.SEARCH,
                    "Ready when you are",
                    "Search movies, series and anime across your installed extensions. Start typing above to see suggestions.",
                ).apply { styleClass += "global-search-empty" },
                discoverPanel,
            )
            return
        }
        val historyList = FlowPane(8.0, 8.0).apply {
            styleClass += "recent-search-list"
            maxWidth = 760.0
            recent.forEach { q ->
                val openSearch = button(q, Icons.SEARCH, "btn-ghost", "btn-small") {
                    field.text = q
                    run(q)
                }.apply {
                    styleClass += "recent-search-open"
                    tooltip("Search again for $q")
                }
                val remove = button(null, Icons.CLOSE, "btn-ghost", "btn-small") {
                    SearchHistory.remove(q)
                    showRecent()
                }.apply {
                    styleClass += "recent-search-remove"
                    tooltip("Remove recent search")
                }
                val chip = hbox(4.0, openSearch, remove).apply {
                    styleClass += "recent-search-chip"
                    alignment = Pos.CENTER_LEFT
                }
                children += chip
            }
        }
        val section = vbox(14.0,
            hbox(12.0,
                vbox(3.0,
                    label("Recent searches", "h3"),
                    label("Pick up where you left off", "muted"),
                ),
                spacer(),
                button("Clear history", null, "btn-ghost", "btn-small") {
                    SearchHistory.clear()
                    showRecent()
                }.apply { styleClass += "global-search-clear-history" },
            ).apply { alignment = Pos.CENTER_LEFT },
            historyList,
        ).apply {
            styleClass += "recent-search-section"
            maxWidth = 760.0
        }
        results.children.setAll(section, discoverPanel)
    }

    private val discoverPanel: Node by lazy { buildDiscoverPanel() }

    private fun buildDiscoverPanel(): Node {
        val askField = TextField().apply {
            styleClass += "discover-ask-field"
            promptText = "Ask for something to watch, e.g. “funny family movies”"
            maxWidth = 760.0
        }
        val ask = {
            val prompt = askField.text.trim()
            if (prompt.length >= 2) { askField.clear(); runAsk(prompt) }
        }
        askField.setOnAction { ask() }
        val askRow = hbox(10.0,
            icon(Icons.SPARK, 18.0).apply { styleClass += "accent-icon" },
            askField,
            button("Ask", null, "btn-accent", "btn-small") { ask() },
        ).apply { styleClass += "discover-ask-row"; alignment = Pos.CENTER_LEFT }
        val chips = FlowPane(8.0, 8.0).apply {
            styleClass += "discover-chips"
            Discover.genres.forEach { genre ->
                children += button(genre, null, "btn-ghost", "btn-small") {
                    showDiscover("$genre", listOf("movie" to genre, "series" to genre))
                }.apply { tooltip("Browse $genre movies and series") }
            }
        }
        val shelves = VBox(26.0,
            hbox(10.0, ProgressIndicator().apply { setPrefSize(16.0, 16.0) }, label("Loading Discover…", "muted")),
        ).apply { styleClass += "discover-shelves" }
        val root = VBox(16.0,
            hbox(10.0, label("Discover", "h3"), spacer(),
                label("Trending, new and popular — click a title to search your extensions", "muted", "small")),
            askRow,
            chips,
            shelves,
        ).apply { styleClass += "discover-section" }
        ui.launch {
            val currentYear = java.time.Year.now().value
            val specs = listOf(
                Triple("Popular movies", "movie", Discover.Plan("movie", "top", null, "")),
                Triple("Popular series", "series", Discover.Plan("series", "top", null, "")),
                Triple("Top rated movies", "movie", Discover.Plan("movie", "imdbRating", null, "")),
                Triple("Top rated series", "series", Discover.Plan("series", "imdbRating", null, "")),
                Triple("New movies ($currentYear)", "movie", Discover.Plan("movie", "year", currentYear.toString(), "")),
                Triple("New series ($currentYear)", "series", Discover.Plan("series", "year", currentYear.toString(), "")),
            )
            val loaded = coroutineScope {
                specs.map { (title, type, plan) ->
                    async(Dispatchers.IO) { title to Discover.catalog(type, plan.catalogId, plan.genre) }
                }.awaitAll()
            }
            if (results.children.firstOrNull() === root || results.children.contains(root)) {
                shelves.children.setAll(loaded.mapNotNull { (title, hits) ->
                    if (hits.isEmpty()) null else discoverShelf(title, hits)
                })
                if (shelves.children.isEmpty()) shelves.children.setAll(
                    label("Discover is unavailable right now — check your connection.", "muted"),
                )
            }
        }
        return root
    }

    private fun discoverShelf(title: String, hits: List<Discover.Hit>): Node =
        Shelf(title).apply {
            hits.forEach { hit ->
                add(PosterCard(
                    hit.name, hit.poster,
                    topLeft = hit.rating?.let { "★ $it" },
                    width = 150.0, height = 225.0,
                ) {
                    picking = true
                    field.text = hit.name
                    picking = false
                    hideSuggestions()
                    run(hit.name)
                })
            }
        }

    private fun showDiscover(title: String, queries: List<Pair<String, String>>) {
        job?.cancel()
        debounce.stop()
        hideSuggestions()
        results.children.clear()
        status.children.setAll(
            ProgressIndicator().apply { setPrefSize(16.0, 16.0) },
            label("Loading $title…", "muted"),
        )
        job = ui.launch {
            val loaded = coroutineScope {
                queries.map { (type, genre) ->
                    async(Dispatchers.IO) { Discover.catalog(type, "top", genre) to type }
                }.awaitAll()
            }
            val shelves: List<Node> = loaded.flatMap { (hits, type) ->
                if (hits.isEmpty()) emptyList<Node>() else listOf<Node>(
                    discoverShelf("$title · ${if (type == "series") "Series" else "Movies"}", hits),
                )
            }
            status.children.clear()
            if (shelves.isEmpty()) {
                results.children.setAll(emptyState(Icons.SEARCH, "Nothing to show for $title",
                    "Discover could not be reached. Check your connection and try again."))
            } else {
                results.children.setAll(*shelves.toTypedArray())
                searchScroll.vvalue = 0.0
            }
        }
    }

    private fun runAsk(prompt: String) {
        val plan = Discover.ask(prompt)
        SearchHistory.add(prompt)
        job?.cancel()
        debounce.stop()
        hideSuggestions()
        results.children.clear()
        status.children.setAll(
            ProgressIndicator().apply { setPrefSize(16.0, 16.0) },
            label("Finding something for “$prompt”…", "muted").apply { isWrapText = true },
        )
        job = ui.launch {
            val types = if (plan.type == "series") listOf("series") else listOf("movie", "series")
            val loaded = coroutineScope {
                types.map { type ->
                    async(Dispatchers.IO) { type to Discover.catalog(type, plan.catalogId, plan.genre) }
                }.awaitAll()
            }
            val shelves: List<Node> = loaded.flatMap { (type, hits) ->
                if (hits.isEmpty()) emptyList<Node>() else listOf<Node>(
                    discoverShelf("${plan.label} · ${if (type == "series") "Series" else "Movies"}", hits),
                )
            }
            if (shelves.isEmpty()) {
                status.children.clear()
                results.children.setAll(emptyState(Icons.SPARK, "Nothing matched that request",
                    "Try a different wording, or search your extensions directly.",
                    button("Search “$prompt”", Icons.SEARCH, "btn-accent") { field.text = prompt; run(prompt) }))
            } else {
                status.children.clear()
                results.children.setAll(*shelves.toTypedArray())
                searchScroll.vvalue = 0.0
            }
        }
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

    private fun isNsfwProvider(name: String): Boolean =
        apis.any { it.name == name && com.lagradost.cloudstream3.TvType.NSFW in it.supportedTypes }

    /** NSFW is a selectable scope; individual adult providers remain available below it. */
    private fun dropdownOptions(): List<String> {
        // Keep the standard providers and the NSFW group independently alphabetical.
        // Provider registration order is asynchronous, so using Engine's raw list made
        // the NSFW entries appear in a different, unstable order after startup/updates.
        val adult = apis
            .filter { com.lagradost.cloudstream3.TvType.NSFW in it.supportedTypes }
            .sortedBy { it.name.lowercase() }
        val regular = apis
            .filterNot { com.lagradost.cloudstream3.TvType.NSFW in it.supportedTypes }
            .sortedBy { it.name.lowercase() }
        return buildList {
            add(GlobalSearchSourceSelection.ALL_SOURCES)
            addAll(regular.map { it.name })
            if (adult.isNotEmpty()) {
                add(NSFW_SCOPE)
                addAll(adult.map { it.name })
            }
        }
    }

    private fun refreshProviders() {
        apis = Engine.providers()
        sourceSelection.refresh(apis)
        if (pendingProviderScope) sourceSelection.selectProvider(userSelectedProvider?.takeUnless { it == NSFW_SCOPE })
        val names = dropdownOptions().toMutableList()
        // Home can be showing an installed extension that is not in the profile-filtered
        // global-search inventory. Keep that Home-only scope visible while its search runs.
        val homeProvider = userSelectedProvider
        if (pendingProviderScope && homeProvider != null && homeProvider !in names &&
            Engine.allProviders().any { it.name == homeProvider }) {
            names.add(homeProvider)
        }
        changingSource = true
        sourceSelector.items.setAll(names)
        val selectedName = if (userSelectedProvider == NSFW_SCOPE) NSFW_SCOPE
            else if (pendingProviderScope) homeProvider ?: GlobalSearchSourceSelection.ALL_SOURCES
            else sourceSelection.selectedName ?: GlobalSearchSourceSelection.ALL_SOURCES
        sourceSelector.selectionModel.select(selectedName)
        changingSource = false
        promptText()
        val waitingQuery = pendingHomeQuery
        if (waitingQuery != null && (userSelectedProvider == null || userSelectedProvider == NSFW_SCOPE || apis.any { it.name == userSelectedProvider })) {
            pendingHomeQuery = null
            run(waitingQuery)
        }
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
        if (userSelectedProvider != null && userSelectedProvider != NSFW_SCOPE && Engine.allProviders().none { it.name == userSelectedProvider }) {
            pendingHomeQuery = query
            status.children.setAll(label("Waiting for extension to finish loading…", "muted"))
            return
        }
        pendingHomeQuery = null
        // Re-apply Home's temporary scope immediately before resolving targets. Provider
        // discovery can refresh the selector between navigation and the first search.
        if (pendingProviderScope) {
            sourceSelection.selectProvider(userSelectedProvider?.takeUnless { it == NSFW_SCOPE })
            val selectedOption = userSelectedProvider ?: GlobalSearchSourceSelection.ALL_SOURCES
            val visibleNames = sourceSelector.items.toMutableList()
            if (selectedOption !in visibleNames && userSelectedProvider != null &&
                Engine.allProviders().any { it.name == userSelectedProvider }) {
                visibleNames.add(userSelectedProvider!!)
                changingSource = true
                sourceSelector.items.setAll(visibleNames)
            }
            changingSource = true
            sourceSelector.selectionModel.select(selectedOption)
            changingSource = false
        }
        // Home search must be constrained to the exact selected Home extension.
        // Do not rely only on the dropdown selection model here: provider refreshes can
        // briefly reset that model to All Sources while the cached Search page is attached.
        val targets = when (val selected = userSelectedProvider) {
            NSFW_SCOPE -> apis.filter { com.lagradost.cloudstream3.TvType.NSFW in it.supportedTypes }
            null -> sourceSelection.targets()
            else -> {
                // Home's source picker uses the installed-provider inventory. SearchPage's
                // global list is profile-filtered, so resolve this explicit Home selection
                // from the same inventory rather than silently falling back to All Sources.
                Engine.allProviders().filter { it.name == selected }
            }
        }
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
                        batch.results.forEach { item -> add(PosterCard.of(item, batch.api) { Nav.open(batch.api, item) }) }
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
        SearchPageResult(SearchRelevance.filter(query, ContentFilter.filter(response.items)) { it.name }, response.hasNext)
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
        // Fetch only when the user approaches the end. If the first page does not
        // fill the viewport, keep loading until there is something to scroll.
        scroll.vvalueProperty().addListener { _, _, _ -> loadMoreIfNearEnd() }
        scroll.viewportBoundsProperty().addListener { _, _, _ -> loadMoreIfNearEnd() }
        scroll.content.layoutBoundsProperty().addListener { _, _, _ -> loadMoreIfNearEnd() }
        javafx.application.Platform.runLater { loadMoreIfNearEnd() }
    }

    private fun add(item: com.lagradost.cloudstream3.SearchResponse) {
        if (renderedUrls.add(item.url)) grid.children += PosterCard.of(item, api) { api?.let { Nav.open(it, item) } }
    }

    private fun loadMoreIfNearEnd() {
        if (!session.hasNext || job?.isActive == true) return
        val contentHeight = scroll.content.layoutBounds.height
        val viewportHeight = scroll.viewportBounds.height
        val viewportIsFilled = contentHeight > viewportHeight + 24.0
        if (!viewportIsFilled || scroll.vvalue >= 0.88) loadMore()
    }

    internal fun loadMore() {
        if (!session.hasNext || job?.isActive == true) return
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
