package android.app

import android.content.Context
import java.io.File

/**
 * Process-wide Android Application equivalent for the desktop host.
 * Activities wrap this object, so getApplicationContext() returns the same
 * Application instance throughout an extension's lifetime.
 */
open class Application(dataDir: File) : Context(dataDir) {
    @Volatile private var created = false

    open fun onCreate() {
        created = true
    }

    open fun onTerminate() = Unit
    open fun onLowMemory() = Unit
    open fun onTrimMemory(level: Int) = Unit

    fun isCreated(): Boolean = created
}
