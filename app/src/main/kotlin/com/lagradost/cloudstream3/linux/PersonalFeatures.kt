package com.lagradost.cloudstream3.linux

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Local-only tools: provider timings, personal collections, library checks and per-title preferences. */
object PersonalFeatures {
    data class ProviderSample(
        val provider: String,
        val operation: String,
        val durationMs: Long,
        val success: Boolean,
        val error: String?,
        val at: Long,
    )
    data class CollectionEntry(val provider: String, val url: String, val title: String, val poster: String?)
    data class PersonalCollection(
        val id: String, val name: String, val entries: List<CollectionEntry>, val updatedAt: Long,
        val kind: String = "Custom", val description: String = "", val artwork: String = "", val smartFilter: String = "",
    )
    data class SeriesPreferences(
        val audioLanguage: String = "", val subtitleLanguage: String = "",
        val subtitleSize: String = "", val subtitleColor: String = "",
        val subtitleOutline: Int? = null, val subtitleBackground: Boolean? = null,
    )
    data class TitleMetadata(
        val provider: String, val url: String, val title: String, val poster: String? = null,
        val genres: List<String> = emptyList(), val actors: List<String> = emptyList(),
        val directors: List<String> = emptyList(), val mediaType: String = "", val year: Int? = null,
        val updatedAt: Long = System.currentTimeMillis(),
    )
    data class WatchSample(val position: Double, val at: Long)
    data class CacheCategory(val name: String, val path: String, val bytes: Long, val files: Int, val newestAt: Long, val oldestAt: Long)
    data class WatchStatistics(
        val trackedEpisodes: Int, val completedEpisodes: Int, val progressSeconds: Long,
        val titlesActiveLast30Days: Int, val topProviders: List<Map.Entry<String, Int>>,
        val monthlySeconds: Map<String, Long>, val yearlySeconds: Map<String, Long>,
        val topGenres: List<Map.Entry<String, Int>>, val longestSeries: List<Pair<String, Int>>,
        val milestones: List<String>,
    )
    data class LibraryIssue(val kind: String, val title: String, val detail: String)

    private val prefs get() = Platform.context.getSharedPreferences(Profiles.file("personal_features"), 0)

    var newEpisodeNotifications: Boolean
        get() = prefs.getBoolean("notify_new_episodes", true)
        set(value) { prefs.edit().putBoolean("notify_new_episodes", value).apply() }

    /** First-run badges are profile-local and disappear permanently after the feature is opened. */
    fun isFeatureNew(key: String): Boolean = prefs.getBoolean("new_badge_${key}", true)
    fun markFeatureSeen(key: String) {
        if (key.isNotBlank()) prefs.edit().putBoolean("new_badge_${key}", false).apply()
    }
    private val samples = java.util.concurrent.CopyOnWriteArrayList<ProviderSample>()
    private val latestPlayback = java.util.concurrent.atomic.AtomicReference("No playback session recorded")
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val providerCooldowns = ConcurrentHashMap<String, Long>()
    @Volatile private var cachedProviderPreferences: Map<String, ProviderPreference>? = null
    private var activeProfileKey: String? = null
    private var successfulSamplesSincePersist = 0

    init { ensureProfileLoaded() }

    @Synchronized private fun ensureProfileLoaded() {
        val key = Profiles.file("personal_features")
        if (activeProfileKey == key) return
        samples.clear()
        providerCooldowns.clear()
        cachedProviderPreferences = null
        successfulSamplesSincePersist = 0
        latestPlayback.set(prefs.getString("last_playback", "No playback session recorded") ?: "No playback session recorded")
        runCatching {
            val saved = mapper.readValue<List<ProviderSample>>(prefs.getString("provider_samples", "[]") ?: "[]")
            samples.addAll(saved.takeLast(500))
            samples.groupBy { it.provider }.forEach { (provider, rows) ->
                val recent = rows.takeLast(3)
                val cooldownUntil = (recent.lastOrNull()?.at ?: 0L) + PROVIDER_COOLDOWN_MS
                if (recent.size == 3 && recent.all { !it.success } && cooldownUntil > System.currentTimeMillis()) {
                    providerCooldowns[provider] = cooldownUntil
                }
            }
        }
        activeProfileKey = key
    }

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    @Synchronized fun recordProvider(provider: String, operation: String, durationMs: Long, success: Boolean, error: String? = null) {
        ensureProfileLoaded()
        val now = System.currentTimeMillis()
        val safeError = error?.lowercase()?.let { message ->
            when {
                "timeout" in message || "timed out" in message -> "timeout"
                "403" in message -> "HTTP 403"
                "404" in message -> "HTTP 404"
                "429" in message -> "rate limited"
                "401" in message -> "HTTP 401"
                "5xx" in message || "500" in message || "502" in message || "503" in message -> "server error"
                "cancellation" in message -> "cancelled"
                else -> "request failed"
            }
        }
        samples += ProviderSample(provider, operation, durationMs.coerceAtLeast(0), success, safeError, now)
        while (samples.size > 500) samples.removeAt(0)
        if (success) providerCooldowns.remove(provider) else {
            val recentFailures = samples.filter { it.provider.equals(provider, true) }.takeLast(3)
            if (recentFailures.size == 3 && recentFailures.all { !it.success }) {
                providerCooldowns[provider] = now + PROVIDER_COOLDOWN_MS
            }
        }
        // Avoid serializing the whole history on every successful request; persist failures
        // immediately and successful samples in small batches to keep provider calls light.
        if (!success) successfulSamplesSincePersist = 0 else successfulSamplesSincePersist++
        if (!success || successfulSamplesSincePersist >= 5) {
            successfulSamplesSincePersist = 0
            prefs.edit().putString("provider_samples", mapper.writeValueAsString(samples.toList())).apply()
            listeners.forEach { runCatching(it) }
        }
    }

    private const val PROVIDER_COOLDOWN_MS = 120_000L

    data class ProviderPreference(val enabled: Boolean = true, val priority: Int = 0)

    private fun providerPreferences(): Map<String, ProviderPreference> {
        ensureProfileLoaded()
        return cachedProviderPreferences ?: runCatching {
            mapper.readValue<Map<String, ProviderPreference>>(prefs.getString("provider_preferences", "{}") ?: "{}")
        }.getOrDefault(emptyMap()).also { cachedProviderPreferences = it }
    }

    fun isProviderEnabled(name: String): Boolean = providerPreferences()[name]?.enabled ?: true
    fun providerPriority(name: String): Int = providerPreferences()[name]?.priority ?: 0
    fun isProviderCoolingDown(name: String): Boolean {
        ensureProfileLoaded()
        return (providerCooldowns[name] ?: 0L) > System.currentTimeMillis()
    }
    fun providerCooldownRemaining(name: String): Long {
        ensureProfileLoaded()
        return ((providerCooldowns[name] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
    }
    fun isProviderAvailable(name: String): Boolean = isProviderEnabled(name) && !isProviderCoolingDown(name)

    @Synchronized fun setProviderEnabled(name: String, enabled: Boolean) {
        val values = providerPreferences().toMutableMap()
        values[name] = (values[name] ?: ProviderPreference()).copy(enabled = enabled)
        cachedProviderPreferences = values
        prefs.edit().putString("provider_preferences", mapper.writeValueAsString(values)).apply()
        listeners.forEach { runCatching(it) }
    }

    @Synchronized fun changeProviderPriority(name: String, delta: Int) {
        val values = providerPreferences().toMutableMap()
        val current = values[name] ?: ProviderPreference()
        values[name] = current.copy(priority = (current.priority + delta).coerceIn(-100, 100))
        cachedProviderPreferences = values
        prefs.edit().putString("provider_preferences", mapper.writeValueAsString(values)).apply()
        listeners.forEach { runCatching(it) }
    }

    fun providerSamples(): List<ProviderSample> {
        ensureProfileLoaded()
        return samples.toList()
    }
    fun providerSummary(): List<ProviderSummary> {
        ensureProfileLoaded()
        return samples.groupBy { it.provider }.map { (name, rows) ->
        val times = rows.map { it.durationMs }.sorted()
        ProviderSummary(name, rows.size, rows.count { it.success }, rows.count { !it.success },
            times.average().toLong(), times.getOrNull((times.size * 0.95).toInt().coerceAtMost(times.lastIndex)) ?: 0L,
            rows.maxOfOrNull { it.at } ?: 0L, rows.filter { it.success }.maxOfOrNull { it.at })
    }.sortedWith(compareBy<ProviderSummary> { it.failures }.thenByDescending { it.averageMs })
    }

    data class ProviderSummary(val name: String, val requests: Int, val successes: Int, val failures: Int,
        val averageMs: Long, val p95Ms: Long, val lastAt: Long, val lastSuccessAt: Long?)

    fun recordPlayback(engine: String, title: String, source: String, resolution: String = "Unknown", error: String? = null) {
        ensureProfileLoaded()
        latestPlayback.set(listOf("Title: $title", "Engine: $engine", "Source: $source", "Resolution: $resolution",
            "Last error: ${error ?: "None"}", "Recorded: ${java.time.Instant.now()}").joinToString("\n"))
        prefs.edit().putString("last_playback", latestPlayback.get()).apply()
        listeners.forEach { runCatching(it) }
    }
    fun playbackDiagnostics(): String { ensureProfileLoaded(); return latestPlayback.get() }

    private fun collections(): List<PersonalCollection> = runCatching {
        mapper.readValue<List<PersonalCollection>>(prefs.getString("collections", "[]") ?: "[]")
    }.getOrDefault(emptyList())

    fun collectionsSnapshot(): List<PersonalCollection> = collections()
    @Synchronized fun createCollection(name: String): Boolean = createCollection(name, "Custom", "", "", "")

    @Synchronized fun createCollection(name: String, kind: String, description: String, artwork: String, smartFilter: String): Boolean {
        val clean = name.trim().take(60)
        if (clean.isBlank() || collections().any { it.name.equals(clean, true) }) return false
        val allowed = setOf("Custom", "Franchise", "Actor", "Director", "Genre", "Theme", "Smart filter")
        val item = PersonalCollection(java.util.UUID.randomUUID().toString(), clean, emptyList(), System.currentTimeMillis(),
            kind.takeIf { it in allowed } ?: "Custom", description.trim().take(500), artwork.trim().take(1000), smartFilter.trim().take(240))
        saveCollections(collections() + item)
        return true
    }

    @Synchronized fun updateCollection(id: String, name: String, kind: String, description: String, artwork: String, smartFilter: String): Boolean {
        val clean = name.trim().take(60)
        if (clean.isBlank()) return false
        val all = collections()
        if (all.any { it.id != id && it.name.equals(clean, true) } || all.none { it.id == id }) return false
        saveCollections(all.map { if (it.id == id) it.copy(name = clean, description = description.trim().take(500),
            kind = kind.takeIf { value -> value in setOf("Custom", "Franchise", "Actor", "Director", "Genre", "Theme", "Smart filter") } ?: it.kind,
            artwork = artwork.trim().take(1000), smartFilter = smartFilter.trim().take(240), updatedAt = System.currentTimeMillis()) else it })
        return true
    }

    fun collectionEntries(collection: PersonalCollection): List<CollectionEntry> {
        if (collection.kind != "Smart filter" && collection.smartFilter.isBlank()) return collection.entries
        val filters = collection.smartFilter.split(";", ",").map { it.trim() }.filter { it.isNotBlank() }
        if (filters.isEmpty()) return collection.entries
        val matched = Library.bookmarks().map { CollectionEntry(it.apiName, it.url, it.name, it.posterUrl) }.filter { entry ->
            val meta = titleMetadata(entry.provider, entry.url)
            filters.all { token ->
                val key = token.substringBefore(':').trim().lowercase()
                val value = token.substringAfter(':', token).trim()
                when (key) {
                    "genre", "tag" -> meta?.genres.orEmpty().any { it.contains(value, true) }
                    "actor" -> meta?.actors.orEmpty().any { it.contains(value, true) }
                    "director" -> meta?.directors.orEmpty().any { it.contains(value, true) }
                    "provider" -> entry.provider.contains(value, true)
                    "type" -> meta?.mediaType?.contains(value, true) == true
                    "year" -> meta?.year?.toString() == value
                    "title", "keyword" -> entry.title.contains(value, true) || meta?.genres.orEmpty().any { it.contains(value, true) }
                    else -> entry.title.contains(token, true) || entry.provider.contains(token, true)
                }
            }
        }
        return (collection.entries + matched).distinctBy { it.provider to it.url }
    }
    @Synchronized fun deleteCollection(id: String) = saveCollections(collections().filterNot { it.id == id })
    @Synchronized fun addToCollection(id: String, entry: CollectionEntry): Boolean {
        val list = collections().toMutableList()
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return false
        val old = list[i]
        if (old.entries.any { it.provider == entry.provider && it.url == entry.url }) return false
        list[i] = old.copy(entries = old.entries + entry, updatedAt = System.currentTimeMillis())
        saveCollections(list)
        return true
    }
    @Synchronized fun removeFromCollection(id: String, provider: String, url: String) {
        saveCollections(collections().map { c -> if (c.id == id) c.copy(entries = c.entries.filterNot { it.provider == provider && it.url == url }, updatedAt = System.currentTimeMillis()) else c })
    }
    private fun saveCollections(value: List<PersonalCollection>) { prefs.edit().putString("collections", mapper.writeValueAsString(value)).apply() }

    private fun seriesKey(provider: String, url: String) =
        "series:" + java.security.MessageDigest.getInstance("SHA-256").digest("$provider\u0000$url".toByteArray())
            .joinToString("") { "%02x".format(it) }
    fun seriesPreferences(provider: String, url: String): SeriesPreferences = runCatching {
        mapper.readValue<SeriesPreferences>(prefs.getString(seriesKey(provider, url), "{}") ?: "{}")
    }.getOrDefault(SeriesPreferences())
    fun saveSeriesPreferences(provider: String, url: String, value: SeriesPreferences) {
        prefs.edit().putString(seriesKey(provider, url), mapper.writeValueAsString(value)).apply()
        listeners.forEach { runCatching(it) }
    }

    private fun metadataKey(provider: String, url: String) = seriesKey("metadata:$provider", url)
    private fun metadataMap(): MutableMap<String, TitleMetadata> = runCatching {
        mapper.readValue<Map<String, TitleMetadata>>(prefs.getString("title_metadata", "{}") ?: "{}").toMutableMap()
    }.getOrDefault(mutableMapOf())
    fun titleMetadata(provider: String, url: String): TitleMetadata? = metadataMap()[metadataKey(provider, url)]

    fun recordTitleMetadata(provider: String, url: String, title: String, poster: String?, genres: List<String>, actors: List<String>, mediaType: String, year: Int?) {
        val all = metadataMap()
        val key = metadataKey(provider, url)
        val old = all[key]
        all[key] = TitleMetadata(provider, url, title, poster?.takeIf { it.isNotBlank() } ?: old?.poster,
            (genres + old?.genres.orEmpty()).map { it.trim() }.filter { it.isNotBlank() }.distinct().take(40),
            (actors + old?.actors.orEmpty()).map { it.trim() }.filter { it.isNotBlank() }.distinct().take(60),
            old?.directors.orEmpty(), mediaType.ifBlank { old?.mediaType.orEmpty() }, year ?: old?.year, System.currentTimeMillis())
        prefs.edit().putString("title_metadata", mapper.writeValueAsString(all)).apply()
        Library.updateBookmarkMetadata(provider, url, all[key]?.poster)
        listeners.forEach { runCatching(it) }
    }

    fun correctTitleMetadata(provider: String, url: String, title: String, poster: String?, genres: List<String>, actors: List<String>, directors: List<String>, mediaType: String, year: Int?): Boolean {
        val key = metadataKey(provider, url)
        val all = metadataMap()
        val old = all[key]
        all[key] = TitleMetadata(provider, url, title.ifBlank { old?.title ?: title }, poster?.trim()?.takeIf { it.isNotBlank() } ?: old?.poster,
            genres.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(40),
            actors.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(60),
            directors.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(30),
            mediaType.ifBlank { old?.mediaType.orEmpty() }, year ?: old?.year, System.currentTimeMillis())
        prefs.edit().putString("title_metadata", mapper.writeValueAsString(all)).apply()
        listeners.forEach { runCatching(it) }
        return true
    }

    @Synchronized fun recordWatchProgress(entry: WatchEntry) {
        val now = System.currentTimeMillis()
        val key = "${entry.apiName}|${entry.episodeData}"
        val samplesMap = runCatching { mapper.readValue<Map<String, WatchSample>>(prefs.getString("watch_samples", "{}") ?: "{}").toMutableMap() }.getOrDefault(mutableMapOf())
        val previous = samplesMap[key]
        if (previous != null && entry.position >= previous.position) {
            val elapsed = ((now - previous.at) / 1000).coerceIn(0L, 60L)
            val delta = (entry.position - previous.position).toLong().coerceAtLeast(0L).coerceAtMost((elapsed * 2L + 3L).coerceAtMost(60L))
            if (delta > 0) {
                val daily = runCatching { mapper.readValue<Map<String, Long>>(prefs.getString("watch_daily", "{}") ?: "{}").toMutableMap() }.getOrDefault(mutableMapOf())
                val day = java.time.LocalDate.now().toString()
                daily[day] = (daily[day] ?: 0L) + delta
                prefs.edit().putString("watch_daily", mapper.writeValueAsString(daily)).apply()
            }
        }
        samplesMap[key] = WatchSample(entry.position, now)
        while (samplesMap.size > 1200) samplesMap.remove(samplesMap.minByOrNull { it.value.at }?.key)
        prefs.edit().putString("watch_samples", mapper.writeValueAsString(samplesMap)).apply()
    }

    fun watchStatistics(): WatchStatistics {
        val history = Library.history()
        val progress = Library.progressSnapshot().values
        val now = System.currentTimeMillis()
        val month = history.count { now >= it.updatedAt && now - it.updatedAt <= 30L * 24 * 60 * 60 * 1000 }
        val providers = history.groupingBy { it.apiName }.eachCount().entries.sortedByDescending { it.value }.take(5)
        val completed = progress.count { it.duration > 0 && it.position / it.duration >= Library.WATCHED_AT }
        val daily = runCatching { mapper.readValue<Map<String, Long>>(prefs.getString("watch_daily", "{}") ?: "{}") }.getOrDefault(emptyMap())
        val monthly = daily.entries.groupBy { it.key.take(7) }.mapValues { (_, rows) -> rows.sumOf { it.value } }.toSortedMap()
        val yearly = daily.entries.groupBy { it.key.take(4) }.mapValues { (_, rows) -> rows.sumOf { it.value } }.toSortedMap()
        val fallback = progress.sumOf { it.position.coerceIn(0.0, it.duration.coerceAtLeast(0.0)) }.toLong()
        val totalSeconds = maxOf(daily.values.sum(), fallback)
        val genres = history.flatMap { entry -> titleMetadata(entry.apiName, entry.url)?.genres.orEmpty().map { it.lowercase() } }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(8)
        val longest = Library.episodeCatalogsSnapshot().groupBy { it.title }.map { (title, catalogs) ->
            title to (catalogs.maxOfOrNull { it.episodes.size } ?: 0)
        }.sortedByDescending { it.second }.take(5)
        val milestones = mutableListOf<String>()
        listOf(1, 10, 25, 50, 100, 250, 500).filter { completed >= it }.forEach { milestones += "$it episodes completed" }
        listOf(1, 10, 25, 50, 100, 250).filter { totalSeconds >= it * 3600L }.forEach { milestones += "$it hours watched" }
        return WatchStatistics(progress.size, completed, totalSeconds, month, providers, monthly, yearly, genres, longest, milestones)
    }
    fun checkLibrary(): List<LibraryIssue> {
        val issues = mutableListOf<LibraryIssue>()
        val bookmarks = Library.bookmarks()
        bookmarks.groupBy { it.name.trim().lowercase() }.filterValues { it.size > 1 }.forEach { (_, rows) ->
            issues += LibraryIssue("Duplicate saved title", rows.first().name,
                "${rows.size} saved entries across providers: ${rows.joinToString { it.apiName }}")
        }
        bookmarks.forEach { bookmark ->
            val meta = titleMetadata(bookmark.apiName, bookmark.url)
            if (bookmark.posterUrl.isNullOrBlank() && meta?.poster.isNullOrBlank()) {
                issues += LibraryIssue("Missing artwork", bookmark.name, "No poster URL is saved for ${bookmark.apiName}")
            }
            if (meta == null) {
                issues += LibraryIssue("Missing metadata", bookmark.name, "Open this title's details to fetch metadata, or use Manual metadata correction below")
            } else {
                if (meta.genres.isEmpty()) issues += LibraryIssue("Missing genres", bookmark.name, "No genres are saved")
                if (meta.year == null) issues += LibraryIssue("Missing release year", bookmark.name, "No release year is saved")
                if (meta.mediaType.isBlank()) issues += LibraryIssue("Missing media type", bookmark.name, "No movie/series type is saved")
            }
        }
        val history = Library.history()
        history.filter { it.duration <= 0 || it.position < 0 || it.position > it.duration + 60 }.forEach {
            issues += LibraryIssue("Progress data", it.name, "Unusual playback position/duration; review this history entry")
        }
        history.groupBy { it.apiName to it.url }.filterValues { it.size > 1 }.forEach { (key, rows) ->
            issues += LibraryIssue("Duplicate history", rows.first().name, "${rows.size} history records for ${key.first}")
        }
        Library.episodeCatalogsSnapshot().forEach { catalog ->
            val duplicateKeys = catalog.episodes.groupBy { it.key }.filterValues { it.size > 1 }
            if (duplicateKeys.isNotEmpty()) issues += LibraryIssue("Duplicate episodes", catalog.title,
                "${duplicateKeys.size} duplicate episode identifier(s) in ${catalog.provider}'s catalogue")
            val unnumbered = catalog.episodes.count { it.season == null || it.episode == null }
            if (unnumbered > 0) issues += LibraryIssue("Incomplete episode metadata", catalog.title,
                "${unnumbered} episode(s) have no season/episode number in ${catalog.provider}'s catalogue")
        }
        providerSummary().filter { it.requests >= 3 && it.failures * 2 >= it.requests }.forEach {
            issues += LibraryIssue("Unreliable provider", it.name, "${it.failures} of ${it.requests} recent requests failed; last success ${it.lastSuccessAt?.let(::relativeTime) ?: "not recorded"}")
        }
        return issues.distinctBy { "${it.kind}|${it.title}|${it.detail}" }
    }

    private fun relativeTime(at: Long): String = if (at <= 0) "never" else
        java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.ofEpochMilli(at))

    data class CacheReport(val path: String, val bytes: Long, val files: Int)
    var cacheLimitMb: Int
        get() = prefs.getInt("cache_limit_mb", 2048).coerceIn(128, 65536)
        set(value) { prefs.edit().putInt("cache_limit_mb", value.coerceIn(128, 65536)).apply() }
    var cacheExpiryDays: Int
        get() = prefs.getInt("cache_expiry_days", 30).coerceIn(1, 365)
        set(value) { prefs.edit().putInt("cache_expiry_days", value.coerceIn(1, 365)).apply() }

    private fun cacheRoot() = File(AppDirs.data, "cache").canonicalFile
    private fun isInsideCache(file: File): Boolean = runCatching { file.canonicalFile.toPath().startsWith(cacheRoot().toPath()) }.getOrDefault(false)
    fun cacheCategories(): List<CacheCategory> {
        val root = cacheRoot()
        if (!root.exists()) return emptyList()
        val children = root.listFiles().orEmpty().filter { isInsideCache(it) }.sortedBy { it.name.lowercase() }
        val dirs = children.filter { it.isDirectory }
        val files = children.filter { it.isFile }
        val groups = dirs.map { it.name to it } + (if (files.isNotEmpty()) listOf("Other" to root) else emptyList())
        return groups.map { (name, dir) ->
            val actual = if (name == "Other") files else dir.walkTopDown().filter { it.isFile && isInsideCache(it) }.toList()
            CacheCategory(name, if (name == "Other") root.absolutePath else dir.absolutePath,
                actual.sumOf { it.length() }, actual.size, actual.maxOfOrNull { it.lastModified() } ?: 0L,
                actual.minOfOrNull { it.lastModified() } ?: 0L)
        }
    }
    fun cacheReport(): CacheReport {
        val categories = cacheCategories()
        return CacheReport(cacheRoot().absolutePath, categories.sumOf { it.bytes }, categories.sumOf { it.files })
    }
    private fun deleteCacheTree(file: File) {
        if (!isInsideCache(file)) return
        if (file.isDirectory) file.listFiles().orEmpty().forEach { child -> deleteCacheTree(child) }
        file.delete()
    }

    fun clearCacheCategory(name: String): CacheReport {
        val root = cacheRoot()
        val target = if (name == "Other") root else File(root, name)
        if (!target.exists() || !isInsideCache(target) || (name != "Other" && target.canonicalFile.parentFile != root)) return cacheReport()
        if (name == "Other") target.listFiles().orEmpty().filter { it.isFile && isInsideCache(it) }.forEach { it.delete() }
        else deleteCacheTree(target)
        return cacheReport()
    }
    fun cleanupExpiredCache(days: Int = cacheExpiryDays): Int {
        val root = cacheRoot()
        if (!root.exists()) return 0
        val cutoff = System.currentTimeMillis() - days.coerceIn(1, 365).toLong() * 24 * 60 * 60 * 1000
        var removed = 0
        root.walkBottomUp().filter { it.isFile && isInsideCache(it) && it.lastModified() in 1..cutoff }.forEach {
            if (it.delete()) removed++
        }
        root.walkBottomUp().filter { it.isDirectory && it != root && isInsideCache(it) }.forEach {
            if (it.list().isNullOrEmpty()) it.delete()
        }
        return removed
    }
    fun trimCacheToLimit(): Int {
        val root = cacheRoot()
        if (!root.exists()) return 0
        val files = root.walkTopDown().filter { it.isFile && isInsideCache(it) }.sortedBy { it.lastModified() }.toList()
        var bytes = files.sumOf { it.length() }
        val limit = cacheLimitMb.toLong() * 1024L * 1024L
        var removed = 0
        for (file in files) {
            if (bytes <= limit) break
            val size = file.length()
            if (file.delete()) { bytes -= size; removed++ }
        }
        return removed
    }
    fun clearTemporaryCache(): CacheReport {
        cacheCategories().forEach { clearCacheCategory(it.name) }
        return cacheReport()
    }

    fun formatDuration(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }
}
