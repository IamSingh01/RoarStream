package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Discover feed for the Search page: popular, new and genre shelves from Cinemeta
 * (no API key needed) plus a small natural-language "Ask" matcher that turns a plain
 * request like "something funny for the family" into a Cinemeta catalog query.
 * Clicking a card runs the title through the installed extensions.
 */
object Discover {
    data class Hit(val name: String, val poster: String?, val type: String, val rating: String?)

    data class Plan(val type: String, val catalogId: String, val genre: String?, val label: String)

    private const val BASE = "https://v3-cinemeta.strem.io"
    private val cache = ConcurrentHashMap<String, Pair<Long, List<Hit>>>()
    private const val CACHE_MS = 30 * 60 * 1000
    private const val DISK_TTL_MS = 12 * 60 * 60 * 1000
    private val diskFile by lazy { java.io.File(com.lagradost.cloudstream3.linux.AppDirs.data, "cache/discover-cache.json").apply { parentFile?.mkdirs() } }
    private val diskLoaded = java.util.concurrent.atomic.AtomicBoolean(false)

    @Synchronized
    private fun loadDisk() {
        if (!diskLoaded.compareAndSet(false, true)) return
        runCatching {
            if (!diskFile.isFile) return@runCatching
            val root = JSONObject(diskFile.readText())
            val now = System.currentTimeMillis()
            root.keys().forEach { key ->
                val obj = root.optJSONObject(key) ?: return@forEach
                val at = obj.optLong("at")
                if (now - at > DISK_TTL_MS) return@forEach
                val array = obj.optJSONArray("hits") ?: return@forEach
                val hits = (0 until array.length()).mapNotNull { i ->
                    val h = array.optJSONObject(i) ?: return@mapNotNull null
                    Hit(h.optString("name"), h.optString("poster").takeIf { it.isNotBlank() && it != "null" }, h.optString("type"), h.optString("rating").takeIf { it.isNotBlank() && it != "null" })
                }
                if (hits.isNotEmpty()) cache[key] = at to hits
            }
        }
    }

    @Synchronized
    private fun saveDisk() {
        runCatching {
            val root = JSONObject()
            cache.forEach { (key, value) ->
                val (at, hits) = value
                val arr = org.json.JSONArray()
                hits.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("name", h.name); put("poster", h.poster ?: ""); put("type", h.type); put("rating", h.rating ?: "")
                    })
                }
                root.put(key, JSONObject().apply { put("at", at); put("hits", arr) })
            }
            diskFile.writeText(root.toString())
        }
    }

    val genres = listOf(
        "Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama",
        "Family", "Fantasy", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller",
    )

    suspend fun catalog(type: String, catalogId: String, genre: String? = null): List<Hit> {
        val key = "$type/$catalogId/${genre.orEmpty()}"
        loadDisk()
        cache[key]?.let { (at, hits) -> if (System.currentTimeMillis() - at < CACHE_MS) return hits }
        val hits = withContext(Dispatchers.IO) {
            val suffix = genre?.takeIf { it.isNotBlank() }?.let { "/genre=" + URLEncoder.encode(it, "UTF-8").replace("+", "%20") }.orEmpty()
            val url = "$BASE/catalog/$type/$catalogId$suffix.json"
            runCatching {
                val request = Request.Builder().url(url)
                    .header("User-Agent", com.lagradost.cloudstream3.USER_AGENT).build()
                Network.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use emptyList<Hit>()
                    val metas = JSONObject(response.body!!.string()).optJSONArray("metas") ?: return@use emptyList()
                    (0 until metas.length()).mapNotNull { i ->
                        val meta = metas.optJSONObject(i) ?: return@mapNotNull null
                        val name = meta.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val poster = meta.optString("poster").takeIf { it.isNotBlank() && it != "null" }
                        val rating = meta.optString("imdbRating").takeIf { it.isNotBlank() && it != "null" }
                        Hit(name, poster, type, rating)
                    }.distinctBy { it.name }.take(22)
                }
            }.getOrDefault(emptyList())
        }
        if (hits.isNotEmpty()) {
            cache[key] = System.currentTimeMillis() to hits
            saveDisk()
        } else {
            // Network failed: fall back to the last saved copy if it is still valid.
            cache[key]?.let { return it.second }
        }
        return hits
    }

    private val genreWords = listOf(
        "comedy" to listOf("funny", "comedy", "comedies", "hilarious", "laugh", "sitcom", "light-hearted"),
        "action" to listOf("action", "fight", "explosion", "superhero", "adrenaline"),
        "horror" to listOf("horror", "scary", "spooky", "ghost", "zombie", "frightening"),
        "romance" to listOf("romance", "romantic", "love", "date night", "rom-com"),
        "sci-fi" to listOf("sci-fi", "scifi", "science fiction", "space", "alien", "futuristic", "dystopian", "robot"),
        "family" to listOf("family", "kids", "children", "kid-friendly", "disney"),
        "fantasy" to listOf("fantasy", "magic", "magical", "dragon", "fairy"),
        "crime" to listOf("crime", "gangster", "heist", "detective", "murder", "police"),
        "thriller" to listOf("thriller", "suspense", "tense", "mind-bending"),
        "animation" to listOf("animated", "animation", "cartoon"),
        "documentary" to listOf("documentary", "true story", "real life", "biopic"),
        "adventure" to listOf("adventure", "journey", "quest", "treasure"),
        "drama" to listOf("drama", "emotional", "tearjerker"),
        "mystery" to listOf("mystery", "whodunit", "puzzle"),
        "war" to listOf("war", "ww2", "battle"),
        "western" to listOf("western", "cowboy", "wild west"),
    )

    /** Maps a plain request to a Cinemeta catalog query. Unknown prompts still get top picks. */
    fun ask(prompt: String): Plan {
        val text = prompt.lowercase()
        val type = if (Regex("\\b(series|shows?|tv|episodes?|anime|sitcom)\\b").containsMatchIn(text)) "series" else "movie"
        val typeLabel = if (type == "series") "series" else "movies"
        val year = Regex("\\b(19\\d{2}|20\\d{2})\\b").find(text)?.value
        if (year != null) return Plan(type, "year", year, "$typeLabel from $year")
        if (Regex("\\b(new|latest|recent|fresh|this year|brand new)\\b").containsMatchIn(text)) {
            val current = java.time.Year.now().value
            return Plan(type, "year", current.toString(), "New $typeLabel ($current)")
        }
        val genre = genreWords.firstOrNull { (_, words) -> words.any { text.contains(it) } }?.first
        val label = buildString {
            append("Ask: ")
            append(prompt.trim().take(60))
        }
        return Plan(type, "top", genre?.let(::canonicalGenre), label)
    }

    private fun canonicalGenre(word: String): String = when (word) {
        "sci-fi" -> "Sci-Fi"
        else -> genres.firstOrNull { it.equals(word, ignoreCase = true) } ?: word.replaceFirstChar { it.uppercase() }
    }
}
