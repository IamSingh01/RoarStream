package com.lagradost.cloudstream3.linux

import android.content.SharedPreferences

/** DNS-over-HTTPS resolvers, the same list the Android app offers (RequestsHelper.kt / DohProviders.kt). */
enum class DnsProvider(val label: String, val url: String?, val ips: List<String>) {
    SYSTEM("System default", null, emptyList()),
    CLOUDFLARE("Cloudflare", "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")),
    GOOGLE("Google", "https://dns.google/dns-query", listOf("8.8.4.4", "8.8.8.8")),
    ADGUARD("AdGuard", "https://dns.adguard.com/dns-query", listOf("94.140.14.140", "94.140.14.141")),
    QUAD9("Quad9", "https://dns.quad9.net/dns-query", listOf("9.9.9.9", "149.112.112.112")),
    DNS_SB("DNS.SB", "https://doh.dns.sb/dns-query", listOf("185.222.222.222", "45.11.45.11")),
    DNS_WATCH("DNS.Watch", "https://resolver2.dns.watch/dns-query", listOf("84.200.69.80", "84.200.70.40")),
    CANADIAN_SHIELD("Canadian Shield", "https://private.canadianshield.cira.ca/dns-query", listOf("149.112.121.10", "149.112.122.10")),
}

/**
 * App settings (separate from the key store extensions use). App-wide ones live in
 * "linux_settings"; the look and player preferences belong to the current [Profiles] profile.
 */
object Settings {
    private val prefs: SharedPreferences get() = Platform.context.getSharedPreferences("linux_settings", 0)

    /** The current profile's preferences (theme, player, home). */
    val profilePrefs: SharedPreferences get() = Platform.context.getSharedPreferences(Profiles.file("profile_settings"), 0)

    private val PROFILE_KEYS = setOf(
        "auto_play_next", "skip_buttons", "auto_skip", "subtitle_language", "preferred_quality", "player_volume", "hero_slider", "anti_spoiler",
        "player_equalizer", "audio_language", "subtitle_size", "subtitle_color", "subtitle_outline", "subtitle_background",
        "player_zoom", "player_auto_hide_controls", "show_nsfw",
        "theme_mode", "theme_accent", "theme_wallpaper", "theme_wallpaper_dim", "theme_wallpaper_blur",
    )

    private fun store(key: String) = if (key in PROFILE_KEYS) profilePrefs else prefs
    private fun string(key: String, def: String) = store(key).getString(key, null) ?: def
    private fun put(key: String, value: Any) {
        store(key).edit().putString(key, value.toString()).apply()
    }

    /** Before profiles (v5 and older) these were app-wide: they become the first profile's. */
    fun migrateToProfiles() {
        if (prefs.contains("profiles_migrated")) return
        val existingProfile = Platform.context.getSharedPreferences("profile_settings", 0)
        val target = existingProfile.edit()
        // A partially restored/new profile wins over legacy values; migrate only absent keys.
        prefs.getAll().forEach { (k, v) ->
            if (k in PROFILE_KEYS && v is String && !existingProfile.contains(k)) target.putString(k, v)
        }
        // Commit the target first. The migration marker is written only once all copied
        // profile values are durable, so a crash cannot mark an incomplete migration done.
        if (target.commit()) {
            prefs.edit().putString("profiles_migrated", "true").commit()
        }
    }

    /** Lower-power playback for low-end PCs and battery: skip H.264 deblocking, buffer more. */
    var batterySaver: Boolean
        get() = string("battery_saver", "false").toBoolean()
        set(v) = put("battery_saver", v)

    var autoPlayNext: Boolean
        get() = string("auto_play_next", "true").toBoolean()
        set(v) = put("auto_play_next", v)

    /** Anime: show "Skip intro" / "Skip credits" buttons (times from AniSkip). */
    var skipButtons: Boolean
        get() = string("skip_buttons", "true").toBoolean()
        set(v) = put("skip_buttons", v)

    /** Anime: skip intros and recaps without asking. */
    var autoSkip: Boolean
        get() = string("auto_skip", "false").toBoolean()
        set(v) = put("auto_skip", v)

    /** Subtitle languages to turn on automatically, e.g. "en" or "ar,en"; empty = off by default. */
    var subtitleLanguage: String
        get() = string("subtitle_language", "")
        set(v) = put("subtitle_language", v)

    /** Start the best source automatically once sources have been found. */
    var autoPlay: Boolean
        get() = string("auto_play", "true").toBoolean()
        set(v) = put("auto_play", v)

    /** Preferred maximum quality in pixels; higher sources are ranked below it. 0 = best available. */
    var preferredQuality: Int
        get() = string("preferred_quality", "1080").toInt()
        set(v) = put("preferred_quality", v)

    /** Enable network and cosmetic ad filtering in the built-in Chromium browser. */
    var browserAdBlocking: Boolean
        get() = string("browser_ad_blocking", "true").toBoolean()
        set(v) = put("browser_ad_blocking", v)

    var dns: DnsProvider
        get() = runCatching { DnsProvider.valueOf(string("dns", "SYSTEM")) }.getOrDefault(DnsProvider.SYSTEM)
        set(v) = put("dns", v.name)

    /** Use system DNS for a while when the DNS-over-HTTPS resolver fails. */
    var dnsFallback: Boolean
        get() = string("dns_fallback", "true").toBoolean()
        set(v) = put("dns_fallback", v)

    /** Upper bound for one provider's loadLinks call; links found before it are kept. */
    var sourcesTimeoutSeconds: Int
        get() = string("sources_timeout", "60").toInt()
        set(v) = put("sources_timeout", v)

    var autoUpdateExtensions: Boolean
        get() = string("auto_update_extensions", "true").toBoolean()
        set(v) = put("auto_update_extensions", v)

    /** Built-in player volume, 0–200 (VLC allows boosting above 100). */
    var playerVolume: Int
        get() = string("player_volume", "100").toIntOrNull()?.coerceIn(0, 200) ?: 100
        set(v) = put("player_volume", v)

    /** Look for a newer release on GitHub once a day at startup. */
    var checkUpdates: Boolean
        get() = string("check_updates", "true") == "true"
        set(v) = put("check_updates", v)

    /** Updates from the "test-build" pre-release instead of releases. */
    var testBuilds: Boolean
        get() = string("update_test_builds", "false") == "true"
        set(v) = put("update_test_builds", v)

    /** Home: rotate the featured banner through the first catalog's top titles. */
    var heroSlider: Boolean
        get() = string("hero_slider", "true") == "true"
        set(v) = put("hero_slider", v)

    /** Hide thumbnails and descriptions of episodes not watched yet. */
    var antiSpoiler: Boolean
        get() = string("anti_spoiler", "false") == "true"
        set(v) = put("anti_spoiler", v)

    /** VLC equalizer preset name ("Rock", "Classical", …); empty = off. */
    var playerEqualizer: String
        get() = string("player_equalizer", "")
        set(v) = put("player_equalizer", v)

    /** Audio languages to pick automatically, e.g. "en" or "ja,en"; empty = the stream's default. */
    var audioLanguage: String
        get() = string("audio_language", "")
        set(v) = put("audio_language", v.trim())

    /** Subtitle look: size SMALL/NORMAL/LARGE/HUGE, text colour, outline 0–6, background box. */
    var subtitleSize: String
        get() = string("subtitle_size", "NORMAL")
        set(v) = put("subtitle_size", v)
    var subtitleColor: String
        get() = string("subtitle_color", "#ffffff")
        set(v) = put("subtitle_color", v)
    var subtitleOutline: Int
        get() = string("subtitle_outline", "4").toIntOrNull()?.coerceIn(0, 6) ?: 4
        set(v) = put("subtitle_outline", v)
    var subtitleBackground: Boolean
        get() = string("subtitle_background", "false") == "true"
        set(v) = put("subtitle_background", v)

    /** Built-in player zoom mode, a [com.lagradost.cloudstream3.linux.ui.Zoom] name. */
    /**
     * Which player plays a source: "IINA" (external macOS app), "AUTO" (mpv, VLC when mpv isn't there), or "VLC".
     */
    var playerEngine: String
        get() = string("player_engine", "VLC")
        set(v) = put("player_engine", v)

    /** Automatically hide the built-in player controls after inactivity. */
    var playerAutoHideControls: Boolean
        get() = string("player_auto_hide_controls", "true").toBoolean()
        set(v) = put("player_auto_hide_controls", v)

    var playerZoom: String
        get() = string("player_zoom", "FIT")
        set(v) = put("player_zoom", v)

    /**
     * Show adult (NSFW) extensions and titles, like the Android app's setting. Off by default,
     * per profile, never in kids profiles.
     */
    var showNsfw: Boolean
        get() = string("show_nsfw", "false") == "true"
        set(v) { put("show_nsfw", v); ContentFilter.syncAdult() }

    /** Where downloads go; blank = ~/Downloads/CloudStream. */
    var downloadFolder: String
        get() = string("download_folder", "")
        set(v) = put("download_folder", v)

    /** User-defined order of sources in the Home source dropdown. */
    var homeSourceOrder: List<String>
        get() = string("home_source_order", "").split('|').filter { it.isNotBlank() }
        set(v) = put("home_source_order", v.joinToString("|"))

    var lastHomeProvider: String?
        // Keep the Home source app-wide. Older builds stored it in profile_settings.
        // The previous startup race could overwrite the new app-wide key with Cinemeta
        // while leaving the older profile value intact; recover that older non-Cinemeta
        // choice once instead of treating the accidental fallback as the user's preference.
        get() {
            val appValue = prefs.getString("last_home_provider", null).orEmpty()
            val legacyValue = profilePrefs.getString("last_home_provider", null).orEmpty()
            if (!prefs.getBoolean("last_home_provider_migrated", false)) {
                val recovered = appValue.equals("Cinemeta", ignoreCase = true) &&
                    legacyValue.isNotBlank() && !legacyValue.equals("Cinemeta", ignoreCase = true)
                prefs.edit().apply {
                    if (recovered) putString("last_home_provider", legacyValue)
                    putBoolean("last_home_provider_migrated", true)
                }.commit()
                if (recovered) return legacyValue
            }
            return appValue.ifBlank { legacyValue }.ifBlank { null }
        }
        // This selection is made immediately before an app may be closed; commit synchronously.
        set(v) { prefs.edit().putString("last_home_provider", v ?: "").commit() }

    /** Installed extension ID backing the saved Home provider, used to restore it first at startup. */
    var lastHomePlugin: String
        get() = prefs.getString("last_home_plugin", "") ?: ""
        set(v) { prefs.edit().putString("last_home_plugin", v).commit() }

    /** Extension languages to show (lowercase codes such as "en", "hi"); empty = all, like the official app. */
    var extensionLanguages: Set<String>
        get() = string("extension_languages", "").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        set(v) = put("extension_languages", v.joinToString(","))

    /** Media types to show extensions for (TvType names); empty = all ("Preferred media" in the official app). */
    var mediaTypes: Set<String>
        get() = string("media_types", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        set(v) = put("media_types", v.joinToString(","))

    /** Install every new extension of the added repositories by itself, at startup. */
    var autoInstallExtensions: Boolean
        get() = string("auto_install_extensions", "false").toBoolean()
        set(v) = put("auto_install_extensions", v)

    /** Downloads running at the same time (1–5). */
    /** Start finding an episode's sources when its title page opens, so Play starts sooner. */
    var prepareSources: Boolean
        get() = string("prepare_sources", "true").toBoolean()
        set(v) = put("prepare_sources", v)

    /** Connections per download (like IDM): pieces of a file, or stream segments, fetched at the same time. */
    var downloadConnections: Int
        get() = string("download_connections", "8").toIntOrNull()?.coerceIn(1, 16) ?: 8
        set(v) = put("download_connections", v.coerceIn(1, 16))

    /** Ask which source and quality to download (otherwise the best one is picked). */
    var downloadAsk: Boolean
        get() = string("download_ask", "true").toBoolean()
        set(v) = put("download_ask", v)

    var parallelDownloads: Int
        get() = string("parallel_downloads", "2").toIntOrNull()?.coerceIn(1, 5) ?: 2
        set(v) = put("parallel_downloads", v.coerceIn(1, 5))

    /** Sharper lines for animation: OFF, AUTO (animated titles) or ON (everything). */
    var animeEnhance: String
        get() = string("anime_enhance", "AUTO")
        set(v) = put("anime_enhance", v)

    /** Colour correction for HDR video shown on an SDR picture: OFF, AUTO (sources marked HDR/Dolby Vision) or ON. */
    var hdrFix: String
        get() = string("hdr_fix", "AUTO")
        set(v) = put("hdr_fix", v)
}
