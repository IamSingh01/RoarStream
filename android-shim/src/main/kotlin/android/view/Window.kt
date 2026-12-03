package android.view

/** Small desktop-side stand-in for android.view.View used by extension window setup code. */
open class View {
    private var visibilityFlags: Int = 0
    open fun getSystemUiVisibility(): Int = visibilityFlags
    open fun setSystemUiVisibility(flags: Int) { visibilityFlags = flags }

    companion object {
        const val SYSTEM_UI_FLAG_FULLSCREEN = 0x00000004
        const val SYSTEM_UI_FLAG_HIDE_NAVIGATION = 0x00000002
        const val SYSTEM_UI_FLAG_IMMERSIVE_STICKY = 0x00001000
        const val SYSTEM_UI_FLAG_LAYOUT_STABLE = 0x00000100
        const val SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN = 0x00000400
        const val SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION = 0x00000200
    }
}

/**
 * Compatibility surface for extensions that configure Android system bars.
 * macOS owns the actual window chrome; flags are retained for API compatibility.
 */
open class Window {
    private val desktopDecorView = View()
    private val windowAttributes = LayoutParams()
    private var windowFlags: Int = 0
    private var desktopStatusBarColor: Int = 0
    private var desktopNavigationBarColor: Int = 0

    open fun getDecorView(): View = desktopDecorView
    open fun getAttributes(): LayoutParams = windowAttributes
    open fun setAttributes(params: LayoutParams) { windowAttributes.copyFrom(params) }
    open fun addFlags(flags: Int) { this.windowFlags = this.windowFlags or flags }
    open fun clearFlags(flags: Int) { this.windowFlags = this.windowFlags and flags.inv() }
    open fun setFlags(flags: Int, mask: Int) { this.windowFlags = (this.windowFlags and mask.inv()) or (flags and mask) }
    open fun getFlags(): Int = windowFlags
    open fun setStatusBarColor(color: Int) { desktopStatusBarColor = color }
    open fun getStatusBarColor(): Int = desktopStatusBarColor
    open fun setNavigationBarColor(color: Int) { desktopNavigationBarColor = color }
    open fun getNavigationBarColor(): Int = desktopNavigationBarColor

    open class LayoutParams {
        @JvmField var width: Int = 0
        @JvmField var height: Int = 0
        @JvmField var gravity: Int = 0
        @JvmField var flags: Int = 0
        @JvmField var dimAmount: Float = 0f
        internal fun copyFrom(other: LayoutParams) {
            width = other.width; height = other.height; gravity = other.gravity
            flags = other.flags; dimAmount = other.dimAmount
        }
    }

    companion object {
        const val FLAG_FULLSCREEN = 0x00000400
        const val FLAG_KEEP_SCREEN_ON = 0x00000080
        const val FLAG_DIM_BEHIND = 0x00000002
        const val FLAG_TRANSLUCENT_STATUS = 0x04000000
        const val FLAG_TRANSLUCENT_NAVIGATION = 0x08000000
    }
}
