package androidx.appcompat.app

import android.app.Activity
import android.content.Context
import java.io.File

/** The Context handed to plugins, so context casts to AppCompatActivity keep working. */
open class AppCompatActivity : Activity {
    constructor(base: Context) : super(base)
    constructor(dataDir: File) : super(dataDir)
}
