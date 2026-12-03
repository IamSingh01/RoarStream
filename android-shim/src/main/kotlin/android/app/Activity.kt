package android.app

import android.content.ContextWrapper
import android.view.Window
import java.io.File

open class Activity(dataDir: File) : ContextWrapper(dataDir) {
    private val desktopWindow = Window()
    open fun getWindow(): Window = desktopWindow
    open fun runOnUiThread(action: Runnable) = action.run()
    open fun isFinishing(): Boolean = false
    open fun isDestroyed(): Boolean = false
}
