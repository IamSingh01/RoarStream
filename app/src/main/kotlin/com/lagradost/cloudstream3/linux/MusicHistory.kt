package com.lagradost.cloudstream3.linux

import org.json.JSONArray
import org.json.JSONObject

/**
 * Music-only listening history. Stored in its own preferences file so it is not
 * mixed into RoarStream's video/watch history or portable app settings.
 */
object MusicHistory {
    data class Entry(
        val title: String,
        val url: String,
        val artist: String,
        val durationSeconds: Long,
        val thumbnailUrl: String,
        val lastPlayed: Long,
        val playCount: Int,
    ) {
        fun asSearchItem() = MusicExtractor.SearchItem(
            title = title,
            url = url,
            uploader = artist,
            durationSeconds = durationSeconds,
            thumbnailUrl = thumbnailUrl,
        )
    }

    private const val PREFS = "roar_music_history"
    private const val KEY_ENTRIES = "played_tracks"
    private const val MAX_ENTRIES = 200

    private fun prefs() = Platform.context.getSharedPreferences(PREFS, 0)

    @Synchronized
    fun all(): List<Entry> {
        val raw = prefs().getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                    add(
                        Entry(
                            title = item.optString("title", "Unknown track"),
                            url = url,
                            artist = item.optString("artist", "Unknown artist"),
                            durationSeconds = item.optLong("duration", 0L).coerceAtLeast(0L),
                            thumbnailUrl = item.optString("thumbnail", ""),
                            lastPlayed = item.optLong("playedAt", 0L),
                            playCount = item.optInt("playCount", 1).coerceAtLeast(1),
                        ),
                    )
                }
            }.sortedByDescending { it.lastPlayed }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun record(item: MusicExtractor.SearchItem) {
        val now = System.currentTimeMillis()
        val entries = all().toMutableList()
        val oldIndex = entries.indexOfFirst { it.url == item.url }
        val previous = if (oldIndex >= 0) entries.removeAt(oldIndex) else null
        entries.add(
            0,
            Entry(
                title = item.title,
                url = item.url,
                artist = item.uploader.ifBlank { previous?.artist ?: "Unknown artist" },
                durationSeconds = item.durationSeconds.takeIf { it > 0 } ?: previous?.durationSeconds ?: 0L,
                thumbnailUrl = item.thumbnailUrl.ifBlank { previous?.thumbnailUrl.orEmpty() },
                lastPlayed = now,
                playCount = (previous?.playCount ?: 0) + 1,
            ),
        )
        val array = JSONArray()
        entries.take(MAX_ENTRIES).forEach { entry ->
            array.put(
                JSONObject()
                    .put("title", entry.title)
                    .put("url", entry.url)
                    .put("artist", entry.artist)
                    .put("duration", entry.durationSeconds)
                    .put("thumbnail", entry.thumbnailUrl)
                    .put("playedAt", entry.lastPlayed)
                    .put("playCount", entry.playCount),
            )
        }
        prefs().edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    fun topArtists(limit: Int = 5): List<String> = all()
        .filter { it.artist.isNotBlank() && !it.artist.equals("Unknown artist", true) }
        .groupBy { it.artist }
        .mapValues { (_, tracks) -> tracks.sumOf { it.playCount } }
        .entries
        .sortedByDescending { it.value }
        .take(limit)
        .map { it.key }

    fun clear() {
        prefs().edit().remove(KEY_ENTRIES).apply()
    }
}
