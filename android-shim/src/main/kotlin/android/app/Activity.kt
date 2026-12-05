package android.app

import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import java.io.File

open class Activity : ContextWrapper {
    constructor(base: Context) : super(base)
    constructor(dataDir: File) : this(Context(dataDir))

    private val desktopWindow = Window()
    open fun getWindow(): Window = desktopWindow
    open fun runOnUiThread(action: Runnable) = action.run()
    open fun isFinishing(): Boolean = false
    open fun isDestroyed(): Boolean = false
}
