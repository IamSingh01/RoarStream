package com.lagradost.cloudstream3.linux

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Backup and restore of every settings store; extension language / media type filters. */
class BackupTest {
    @Test
    fun `a backup restores settings of every kind`() {
        Platform.init()
        val p = Platform.context.getSharedPreferences("backup_test", 0)
        p.edit().clear().putString("s", "text").putBoolean("b", true).putInt("i", 7).putLong("l", 1L shl 40)
            .putFloat("f", 1.5f).putStringSet("set", setOf("a", "b")).commit()
        val json = Backup.export()
        p.edit().clear().putString("other", "x").commit()
        assertTrue(Backup.import(json) > 0)
        assertEquals("text", p.getString("s", null))
        assertTrue(p.getBoolean("b", false))
        assertEquals(7, p.getInt("i", 0))
        assertEquals(1L shl 40, p.getLong("l", 0))
        assertEquals(1.5f, p.getFloat("f", 0f))
        assertEquals(setOf("a", "b"), p.getStringSet("set", null))
        assertEquals(null, p.getString("other", null), "a restored store replaces what was there")
        assertFailsWith<IllegalArgumentException> { Backup.import("""{"format":"something else","stores":{}}""") }
        p.edit().clear().commit()
    }

    @Test
    fun `extension languages and media types hide other extensions`() {
        Platform.init()
        val hindi = object : MainAPI() { override var name = "HindiTest"; override var lang = "hi"; override val supportedTypes = setOf(TvType.Movie) }
        val anime = object : MainAPI() { override var name = "AnimeTest"; override var lang = "en"; override val supportedTypes = setOf(TvType.Anime) }
        try {
            assertTrue(ContentFilter.allows(hindi) && ContentFilter.allows(anime))
            Settings.extensionLanguages = setOf("en")
            assertFalse(ContentFilter.allows(hindi)); assertTrue(ContentFilter.allows(anime))
            Settings.extensionLanguages = emptySet()
            Settings.mediaTypes = setOf("Movie")
            assertTrue(ContentFilter.allows(hindi)); assertFalse(ContentFilter.allows(anime))
        } finally {
            Settings.extensionLanguages = emptySet(); Settings.mediaTypes = emptySet()
        }
    }
    @Test
    fun `restore removes portable stores absent from the backup and preserves device only stores`() {
        Platform.init()
        val p = Platform.context.getSharedPreferences("backup_absent_store_test", 0)
        p.edit().putString("old", "must be cleared").commit()
        val cloud = Platform.context.getSharedPreferences("cloud_backup", 0)
        val signIn = Platform.context.getSharedPreferences("wetrakr", 0)
        val torrents = Platform.context.getSharedPreferences("torrents", 0)
        cloud.edit().putString("device-token", "keep").commit()
        signIn.edit().putString("token", "keep-local").commit()
        torrents.edit().putString("path", "local-path").commit()
        val root = org.json.JSONObject(Backup.export())
        assertFalse(root.getJSONObject("stores").has("cloud_backup"))
        assertFalse(root.getJSONObject("stores").has("wetrakr"))
        assertFalse(root.getJSONObject("stores").has("torrents"))
        root.getJSONObject("stores").remove("backup_absent_store_test")
        Backup.import(root.toString())
        assertEquals(null, p.getString("old", null))
        assertEquals("keep", cloud.getString("device-token", null))
        assertEquals("keep-local", signIn.getString("token", null))
        assertEquals("local-path", torrents.getString("path", null))
        p.edit().clear().commit()
        cloud.edit().remove("device-token").commit()
        signIn.edit().clear().commit()
        torrents.edit().clear().commit()
    }

    @Test
    fun `malformed backup is rejected before preferences are changed`() {
        Platform.init()
        val p = Platform.context.getSharedPreferences("backup_validation_test", 0)
        p.edit().putString("safe", "unchanged").commit()
        val root = org.json.JSONObject(Backup.export())
        root.getJSONObject("stores").put("backup_validation_test",
            org.json.JSONObject().put("broken", org.json.JSONObject().put("s", "ok").put("b", true)))
        assertFailsWith<IllegalArgumentException> { Backup.import(root.toString()) }
        assertEquals("unchanged", p.getString("safe", null))
        p.edit().clear().commit()
    }

    @Test
    fun `backup round trips app profile extension repository and dropdown preferences`() {
        Platform.init()
        val stores = mapOf(
            "linux_settings" to mapOf("home_source_order" to "ProviderB|ProviderA"),
            "profile_settings" to mapOf("theme" to "dark", "player_engine" to "VLC"),
            "profiles" to mapOf("current" to "default", "list" to "[]"),
            "custom_web_extensions" to mapOf("sites" to "[{\\"name\\":\\"My Site\\"}]"),
            "livetv_sources" to mapOf("sources" to "[{\\"id\\":\\"iptv-1\\"}]"),
            "stremio_addons" to mapOf("addons" to "[{\\"url\\":\\"https://example.test/manifest.json\\"}]"),
        )
        stores.forEach { (name, values) ->
            val p = Platform.context.getSharedPreferences(name, 0)
            val edit = p.edit().clear()
            values.forEach { (key, value) -> edit.putString(key, value) }
            check(edit.commit())
        }

        // The extension registry and extension-specific preferences use CloudStream's default prefs store.
        val extensionPrefs = Platform.context.getSharedPrefs()
        extensionPrefs.edit().clear()
            .putString("PLUGINS_KEY", """[{"internalName":"TestExtension"}]""")
            .putString("extension_test_setting", "enabled")
            .commit()

        val backup = Backup.export()
        stores.forEach { (name, values) ->
            val p = Platform.context.getSharedPreferences(name, 0)
            p.edit().clear().commit()
            values.keys.forEach { key -> assertEquals(null, p.getString(key, null)) }
        }

        extensionPrefs.edit().clear().commit()
        Backup.import(backup)
        // The Home source picker uses a user-defined sequence, not alphabetical order.
        // Restore must preserve the exact sequence saved in linux_settings.
        assertEquals(listOf("ProviderB", "ProviderA"), Settings.homeSourceOrder)
        assertEquals("""[{"internalName":"TestExtension"}]""", extensionPrefs.getString("PLUGINS_KEY", null))
        assertEquals("enabled", extensionPrefs.getString("extension_test_setting", null))
        stores.forEach { (name, values) ->
            val p = Platform.context.getSharedPreferences(name, 0)
            values.forEach { (key, value) -> assertEquals(value, p.getString(key, null), "$name.$key") }
            p.edit().clear().commit()
        }
    }

}
