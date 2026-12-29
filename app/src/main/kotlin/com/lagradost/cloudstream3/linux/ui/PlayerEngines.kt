package com.lagradost.cloudstream3.linux.ui

import uk.co.caprica.vlcj.media.TrackType
import uk.co.caprica.vlcj.player.base.Equalizer
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.base.State
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import java.io.File

/** Built-in playback engine available in the macOS desktop app. */
enum class EngineKind(val label: String) {
    VLC("VLC"),
}

/** An audio or subtitle track (id -1 = off). Named like vlcj's, so the player code reads the same for both players. */
class EngineTrack(private val id: Int, private val description: String) {
    fun id() = id
    fun description() = description
}

/** What a player tells the screen around it (on any thread; the screen moves it to the UI thread). */
interface EngineEvents {
    fun playing()
    fun paused()
    fun buffering(cache: Float)
    fun timeChanged(ms: Long)
    fun lengthChanged(ms: Long)
    fun seekableChanged(seekable: Boolean)
    fun streamAdded(audio: Boolean)
    fun finished()
    fun error()
}

/** Built-in VLC player behind the common playback interface. */
interface PlayerEngine {
    val kind: EngineKind
    /** Opens [url] (VLC: with its options), starting at [startAt] ms. False when it can't even start. */
    fun open(url: String, options: List<String>, startAt: Long?, headers: Map<String, String> = emptyMap()): Boolean
    fun play()
    fun pause()
    fun stop()
    fun release()
    fun setTime(ms: Long)
    fun time(): Long
    val isPlaying: Boolean
    val isSeekable: Boolean
    fun ended(): Boolean
    fun rate(): Float
    fun setRate(rate: Float)
    /** Percent, 0-200 (VLC goes louder than 100). */
    fun setVolume(percent: Int)
    fun setMute(muted: Boolean)
    fun setEqualizer(eq: Equalizer?)
    fun audioTracks(): List<EngineTrack>
    fun audioTrack(): Int
    fun setAudioTrack(id: Int)
    fun audioDelay(): Long
    fun setAudioDelay(us: Long)
    fun subtitleTracks(): List<EngineTrack>
    fun subtitleTrack(): Int
    fun setSubtitleTrack(id: Int)
    fun subtitleDelay(): Long
    fun setSubtitleDelay(us: Long)
    /** A subtitle file (SRT or WebVTT); [select] shows it at once. */
    fun addSubtitle(file: File, select: Boolean)
    fun snapshot(file: File): Boolean
}

// ---------------------------------------------------------------- VLC

class VlcEngine(video: VideoView, events: EngineEvents) : PlayerEngine {
    override val kind = EngineKind.VLC
    private val player: EmbeddedMediaPlayer = Vlc.factory!!.mediaPlayers().newEmbeddedMediaPlayer()

    init {
        player.videoSurface().set(video.surface)
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun playing(mediaPlayer: MediaPlayer) = events.playing()
            override fun paused(mediaPlayer: MediaPlayer) = events.paused()
            override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) = events.buffering(newCache)
            override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) = events.timeChanged(newTime)
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = events.lengthChanged(newLength)
            override fun seekableChanged(mediaPlayer: MediaPlayer, newSeekable: Int) = events.seekableChanged(newSeekable == 1)
            override fun elementaryStreamAdded(mediaPlayer: MediaPlayer, type: TrackType, id: Int) = events.streamAdded(type == TrackType.AUDIO)
            override fun finished(mediaPlayer: MediaPlayer) = events.finished()
            override fun error(mediaPlayer: MediaPlayer) = events.error()
        })
    }

    override fun open(url: String, options: List<String>, startAt: Long?, headers: Map<String, String>): Boolean {
        val opts = options.toMutableList()
        // Apply request headers to VLC itself; callers pass the headers returned by
        // extractors, and silently dropping them can leave signed media URLs buffering.
        headers.forEach { (name, value) ->
            when (name.lowercase()) {
                "user-agent" -> opts += ":http-user-agent=$value"
                "referer" -> opts += ":http-referrer=$value"
                "cookie" -> opts += ":http-cookies=$value"
            }
        }
        // Seeking with :start-time works for files and HLS alike, before the first frame.
        startAt?.takeIf { it > 1000 }?.let { opts += ":start-time=${it / 1000.0}" }
        return player.media().play(url, *opts.distinct().toTypedArray())
    }
    override fun play() = player.controls().play()
    override fun pause() = player.controls().pause()
    override fun stop() = player.controls().stop()
    override fun release() = player.release()
    override fun setTime(ms: Long) = player.controls().setTime(ms)
    override fun time() = player.status().time()
    override val isPlaying get() = player.status().isPlaying
    override val isSeekable get() = player.status().isSeekable
    override fun ended() = player.status().state() == State.ENDED
    override fun rate() = player.status().rate()
    override fun setRate(rate: Float) { player.controls().setRate(rate) }
    override fun setVolume(percent: Int) { player.audio().setVolume(percent) }
    override fun setMute(muted: Boolean) = player.audio().setMute(muted)
    override fun setEqualizer(eq: Equalizer?) = player.audio().setEqualizer(eq)
    override fun audioTracks() = player.audio().trackDescriptions().map { EngineTrack(it.id(), it.description()) }
    override fun audioTrack() = player.audio().track()
    override fun setAudioTrack(id: Int) { player.audio().setTrack(id) }
    override fun audioDelay() = player.audio().delay()
    override fun setAudioDelay(us: Long) { player.audio().setDelay(us) }
    override fun subtitleTracks() = player.subpictures().trackDescriptions().map { EngineTrack(it.id(), it.description()) }
    override fun subtitleTrack() = player.subpictures().track()
    override fun setSubtitleTrack(id: Int) { player.subpictures().setTrack(id) }
    override fun subtitleDelay() = player.subpictures().delay()
    override fun setSubtitleDelay(us: Long) { player.subpictures().setDelay(us) }
    override fun addSubtitle(file: File, select: Boolean) {
        player.media().addSlave(uk.co.caprica.vlcj.media.MediaSlaveType.SUBTITLE, file.toPath().toUri().toString(), select)
    }
    override fun snapshot(file: File) = runCatching { player.snapshots().save(file) }.getOrDefault(false)
}

