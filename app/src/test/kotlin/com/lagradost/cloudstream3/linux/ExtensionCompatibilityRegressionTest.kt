package com.lagradost.cloudstream3.linux

import android.provider.Settings
import android.webkit.WebView
import com.lagradost.cloudstream3.ui.settings.Globals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtensionCompatibilityRegressionTest {
    @Test
    fun `desktop Activity exposes one process Application context`() {
        Platform.init()
        val activity = Platform.context
        val application = Platform.application

        assertTrue(activity is androidx.appcompat.app.AppCompatActivity)
        assertTrue(application.isCreated())
        assertTrue(activity.getApplicationContext() === application)
        assertTrue(application.getApplicationContext() === application)
        assertTrue(activity.getBaseContext() === application)
        assertEquals(application.getFilesDir(), activity.getFilesDir())
        assertTrue(com.lagradost.cloudstream3.CloudStreamApp.context === application)
    }

    @Test
    fun `desktop suppresses phone-only extension UI paths`() {
        assertTrue(Globals.isLayout(Globals.TV))
        assertTrue(Globals.isLayout(Globals.EMULATOR))
        assertEquals(false, Globals.isLayout(Globals.PHONE))
    }

    @Test
    fun `WebView settings properties link and retain common configuration`() {
        Platform.init()
        val settings = WebView(Platform.context).getSettings()
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.userAgentString = "RoarStream test"
        assertTrue(settings.javaScriptEnabled)
        assertTrue(settings.domStorageEnabled)
        assertEquals("RoarStream test", settings.userAgentString)
    }

    @Test
    fun `Secure android id is stable and unknown settings remain absent`() {
        Platform.init()
        val resolver = Platform.context.getContentResolver()
        val first = Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID)
        val second = Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID)
        assertNotNull(first)
        assertEquals(16, first.length)
        assertEquals(first, second)
        assertNull(Settings.Secure.getString(resolver, "unsupported_setting"))
    }
}
