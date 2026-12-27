package com.lagradost.cloudstream3.linux

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TorrentSearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.mapper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Small persistent cache of provider Home responses.
 *
 * The cache is profile-scoped and is only a first-paint optimization: cached cards are
 * shown immediately, then the extension is queried and the cache is replaced by fresh data.
 * A stale entry is never treated as authoritative.
 */
object HomeCache {
    data class SnapshotEntry(val provider: String, val section: String, val order: Int, val response: HomePageResponse)

    private const val PREFIX = "home_cache:"
    private const val ORDER_KEY = "home_cache_order"
    private const val MAX_ENTRIES = 80
    private const val MAX_RESPONSE_BYTES = 1_500_000L
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val REFRESH_AFTER_MS = 15L * 60 * 1000

    // SearchResponse is an interface. The normal application mapper deliberately does not
    // enable global polymorphic typing, so a HomePageResponse cannot be read back from JSON.
    // Keep the type metadata scoped to this local cache rather than changing app-wide JSON.
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "@homeCacheType")
    private abstract class SearchResponseCacheType

    private val cacheMapper: ObjectMapper by lazy {
        jacksonObjectMapper()
            .addMixIn(SearchResponse::class.java, SearchResponseCacheType::class.java)
            .registerSubtypes(
                AnimeSearchResponse::class.java,
                MovieSearchResponse::class.java,
                TvSeriesSearchResponse::class.java,
                LiveSearchResponse::class.java,
                TorrentSearchResponse::class.java,
            )
    }

    private val prefs get() = Platform.context.getSharedPreferences(Profiles.file("home_cache"), 0)

    private fun key(provider: String, section: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("$provider\u0000$section".toByteArray(Charsets.UTF_8))
        return PREFIX + bytes.joinToString("") { "%02x".format(it) }
    }

    private fun order(): MutableList<String> = runCatching {
        val raw = prefs.getString(ORDER_KEY, null) ?: return@runCatching mutableListOf()
        JSONArray(raw).let { json -> MutableList(json.length()) { json.getString(it) } }
    }.getOrDefault(mutableListOf())

    /** A cached catalog stays usable for seven days, but only needs a network refresh every 15 minutes. */
    fun needsRefresh(provider: String, section: String): Boolean {
        val cacheKey = key(provider, section)
        val savedAt = prefs.getLong("$cacheKey:at", 0L)
        return savedAt <= 0L || prefs.getString(cacheKey, null) == null ||
            System.currentTimeMillis() - savedAt > REFRESH_AFTER_MS
    }

    /** Cached response for a provider/catalog, if it is still within the seven-day window. */
    fun get(provider: String, section: String): HomePageResponse? {
        val cacheKey = key(provider, section)
        val savedAt = prefs.getLong("$cacheKey:at", 0L)
        if (savedAt <= 0L || System.currentTimeMillis() - savedAt > MAX_AGE_MS) {
            prefs.edit().remove(cacheKey).remove("$cacheKey:at").remove("$cacheKey:meta").apply()
            return null
        }
        val raw = prefs.getString(cacheKey, null) ?: return null
        return runCatching<HomePageResponse> { cacheMapper.readValue<HomePageResponse>(raw) }
            .onFailure {
                System.err.println("W/home-cache: discarding incompatible cache for $provider / $section: ${it.javaClass.simpleName}: ${it.message?.take(240)}")
                // Remove corrupt/old-format entries so they are not retried and logged
                // on every Home visit. The live provider request will repopulate the shelf.
                val keys = order().apply { remove(cacheKey) }
                prefs.edit().remove(cacheKey).remove("$cacheKey:at").remove("$cacheKey:meta")
                    .putString(ORDER_KEY, JSONArray(keys).toString()).commit()
            }
            .getOrNull()
    }

    /** Read the previous Home snapshot before extensions have registered. */
    fun snapshot(providerFilter: String? = null): List<SnapshotEntry> = order().mapNotNull { cacheKey ->
        runCatching {
            val meta = prefs.getString("$cacheKey:meta", null)?.let(::JSONObject) ?: return@runCatching null
            val provider = meta.getString("provider")
            // Don't deserialize every extension's cached feed when one source is selected.
            if (!providerFilter.isNullOrBlank() && providerFilter != "__feed__" && provider != providerFilter) {
                return@runCatching null
            }
            val section = meta.getString("section")
            val response = get(provider, section) ?: return@runCatching null
            SnapshotEntry(provider, section, meta.optInt("order"), response)
        }.getOrNull()
    }.sortedBy { it.order }

    /** Store a successful provider response; never replace a good cache with an empty result. */
    fun put(provider: String, section: String, order: Int, response: HomePageResponse) {
        runCatching {
            val raw = cacheMapper.writeValueAsString(response)
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) return
            // SearchResponse is an abstract provider model. Only persist a response when
            // this mapper can deserialize it again; otherwise it becomes a broken cache
            // entry that is discarded on every subsequent startup.
            runCatching<HomePageResponse> { cacheMapper.readValue<HomePageResponse>(raw) }.onFailure {
                System.err.println("W/home-cache: skipping non-round-trippable response for $provider / $section: ${it.javaClass.simpleName}: ${it.message?.take(240)}")
            }.getOrElse { return }
            if (response.items.isEmpty() || response.items.all { it.list.isEmpty() }) return
            val cacheKey = key(provider, section)
            val keys = order().apply {
                remove(cacheKey)
                add(cacheKey)
            }
            val editor = prefs.edit()
                .putString(cacheKey, raw)
                .putLong("$cacheKey:at", System.currentTimeMillis())
                .putString("$cacheKey:meta", JSONObject().put("provider", provider).put("section", section).put("order", order).toString())
            while (keys.size > MAX_ENTRIES) {
                val expired = keys.removeAt(0)
                editor.remove(expired).remove("$expired:at").remove("$expired:meta")
            }
            // Persist the response and its index together before the provider task exits.
            // apply() is asynchronous and can lose the first successful Home response if
            // the app is closed or crashes immediately after the request completes.
            editor.putString(ORDER_KEY, JSONArray(keys).toString())
            if (!editor.commit()) {
                System.err.println("W/home-cache: SharedPreferences commit failed for $provider / $section")
            }
        }.onFailure {
            System.err.println("W/home-cache: couldn't save $provider / $section: $it")
        }
    }

}
