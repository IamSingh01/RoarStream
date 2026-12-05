package com.lagradost.cloudstream3.linux

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import java.io.File

/** Where things live on disk: XDG folders on Linux, %APPDATA%\\CloudStream on Windows (see [Os]). */
object AppDirs {
    val data: File = (System.getProperty("cloudstream.home") ?: System.getenv("CLOUDSTREAM_HOME"))?.let(::File)
        ?: Os.defaultDataDir()
}

/** One process Application and one desktop Activity, matching Android Context semantics. */
object Platform {
    val application: Application by lazy {
        Application(AppDirs.data).also {
            it.onCreate()
            CloudStreamApp.context = it
        }
    }

    val context: Context by lazy {
        AppCompatActivity(application).also {
            CommonActivity.activity = it
        }
    }

    fun init() {
        application
        context
    }
}
