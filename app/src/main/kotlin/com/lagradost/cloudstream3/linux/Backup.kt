package com.lagradost.cloudstream3.linux

import android.content.SharedPreferences
import com.lagradost.cloudstream3.linux.ui.AppInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Back up and restore: every settings store (app settings, profiles, library and history, repositories, the
 * list of installed extensions, extension settings, Live TV sources, Stremio add-ons) as one JSON file.
 * The file works on both apps (Linux and Android). Extensions themselves aren't in it: after a restore,
 * the ones that are missing are downloaded again from their repositories.
 */
object Backup {
    const val FORMAT = "cloudstream-linxdroid-backup"

    /**
     * Settings stores that hold nothing worth moving (caches, this device's paths), or that belong to this device
     * only: its last crash report (crash).
     */
    private val skip = Regex("^(WebView|androidx|com\\.google)|cache|^(cloud_backup|crash|personal_features(?:@.*)?)$", RegexOption.IGNORE_CASE)

    private fun names(): List<String> = File(AppDirs.data, "prefs").listFiles { f -> f.name.endsWith(".json") }
        ?.map { it.name.removeSuffix(".json") }.orEmpty().filterNot { skip.containsMatchIn(it) }.sorted()

    private fun prefs(name: String): SharedPreferences = Platform.context.getSharedPreferences(name, 0)

    fun export(): String {
        val stores = JSONObject()
        for (name in names()) {
            val values = JSONObject()
            prefs(name).getAll().forEach { (k, v) ->
                values.put(k, when (v) {
                    is String -> JSONObject().put("s", v)
                    is Boolean -> JSONObject().put("b", v)
                    is Int -> JSONObject().put("i", v)
                    is Long -> JSONObject().put("l", v)
                    is Float -> JSONObject().put("f", v.toDouble())
                    is Set<*> -> JSONObject().put("set", JSONArray(v.map { it.toString() }))
                    else -> return@forEach
                })
            }
            if (values.length() > 0) stores.put(name, values)
        }
        return JSONObject().put("format", FORMAT).put("version", 1).put("app", AppInfo.VERSION)
            .put("created", System.currentTimeMillis()).put("stores", stores).toString(1)
    }

    /** Validate the full document first, then replace all portable stores. Older v1 backups remain supported. */
    fun import(json: String): Int {
        val root = JSONObject(json)
        require(root.optString("format") == FORMAT) { "This is not a RoarStream backup file" }
        require(root.optInt("version", 1) in 1..2) { "Unsupported backup version" }
        val stores = root.getJSONObject("stores")
        for (name in stores.keys()) {
            require(name.isNotBlank() && !skip.containsMatchIn(name)) { "Invalid backup store: $name" }
            val values = stores.getJSONObject(name)
            for (key in values.keys()) {
                val value = values.optJSONObject(key) ?: error("Invalid value in $name.$key")
                require(listOf("s", "b", "i", "l", "f", "set").count { value.has(it) } == 1) { "Invalid typed value in $name.$key" }
                when {
                    value.has("s") -> value.getString("s")
                    value.has("b") -> value.getBoolean("b")
                    value.has("i") -> value.getInt("i")
                    value.has("l") -> value.getLong("l")
                    value.has("f") -> value.getDouble("f")
                    value.has("set") -> { val a = value.getJSONArray("set"); for (i in 0 until a.length()) a.getString(i) }
                }
            }
        }
        val allNames = (names() + stores.keys().asSequence().toList()).filterNot { skip.containsMatchIn(it) }.toSortedSet()
        val before = allNames.associateWith { prefs(it).getAll().toMap() }
        val changed = mutableListOf<String>()
        try {
            for (name in allNames) {
                val edit = prefs(name).edit().clear()
                stores.optJSONObject(name)?.let { putAll(edit, it) }
                check(edit.commit()) { "Could not restore preferences store: $name" }
                changed += name
            }
        } catch (failure: Throwable) {
            for (name in changed.asReversed()) {
                val edit = prefs(name).edit().clear()
                before[name].orEmpty().forEach { (key, value) ->
                    when (value) {
                        is String -> edit.putString(key, value)
                        is Boolean -> edit.putBoolean(key, value)
                        is Int -> edit.putInt(key, value)
                        is Long -> edit.putLong(key, value)
                        is Float -> edit.putFloat(key, value)
                        is Set<*> -> edit.putStringSet(key, value.map { it.toString() }.toSet())
                    }
                }
                check(edit.commit()) { "Restore failed and rollback failed for $name" }
            }
            throw failure
        }
        return changed.size
    }

    private fun putAll(edit: SharedPreferences.Editor, values: JSONObject) {
        for (k in values.keys()) {
            val o = values.getJSONObject(k)
            when {
                o.has("s") -> edit.putString(k, o.getString("s"))
                o.has("b") -> edit.putBoolean(k, o.getBoolean("b"))
                o.has("i") -> edit.putInt(k, o.getInt("i"))
                o.has("l") -> edit.putLong(k, o.getLong("l"))
                o.has("f") -> edit.putFloat(k, o.getDouble("f").toFloat())
                o.has("set") -> o.getJSONArray("set").let { a -> edit.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
            }
        }
    }

    /** The settings stores of a backup file (name → key → value). */
    fun stores(json: String): JSONObject {
        val root = JSONObject(json)
        require(root.optString("format") == FORMAT) { "This isn't a RoarStream backup file" }
        return root.getJSONObject("stores")
    }

    /** A backup file holding [stores] (the shared Google Drive backup: content only, see BackupMerge). */
    fun document(stores: JSONObject): String = JSONObject().put("format", FORMAT).put("version", 1).put("app", AppInfo.VERSION)
        .put("created", System.currentTimeMillis()).put("stores", stores).toString(1)

    /**
     * Writes the synced stores of [merged] that differ from [current] (both content only, see BackupMerge); a
     * store gone from [merged] is emptied. This device's own settings are never touched. Returns the changed stores.
     */
    fun applyContent(merged: JSONObject, current: JSONObject): Set<String> {
        val changed = mutableSetOf<String>()
        for (name in (merged.keys().asSequence() + current.keys().asSequence()).toSet()) {
            if (skip.containsMatchIn(name)) continue
            val device = BackupMerge.deviceOnly.containsMatchIn(name)
            val keys = if (device) BackupMerge.sharedKeys(name) ?: continue else null
            val m = merged.optJSONObject(name)
            val c = current.optJSONObject(name)
            if (m != null && c != null && BackupMerge.canon(m) == BackupMerge.canon(c)) continue
            if (m == null && c == null) continue
            val edit = if (keys == null) prefs(name).edit().clear() else prefs(name).edit().also { e ->
                // A device's own store: only its shared settings (keys, theme) change; the rest stays this device's.
                c?.keys()?.asSequence()?.filter { keys.containsMatchIn(it) && m?.has(it) != true }?.forEach { e.remove(it) }
            }
            if (m != null) putAll(edit, m)
            edit.commit()
            changed += name
        }
        return changed
    }

    fun fileName(): String = "roarstream-backup-" + java.time.LocalDate.now() + ".json"
}
