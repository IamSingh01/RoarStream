package androidx.appcompat.app

import android.app.Activity
import android.content.Context
import java.io.File

/** The Context handed to plugins, so context casts to AppCompatActivity keep working. */
open class AppCompatActivity : Activity {
    constructor(base: Context) : super(base)
    constructor(dataDir: File) : super(dataDir)

    /** Desktop host has no Android fragment UI; this preserves the expected method descriptor. */
    open fun getSupportFragmentManager(): androidx.fragment.app.FragmentManager =
        androidx.fragment.app.FragmentManager()
}
