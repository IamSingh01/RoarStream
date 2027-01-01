package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Os
import android.widget.Toast
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.linux.Engine
import com.lagradost.cloudstream3.linux.PluginManager
import com.lagradost.cloudstream3.linux.LiveTv
import com.lagradost.cloudstream3.linux.Profiles
import com.lagradost.cloudstream3.linux.Settings
import com.lagradost.cloudstream3.linux.Updates
import javafx.animation.FadeTransition
import javafx.animation.TranslateTransition
import javafx.animation.ParallelTransition
import javafx.animation.Interpolator
import javafx.application.Application
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.Parent
import javafx.scene.Scene
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
import javafx.scene.input.MouseButton
import javafx.scene.input.MouseEvent
import javafx.scene.effect.GaussianBlur
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.layout.BorderPane
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import javafx.stage.Stage
import javafx.util.Duration
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.system.exitProcess

object AppInfo {
    const val NAME = com.lagradost.cloudstream3.linux.BrandIdentity.APP_NAME
    const val VERSION = "14.1"
    const val CREDIT = com.lagradost.cloudstream3.linux.BrandIdentity.DEVELOPER_NAME
}

class DesktopApp : Application() {
    override fun start(stage: Stage) {
        // Inter (SIL OFL) for the same look on every distro; missing glyphs fall back to system fonts.
        listOf("Inter-Regular", "Inter-SemiBold", "Inter-Bold", "InterDisplay-ExtraBold").forEach { f ->
            DesktopApp::class.java.getResourceAsStream("/ui/fonts/$f.otf")?.use { javafx.scene.text.Font.loadFont(it, 13.0) }
        }
        com.lagradost.cloudstream3.linux.Settings.migrateToProfiles()
        val window = AppWindow(stage)
        val scene = Scene(window, 1366.0, 840.0, Color.web(Theme.background))
        scene.stylesheets += DesktopApp::class.java.getResource("/ui/theme.css")!!.toExternalForm()
        stage.title = AppInfo.NAME
        // The window icon is the logo in the current theme colour.
        stage.icons.setAll(Logo.image(256.0))
        Theme.onChange { stage.icons.setAll(Logo.image(256.0)) }
        stage.minWidth = 980.0
        stage.minHeight = 640.0
        stage.scene = scene
        stage.fullScreenExitHint = ""
        stage.setOnCloseRequest {
            Playback.active?.quitForExit()
            Platform.exit()
            exitProcess(0)
        }
        stage.show()
        stage.focusedProperty().addListener { _, _, focused ->
        }
        // The window is up: an installed update works (Boot drops one that never gets here).
        com.lagradost.cloudstream3.linux.Boot.started()
        // VLC starts in the background now, so the first video or Settings doesn't freeze the window (issue #68).
        Vlc.warmUp()
        val startMs = java.lang.management.ManagementFactory.getRuntimeMXBean().startTime
        System.err.println("I/app: window shown ${System.currentTimeMillis() - startMs} ms after launch")
        window.startup(repoLink)
    }

    companion object {
        private var repoLink: String? = null

        fun launch(link: String?) {
            repoLink = link
            // JavaFX warns when loaded from the classpath; harmless for an application.
            Logger.getLogger("com.sun.javafx.application.PlatformImpl").level = Level.SEVERE
            Application.launch(DesktopApp::class.java)
        }
    }
}

enum class Tab(val label: String, val icon: String, val forKids: Boolean = true) {
    HOME("Home", Icons.HOME),
    LIVE("Live TV", Icons.TV),
    MUSIC("Music", Icons.SPARK),
    WHATS_NEW("What's New", Icons.SPARK),
    SEARCH("Search", Icons.SEARCH),
    LIBRARY("My list", Icons.LIBRARY),
    EXTENSIONS("Extensions & add-ons", Icons.EXTENSION, forKids = false),
    SETTINGS("Settings", Icons.SETTINGS, forKids = false),
}

/** A page that puts its own controls in the top bar (e.g. Home's source picker). */
interface TopBarActions {
    fun topBarActions(): List<Node>

    /** True when the page has its own search box (the top bar's Search button is hidden). */
    val hasOwnSearch: Boolean get() = false
}

/**
 * Root layout, back to front: wallpaper, icon rail + pages under a floating top bar, status
 * pill, overlays (sheets, loading screen), toasts, the player surface, and the startup splash.
 */
class AppWindow(val stage: Stage) : StackPane() {
    private companion object {
        val KEYBOARD: javafx.css.PseudoClass = javafx.css.PseudoClass.getPseudoClass("keyboard")
        val ARROWS = setOf(KeyCode.UP, KeyCode.DOWN, KeyCode.LEFT, KeyCode.RIGHT)
    }

    /** True while keyboard or remote input is active; mouse and wheel input clear it. */
    val keyboardInUse: Boolean get() = pseudoClassStates.contains(KEYBOARD)

    private val wallpaper = StackPane().apply { isMouseTransparent = true }
    private val content = StackPane()
    private val topBar = TopBar(this)
    private val main = StackPane(content, topBar).apply { minWidth = 0.0 }
    private val layout = BorderPane(main)
    private val overlay = StackPane().apply { isPickOnBounds = false }
    private val playerLayer = StackPane().apply { isPickOnBounds = false }
    private val navItems = mutableMapOf<Tab, Node>()
    private val pages = mutableMapOf<Tab, Node>()
    /** Each navbar tab owns its own detail/view-all navigation stack. */
    private val backStacks = mutableMapOf<Tab, ArrayDeque<Node>>()
    private var splash: Node? = null
    private val pageFocus = java.util.WeakHashMap<Node, Node>()
    // A catalogue refresh may replace the focused card while a details page is open.
    // Keep its position in the page's keyboard focus order as a fallback.
    private val pageFocusIndex = java.util.WeakHashMap<Node, Int>()
    // Stable catalogue identity survives replacement of a Home PosterCard during refresh.
    private val pageFocusKey = java.util.WeakHashMap<Node, String>()

    // A single cancellable transition prevents overlapping animations when users switch
    // tabs rapidly. Layout bounds are never animated, so page scrolling stays independent.
    private var pageTransition: ParallelTransition? = null
    private var pageTransitionNode: Node? = null

    private fun transitionPage(node: Node, offset: Double, millis: Double = 110.0) {
        pageTransition?.stop()
        pageTransitionNode?.let { previous ->
            previous.opacity = 1.0
            previous.translateX = 0.0
        }
        pageTransitionNode = node
        node.opacity = 0.0
        node.translateX = offset
        val fade = FadeTransition(Duration.millis(millis), node).apply {
            fromValue = 0.0
            toValue = 1.0
        }
        val slide = TranslateTransition(Duration.millis(millis), node).apply {
            fromX = offset
            toX = 0.0
            interpolator = Interpolator.EASE_OUT
        }
        pageTransition = ParallelTransition(fade, slide).apply {
            setOnFinished {
                node.opacity = 1.0
                node.translateX = 0.0
                if (pageTransition === this) {
                    pageTransition = null
                    pageTransitionNode = null
                }
            }
            play()
        }
    }

    private fun savePageFocus(page: Node?) {
        val owner = scene?.focusOwner ?: return
        if (page != null && isInside(owner, page)) {
            pageFocus[page] = owner
            pageFocusIndex[page] = focusables(page).indexOf(owner).takeIf { it >= 0 } ?: 0
            val stableKey = generateSequence(owner as Node?) { it.parent }
                .takeWhile { it !== page }
                .firstNotNullOfOrNull { it.properties["roar.homeFocusKey"] as? String }
            if (stableKey == null) pageFocusKey.remove(page) else pageFocusKey[page] = stableKey
        }
    }

    private fun restorePageFocus(page: Node?) {
        if (page == null) return
        // A Home shelf can be rebuilt by an asynchronous catalog update while its
        // details page is open. Prefer the exact original card, but fall back to the
        // same keyboard-focus position when that card has been replaced.
        Platform.runLater {
            Platform.runLater {
                if (page !== content.children.firstOrNull()) return@runLater
                val remembered = pageFocus[page]
                val stableKey = pageFocusKey[page]
                val keyedCard = stableKey?.let { key ->
                    focusables(page).firstOrNull { it.properties["roar.homeFocusKey"] == key }
                }
                val target = remembered?.takeIf {
                    it.scene === scene && it.isVisible && !it.isDisabled && isInside(it, page)
                } ?: keyedCard ?: focusables(page).getOrNull(pageFocusIndex[page] ?: 0)
                if (target != null && target.scene === scene && target.isVisible && !target.isDisabled) {
                    target.requestFocus()
                    // If the remembered card is outside the viewport, bring it back into
                    // view without changing the page's previously saved scroll position.
                    generateSequence(target.parent) { it.parent }
                        .takeWhile { it !== page }
                        .filterIsInstance<ScrollPane>()
                        .forEach { it.reveal(target) }
                }
            }
        }
    }

    /**
     * A page can rebuild its rows in response to an action or a live data update.
     * Keep every visible scroll position across that rebuild so a click never
     * throws the user back to the beginning of a long page.
     */
    private data class ScrollPosition(
        val pane: ScrollPane,
        val horizontal: Double,
        val vertical: Double,
        val horizontalOffset: Double,
        val verticalOffset: Double,
    )
    private data class ScrollSnapshot(val page: Node?, val positions: List<ScrollPosition>)
    private var pressedScrollPositions: ScrollSnapshot? = null
    private var playerScrollPositions: ScrollSnapshot? = null

    private fun captureScrollPositions(target: Node?): ScrollSnapshot {
        val page = content.children.firstOrNull() ?: return ScrollSnapshot(null, emptyList())
        // Only capture scroll panes containing the clicked control. Walking every card and
        // child in a long page before every click made navigation feel unresponsive.
        val panes = generateSequence(target) { it.parent }
            .takeWhile { it !== page.parent }
            .filterIsInstance<ScrollPane>()
            .toList()
        val found = panes.map { pane ->
            val contentNode = pane.content
            val maxX = (contentNode?.boundsInLocal?.width ?: 0.0) - pane.viewportBounds.width
            val maxY = (contentNode?.boundsInLocal?.height ?: 0.0) - pane.viewportBounds.height
            val xRange = (pane.hmax - pane.hmin).takeIf { it > 0.0 } ?: 1.0
            val yRange = (pane.vmax - pane.vmin).takeIf { it > 0.0 } ?: 1.0
            ScrollPosition(
                pane, pane.hvalue, pane.vvalue,
                ((pane.hvalue - pane.hmin) / xRange) * maxX.coerceAtLeast(0.0),
                ((pane.vvalue - pane.vmin) / yRange) * maxY.coerceAtLeast(0.0),
            )
        }
        return ScrollSnapshot(page, found)
    }

    private fun restoreScrollPositions(saved: ScrollSnapshot?) {
        if (saved == null || saved.page == null || content.children.firstOrNull() !== saved.page) return
        saved.positions.forEach { position ->
            // Restore only the pane that contained the clicked control. If the action
            // replaced that pane entirely, leave the new layout alone rather than scanning
            // the whole page tree on the interaction path.
            val pane = position.pane
            if (pane.scene === scene) {
                val contentNode = pane.content
                val maxX = ((contentNode?.boundsInLocal?.width ?: 0.0) - pane.viewportBounds.width).coerceAtLeast(0.0)
                val maxY = ((contentNode?.boundsInLocal?.height ?: 0.0) - pane.viewportBounds.height).coerceAtLeast(0.0)
                val xRange = pane.hmax - pane.hmin
                val yRange = pane.vmax - pane.vmin
                pane.hvalue = if (maxX > 0.0 && xRange > 0.0)
                    pane.hmin + (position.horizontalOffset / maxX).coerceIn(0.0, 1.0) * xRange
                else position.horizontal.coerceIn(pane.hmin, pane.hmax)
                pane.vvalue = if (maxY > 0.0 && yRange > 0.0)
                    pane.vmin + (position.verticalOffset / maxY).coerceIn(0.0, 1.0) * yRange
                else position.vertical.coerceIn(pane.vmin, pane.vmax)
            }
        }
    }

    private fun restoreScrollPositionsAfterLayout(saved: ScrollSnapshot?) {
        Platform.runLater {
            Platform.runLater {
                restoreScrollPositions(saved)
            }
        }
    }

    var currentTab = Tab.HOME
        private set
    private val backStack: ArrayDeque<Node>
        get() = backStacks.getOrPut(currentTab) { ArrayDeque() }
    private val statusPill = hbox(8.0).apply {
        styleClass += "status-pill"
        isVisible = false
        isMouseTransparent = true
        maxWidth = Region.USE_PREF_SIZE
        maxHeight = Region.USE_PREF_SIZE
    }

    init {
        Nav.window = this
        StackPane.setAlignment(topBar, Pos.TOP_CENTER)
        val toastHost = VBox(8.0).apply {
            alignment = Pos.BOTTOM_CENTER
            isPickOnBounds = false
            pad(0.0, 0.0, 28.0, 0.0)
        }
        Toasts.host = toastHost
        StackPane.setAlignment(statusPill, Pos.TOP_CENTER)
        StackPane.setMargin(statusPill, Insets(8.0, 0.0, 0.0, 0.0))
        // Static splash only; no animated waves or intro sequence on any launch.
        splash = SplashScreen()
        children.addAll(wallpaper, layout, statusPill, overlay, toastHost, playerLayer, splash)

        applyTheme()
        Theme.onChange { applyTheme() }

        // Buttons can rebuild parts of a page. Snapshot scroll positions before the
        // action and restore after layout, even if the pointer moved a few pixels while
        // clicking. Real drags and scrollbar manipulation are left untouched.
        var pressSceneX = 0.0
        var pressSceneY = 0.0
        var pressWasScrollbar = false
        addEventFilter(MouseEvent.MOUSE_PRESSED) { e ->
            if (e.button == MouseButton.PRIMARY) {
                pressSceneX = e.sceneX
                pressSceneY = e.sceneY
                pressWasScrollbar = generateSequence(e.target as? Node) { it.parent }
                    .any { it is javafx.scene.control.ScrollBar }
                pressedScrollPositions = if (pressWasScrollbar) null else captureScrollPositions(e.target as? Node)
            }
        }
        addEventFilter(MouseEvent.MOUSE_RELEASED) { e ->
            if (e.button == MouseButton.PRIMARY) {
                val moved = kotlin.math.hypot(e.sceneX - pressSceneX, e.sceneY - pressSceneY)
                val saved = pressedScrollPositions
                if (!pressWasScrollbar && moved <= 8.0 && saved?.positions?.isNotEmpty() == true) restoreScrollPositionsAfterLayout(saved)
                pressedScrollPositions = null
                pressWasScrollbar = false
            }
        }

        addEventFilter(MouseEvent.MOUSE_PRESSED) { pseudoClassStateChanged(KEYBOARD, false) }
        addEventFilter(javafx.scene.input.ScrollEvent.SCROLL) { pseudoClassStateChanged(KEYBOARD, false) }
        addEventFilter(KeyEvent.KEY_PRESSED) { e ->
            pseudoClassStateChanged(KEYBOARD, true)
            // Report a glitch: F12, or ⌘⇧R on a Mac (also over the player).
            if (e.code == KeyCode.F12 || (Os.isMac && e.isMetaDown && e.isShiftDown && e.code == KeyCode.R)) {
                GlitchWindow.report(stage); e.consume(); return@addEventFilter
            }
            (playerLayer.children.firstOrNull() as? PlayerKeys)?.let { it.handle(e); return@addEventFilter }
            val target = e.target as? Node
            val plain = !e.isShiftDown && !e.isShortcutDown && !e.isAltDown && !e.isControlDown
            when {
                // JavaFX on macOS does not activate a focused button with Enter by default.
                Os.isMac && e.code == KeyCode.ENTER && plain &&
                    target is javafx.scene.control.ButtonBase && target !is javafx.scene.control.MenuButton -> {
                    if (enterArmed == null && !target.isDisabled) {
                        enterArmed = target
                        target.arm()
                    }
                    e.consume()
                }
                e.code == KeyCode.BACK_SPACE && target !is javafx.scene.control.TextInputControl &&
                    (target as? javafx.scene.control.ComboBoxBase<*>)?.isEditable != true -> {
                    if (closeOverlay() || back()) e.consume()
                }
                e.code in ARROWS && plain && target != null &&
                    (arrowsMoveFocus(target) || arrowsLeave(target, e.code)) -> {
                    if (moveFocus(target, e.code, focusScope() ?: content)) e.consume()
                }
                Os.isMac && e.isMetaDown && !e.isShiftDown && e.code == KeyCode.R && currentTab == Tab.HOME -> {
                    (pages[Tab.HOME] as? HomePage)?.refresh()
                    e.consume()
                }
                e.code == KeyCode.ESCAPE -> {
                    if (currentTab == Tab.MUSIC && stage.isFullScreen) {
                        stage.isFullScreen = false
                        e.consume()
                    } else if (closeOverlay() || back()) e.consume()
                }
                e.code == KeyCode.TAB && !e.isShortcutDown && overlay.children.isNotEmpty() &&
                    scene?.focusOwner !is javafx.scene.control.TextArea -> {
                    if (tabInOverlay(e.isShiftDown)) e.consume()
                }
                e.code == KeyCode.F11 || (Os.isMac && e.code == KeyCode.F && e.isControlDown && e.isMetaDown) ->
                    { stage.isFullScreen = !stage.isFullScreen; e.consume() }
                e.code == KeyCode.LEFT && e.isAltDown -> { back(); e.consume() }
                // macOS: ⌘[ goes back, ⌘W closes the window (⌘Q quits through the app menu).
                Os.isMac && e.isMetaDown && e.code == KeyCode.OPEN_BRACKET -> { back(); e.consume() }
                Os.isMac && e.isMetaDown && e.code == KeyCode.W -> { stage.close(); e.consume() }
                (e.code == KeyCode.F && e.isShortcutDown && !(Os.isMac && e.isControlDown)) || (e.code == KeyCode.SLASH && e.target !is javafx.scene.control.TextInputControl) -> {
                    show(Tab.SEARCH); (pages[Tab.SEARCH] as? SearchPage)?.focusField(); e.consume()
                }
            }
        }
        addEventFilter(KeyEvent.KEY_RELEASED) { e ->
            val armed = enterArmed ?: return@addEventFilter
            if (e.code != KeyCode.ENTER) return@addEventFilter
            enterArmed = null
            e.consume()
            if (armed.isArmed && e.target === armed) {
                armed.disarm()
                armed.fire()
            } else armed.disarm()
        }
        show(Tab.HOME)
        Profiles.onChange { Platform.runLater { profileChanged() } }
        sceneProperty().addListener { _, _, attached ->
            attached?.focusOwnerProperty()?.addListener { _, old, now ->
                keepFocusInOverlay(old, now)
                keepClearOfTopBar(now)
                enterArmed?.takeIf { it !== now }?.let {
                    it.disarm()
                    enterArmed = null
                }
            }
        }
    }

    private var enterArmed: javafx.scene.control.ButtonBase? = null

    /** Controls which handle arrows themselves can leave at their edges for remote navigation. */
    private fun arrowsLeave(target: Node, code: KeyCode): Boolean = when (target) {
        is javafx.scene.control.TextField ->
            (code == KeyCode.UP || code == KeyCode.DOWN) &&
                (target.properties["keys.ownArrows"] as? () -> Boolean)?.invoke() != true
        is javafx.scene.control.ComboBoxBase<*> ->
            !target.isEditable && !target.isShowing &&
                (code == KeyCode.LEFT || code == KeyCode.RIGHT)
        else -> false
    }

    /** Clickable cards in scrolling shelves use arrows for spatial focus, not page scrolling. */
    private fun arrowsMoveFocus(target: Node): Boolean =
        ("clickable" in target.styleClass ||
            (target is javafx.scene.control.ButtonBase && target !is javafx.scene.control.MenuButton)) &&
            generateSequence(target.parent) { it.parent }.any { it is ScrollPane }

    /** The active overlay (or an inner sheet) is the only directional-focus scope while it is open. */
    private fun focusScope(): Node? = overlay.children.lastOrNull()

    /** A focus change must not escape behind a modal overlay, even when a key targets a page control. */
    private fun keepFocusInOverlay(old: Node?, now: Node?) {
        val top = overlay.children.lastOrNull() ?: return
        if (now == null || !overlay.isVisible || playerLayer.children.isNotEmpty() || isInside(now, overlay)) return
        Platform.runLater {
            val owner = scene?.focusOwner
            if (overlay.children.lastOrNull() !== top || !overlay.isVisible ||
                playerLayer.children.isNotEmpty() || owner == null || isInside(owner, overlay)) return@runLater
            (old?.takeIf { it.scene != null && isInside(it, top) } ?: focusables(top).firstOrNull())?.requestFocus()
        }
    }

    /** Keep keyboard-focused content below the floating top bar visible while navigating. */
    private fun keepClearOfTopBar(now: Node?) {
        if (now == null || !now.isFocusTraversable || !keyboardInUse ||
            !isInside(now, content) || content.padding.top > 0.0) return
        Platform.runLater {
            if (scene?.focusOwner !== now) return@runLater
            val pane = generateSequence(now.parent) { it.parent }
                .takeWhile { it !== content }
                .filterIsInstance<ScrollPane>().lastOrNull() ?: return@runLater
            val minY = now.localToScene(now.layoutBounds)?.minY ?: return@runLater
            val under = TopBar.HEIGHT + 10.0 - minY
            val extra = ((pane.content as? Region)?.height ?: return@runLater) - pane.viewportBounds.height
            if (under > 0.0 && extra > 0.0)
                pane.vvalue = (pane.vvalue - under / extra).coerceIn(0.0, 1.0)
        }
    }

    /** After switching profile: its own look, library and home; kids lose the grown-up pages. */
    private fun profileChanged() {
        backStacks.values.forEach { stack ->
            stack.forEach { (it as? Disposable)?.dispose() }
        }
        backStacks.clear()
        pages.values.forEach { (it as? Disposable)?.dispose() }
        pages.clear()
        Theme.changed()
        Vlc.optionsChanged(Playback.active != null)
        topBar.render()
        PluginManager.bumpVersion()
        show(Tab.HOME)
    }

    /** The top bar sits over the page; it turns solid once the page scrolls under it. */
    fun setTopBarSolid(solid: Boolean) = topBar.setSolid(solid)

    private fun applyTheme() {
        style = Theme.rootStyle()
        scene?.fill = Color.web(Theme.background)
        styleClass.remove("glass")
        if (Theme.isGlass) styleClass += "glass"
        val path = Theme.wallpaper
        if (path == null) {
            wallpaper.children.setAll(listOfNotNull(
                if (Theme.isGlass) Region().apply { style = Theme.glassBackdropStyle(); isMouseTransparent = true } else null,
            ))
            return
        }
        val view = ImageView(Image(File(path).toURI().toString(), 1920.0, 1080.0, true, true, true)).apply {
            isPreserveRatio = false
            fitWidthProperty().bind(this@AppWindow.widthProperty())
            fitHeightProperty().bind(this@AppWindow.heightProperty())
            if (Theme.wallpaperBlur || Theme.isGlass) effect = GaussianBlur(if (Theme.isGlass) 40.0 else 28.0)
        }
        val dim = Region().apply { styleClass += "wallpaper-dim"; opacity = Theme.wallpaperDim }
        wallpaper.children.setAll(view, dim)
    }

    private fun page(tab: Tab): Node = pages.getOrPut(tab) {
        when (tab) {
            Tab.HOME -> HomePage()
            Tab.LIVE -> LiveTvPage()
            Tab.MUSIC -> MusicPage()
            Tab.WHATS_NEW -> WhatsNewPage()
            Tab.SEARCH -> SearchPage()
            Tab.LIBRARY -> LibraryPage()
            Tab.EXTENSIONS -> ExtensionsPage()
            Tab.SETTINGS -> SettingsPage()
        }
    }

    fun show(tab: Tab) {
        if (Profiles.isKids && !tab.forKids) return
        if (tab == Tab.LIVE && !LiveTv.availableToProfile) return

        // Keep a separate navigation stack for every navbar tab. A movie/show details page
        // (and its scroll, season and episode selection) must remain alive when another tab
        // is opened, then be restored exactly as it was.
        val targetStack = backStacks.getOrPut(tab) { ArrayDeque() }
        val node = targetStack.lastOrNull() ?: page(tab)
        if (tab == currentTab && content.children.firstOrNull() === node) return

        val previous = content.children.firstOrNull()
        savePageFocus(previous)
        currentTab = tab
        setContent(node)
        restorePageFocus(node)
        // Main-tab changes use the same lightweight motion as detail-page navigation.
        // Skip the initial attach; animate only a real switch between different pages.
        if (previous != null && previous !== node) {
            transitionPage(node, 10.0, 110.0)
        }

        // Root pages still need their visibility hook (notably Home's initial/revisit render).
        // Retained sub-pages are already alive; calling onShow on DetailsPage would rebuild
        // its content and risk disturbing the user's exact scroll position.
        if (node === pages[tab]) (node as? Refreshable)?.onShow()

        // Switching tabs always starts the newly opened page at the top. Pages used to
        // restore a stale saved offset after their content had been rebuilt, which made
        // navigation land half-way down the page (or jump back up) unpredictably.
        if (previous != null && previous !== node) {
            Platform.runLater {
                Platform.runLater {
                    if (content.children.firstOrNull() !== node) return@runLater
                    node.lookupAll(".scroll-pane").forEach { pane ->
                        if (pane is ScrollPane && pane.scene != null) pane.vvalue = 0.0
                    }
                }
            }
        }
    }

    /** Logo action: explicitly return to the Home root, unlike the Home navbar tab. */
    fun showHomeRoot() {
        val homeStack = backStacks.getOrPut(Tab.HOME) { ArrayDeque() }
        homeStack.forEach { (it as? Disposable)?.dispose() }
        homeStack.clear()
        show(Tab.HOME)
    }

    /** Rebind page-owned top-bar controls after a page is attached to the scene. */
    fun refreshTopBarActions(node: Node) {
        if (content.children.firstOrNull() === node) topBar.pageChanged(node, currentTab)
    }

    /** Shows a page under the top bar; Home's banner runs underneath it, other pages start below. */
    private fun setContent(node: Node) {
        content.children.setAll(node)
        com.lagradost.cloudstream3.linux.Glitch.screen = (node as? GlitchNamed)?.glitchName ?: "${currentTab.label}" +
            (if (node !== pages[currentTab]) " → ${node.javaClass.simpleName.removeSuffix("Page")}" else "")
        com.lagradost.cloudstream3.linux.Glitch.step("Opened ${com.lagradost.cloudstream3.linux.Glitch.screen}")
        // The top bar keeps the same height on every page; only the content below it
        // changes, so navigation never shifts the chrome up or down.
        content.padding = Insets(TopBar.HEIGHT + 4.0, 0.0, 0.0, 0.0)
        topBar.setSolid(true)
        topBar.pageChanged(node, currentTab)
        // The initial Home can be attached while startup/splash layout is still settling.
        // Reapply its page-owned controls after the scene pulse so they are not lost during boot.
        Platform.runLater {
            if (content.children.firstOrNull() === node) {
                topBar.pageChanged(node, currentTab)
            }
        }
    }

    /** Navbar Search keeps the Search page's current dropdown scope (All sources by default). */
    fun searchFrom(tab: Tab) {
        // Clicking Search again while already inside Search returns to its main search page,
        // clearing any provider-specific View All/results sub-page on that tab.
        if (currentTab == Tab.SEARCH) {
            val searchStack = backStacks.getOrPut(Tab.SEARCH) { ArrayDeque() }
            searchStack.forEach { (it as? Disposable)?.dispose() }
            searchStack.clear()
        }
        show(Tab.SEARCH)
        (pages[Tab.SEARCH] as? SearchPage)?.prepareNavbarSearch()
    }

    /** Opens Search with [query] already running (e.g. a similar title from TMDB). */
    fun search(query: String) = search(query, null)

    /** Opens Search scoped to one extension, or all extensions when [provider] is null. */
    fun search(query: String, provider: String?) {
        show(Tab.SEARCH)
        (pages[Tab.SEARCH] as? SearchPage)?.let { page ->
            page.scopeTo(provider, rerun = false)
            page.run(query)
        }
    }

    /** Opens a settings category directly. */
    fun openSettings(category: String) {
        show(Tab.SETTINGS)
        (pages[Tab.SETTINGS] as? SettingsPage)?.open(category)
    }

    /** Opens a sub-page (details, view-all) on top of the current tab. */
    fun push(node: Node) {
        val below = backStack.lastOrNull() ?: pages[currentTab]
        val openedFromKeyboardFocus = below != null && isInside(scene?.focusOwner, below)
        savePageFocus(below)
        backStack.addLast(node)
        setContent(node)
        if (openedFromKeyboardFocus) {
            node.applyCss()
            focusables(node).firstOrNull()?.requestFocus()
        }
        // A short fade plus a subtle horizontal movement makes sub-page navigation
        // feel continuous without animating layout bounds or disturbing scroll state.
        transitionPage(node, 14.0, 120.0)
    }

    fun back(): Boolean {
        val top = backStack.removeLastOrNull() ?: return false
        (top as? Disposable)?.dispose()
        val node = backStack.lastOrNull() ?: page(currentTab)
        setContent(node)
        if (node !== pages[currentTab]) (node as? Refreshable)?.onShow()
        restorePageFocus(node)
        // Mirror the push transition when returning to the previous page.
        transitionPage(node, -14.0, 120.0)
        return true
    }

    private var focusBeforeOverlay: Node? = null
    private var selectionBeforeOverlay: Pair<Int, Int>? = null

    fun showOverlay(node: Node) {
        // The player normally hides the app overlay layer to avoid rendering it.
        // If a player control opens a chooser (for example Download), reveal that
        // layer above the player instead of leaving the sheet hidden behind it.
        overlay.isVisible = true
        if (playerLayer.children.isNotEmpty()) overlay.toFront()
        overlay.children.lastOrNull()?.let { (it as? Disposable)?.dispose() }
        if (overlay.children.isEmpty()) {
            focusBeforeOverlay = scene?.focusOwner?.takeIf { !isInside(it, overlay) }
            selectionBeforeOverlay = (focusBeforeOverlay as? javafx.scene.control.TextInputControl)?.let {
                it.anchor to it.caretPosition
            }
        }
        overlay.children.setAll(node)
        // Move focus into the sheet without walking and allocating a list of every
        // control in a potentially huge menu (the Home source picker can contain hundreds).
        // CSS is applied naturally on the next JavaFX pulse; control focusability is
        // already known from the control type and does not require a forced subtree pass.
        fun firstFocusable(accept: (Node) -> Boolean): Node? {
            fun visit(candidate: Node): Node? {
                if (!candidate.isVisible || candidate.isDisabled) return null
                if (candidate.isFocusTraversable && accept(candidate)) return candidate
                if (candidate is Parent) {
                    for (child in candidate.childrenUnmodifiable) {
                        visit(child)?.let { return it }
                    }
                }
                return null
            }
            return visit(node)
        }
        val textInput = javafx.scene.control.TextInputControl::class.java
        (firstFocusable { !textInput.isInstance(it) && "btn-icon" !in it.styleClass }
            ?: firstFocusable { !textInput.isInstance(it) }
            ?: firstFocusable { true })?.requestFocus()
    }

    private fun tabInOverlay(backwards: Boolean): Boolean {
        val top = overlay.children.lastOrNull() ?: return false
        val controls = focusables(top)
        if (controls.isEmpty()) return false
        val current = controls.indexOf(scene?.focusOwner)
        val target = when {
            current < 0 -> if (backwards) controls.last() else controls.first()
            backwards && current == 0 -> controls.last()
            !backwards && current == controls.lastIndex -> controls.first()
            backwards -> controls[current - 1]
            else -> controls[current + 1]
        }
        target.requestFocus()
        generateSequence(target.parent) { it.parent }.filterIsInstance<ScrollPane>().forEach { it.reveal(target) }
        return true
    }

    fun isTopOverlay(node: Node) = overlay.children.lastOrNull() === node

    /** Closes the sheet or menu on top; a [Blocking] one (startup profile picker) only with [force]. */
    fun closeOverlay(force: Boolean = false): Boolean {
        val top = overlay.children.lastOrNull() ?: return false
        if (!force && (top as? Blocking)?.blocking == true) return true
        (top as? Disposable)?.dispose()
        overlay.children.clear()
        // Keep the normal full-screen player unobstructed after its chooser closes.
        if (playerLayer.children.isNotEmpty()) overlay.isVisible = false
        focusBeforeOverlay?.takeIf {
            it.scene === scene && !it.isDisabled &&
                generateSequence(it) { node -> node.parent }.all { node -> node.isVisible }
        }?.let { previous ->
            previous.requestFocus()
            val selection = selectionBeforeOverlay
            if (previous is javafx.scene.control.TextInputControl && selection != null) Platform.runLater {
                if (previous.isFocused) previous.selectRange(
                    selection.first.coerceAtMost(previous.length),
                    selection.second.coerceAtMost(previous.length),
                )
            }
        }
        focusBeforeOverlay = null
        selectionBeforeOverlay = null
        return true
    }

    /** While the player fills the window, hide everything else so JavaFX does no extra work. */
    fun enterPlayer(surface: Node) {
        savePageFocus(backStack.lastOrNull() ?: pages[currentTab])
        // Playback hides the page but must not lose its scroll position when the
        // player closes, even if watch-progress callbacks refresh the page meanwhile.
        playerScrollPositions = captureScrollPositions(scene.focusOwner)
        layout.isVisible = false
        overlay.isVisible = false
        wallpaper.isVisible = false
        (surface as? Region)?.apply {
            maxWidth = Double.MAX_VALUE
            maxHeight = Double.MAX_VALUE
        }
        playerLayer.children.setAll(surface)
        playerLayer.requestLayout()
        surface.requestFocus()
    }

    fun exitPlayer(surface: Node) {
        playerLayer.children.remove(surface)
        layout.isVisible = true
        overlay.isVisible = true
        wallpaper.isVisible = true

        // Restore the exact page beneath the player, including a movie/show details
        // page held on the current tab's navigation stack. Do not fall back to Home.
        val visible = backStack.lastOrNull() ?: page(currentTab)
        setContent(visible)
        if (visible !== pages[currentTab]) (visible as? Refreshable)?.onShow()
        restorePageFocus(visible)
        val saved = playerScrollPositions
        playerScrollPositions = null
        restoreScrollPositionsAfterLayout(saved)
    }

    fun startup(repoLink: String?) {
        Toast.showHandler = { msg -> Platform.runLater { Toasts.show(msg) } }
        // The last run didn't close properly (a crash in the video engine, a force-quit freeze): say what's known.
        com.lagradost.cloudstream3.linux.Glitch.pending?.let { report ->
            if (System.getenv("CS_SCREENSHOT") == null) javafx.animation.PauseTransition(javafx.util.Duration.seconds(4.5)).apply {
                setOnFinished { GlitchWindow.showCrash(stage, report) }
            }.play()
        }
        ui.launch {
            PluginManager.progress.collectLatest { p ->
                (splash as? SplashScreen)?.status(if (p.total == 0) "Starting…" else "Loading extensions ${p.done}/${p.total}")
                statusPill.isVisible = p.running && splash == null
                statusPill.children.setAll(
                    ProgressIndicator().apply { setPrefSize(16.0, 16.0); setMaxSize(16.0, 16.0) },
                    label("Loading extensions ${p.done}/${p.total}", "small"),
                )
            }
        }
        ui.launch {
            val shownAt = System.currentTimeMillis()
            System.err.println("I/startup: Home startup pipeline entered; tab=${currentTab}")
            if (System.getenv("CS_SCREENSHOT_ONLY") == "intro") Screenshots.captureIntro(this@AppWindow)

            // Restore the saved Home extension first. Its cached shelves appear
            // immediately, and its live Home feed finishes before the other extensions
            // begin loading in parallel.
            val loading = launch {
                // Restore Stremio add-ons at the same time as extensions. A saved Home source
                // may be a Stremio catalog; waiting for every CloudStream extension first
                // unnecessarily leaves that source idle behind the splash screen.
                val addonsStarted = System.nanoTime()
                val addonRestore = async {
                    runCatching { com.lagradost.cloudstream3.linux.StremioAddons.preinstall() }
                        .also { result ->
                            result.onFailure { System.err.println("W/startup: Stremio add-on restore failed: $it") }
                            System.err.println("I/startup: Stremio add-on restore ${(System.nanoTime() - addonsStarted) / 1_000_000} ms; added=${result.getOrDefault(emptyList()).size}")
                        }
                }

                val pluginLoadStarted = System.nanoTime()
                System.err.println("I/startup: extension loading started")
                val failures = withContext(Engine.dispatcher) { PluginManager.loadAll() }
                System.err.println("I/startup: extension loading ${(System.nanoTime() - pluginLoadStarted) / 1_000_000} ms; providers=${Engine.providers().size}")
                addonRestore.await()
                // Home uses this flag to decide when it is safe to show the final empty state.
                // Set it only after both extension and built-in Stremio restoration have finished.
                PluginManager.completeInitialLoad()
                System.err.println("I/startup: all initial providers ready; providers=${Engine.providers().size}")
                PluginManager.bumpVersion()
                if (failures.isNotEmpty()) {
                    Toasts.show("${failures.size} extension(s) failed to load", "Details" to { show(Tab.EXTENSIONS) }, 6.0)
                }
            }

            // Keep the splash only briefly; extension loading is already underway.
            delay((1100 - (System.currentTimeMillis() - shownAt)).coerceAtLeast(0))
            if (Profiles.all().size > 1 && (Profiles.askOnStart || Profiles.current.pin != null) && System.getenv("CS_SCREENSHOT") == null) {
                showOverlay(ProfilePicker(startup = true))
            }
            hideSplash()

            // Carry on with local downloads without waiting for extensions.
            runCatching { com.lagradost.cloudstream3.linux.Downloads.init() }

            // Network/update work is deliberately downstream of the first usable Home screen.
            launch {
                loading.join()
                if (Settings.autoUpdateExtensions) {
                    val updated = withContext(Engine.dispatcher) { runCatching { PluginManager.updateAll() }.getOrDefault(emptyList()) }
                    if (updated.isNotEmpty()) Toasts.show("Updated ${updated.joinToString()}")
                }
                if (Settings.autoInstallExtensions) {
                    val added = withContext(Engine.dispatcher) { runCatching { PluginManager.installMissing(includeNew = true) }.getOrDefault(emptyList()) }
                    if (added.isNotEmpty()) Toasts.show("Installed ${added.size} new extension(s)")
                }
                if (Settings.checkUpdates && System.currentTimeMillis() - Updates.lastCheck > 20 * 3600_000L &&
                    System.getenv("CS_SCREENSHOT") == null) {
                    Updates.lastCheck = System.currentTimeMillis()
                    runCatching { Updates.check(AppInfo.VERSION) }.getOrNull()?.let { r ->
                        if (r.patch != null) Toasts.show("${AppInfo.NAME} ${r.version} is available (${"%.1f".format(r.patch.size / 1048576.0)} MB)",
                            "Settings" to { show(Tab.SETTINGS) }, 15.0)
                        else Toasts.show("RoarStream ${r.version} is available", "Download" to { openUrl(r.url) }, 15.0)
                    }
                }
                Screenshots.runIfRequested(this@AppWindow)
            }
        }
        repoLink?.let {
            show(Tab.EXTENSIONS)
            (pages[Tab.EXTENSIONS] as? ExtensionsPage)?.promptAddRepository(it)
        }
    }

    private fun hideSplash() {
        val node = splash ?: return
        splash = null
        statusPill.isVisible = PluginManager.progress.value.running
        FadeTransition(Duration.millis(320.0), node).apply {
            toValue = 0.0
            setOnFinished {
                children.remove(node)
                // Splash removal is the final startup layout change; restore the active
                // page's controls once the Home screen is fully uncovered.
                Platform.runLater {
                    val visible = content.children.firstOrNull()
                    if (visible != null) topBar.pageChanged(visible, currentTab)

                    // Rebind Home after the splash has completely left the scene without
                    // building and switching to another page. Refresh its top-bar actions,
                    // render against the providers registered meanwhile, and retry the
                    // persisted Home source if its provider registered during the splash.
                    if (currentTab == Tab.HOME) {
                        (pages[Tab.HOME] as? HomePage)?.let { home ->
                            refreshTopBarActions(home)
                            home.onShow()
                            home.ensureStartupReady()
                        }
                        System.err.println("I/startup: rebound Home after splash")
                    }
                }
            }
        }.play()
    }
}

/** Pages that refresh when navigated to. */
interface Refreshable {
    fun onShow()
}

/** Pages/overlays that cancel their work when closed. */
interface Disposable {
    fun dispose()
}

/** Global navigation entry points. */
object Nav {
    lateinit var window: AppWindow

    fun open(api: MainAPI, item: SearchResponse) =
        window.push(DetailsPage(api, item.url, item.name, item.posterUrl, item.posterHeaders))

    fun open(apiName: String, url: String, name: String, poster: String?) {
        // Resolve against every loaded provider, not only the current Home/search filters.
        Engine.allProviders().firstOrNull { it.name.equals(apiName, ignoreCase = true) }?.let { api ->
            window.push(DetailsPage(api, url, name, poster, null))
            return
        }

        // A history entry can be restored before its extension has finished loading.
        // Load that installed extension on demand instead of failing the click.
        val installed = PluginManager.installed().firstOrNull {
            it.internalName.equals(apiName, ignoreCase = true) ||
                it.name?.equals(apiName, ignoreCase = true) == true
        }
        if (installed == null) {
            Toasts.show("The \"$apiName\" extension is not installed.")
            return
        }
        Toasts.show("Loading $apiName…")
        ui.launch {
            runCatching { PluginManager.ensureLoaded(installed.internalName) }
                .onSuccess { plugin ->
                    val api = plugin.providers.firstOrNull { it.name.equals(apiName, ignoreCase = true) }
                        ?: Engine.allProviders().firstOrNull { it.name.equals(apiName, ignoreCase = true) }
                    if (api != null) window.push(DetailsPage(api, url, name, poster, null))
                    else Toasts.show("$apiName loaded, but its title provider was not registered.")
                }
                .onFailure { Toasts.show("Couldn't load $apiName: ${it.message ?: it}") }
        }
    }
}

/** A page that names itself in glitch reports ("Details: Dune (HDHub4U)"). */
interface GlitchNamed { val glitchName: String }
