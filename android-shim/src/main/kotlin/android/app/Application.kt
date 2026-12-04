package android.app

import android.content.Context
import android.content.ContextWrapper
import java.io.File

/**
 * Android-compatible process Application. Android defines Application as a
 * ContextWrapper, not a bare Context; preserve that hierarchy for extension
 * bytecode casts and method descriptors.
 */
open class Application : ContextWrapper {
    constructor(base: Context) : super(base)
    constructor(dataDir: File) : this(Context(dataDir))
    constructor() : this(
        File(System.getProperty("cloudstream.home") ?: File(System.getProperty("user.home"), ".local/share/RoarStream").path)
    )

    @Volatile private var created = false

    override fun getApplicationContext(): Context = this

    open fun onCreate() {
        created = true
    }

    open fun onTerminate() = Unit
    open fun onLowMemory() = Unit
    open fun onTrimMemory(level: Int) = Unit

    fun isCreated(): Boolean = created
}
