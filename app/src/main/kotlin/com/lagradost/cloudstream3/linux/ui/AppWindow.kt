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
import javafx.application.Application
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.Scene
import javafx.scene.control.ProgressIndicator
import javafx.scene.control.ScrollPane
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
    const val VERSION = "11.0.0"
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
            Playback.active?.quit()
            Platform.exit()
            exitProcess(0)
        }
        stage.show()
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
    var currentTab = Tab.HOME
        private set
    private val backStack: ArrayDeque<Node>
        get() = backStacks.getOrPut(currentTab) { ArrayDeque() }
    private var extensionReportJob: kotlinx.coroutines.Job? = null
    private val statusPill = hbox(8.0).apply {
        styleClass += "status-pill"
        isVisible = false
        isMouseTransparent = false
        tooltip("Click to inspect extension loading")
        setOnMouseClicked { showExtensionLoadReport() }
        maxWidth = Region.USE_PREF_SIZE
        maxHeight = Region.USE_PREF_SIZE
    }

    private val rail = VBox(6.0).apply { styleClass += "rail"; alignment = Pos.TOP_CENTER }
    private val railAvatar = StackPane().apply { styleClass += "rail-avatar" }

    init {
        Nav.window = this
        StackPane.setAlignment(topBar, Pos.TOP_CENTER)
        layout.left = dock()
        val toastHost = VBox(8.0).apply {
            alignment = Pos.BOTTOM_CENTER
            isPickOnBounds = false
            pad(0.0, 0.0, 28.0, 0.0)
        }
        Toasts.host = toastHost
        // Keep startup progress between the source selector and search/profile controls.
        // Anchoring it to the far right made it overlap the top-bar actions.
        StackPane.setAlignment(statusPill, Pos.TOP_LEFT)
        StackPane.setMargin(statusPill, Insets(16.0, 0.0, 0.0, 360.0))
        // Static splash only; no animated waves or intro sequence on any launch.
        splash = SplashScreen()
        children.addAll(wallpaper, layout, statusPill, overlay, toastHost, playerLayer, splash)

        applyTheme()
        Theme.onChange { applyTheme() }

        addEventFilter(KeyEvent.KEY_PRESSED) { e ->
            // Report a glitch: F12, or ⌘⇧R on a Mac (also over the player).
            if (e.code == KeyCode.F12 || (Os.isMac && e.isMetaDown && e.isShiftDown && e.code == KeyCode.R)) {
                GlitchWindow.report(stage); e.consume(); return@addEventFilter
            }
            (playerLayer.children.firstOrNull() as? PlayerKeys)?.let { it.handle(e); return@addEventFilter }
            when {
                Os.isMac && e.isMetaDown && !e.isShiftDown && e.code == KeyCode.R && currentTab == Tab.HOME -> {
                    (pages[Tab.HOME] as? HomePage)?.refresh()
                    e.consume()
                }
                e.code == KeyCode.ESCAPE -> { if (closeOverlay() || back()) e.consume() }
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
        show(Tab.HOME)
        Profiles.onChange { Platform.runLater { profileChanged() } }
    }

    /** Slim icon rail: logo, pages, then settings, fullscreen and the profile picture. */
    private fun dock(): Node {
        renderRail()
        return rail
    }

    private fun renderRail() {
        val logo = Logo(40.0).apply { styleClass += "rail-logo" }
        rail.children.setAll(StackPane(logo).apply { pad(2.0, 0.0, 18.0, 0.0); onClick { show(Tab.HOME) } })
        navItems.clear()
        val kids = Profiles.isKids
        // The tabs sit in a vertical pill, centred beside the page; Settings after a thin line.
        val pill = VBox(6.0).apply { styleClass += "rail-pill"; alignment = Pos.CENTER }
        rail.children += spacer()
        rail.children += pill
        Tab.entries.filter { (!kids || it.forKids) && (it != Tab.LIVE || LiveTv.availableToProfile) }.forEach { tab ->
            if (tab == Tab.SETTINGS) pill.children += Region().apply { styleClass += "rail-divider" }
            val item = StackPane(icon(tab.icon, 22.0)).apply {
                styleClass += "rail-item"
                if (tab == currentTab) styleClass += "active"
                // Navigate on the initial primary press. Waiting for MOUSE_CLICKED can
                // lose activation when the rail is overlaid/re-laid out during startup.
                setOnMousePressed { event ->
                    if (event.button == javafx.scene.input.MouseButton.PRIMARY) {
                        event.consume()
                        if (tab == Tab.SEARCH) searchFrom(tab) else show(tab)
                    }
                }
                tooltip(tab.label)
            }
            navItems[tab] = item
            pill.children += item
        }
        rail.children += spacer()
        rail.children += StackPane(icon(Icons.FULLSCREEN, 20.0)).apply {
            styleClass += "rail-item"
            onClick { stage.isFullScreen = !stage.isFullScreen }
            tooltip("Fullscreen (F11)")
        }
        railAvatar.children.setAll(Avatars.node(Profiles.current.avatar, 36.0, round = true))
        railAvatar.onClick { ProfileMenu.show(railAvatar) }
        railAvatar.tooltip(Profiles.current.name)
        rail.children += railAvatar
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
        renderRail()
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

        navItems[currentTab]?.styleClass?.remove("active")
        currentTab = tab
        navItems[tab]?.styleClass?.add("active")
        setContent(node)

        // Root pages still need their visibility hook (notably Home's initial/revisit render).
        // Retained sub-pages are already alive; calling onShow on DetailsPage would rebuild
        // its content and risk disturbing the user's exact scroll position.
        if (node === pages[tab]) (node as? Refreshable)?.onShow()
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
        val fullBleed = node is HomePage || node is LiveTvPage
        content.padding = if (fullBleed) Insets.EMPTY else Insets(TopBar.HEIGHT, 0.0, 0.0, 0.0)
        topBar.setSolid(!fullBleed)
        topBar.pageChanged(node, currentTab)
        // The initial Home can be attached while startup/splash layout is still settling.
        // Reapply its page-owned controls after the scene pulse so they are not lost during boot.
        Platform.runLater {
            if (content.children.firstOrNull() === node) {
                topBar.pageChanged(node, currentTab)
            }
        }
    }

    /** Home's Search button: searches only the extension Home shows; elsewhere, every extension. */
    fun searchFrom(tab: Tab) {
        val only = if (tab == Tab.HOME) (pages[Tab.HOME] as? HomePage)?.searchProvider else null
        show(Tab.SEARCH)
        (pages[Tab.SEARCH] as? SearchPage)?.scopeTo(only)
    }

    /** Opens Search with [query] already running (e.g. a similar title from TMDB). */
    fun search(query: String) {
        show(Tab.SEARCH)
        (pages[Tab.SEARCH] as? SearchPage)?.run(query)
    }

    /** Opens a settings category directly. */
    fun openSettings(category: String) {
        show(Tab.SETTINGS)
        (pages[Tab.SETTINGS] as? SettingsPage)?.open(category)
    }

    /** Opens a sub-page (details, view-all) on top of the current tab. */
    fun push(node: Node) {
        backStack.addLast(node)
        setContent(node)
        node.opacity = 0.0
        animate(node.opacityProperty(), 1.0, 160.0)
    }

    fun back(): Boolean {
        val top = backStack.removeLastOrNull() ?: return false
        (top as? Disposable)?.dispose()
        val node = backStack.lastOrNull() ?: page(currentTab)
        setContent(node)
        if (node !== pages[currentTab]) (node as? Refreshable)?.onShow()
        return true
    }

    fun showOverlay(node: Node) {
        overlay.children.lastOrNull()?.let { (it as? Disposable)?.dispose() }
        overlay.children.setAll(node)
    }

    fun isTopOverlay(node: Node) = overlay.children.lastOrNull() === node

    /** Closes the sheet or menu on top; a [Blocking] one (startup profile picker) only with [force]. */
    fun closeOverlay(force: Boolean = false): Boolean {
        val top = overlay.children.lastOrNull() ?: return false
        if (!force && (top as? Blocking)?.blocking == true) return true
        (top as? Disposable)?.dispose()
        overlay.children.clear()
        return true
    }

    /** While the player fills the window, hide everything else so JavaFX does no extra work. */
    fun enterPlayer(surface: Node) {
        layout.isVisible = false
        overlay.isVisible = false
        wallpaper.isVisible = false
        playerLayer.children.setAll(surface)
        surface.requestFocus()
    }

    fun exitPlayer(surface: Node) {
        playerLayer.children.remove(surface)
        layout.isVisible = true
        overlay.isVisible = true
        wallpaper.isVisible = true
        val visible = backStack.lastOrNull() ?: pages[currentTab]
        if (visible !== pages[currentTab]) (visible as? Refreshable)?.onShow()
    }

    private fun showExtensionLoadReport() {
        extensionReportJob?.cancel()
        val rows = VBox(6.0)
        val summary = label("Loading extension diagnostics…", "muted")
        val list = ScrollPane(rows).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            prefViewportHeight = 440.0
            styleClass += "report-scroll"
        }
        val close = button("Close", null, "btn-ghost", "btn-small") {
            extensionReportJob?.cancel()
            extensionReportJob = null
            closeOverlay()
        }
        val card = vbox(14.0,
            hbox(10.0, vbox(3.0, label("Extension loading report", "h2"),
                label("Live status for every installed extension. Failed entries include the underlying error.", "muted", "small")), spacer(), close),
            summary,
            list,
        ).apply {
            styleClass += "card"
            setMaxSize(760.0, 620.0)
            prefWidth = 760.0
            pad(22.0)
        }
        val backdrop = StackPane(card).apply {
            style = "-fx-background-color: rgba(0,0,0,0.68);"
            isPickOnBounds = true
        }
        showOverlay(backdrop)
        extensionReportJob = ui.launch {
            PluginManager.loadReport.collectLatest { report ->
                val failed = report.count { it.state == "Failed" }
                val loaded = report.count { it.state == "Loaded" }
                val loading = report.count { it.state == "Loading" }
                val queued = report.count { it.state == "Queued" }
                Platform.runLater {
                    if (!isTopOverlay(backdrop)) return@runLater
                    summary.text = "Loaded: $loaded   Loading: $loading   Queued: $queued   Failed: $failed   Total: ${report.size}"
                    rows.children.setAll(report.sortedWith(compareBy< com.lagradost.cloudstream3.linux.ExtensionLoadStatus> {
                        when (it.state) { "Failed" -> 0; "Loading" -> 1; "Queued" -> 2; else -> 3 }
                    }.thenBy { it.name.lowercase() }).map { item ->
                        val stateLabel = label(item.state.uppercase(), "tag")
                        val detail = label(item.detail, "muted", "small").apply {
                            isWrapText = true
                            maxWidth = 600.0
                            isVisible = item.detail.isNotBlank()
                            isManaged = isVisible
                        }
                        vbox(3.0, hbox(8.0, label(item.name, "bold"), spacer(), stateLabel), detail).apply {
                            styleClass += "card-row"
                            pad(7.0, 10.0)
                        }
                    })
                }
            }
        }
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

            // Start extension restoration immediately. The Home page listens for each
            // provider registration and can paint that provider's persisted catalog cache
            // without waiting for the slowest extension in the installation.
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
                com.lagradost.cloudstream3.linux.CloudBackup.startAuto()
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

            // Carry on with local downloads and account sync without waiting for extensions.
            runCatching { com.lagradost.cloudstream3.linux.Downloads.init() }
            runCatching { com.lagradost.cloudstream3.linux.WeTrakrSync.start() }
            stage.focusedProperty().addListener { _, _, focused ->
                if (focused) ui.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.lagradost.cloudstream3.linux.WeTrakrSync.pull() } }
                com.lagradost.cloudstream3.linux.CloudBackup.soon(always = !focused)
            }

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
                        else Toasts.show("Stream Goat ${r.version} is available", "Download" to { openUrl(r.url) }, 15.0)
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

                    // Re-attach Home after the splash has completely left the scene.
                    // This mirrors the user's manual workaround (open another tab, then
                    // return Home) without exposing a visible tab switch or user interaction.
                    // Explicit refresh also retries the persisted Home source if its provider
                    // registered while Home was covered by the splash.
                    if (currentTab == Tab.HOME) {
                        show(Tab.LIBRARY)
                        show(Tab.HOME)
                        (pages[Tab.HOME] as? HomePage)?.ensureStartupReady()
                        System.err.println("I/startup: silently reactivated Home after splash")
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
        val api = Engine.provider(apiName)
        if (api == null) {
            Toasts.show("The \"$apiName\" extension isn't loaded")
            return
        }
        window.push(DetailsPage(api, url, name, poster, null))
    }
}

/** A page that names itself in glitch reports ("Details: Dune (HDHub4U)"). */
interface GlitchNamed { val glitchName: String }
