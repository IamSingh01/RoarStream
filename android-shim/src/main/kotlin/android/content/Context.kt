package android.content

import android.content.res.Resources
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Desktop implementation of the Android Context contract used by extensions. */
open class Context(
    val dataDir: File,
    private val application: Context? = null,
) {
    private val prefs = ConcurrentHashMap<String, FileSharedPreferences>()

    open fun getFilesDir(): File = File(dataDir, "files").apply { mkdirs() }
    open fun getCacheDir(): File = File(dataDir, "cache").apply { mkdirs() }
    open fun getExternalFilesDir(type: String?): File? = getFilesDir()
    open fun getApplicationContext(): Context = application?.getApplicationContext() ?: this
    private val resolverInstance by lazy { ContentResolver(this) }
    open fun getContentResolver(): ContentResolver = resolverInstance
    open fun getPackageName(): String = "com.lagradost.cloudstream3"
    open fun getResources(): Resources = Resources.EMPTY
    open fun getString(resId: Int): String = getResources().getString(resId)
    open fun getClassLoader(): ClassLoader = Context::class.java.classLoader

    /** System services available in the desktop host. */
    open fun getSystemService(name: String): Any? = when (name) {
        ACTIVITY_SERVICE -> android.app.ActivityManager.instance
        else -> null
    }

    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        prefs.getOrPut(name) { FileSharedPreferences(File(dataDir, "prefs/$name.json")) }

    companion object {
        const val MODE_PRIVATE = 0
        const val MODE_WORLD_READABLE = 1
        const val MODE_WORLD_WRITEABLE = 2
        const val MODE_APPEND = 0x8000
        const val ACTIVITY_SERVICE = "activity"
        const val CONNECTIVITY_SERVICE = "connectivity"
        const val CLIPBOARD_SERVICE = "clipboard"
        const val UI_MODE_SERVICE = "uimode"
    }
}
