package com.lagradost.cloudstream3.linux

import org.json.JSONArray
import org.json.JSONObject

/** User-curated music library, stored separately from watch history. */
object MusicLibrary {
    private const val PREFS = "roar_music_library"
    private const val KEY_LIKED = "liked_tracks"

    private fun prefs() = Platform.context.getSharedPreferences(PREFS, 0)

    @Synchronized
    fun liked(): List<MusicExtractor.SearchItem> {
        val raw = prefs().getString(KEY_LIKED, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                    add(
                        MusicExtractor.SearchItem(
                            title = item.optString("title", "Unknown track"),
                            url = url,
                            uploader = item.optString("artist", "Unknown artist"),
                            durationSeconds = item.optLong("duration", 0L).coerceAtLeast(0L),
                            thumbnailUrl = item.optString("thumbnail", ""),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun contains(url: String): Boolean = liked().any { it.url == url }

    @Synchronized
    fun toggle(item: MusicExtractor.SearchItem): Boolean {
        val tracks = liked().toMutableList()
        val existing = tracks.indexOfFirst { it.url == item.url }
        val added = existing < 0
        if (added) tracks.add(0, item) else tracks.removeAt(existing)
        val array = JSONArray()
        tracks.take(500).forEach { track ->
            array.put(
                JSONObject()
                    .put("title", track.title)
                    .put("url", track.url)
                    .put("artist", track.uploader)
                    .put("duration", track.durationSeconds)
                    .put("thumbnail", track.thumbnailUrl),
            )
        }
        prefs().edit().putString(KEY_LIKED, array.toString()).apply()
        return added
    }
}
