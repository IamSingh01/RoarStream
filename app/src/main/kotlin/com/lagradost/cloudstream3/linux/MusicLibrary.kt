package com.lagradost.cloudstream3.linux

import org.json.JSONArray
import org.json.JSONObject

/** User-curated music library, stored separately from watch history. */
object MusicLibrary {
    private const val PREFS = "roar_music_library"
    private const val KEY_LIKED = "liked_tracks"
    private const val KEY_HIDDEN = "hidden_tracks"
    private const val KEY_BLOCKED_ARTISTS = "blocked_artists"
    private const val KEY_QUEUE = "music_queue"
    private const val KEY_DOWNLOADED = "downloaded_tracks"
    private const val KEY_DOWNLOADED = "downloaded_tracks"

    private fun prefs() = Platform.context.getSharedPreferences(PREFS, 0)


    data class Playlist(
        val id: String,
        val name: String,
        val tracks: List<MusicExtractor.SearchItem>,
        val createdAt: Long,
        val updatedAt: Long,
    )

    private const val KEY_PLAYLISTS = "music_playlists"

    /** Playlists are independent of likes and listening history and survive app restarts. */
    @Synchronized
    fun playlists(): List<Playlist> {
        val raw = prefs().getString(KEY_PLAYLISTS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val value = array.optJSONObject(i) ?: continue
                    val id = value.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = value.optString("name").trim().takeIf { it.isNotBlank() } ?: continue
                    val tracksArray = value.optJSONArray("tracks") ?: JSONArray()
                    val tracks = buildList {
                        for (j in 0 until tracksArray.length()) {
                            val track = tracksArray.optJSONObject(j) ?: continue
                            val url = track.optString("url").takeIf { it.isNotBlank() } ?: continue
                            add(MusicExtractor.SearchItem(
                                title = track.optString("title", "Unknown track"),
                                url = url,
                                uploader = track.optString("artist", "Unknown artist"),
                                durationSeconds = track.optLong("duration", 0L).coerceAtLeast(0L),
                                thumbnailUrl = track.optString("thumbnail", ""),
                            ))
                        }
                    }
                    add(Playlist(id, name, tracks, value.optLong("createdAt", 0L), value.optLong("updatedAt", 0L)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun savePlaylists(values: List<Playlist>) {
        val array = JSONArray()
        values.forEach { playlist ->
            val tracks = JSONArray()
            playlist.tracks.forEach { track ->
                tracks.put(JSONObject()
                    .put("title", track.title)
                    .put("url", track.url)
                    .put("artist", track.uploader)
                    .put("duration", track.durationSeconds)
                    .put("thumbnail", track.thumbnailUrl))
            }
            array.put(JSONObject()
                .put("id", playlist.id)
                .put("name", playlist.name)
                .put("tracks", tracks)
                .put("createdAt", playlist.createdAt)
                .put("updatedAt", playlist.updatedAt))
        }
        prefs().edit().putString(KEY_PLAYLISTS, array.toString()).apply()
    }

    @Synchronized
    fun createPlaylist(name: String): Playlist? {
        val clean = name.trim().take(80)
        if (clean.isBlank() || playlists().any { it.name.equals(clean, true) }) return null
        val now = System.currentTimeMillis()
        val playlist = Playlist(java.util.UUID.randomUUID().toString(), clean, emptyList(), now, now)
        savePlaylists(playlists() + playlist)
        return playlist
    }

    @Synchronized
    fun renamePlaylist(id: String, name: String): Boolean {
        val clean = name.trim().take(80)
        if (clean.isBlank()) return false
        val values = playlists()
        if (values.none { it.id == id } || values.any { it.id != id && it.name.equals(clean, true) }) return false
        savePlaylists(values.map { if (it.id == id) it.copy(name = clean, updatedAt = System.currentTimeMillis()) else it })
        return true
    }

    @Synchronized
    fun deletePlaylist(id: String): Boolean {
        val values = playlists()
        if (values.none { it.id == id }) return false
        savePlaylists(values.filterNot { it.id == id })
        return true
    }

    @Synchronized
    fun addToPlaylist(id: String, item: MusicExtractor.SearchItem): Boolean {
        val values = playlists()
        val playlist = values.firstOrNull { it.id == id } ?: return false
        if (playlist.tracks.any { it.url == item.url }) return false
        savePlaylists(values.map {
            if (it.id == id) it.copy(tracks = it.tracks + item, updatedAt = System.currentTimeMillis()) else it
        })
        return true
    }

    @Synchronized
    fun removeFromPlaylist(id: String, url: String): Boolean {
        val values = playlists()
        val playlist = values.firstOrNull { it.id == id } ?: return false
        if (playlist.tracks.none { it.url == url }) return false
        savePlaylists(values.map {
            if (it.id == id) it.copy(tracks = it.tracks.filterNot { track -> track.url == url }, updatedAt = System.currentTimeMillis()) else it
        })
        return true
    }

    @Synchronized
    fun movePlaylistTrack(id: String, from: Int, to: Int): Boolean {
        val values = playlists()
        val playlist = values.firstOrNull { it.id == id } ?: return false
        if (from !in playlist.tracks.indices || to !in playlist.tracks.indices || from == to) return false
        val tracks = playlist.tracks.toMutableList()
        val moved = tracks.removeAt(from)
        tracks.add(to, moved)
        savePlaylists(values.map {
            if (it.id == id) it.copy(tracks = tracks, updatedAt = System.currentTimeMillis()) else it
        })
        return true
    }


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
    fun downloaded(): List<MusicExtractor.SearchItem> {
        val raw = prefs().getString(KEY_DOWNLOADED, null) ?: return emptyList()
        return runCatching { readTrackList(raw) }.getOrDefault(emptyList())
            .filter { MusicExtractor.offlineFile(it.url) != null }
    }

    @Synchronized
    fun isDownloaded(url: String): Boolean = MusicExtractor.offlineFile(url) != null

    @Synchronized
    fun markDownloaded(item: MusicExtractor.SearchItem) {
        val tracks = downloaded().filterNot { it.url == item.url }.toMutableList()
        tracks.add(0, item)
        writeTrackList(KEY_DOWNLOADED, tracks.take(500))
    }

    @Synchronized
    fun removeDownloaded(url: String): Boolean {
        val removed = MusicExtractor.deleteOffline(url)
        val tracks = downloaded().filterNot { it.url == url }
        writeTrackList(KEY_DOWNLOADED, tracks)
        return removed
    }


    @Synchronized
    fun downloaded(): List<MusicExtractor.SearchItem> {
        val raw = prefs().getString(KEY_DOWNLOADED, null) ?: return emptyList()
        val saved = runCatching { readTrackList(raw) }.getOrDefault(emptyList())
        val valid = saved.filter { MusicExtractor.offlineFile(it.url) != null }
        if (valid.size != saved.size) writeTrackList(KEY_DOWNLOADED, valid)
        return valid
    }

    @Synchronized
    fun isDownloaded(url: String): Boolean =
        downloaded().any { it.url == url }

    @Synchronized
    fun markDownloaded(item: MusicExtractor.SearchItem) {
        val tracks = downloaded().filterNot { it.url == item.url }.toMutableList()
        tracks.add(0, item)
        writeTrackList(KEY_DOWNLOADED, tracks.take(500))
    }

    @Synchronized
    fun removeDownloaded(url: String): Boolean {
        val tracks = downloaded()
        if (tracks.none { it.url == url }) return false
        val removed = MusicExtractor.deleteOffline(url)
        writeTrackList(KEY_DOWNLOADED, tracks.filterNot { it.url == url })
        return removed
    }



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

    /** Restore the last queue without automatically resuming playback. */
    @Synchronized
    fun savedQueue(): List<MusicExtractor.SearchItem> {
        val raw = prefs().getString(KEY_QUEUE, null) ?: return emptyList()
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
    fun saveQueue(tracks: List<MusicExtractor.SearchItem>) {
        writeTrackList(KEY_QUEUE, tracks)
    }

    private fun readTrackList(raw: String): List<MusicExtractor.SearchItem> {
        val array = JSONArray(raw)
        return buildList {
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
