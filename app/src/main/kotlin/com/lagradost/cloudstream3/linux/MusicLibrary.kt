package com.lagradost.cloudstream3.linux

import org.json.JSONArray
import org.json.JSONObject

/** User-curated music library, stored separately from watch history. */
object MusicLibrary {
    private const val PREFS = "roar_music_library"
    private const val KEY_LIKED = "liked_tracks"
    private const val KEY_HIDDEN = "hidden_tracks"
    private const val KEY_BLOCKED_ARTISTS = "blocked_artists"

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


    /** Tracks hidden by the user; retained with metadata so they can be restored. */
    @Synchronized
    fun hiddenTracks(): List<MusicExtractor.SearchItem> {
        val raw = prefs().getString(KEY_HIDDEN, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                    add(MusicExtractor.SearchItem(
                        title = item.optString("title", "Unknown track"),
                        url = url,
                        uploader = item.optString("artist", "Unknown artist"),
                        durationSeconds = item.optLong("duration", 0L).coerceAtLeast(0L),
                        thumbnailUrl = item.optString("thumbnail", ""),
                    ))
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun hide(item: MusicExtractor.SearchItem) {
        val tracks = hiddenTracks().filterNot { it.url == item.url }.toMutableList()
        tracks.add(0, item)
        writeTrackList(KEY_HIDDEN, tracks)
    }

    @Synchronized
    fun unhide(url: String) {
        writeTrackList(KEY_HIDDEN, hiddenTracks().filterNot { it.url == url })
    }

    private fun writeTrackList(key: String, tracks: List<MusicExtractor.SearchItem>) {
        val array = JSONArray()
        tracks.take(1000).forEach { track ->
            array.put(JSONObject()
                .put("title", track.title)
                .put("url", track.url)
                .put("artist", track.uploader)
                .put("duration", track.durationSeconds)
                .put("thumbnail", track.thumbnailUrl))
        }
        prefs().edit().putString(key, array.toString()).apply()
    }

    @Synchronized
    fun blockedArtists(): List<String> {
        val raw = prefs().getString(KEY_BLOCKED_ARTISTS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList<String> {
                for (i in 0 until array.length()) {
                    val artist = array.optString(i).trim()
                    if (artist.isNotBlank() && none<String> { it.equals(artist, ignoreCase = true) }) add(artist)
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun isArtistBlocked(artist: String): Boolean =
        artist.isNotBlank() && blockedArtists().any { it.equals(artist.trim(), ignoreCase = true) }

    @Synchronized
    fun blockArtist(artist: String) {
        val name = artist.trim()
        if (name.isBlank() || isArtistBlocked(name)) return
        val array = JSONArray()
        (blockedArtists() + name).forEach(array::put)
        prefs().edit().putString(KEY_BLOCKED_ARTISTS, array.toString()).apply()
    }

    @Synchronized
    fun unblockArtist(artist: String) {
        val array = JSONArray()
        blockedArtists().filterNot { it.equals(artist.trim(), ignoreCase = true) }.forEach(array::put)
        prefs().edit().putString(KEY_BLOCKED_ARTISTS, array.toString()).apply()
    }

    fun isVisible(item: MusicExtractor.SearchItem): Boolean =
        !hiddenTracks().any {
            it.url == item.url ||
                (it.title.trim().equals(item.title.trim(), ignoreCase = true) &&
                    it.uploader.trim().equals(item.uploader.trim(), ignoreCase = true))
        } && !isArtistBlocked(item.uploader)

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
