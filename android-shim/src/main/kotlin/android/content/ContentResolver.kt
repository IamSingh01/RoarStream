package android.content

import android.net.Uri
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLConnection
import java.util.Locale

/**
 * Desktop implementation of the Android ContentResolver operations commonly used by extensions.
 * File and HTTP(S) URIs are supported; unsupported content-provider schemes fail explicitly.
 */
open class ContentResolver(private val context: Context) {
    open fun openInputStream(uri: Uri): InputStream {
        return when (uri.getScheme()?.lowercase(Locale.ROOT)) {
            "file" -> File(uri.getPath() ?: error("File URI has no path")).inputStream()
            "http", "https" -> (uri.toString().let { java.net.URL(it).openConnection() as URLConnection }).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                useCaches = true
            }.getInputStream()
            else -> throw UnsupportedOperationException("Desktop ContentResolver cannot open URI scheme: ${uri.getScheme() ?: "(none)"}")
        }
    }

    open fun openOutputStream(uri: Uri): OutputStream {
        if (uri.getScheme() != "file") {
            throw UnsupportedOperationException("Desktop ContentResolver can only write file:// URIs")
        }
        val file = File(uri.getPath() ?: error("File URI has no path"))
        file.parentFile?.mkdirs()
        return file.outputStream()
    }

    open fun getType(uri: Uri): String? {
        val name = uri.getPath()?.substringAfterLast('/') ?: return null
        return URLConnection.guessContentTypeFromName(name)
    }
}
