package android.content

import android.content.res.Resources
import java.io.File

/** Android-compatible ContextWrapper: context operations delegate to the wrapped base context. */
open class ContextWrapper(private val base: Context) : Context(base.dataDir, base.getApplicationContext()) {
    constructor(dataDir: File) : this(Context(dataDir))

    open fun getBaseContext(): Context = base
    override fun getApplicationContext(): Context = base.getApplicationContext()
    override fun getFilesDir(): File = base.getFilesDir()
    override fun getCacheDir(): File = base.getCacheDir()
    override fun getExternalFilesDir(type: String?): File? = base.getExternalFilesDir(type)
    override fun getContentResolver(): ContentResolver = base.getContentResolver()
    override fun getPackageName(): String = base.getPackageName()
    override fun getResources(): Resources = base.getResources()
    override fun getString(resId: Int): String = base.getString(resId)
    override fun getClassLoader(): ClassLoader = base.getClassLoader()
    override fun getSystemService(name: String): Any? = base.getSystemService(name)
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        base.getSharedPreferences(name, mode)
}
