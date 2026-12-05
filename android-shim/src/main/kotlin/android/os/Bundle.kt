package android.os

/**
 * Minimal desktop-side Android Bundle placeholder.
 * Provides the JVM type required by Android lifecycle callback signatures.
 */
open class Bundle {
    private val values = LinkedHashMap<String, Any?>()

    open fun putString(key: String, value: String?) { values[key] = value }
    open fun getString(key: String): String? = values[key] as? String
    open fun putInt(key: String, value: Int) { values[key] = value }
    open fun getInt(key: String, defaultValue: Int = 0): Int = values[key] as? Int ?: defaultValue
    open fun putBoolean(key: String, value: Boolean) { values[key] = value }
    open fun getBoolean(key: String, defaultValue: Boolean = false): Boolean = values[key] as? Boolean ?: defaultValue
    open fun containsKey(key: String): Boolean = values.containsKey(key)
    open fun remove(key: String) { values.remove(key) }
    open fun clear() { values.clear() }
}
