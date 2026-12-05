package android.webkit

/**
 * State-only subset of Android WebSettings for desktop extension linkage.
 * The desktop runtime does not embed an Android WebView or execute page JavaScript.
 */
open class WebSettings {
    open var javaScriptEnabled: Boolean = false
    open var domStorageEnabled: Boolean = false
    open var databaseEnabled: Boolean = false
    open var javaScriptCanOpenWindowsAutomatically: Boolean = false
    open var supportMultipleWindows: Boolean = false
    open var mediaPlaybackRequiresUserGesture: Boolean = true
    open var allowFileAccess: Boolean = true
    open var allowContentAccess: Boolean = true
    open var loadsImagesAutomatically: Boolean = true
    open var blockNetworkImage: Boolean = false
    open var loadWithOverviewMode: Boolean = false
    open var useWideViewPort: Boolean = false
    open var supportZoom: Boolean = true
    open var builtInZoomControls: Boolean = false
    open var displayZoomControls: Boolean = true
    open var geolocationEnabled: Boolean = false
    open var safeBrowsingEnabled: Boolean = true
    open var userAgentString: String? = null
    open var defaultTextEncodingName: String = "UTF-8"
    open var defaultFontSize: Int = 16
    open var textZoom: Int = 100
    open var cacheMode: Int = LOAD_DEFAULT
    open var mixedContentMode: Int = MIXED_CONTENT_NEVER_ALLOW

    open fun setAppCacheEnabled(enabled: Boolean) = Unit
    open fun setAppCachePath(path: String?) = Unit
    open fun setAllowFileAccessFromFileURLs(allow: Boolean) = Unit
    open fun setAllowUniversalAccessFromFileURLs(allow: Boolean) = Unit

    companion object {
        const val LOAD_DEFAULT = -1
        const val LOAD_CACHE_ELSE_NETWORK = 1
        const val LOAD_NO_CACHE = 2
        const val LOAD_CACHE_ONLY = 3

        const val MIXED_CONTENT_ALWAYS_ALLOW = 0
        const val MIXED_CONTENT_NEVER_ALLOW = 1
        const val MIXED_CONTENT_COMPATIBILITY_MODE = 2
    }
}
