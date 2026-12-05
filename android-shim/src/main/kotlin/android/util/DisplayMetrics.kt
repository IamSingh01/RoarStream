package android.util

/** Desktop approximation of Android display metrics used by extension settings code. */
open class DisplayMetrics {
    @JvmField var widthPixels: Int = 1280
    @JvmField var heightPixels: Int = 800
    @JvmField var density: Float = 1.0f
    @JvmField var scaledDensity: Float = 1.0f
    @JvmField var densityDpi: Int = 160
    @JvmField var xdpi: Float = 160.0f
    @JvmField var ydpi: Float = 160.0f
}
