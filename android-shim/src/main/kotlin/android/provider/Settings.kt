package android.provider

import android.content.ContentResolver
import java.io.File
import java.security.MessageDigest

/** Desktop-safe subset of android.provider.Settings used by third-party extensions. */
object Settings {
    object Secure {
        const val ANDROID_ID: String = "android_id"

        /**
         * There is no Android system settings database on desktop. Return a stable, synthetic
         * installation identifier for ANDROID_ID and null for unsupported secure settings.
         * The identifier is a one-way hash; the OS account path itself is never exposed.
         */
        @JvmStatic
        fun getString(@Suppress("UNUSED_PARAMETER") resolver: ContentResolver?, name: String?): String? {
            if (!name.equals(ANDROID_ID, ignoreCase = true)) return null
            val home = runCatching { File(System.getProperty("user.home", ".")).canonicalPath }
                .getOrDefault("roarstream-desktop")
            val digest = MessageDigest.getInstance("SHA-256").digest("RoarStream:$home".toByteArray())
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
