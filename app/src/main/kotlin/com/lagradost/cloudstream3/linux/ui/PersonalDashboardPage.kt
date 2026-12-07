package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.ContentFilter
import com.lagradost.cloudstream3.linux.Library
import com.lagradost.cloudstream3.linux.PersonalFeatures
import javafx.scene.Node
import javafx.scene.control.ComboBox
import javafx.scene.control.TextField
import javafx.scene.control.CheckBox
import javafx.scene.chart.BarChart
import javafx.scene.chart.CategoryAxis
import javafx.scene.chart.NumberAxis
import javafx.scene.chart.XYChart
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.layout.GridPane
import javafx.scene.image.ImageView
import java.text.DecimalFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Local-only dashboards and tools. Nothing in this page uploads viewing data. */
class PersonalDashboardPage(
    private val focus: String? = null,
    private val embedded: Boolean = false,
    private val initialProvider: String? = null,
    private val initialUrl: String? = null,
) : StackPane(), Refreshable, Disposable {
    private val body = VBox(18.0)
    private val collectionName = TextField().apply { promptText = "New collection name"; prefWidth = 260.0 }
    private val selectedCollection = ComboBox<String>().apply { prefWidth = 230.0 }
    private val selectedBookmark = ComboBox<String>().apply { prefWidth = 300.0 }
    private val selectedSeries = ComboBox<String>().apply { prefWidth = 300.0 }
    private val audioLanguage = TextField().apply { promptText = "e.g. en, ja"; prefWidth = 180.0 }
    private val subtitleLanguage = TextField().apply { promptText = "e.g. en"; prefWidth = 180.0 }
    private val subtitleSize = ComboBox<String>().apply { items.setAll("Default", "Small", "Normal", "Large", "Huge"); prefWidth = 130.0 }
    private val subtitleColor = TextField().apply { promptText = "#FFFFFF"; prefWidth = 110.0 }
    private val subtitleOutline = TextField().apply { promptText = "0–8"; prefWidth = 70.0 }
    private val subtitleBackground = CheckBox("Dark background")
    private val collectionKind = ComboBox<String>().apply { items.setAll("Custom", "Franchise", "Actor", "Director", "Genre", "Theme", "Smart filter"); selectionModel.selectFirst() }
    private val collectionDescription = TextField().apply { promptText = "Description"; prefWidth = 220.0 }
    private val collectionArtwork = TextField().apply { promptText = "Artwork URL (optional)"; prefWidth = 240.0 }
    private val collectionFilter = TextField().apply { promptText = "Smart filter: genre:Drama; actor:Name; year:2024"; prefWidth = 340.0 }
    private val calendarMode = ComboBox<String>().apply { items.setAll("Calendar", "List"); selectionModel.selectFirst() }
    private val cacheLimit = TextField().apply { promptText = "Limit MB"; prefWidth = 90.0 }
    private val cacheExpiry = TextField().apply { promptText = "Expiry days"; prefWidth = 90.0 }
    private val metadataPoster = TextField().apply { promptText = "Poster URL"; prefWidth = 360.0 }
    private val metadataGenres = TextField().apply { promptText = "Genres, comma separated"; prefWidth = 360.0 }
    private val metadataActors = TextField().apply { promptText = "Actors, comma separated"; prefWidth = 360.0 }
    private val metadataDirectors = TextField().apply { promptText = "Directors, comma separated"; prefWidth = 360.0 }
    private val metadataYear = TextField().apply { promptText = "Year"; prefWidth = 80.0 }
    private val metadataType = TextField().apply { promptText = "Movie / TV series / Anime"; prefWidth = 180.0 }
    private var removeProviderListener: (() -> Unit)? = null
    private var removeLibraryListener: (() -> Unit)? = null
    private var activeSeriesKey: String? = null

    init {
        val titles = mapOf(
            "activity" to "Viewing activity", "providers" to "Provider health",
            "collections" to "Collections", "calendar" to "Episode calendar",
            "health" to "Library health", "cache" to "Cache & storage",
            "diagnostics" to "Playback diagnostics", "playback" to "Series playback preferences",
        )
        val title = titles[focus] ?: "Personal tools"
        val header = hbox(12.0,
            if (embedded) Region() else button(null, Icons.BACK, "btn-ghost") { Nav.window.back() },
            label(title, "h2"),
            if (focus != null && PersonalFeatures.isFeatureNew(focus)) label("NEW", "tag") else Region(),
            spacer(),
            button("Refresh", Icons.REFRESH, "btn-ghost", "btn-small") { render() })
        val page = vbox(20.0, header, body).pad(22.0, 36.0, 42.0, 36.0)
        if (embedded) children += page else children += pageScroll(page)
        focus?.let(PersonalFeatures::markFeatureSeen)
        selectedSeries.setOnAction { loadSeriesPreferences() }
        selectedBookmark.setOnAction { loadMetadataEditor() }
        calendarMode.setOnAction { render() }
        removeProviderListener = PersonalFeatures.onChange { javafx.application.Platform.runLater { if (scene != null) render() } }
        removeLibraryListener = Library.onChange { javafx.application.Platform.runLater { if (scene != null) render() } }
        render()
    }

    override fun onShow() = render()

    override fun dispose() {
        removeProviderListener?.invoke(); removeProviderListener = null
        removeLibraryListener?.invoke(); removeLibraryListener = null
    }

    private fun section(title: String, vararg nodes: Node): Node =
        vbox(10.0, label(title.uppercase(), "section-label"),
            VBox(8.0, *nodes).apply { styleClass += "card"; pad(14.0, 18.0) })

    private fun row(title: String, detail: String): Node = vbox(3.0, label(title, "bold"),
        label(detail, "muted", "small").apply { isWrapText = true })

    private fun render() {
        val stats = PersonalFeatures.watchStatistics()
        val cache = PersonalFeatures.cacheReport()
        val downloadsFolder = com.lagradost.cloudstream3.linux.Downloads.folder()
        val downloadFiles = if (downloadsFolder.exists()) downloadsFolder.walkTopDown().filter { it.isFile }.toList() else emptyList()
        val downloadBytes = downloadFiles.sumOf { it.length() }
        val issues = PersonalFeatures.checkLibrary()
        val calendar = Library.episodeCalendar()
        val bookmarks = Library.bookmarks()
        val collections = PersonalFeatures.collectionsSnapshot()
        val previousCollection = selectedCollection.value
        val previousBookmark = selectedBookmark.value
        val previousSeries = selectedSeries.value
        selectedCollection.items.setAll(collections.map { it.name })
        selectedCollection.selectionModel.select(collections.indexOfFirst { it.name == previousCollection }.takeIf { it >= 0 } ?: 0)
        val bookmarkItems = bookmarks.map { "${it.name}  ·  ${it.apiName}" }
        selectedBookmark.items.setAll(bookmarkItems)
        selectedBookmark.selectionModel.select(bookmarkItems.indexOf(previousBookmark).takeIf { it >= 0 } ?: 0)
        val seriesItems = bookmarkItems
        selectedSeries.items.setAll(seriesItems)
        val initialIndex = if (focus == "playback" && initialProvider != null && initialUrl != null)
            bookmarks.indexOfFirst { it.apiName == initialProvider && it.url == initialUrl } else -1
        selectedSeries.selectionModel.select(initialIndex.takeIf { it >= 0 }
            ?: seriesItems.indexOf(previousSeries).takeIf { it >= 0 } ?: 0)

        val providerStats = PersonalFeatures.providerSummary()
        val providerNames = (Engine.allProviders().filter { ContentFilter.allows(it) }.map { it.name } +
            providerStats.map { it.name }).distinct().sortedBy { it.lowercase() }
        val providerRows = if (providerNames.isEmpty()) listOf(row("No providers loaded", "Install or enable an extension to see provider health here.")) else providerNames.map { name ->
            val p = providerStats.firstOrNull { it.name.equals(name, true) }
            val enabled = PersonalFeatures.isProviderEnabled(name)
            val cooldown = PersonalFeatures.providerCooldownRemaining(name)
            val status = when {
                !enabled -> "Manually disabled"
                cooldown > 0 -> "Auto cooldown · ${(cooldown + 999) / 1000}s remaining"
                p == null -> "No samples yet"
                p.failures == 0 -> "Healthy"
                p.failures * 2 >= p.requests -> "Unreliable"
                else -> "Some failures"
            }
            val detail = if (p == null) "No provider calls recorded yet" else
                "$status  ·  ${p.requests} requests  ·  ${p.successes} ok  ·  ${p.failures} failed\nAverage ${p.averageMs} ms  ·  P95 ${p.p95Ms} ms  ·  Last used ${relative(p.lastAt)}  ·  Last success ${p.lastSuccessAt?.let(::relative) ?: "never"}"
            hbox(10.0, vbox(3.0, label(name, "bold"), label("$status  ·  Priority ${PersonalFeatures.providerPriority(name)}", "muted", "small"),
                label(detail, "muted", "small").apply { isWrapText = true }), spacer(),
                button(if (enabled) "Disable" else "Enable", null, "btn-ghost", "btn-small") {
                    PersonalFeatures.setProviderEnabled(name, !enabled); render()
                },
                button("Priority −", null, "btn-ghost", "btn-small") {
                    PersonalFeatures.changeProviderPriority(name, -1); render()
                },
                button("Priority +", null, "btn-ghost", "btn-small") {
                    PersonalFeatures.changeProviderPriority(name, 1); render()
                })
        }
        val topProviders = stats.topProviders.joinToString("  ·  ") { "${it.key} (${it.value})" }.ifBlank { "No history yet" }
        val genreSummary = stats.topGenres.joinToString("  ·  ") { "${it.key} (${it.value})" }.ifBlank { "Genre data appears after titles are opened or corrected" }
        val longestSummary = stats.longestSeries.joinToString("  ·  ") { "${it.first} (${it.second} eps)" }.ifBlank { "No episode catalogues recorded yet" }
        val milestones = stats.milestones.joinToString("  ·  ").ifBlank { "Your first milestones will appear as you watch" }
        val monthlyChart = barChart("Monthly watch time (hours)", stats.monthlySeconds.mapValues { it.value / 3600.0 }.toList().takeLast(12).toMap())
        val yearlyChart = barChart("Yearly watch time (hours)", stats.yearlySeconds.mapValues { it.value / 3600.0 }.toList().takeLast(6).toMap())
        val healthRows = if (issues.isEmpty()) listOf(row("No issues found", "The available local checks found no issues.")) else
            issues.take(100).map { row(it.kind + " · " + it.title, it.detail) }
        val dateFormat = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneId.systemDefault())
        val calendarRows = if (calendar.isEmpty()) listOf(row("No episode updates yet",
            "Episode updates appear after a show catalogue is refreshed. Scheduled premiere dates are only shown when a provider supplies them.")) else calendar.map { entry ->
            val code = listOfNotNull(entry.episode.season?.let { "S$it" }, entry.episode.episode?.let { "E$it" }).joinToString("")
            val episodeName = listOf(code, entry.episode.name.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Episode" }
            val premiere = entry.episode.episode == 1
            val date = if (entry.newlyDetected && entry.detectedAt > 0) "Detected ${dateFormat.format(Instant.ofEpochMilli(entry.detectedAt))}" else "Next unwatched"
            val labelText = listOf(episodeName, entry.provider, date, if (premiere) "Season premiere" else null).filterNotNull().joinToString(" · ")
            hbox(12.0, vbox(3.0, label(entry.title, "bold"), label(labelText, "muted", "small")),
                spacer(), button("Open show", Icons.OPEN, "btn-ghost", "btn-small") {
                    Nav.open(entry.watchEntry.apiName, entry.watchEntry.url, entry.watchEntry.name, entry.watchEntry.posterUrl)
                })
        }
        val calendarGrouped = if (calendarMode.value == "List") VBox(8.0, *calendarRows.toTypedArray()) else {
            val discovered = calendar.filter { it.newlyDetected && it.detectedAt > 0 }.groupBy {
                java.time.YearMonth.from(java.time.Instant.ofEpochMilli(it.detectedAt).atZone(ZoneId.systemDefault()).toLocalDate()).toString()
            }.toSortedMap()
            val upcoming = calendar.filterNot { it.newlyDetected && it.detectedAt > 0 }
            val monthViews = discovered.map { (month, entries) ->
                val yearMonth = java.time.YearMonth.parse(month)
                val grid = GridPane().apply { hgap = 6.0; vgap = 6.0 }
                listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").forEachIndexed { column, day ->
                    grid.add(label(day, "muted", "small"), column, 0)
                }
                val firstColumn = yearMonth.atDay(1).dayOfWeek.value - 1
                for (day in 1..yearMonth.lengthOfMonth()) {
                    val date = yearMonth.atDay(day)
                    val dayEntries = entries.filter {
                        java.time.Instant.ofEpochMilli(it.detectedAt).atZone(ZoneId.systemDefault()).toLocalDate() == date
                    }
                    val cell = VBox(3.0).apply {
                        styleClass += "card"
                        pad(6.0, 7.0, 6.0, 7.0)
                        minWidth = 92.0
                        prefWidth = 112.0
                        minHeight = 66.0
                        children += label(day.toString(), "bold")
                        dayEntries.take(2).forEach { item ->
                            val code = listOfNotNull(item.episode.season?.let { "S$it" }, item.episode.episode?.let { "E$it" }).joinToString("")
                            children += button("${item.title} ${code}", null, "btn-ghost", "btn-small") {
                                Nav.open(item.watchEntry.apiName, item.watchEntry.url, item.watchEntry.name, item.watchEntry.posterUrl)
                            }
                        }
                        if (dayEntries.size > 2) children += label("+${dayEntries.size - 2} more", "muted", "small")
                    }
                    val offset = firstColumn + day - 1
                    grid.add(cell, offset % 7, 1 + offset / 7)
                }
                vbox(8.0, label(DateTimeFormatter.ofPattern("MMMM yyyy").format(yearMonth), "bold"), grid)
            }
            VBox(12.0, *monthViews.toTypedArray(),
                if (upcoming.isNotEmpty()) vbox(6.0, label("Next unwatched", "bold"),
                    VBox(6.0, *upcoming.map { item ->
                        row(item.title, "${item.episode.season?.let { "S$it" } ?: ""}${item.episode.episode?.let { "E$it" } ?: ""} · ${item.episode.name.orEmpty()} · ${item.provider}")
                    }.toTypedArray())) else label("No next-up episodes", "muted", "small"))
        }

        val collectionRows = collections.map { c ->
            val resolvedEntries = PersonalFeatures.collectionEntries(c)
            val entryRows = resolvedEntries.map { entry ->
                val removeButton = if (c.kind == "Smart filter" || c.smartFilter.isNotBlank()) emptyList() else listOf(
                    button(null, Icons.DELETE, "btn-ghost", "btn-small") {
                        PersonalFeatures.removeFromCollection(c.id, entry.provider, entry.url); render()
                    })
                hbox(8.0, label(entry.title, "small"), label(entry.provider, "faint", "small"), spacer(),
                    button("Open", Icons.OPEN, "btn-ghost", "btn-small") { Nav.open(entry.provider, entry.url, entry.title, entry.poster) },
                    *removeButton.toTypedArray())
            }
            val artworkNode = c.artwork.takeIf { it.isNotBlank() }?.let { url ->
                ImageView().apply { fitWidth = 84.0; fitHeight = 120.0; isPreserveRatio = true; Images.load(this, url, 84.0, 120.0, null) }
            }
            vbox(8.0,
                hbox(10.0, artworkNode ?: label("", "faint", "small"),
                    vbox(3.0, label(c.name, "bold"), label("${c.kind} · ${resolvedEntries.size} titles", "muted", "small"),
                        if (c.description.isNotBlank()) label(c.description, "muted", "small").apply { isWrapText = true } else label("", "faint", "small")),
                    spacer(),
                    button("Edit", Icons.CHECK, "btn-ghost", "btn-small") {
                        collectionName.text = c.name; collectionKind.selectionModel.select(c.kind)
                        collectionDescription.text = c.description; collectionArtwork.text = c.artwork; collectionFilter.text = c.smartFilter
                        selectedCollection.selectionModel.select(c.name)
                    },
                    button(null, Icons.DELETE, "btn-ghost", "btn-small") { PersonalFeatures.deleteCollection(c.id); render() }),
                if (c.smartFilter.isNotBlank()) row("Smart filter", c.smartFilter) else label("", "faint", "small"),
                if (entryRows.isEmpty()) label("No matching titles yet", "muted", "small") else VBox(5.0, *entryRows.toTypedArray()),
            )
        }
        val collectionControls = VBox(8.0,
            hbox(8.0, collectionName, collectionKind),
            hbox(8.0, collectionDescription, collectionArtwork),
            hbox(8.0, collectionFilter),
            hbox(8.0,
                button("Create collection", Icons.BOOKMARK_OUTLINE, "btn-primary", "btn-small") {
                    if (PersonalFeatures.createCollection(collectionName.text, collectionKind.value ?: "Custom",
                            collectionDescription.text, collectionArtwork.text, collectionFilter.text)) {
                        collectionName.clear(); collectionDescription.clear(); collectionArtwork.clear(); collectionFilter.clear()
                        collectionKind.selectionModel.selectFirst(); render(); Toasts.show("Collection created")
                    } else Toasts.show("Enter a unique collection name")
                },
                button("Save selected", Icons.CHECK, "btn-ghost", "btn-small") {
                    val selected = collections.firstOrNull { it.name == selectedCollection.value }
                    if (selected != null && PersonalFeatures.updateCollection(selected.id, collectionName.text,
                            collectionKind.value ?: "Custom", collectionDescription.text, collectionArtwork.text, collectionFilter.text)) {
                        Toasts.show("Collection updated"); render()
                    } else Toasts.show("Select a collection and enter a valid name")
                }))
        val addControls = hbox(8.0, selectedCollection, selectedBookmark,
            button("Add title", Icons.BOOKMARK_OUTLINE, "btn-ghost", "btn-small") {
                val c = collections.getOrNull(selectedCollection.selectionModel.selectedIndex)
                val b = bookmarks.getOrNull(selectedBookmark.selectionModel.selectedIndex)
                if (c != null && b != null && PersonalFeatures.addToCollection(c.id,
                        PersonalFeatures.CollectionEntry(b.apiName, b.url, b.name, b.posterUrl))) {
                    Toasts.show("Added to collection"); render()
                } else Toasts.show("Choose a collection and saved title")
            })
        cacheLimit.text = PersonalFeatures.cacheLimitMb.toString()
        cacheExpiry.text = PersonalFeatures.cacheExpiryDays.toString()
        val cacheCategories = PersonalFeatures.cacheCategories()
        val cacheRows = if (cacheCategories.isEmpty()) listOf(row("No cache files", "Temporary cache folders will appear as the app uses them.")) else cacheCategories.map { category ->
            hbox(8.0, vbox(3.0, label(category.name, "bold"),
                label("${humanBytes(category.bytes)} · ${category.files} files", "muted", "small")), spacer(),
                button("Open", Icons.FOLDER, "btn-ghost", "btn-small") { com.lagradost.cloudstream3.linux.Os.open(category.path) },
                button("Clear", Icons.DELETE, "btn-danger", "btn-small") {
                    Nav.window.showOverlay(ConfirmSheet("Clear ${category.name} cache?",
                        "Only this temporary cache category will be removed. Downloaded media is stored separately and will not be touched.",
                        "Clear category") {
                        PersonalFeatures.clearCacheCategory(category.name); render()
                    })
                })
        }
        val sections = listOf(
            section("Watch statistics",
                hbox(20.0,
                    metric(stats.trackedEpisodes.toString(), "Tracked episodes"),
                    metric(stats.completedEpisodes.toString(), "Completed episodes"),
                    metric(PersonalFeatures.formatDuration(stats.progressSeconds), "Estimated watch time"),
                    metric(stats.titlesActiveLast30Days.toString(), "Titles active (30d)")),
                monthlyChart, yearlyChart,
                row("Top genres", genreSummary),
                row("Top providers", topProviders),
                row("Longest series by known episode catalogue", longestSummary),
                row("Milestones", milestones),
                row("Data scope", "Watch-time charts accumulate playback progress locally from this update onward. Older history has an estimated fallback total; monthly/yearly charts do not invent past dates.")),
            section("Provider health monitor",
                row("Live provider performance", "Tracks average and P95 latency, failures and last activity. Three consecutive failures trigger a 2-minute cooldown. You can disable providers or change their priority; settings are saved locally."),
                VBox(8.0, *providerRows.toTypedArray())),
            section("Collections",
                row("Custom, franchise, actor, director, genre and theme groups", "Create manual collections or Smart filter collections. Smart filters support genre:Drama; actor:Name; director:Name; provider:Name; type:Movie; year:2024; title:keyword. Matching uses locally saved title metadata."),
                collectionControls, addControls,
                if (collectionRows.isEmpty()) row("No collections yet", "Create your first collection above.")
                else VBox(8.0, *collectionRows.toTypedArray())),
            section("Episode and release calendar",
                row("Newly detected episodes, next-up episodes and season premieres", "Calendar dates show when RoarStream first detected an episode, not a fabricated broadcast date. Official future air dates are shown only when a provider supplies them."),
                hbox(8.0, label("View", "muted"), calendarMode,
                    button(if (PersonalFeatures.newEpisodeNotifications) "Notifications: On" else "Notifications: Off", Icons.CHECK, "btn-ghost", "btn-small") {
                        PersonalFeatures.newEpisodeNotifications = !PersonalFeatures.newEpisodeNotifications
                        render()
                    }),
                calendarGrouped),
            section("Library health checker",
                row("${issues.size} issue(s) found", "Checks duplicates, missing artwork and metadata, incomplete episode identifiers, unusual progress and unreliable providers."),
                VBox(8.0, *healthRows.toTypedArray()),
                row("Manual metadata correction", "Select a saved title and correct its artwork, genres, actors, directors, release year and media type. These edits remain on this device."),
                hbox(8.0, selectedBookmark, metadataYear, metadataType, metadataPoster),
                hbox(8.0, metadataGenres),
                hbox(8.0, metadataActors),
                hbox(8.0, metadataDirectors),
                button("Save metadata corrections", Icons.CHECK, "btn-primary", "btn-small") {
                    val b = bookmarks.getOrNull(selectedBookmark.selectionModel.selectedIndex)
                    if (b == null) Toasts.show("Choose a saved title first") else {
                        val saved = PersonalFeatures.correctTitleMetadata(b.apiName, b.url, b.name, metadataPoster.text,
                            splitValues(metadataGenres.text), splitValues(metadataActors.text), splitValues(metadataDirectors.text),
                            metadataType.text.trim(), metadataYear.text.toIntOrNull())
                        Library.updateBookmarkMetadata(b.apiName, b.url, metadataPoster.text.takeIf { it.isNotBlank() })
                        Toasts.show(if (saved) "Metadata corrections saved" else "Couldn't save metadata")
                        render()
                    }
                }),
            section("Cache and storage manager",
                row("Temporary cache", "${humanBytes(cache.bytes)} across ${cache.files} files · configured limit ${PersonalFeatures.cacheLimitMb} MB · expiry ${PersonalFeatures.cacheExpiryDays} days"),
                row("Cache location", cache.path),
                row("Downloaded media (protected)", "${humanBytes(downloadBytes)} across ${downloadFiles.size} files · ${downloadsFolder.absolutePath}"),
                hbox(8.0, cacheLimit, cacheExpiry,
                    button("Save limits", Icons.CHECK, "btn-ghost", "btn-small") {
                        PersonalFeatures.cacheLimitMb = cacheLimit.text.toIntOrNull()?.coerceIn(128, 65536) ?: PersonalFeatures.cacheLimitMb
                        PersonalFeatures.cacheExpiryDays = cacheExpiry.text.toIntOrNull()?.coerceIn(1, 365) ?: PersonalFeatures.cacheExpiryDays
                        Toasts.show("Cache limits saved")
                        render()
                    }),
                hbox(8.0,
                    button("Open cache folder", Icons.FOLDER, "btn-ghost", "btn-small") { com.lagradost.cloudstream3.linux.Os.open(cache.path) },
                    button("Clean expired temporary files", Icons.REFRESH, "btn-ghost", "btn-small") {
                        val removed = PersonalFeatures.cleanupExpiredCache()
                        Toasts.show("Removed $removed expired cache file(s)")
                        render()
                    },
                    button("Trim to size limit", Icons.DELETE, "btn-ghost", "btn-small") {
                        Nav.window.showOverlay(ConfirmSheet("Trim temporary cache?",
                            "Oldest temporary cache files will be removed until the configured limit is met. Downloaded media is outside this cache and is never touched.",
                            "Trim cache") {
                            val removed = PersonalFeatures.trimCacheToLimit()
                            Toasts.show("Removed $removed old cache file(s) to meet the limit")
                            render()
                        })
                    }),
                VBox(8.0, *cacheRows.toTypedArray()),
                row("Downloads safety", "Downloaded media is stored separately from the temporary cache. Cache cleanup and size trimming never touch downloaded media.")),
            section("Playback diagnostics",
                row("Last recorded session", PersonalFeatures.playbackDiagnostics()),
                row("What is recorded", "Player engine, title, source name, resolution when available, and last error. This diagnostic snapshot stays on this device.")),
            section("Per-series playback preferences",
                row("Override audio, subtitle language and subtitle styling", "Leave any field at Default/blank to inherit the global Playback settings. Applies when the title is played again."),
                hbox(8.0, label("Series", "muted"), selectedSeries),
                hbox(8.0, label("Audio", "muted"), audioLanguage, label("Subtitles", "muted"), subtitleLanguage),
                hbox(8.0, label("Size", "muted"), subtitleSize, label("Colour", "muted"), subtitleColor,
                    label("Outline", "muted"), subtitleOutline, subtitleBackground),
                button("Save series preferences", Icons.CHECK, "btn-primary", "btn-small") {
                    val chosen = bookmarks.getOrNull(selectedSeries.selectionModel.selectedIndex)
                    if (chosen == null) Toasts.show("Choose a saved series first") else {
                        val size = subtitleSize.value?.takeIf { it != "Default" }.orEmpty()
                        val color = subtitleColor.text.trim().takeIf { it.isNotBlank() }.orEmpty()
                        val outline = subtitleOutline.text.toIntOrNull()?.coerceIn(0, 8)
                        PersonalFeatures.saveSeriesPreferences(chosen.apiName, chosen.url,
                            PersonalFeatures.SeriesPreferences(audioLanguage.text.trim(), subtitleLanguage.text.trim(),
                                size, color, outline, subtitleBackground.isSelected))
                        Toasts.show("Series preferences saved")
                    }
                }),
        )
        val index = when (focus) {
            "activity" -> 0
            "providers" -> 1
            "collections" -> 2
            "calendar" -> 3
            "health" -> 4
            "cache" -> 5
            "diagnostics" -> 6
            "playback" -> 7
            else -> -1
        }
        body.children.setAll(if (index in sections.indices) listOf(sections[index]) else sections)
    }

    private fun loadSeriesPreferences() {
        val b = Library.bookmarks().getOrNull(selectedSeries.selectionModel.selectedIndex) ?: return
        val key = "${b.apiName}\u0000${b.url}"
        if (key == activeSeriesKey) return
        activeSeriesKey = key
        val p = PersonalFeatures.seriesPreferences(b.apiName, b.url)
        audioLanguage.text = p.audioLanguage
        subtitleLanguage.text = p.subtitleLanguage
        subtitleSize.selectionModel.select(p.subtitleSize.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() } ?: "Default")
        subtitleColor.text = p.subtitleColor
        subtitleOutline.text = p.subtitleOutline?.toString().orEmpty()
        subtitleBackground.isSelected = p.subtitleBackground ?: com.lagradost.cloudstream3.linux.Settings.subtitleBackground
    }

    private fun loadMetadataEditor() {
        val b = Library.bookmarks().getOrNull(selectedBookmark.selectionModel.selectedIndex) ?: return
        val meta = PersonalFeatures.titleMetadata(b.apiName, b.url)
        metadataPoster.text = meta?.poster ?: b.posterUrl.orEmpty()
        metadataGenres.text = meta?.genres.orEmpty().joinToString(", ")
        metadataActors.text = meta?.actors.orEmpty().joinToString(", ")
        metadataDirectors.text = meta?.directors.orEmpty().joinToString(", ")
        metadataYear.text = meta?.year?.toString().orEmpty()
        metadataType.text = meta?.mediaType.orEmpty()
    }

    private fun splitValues(value: String): List<String> = value.split(",", ";").map { it.trim() }.filter { it.isNotBlank() }

    private fun barChart(title: String, values: Map<String, Double>): Node {
        val chart = BarChart(CategoryAxis(), NumberAxis()).apply {
            this.title = title
            setLegendVisible(false)
            prefHeight = 190.0
            setAnimated(false)
            categoryGap = 12.0
        }
        val series = XYChart.Series<String, Number>()
        values.forEach { (period, hours) -> series.data += XYChart.Data(period, hours) }
        chart.data.add(series)
        return chart
    }

    private fun metric(value: String, caption: String): Node = vbox(3.0,
        label(value, "h2"), label(caption, "muted", "small")).apply { styleClass += "card"; pad(12.0, 16.0) }

    private fun relative(at: Long): String = if (at <= 0) "never" else
        DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(at))

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> DecimalFormat("0.0").format(bytes / (1024.0 * 1024 * 1024)) + " GB"
        bytes >= 1024L * 1024 -> DecimalFormat("0.0").format(bytes / (1024.0 * 1024)) + " MB"
        bytes >= 1024 -> DecimalFormat("0").format(bytes / 1024.0) + " KB"
        else -> "$bytes B"
    }
}
