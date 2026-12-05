package com.lagradost.cloudstream3.ui.settings

/**
 * Desktop layout flags used by CloudStream extensions.
 *
 * Desktop has no Android phone UI or Android TV launcher. Treating the desktop as PHONE caused
 * phone-only extension dialogs and external-browser prompts to run against the headless Android
 * shim. Marking TV/EMULATOR layout flags as present suppresses those mobile-only UI paths while
 * leaving the app's own desktop UI unchanged.
 */
object Globals {
    const val PHONE: Int = 0b00001
    const val TV: Int = 0b00010
    const val EMULATOR: Int = 0b00100

    fun isLayout(flags: Int): Boolean = (flags and (TV or EMULATOR)) != 0

    fun isLandscape(): Boolean = true
}
