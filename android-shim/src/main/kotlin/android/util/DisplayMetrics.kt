package android.util

/**
 * Desktop-compatible subset of Android DisplayMetrics.
 *
 * Values are reported in Java desktop logical pixels. A density of 1 keeps
 * Android dp/sp calculations stable on macOS, Windows and Linux; this class
 * deliberately avoids querying AWT at class initialization so it is safe in
 * headless/test environments too.
 */
class DisplayMetrics {
    @JvmField var widthPixels: Int = 1280
    @JvmField var heightPixels: Int = 800
    @JvmField var density: Float = 1.0f
    @JvmField var densityDpi: Int = DENSITY_DEFAULT
    @JvmField var scaledDensity: Float = 1.0f
    @JvmField var xdpi: Float = DENSITY_DEFAULT.toFloat()
    @JvmField var ydpi: Float = DENSITY_DEFAULT.toFloat()
    @JvmField var noncompatWidthPixels: Int = widthPixels
    @JvmField var noncompatHeightPixels: Int = heightPixels
    @JvmField var noncompatDensity: Float = density
    @JvmField var noncompatDensityDpi: Int = densityDpi
    @JvmField var noncompatScaledDensity: Float = scaledDensity
    @JvmField var noncompatXdpi: Float = xdpi
    @JvmField var noncompatYdpi: Float = ydpi

    fun setTo(other: DisplayMetrics) {
        widthPixels = other.widthPixels
        heightPixels = other.heightPixels
        density = other.density
        densityDpi = other.densityDpi
        scaledDensity = other.scaledDensity
        xdpi = other.xdpi
        ydpi = other.ydpi
        noncompatWidthPixels = other.noncompatWidthPixels
        noncompatHeightPixels = other.noncompatHeightPixels
        noncompatDensity = other.noncompatDensity
        noncompatDensityDpi = other.noncompatDensityDpi
        noncompatScaledDensity = other.noncompatScaledDensity
        noncompatXdpi = other.noncompatXdpi
        noncompatYdpi = other.noncompatYdpi
    }

    fun setToDefaults() {
        widthPixels = 1280
        heightPixels = 800
        density = 1.0f
        densityDpi = DENSITY_DEFAULT
        scaledDensity = 1.0f
        xdpi = DENSITY_DEFAULT.toFloat()
        ydpi = DENSITY_DEFAULT.toFloat()
        noncompatWidthPixels = widthPixels
        noncompatHeightPixels = heightPixels
        noncompatDensity = density
        noncompatDensityDpi = densityDpi
        noncompatScaledDensity = scaledDensity
        noncompatXdpi = xdpi
        noncompatYdpi = ydpi
    }

    companion object {
        const val DENSITY_LOW = 120
        const val DENSITY_MEDIUM = 160
        const val DENSITY_DEFAULT = DENSITY_MEDIUM
        const val DENSITY_HIGH = 240
        const val DENSITY_XHIGH = 320
        const val DENSITY_XXHIGH = 480
        const val DENSITY_XXXHIGH = 640

        @JvmStatic
        fun desktop(): DisplayMetrics = DisplayMetrics().apply {
            // Toolkit can throw in headless mode; defaults above are intentional.
            runCatching {
                val size = java.awt.Toolkit.getDefaultToolkit().screenSize
                widthPixels = size.width.coerceAtLeast(1)
                heightPixels = size.height.coerceAtLeast(1)
                noncompatWidthPixels = widthPixels
                noncompatHeightPixels = heightPixels
            }
        }
    }
}
