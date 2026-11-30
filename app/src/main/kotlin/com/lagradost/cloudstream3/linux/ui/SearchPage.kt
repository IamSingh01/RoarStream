package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.MacSearchRelevance
import com.lagradost.cloudstream3.linux.Os
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.SearchHistory
import javafx.animation.PauseTransition
import javafx.geometry.Pos
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.TextField
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.util.Duration
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Searches every provider in parallel; each provider's row appears the moment it answers. */
class SearchPage : StackPane(), Refreshable {
    private val field = TextField().apply {
        styleClass.setAll("text-field", "search-field")
        promptText = "Search movies, series, anime…"
    }
    private val filter = ChipGroup { promptText(); run() }
    private var apis: List<MainAPI> = emptyList()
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

    init {
        val searchIcon = icon(Icons.SEARCH, 20.0).apply { styleClass += "faint-icon" }
        val fieldBox = StackPane(field, searchIcon).apply { maxWidth = 760.0 }
        StackPane.setAlignment(searchIcon, Pos.CENTER_LEFT)
        StackPane.setMargin(searchIcon, javafx.geometry.Insets(0.0, 0.0, 0.0, 16.0))
        field.textProperty().addListener { _, _, _ -> if (!picking) debounce.playFromStart() }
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
        val top = vbox(16.0, label("Search", "h2"), vbox(6.0, fieldBox, suggestBox), filter, status)
        children += pageScroll(vbox(26.0, top, results).pad(22.0, 36.0, 40.0, 36.0))
        ui.launch { PluginManager.version.collect { refreshProviders() } }
    }

    fun focusField() {
        field.requestFocus()
        field.selectAll()
    }

    /** Search only [provider] (Home's Search button), or every extension (null). Runs again if there's a search. */
    fun scopeTo(provider: String?) {
        val index = provider?.let { name -> apis.indexOfFirst { it.name == name } }?.takeIf { it >= 0 }
        filter.select((index ?: -1) + 1, notify = false)
        promptText()
        if (field.text.trim().length >= 2 && lastQuery.isNotEmpty()) run()
        javafx.application.Platform.runLater { focusField() }
    }

    private fun promptText() {
        val one = apis.getOrNull(filter.selected - 1)
        field.promptText = if (one != null) "Search in ${one.name}…" else "Search movies, series, anime…"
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
        val names = listOf("All") + apis.map { it.name }
        filter.setItems(names, filter.selected.coerceAtLeast(0))
    }

    fun run(query: String = field.text.trim()) {
        if (query.length < 2) return
        if (field.text.trim() != query) field.text = query
        val selected = filter.selected
        val targets = if (selected <= 0) apis else listOfNotNull(apis.getOrNull(selected - 1))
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
        val failed = mutableListOf<String>()
        fun updateStatus() {
            val done = answered == targets.size
            status.children.setAll(listOfNotNull(
                if (!done) ProgressIndicator().apply { setPrefSize(16.0, 16.0) } else null,
                label(
                    if (Os.isMac) {
                        if (done) "$found relevant result(s) from ${targets.size - empty.size - failed.size} of ${targets.size} provider(s)" +
                            (if (empty.isNotEmpty()) " · no matches: ${empty.joinToString()}" else "") +
                            (if (failed.isNotEmpty()) " · failed: ${failed.joinToString()}" else "")
                        else "Searching ${targets.size} provider(s)… $answered answered, $found result(s)"
                    } else {
                        if (done) "$found result(s) from ${targets.size - empty.size} of ${targets.size} provider(s)" +
                            (if (empty.isNotEmpty()) " · nothing from ${empty.joinToString()}" else "")
                        else "Searching ${targets.size} provider(s)… $answered answered, $found result(s)"
                    },
                    "muted",
                ).apply { isWrapText = true },
            ))
        }
        updateStatus()
        job = ui.launch {
            Engine.search(query, targets).collect { batch ->
                answered++
                // Relevance filtering is deliberately limited to macOS; other platforms
                // keep the provider's original result set and ordering.
                val providerResults = if (Os.isMac) {
                    MacSearchRelevance.rank(query, batch.results) { it.name }
                } else batch.results

                if (providerResults.isEmpty()) {
                    if (Os.isMac && batch.error != null) failed += batch.api.name else empty += batch.api.name
                } else {
                    found += providerResults.size
                    results.children += Shelf(batch.api.name, trailing = label("${providerResults.size}", "tag")).apply {
                        providerResults.forEach { item -> add(PosterCard.of(item) { Nav.open(batch.api, item) }) }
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
