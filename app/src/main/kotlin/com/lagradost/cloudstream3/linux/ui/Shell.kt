package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Profiles
import javafx.animation.Interpolator
import javafx.animation.KeyFrame
import javafx.animation.KeyValue
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.layout.HBox
import javafx.scene.layout.Pane
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.shape.Rectangle
import javafx.util.Duration

/** Horizontal main navigation for RoarStream desktop. */
class TopBar(private val window: AppWindow) : VBox() {
    private val actions = HBox(12.0).apply { alignment = Pos.CENTER_LEFT; isPickOnBounds = false }
    private val tabGlider = Rectangle().apply {
        styleClass += "nav-tab-glider"
        arcWidth = 12.0
        arcHeight = 12.0
        height = 30.0
        isManaged = false
        isMouseTransparent = true
    }
    private val tabItems = HBox(2.0).apply { alignment = Pos.CENTER; isPickOnBounds = false }
    private val tabs = StackPane().apply {
        styleClass += "nav-tabs"
        alignment = Pos.CENTER_LEFT
        // The active tab is marked with an underline and accent text, without the
        // pill/oval selection that sat underneath the label.
        children.add(tabItems)
    }
    private var tabGlideTimeline: Timeline? = null
    private var gliderTab: Tab? = null
    private val round = HBox(12.0).apply { alignment = Pos.CENTER }
    private val actionRow = hbox(10.0, actions).pad(0.0, 40.0, 0.0, 40.0).apply {
        HBox.setHgrow(actions, javafx.scene.layout.Priority.ALWAYS)
        actions.maxWidth = Double.MAX_VALUE
    }
    private var tab = Tab.HOME



    init {
        val logo = StackPane(Logo(36.0)).apply {
            styleClass += "nav-logo"
            onClick { window.showHomeRoot() }
            tooltip("Home")
        }
        val brand = hbox(0.0, label("Roar", "nav-word"), label("Stream", "nav-word-accent"))
            .pad(0.0, 8.0, 0.0, 9.0)
        val pill = hbox(0.0, logo, brand, tabs).apply {
            styleClass += "nav-pill"
            alignment = Pos.CENTER_LEFT
            maxWidth = Region.USE_PREF_SIZE
            maxHeight = Region.USE_PREF_SIZE
            minWidth = Region.USE_PREF_SIZE
        }
        val row = hbox(12.0, pill, spacer(), round).pad(0.0, 22.0, 0.0, 22.0).apply {
            alignment = Pos.CENTER_LEFT
            minHeight = BAR
            maxHeight = BAR
            prefHeight = BAR
            styleClass += "topbar-row"
        }
        actionRow.apply {
            alignment = Pos.CENTER_LEFT
            minHeight = ROW
            maxHeight = ROW
            prefHeight = ROW
            isPickOnBounds = false
            isVisible = false
            styleClass += "topbar-actions"
        }
        children += listOf(row, actionRow)
        minHeight = HEIGHT
        prefHeight = HEIGHT
        maxHeight = HEIGHT
        isPickOnBounds = false
        row.isPickOnBounds = false
        render()
    }

    fun render() {
        val kids = Profiles.isKids
        tabItems.children.setAll(
            listOf(Tab.HOME, Tab.MUSIC, Tab.LIVE, Tab.WHATS_NEW, Tab.LIBRARY)
                .filter { (!kids || it.forKids) && (it != Tab.LIVE || com.lagradost.cloudstream3.linux.LiveTv.availableToProfile) }
                .map { item ->
                    label(item.label, "nav-tab").apply {
                        userData = item
                        if (item == tab) styleClass += "active"
                        onClick { if (item == Tab.HOME && window.currentTab == Tab.HOME) window.showHomeRoot() else window.show(item) }
                    }
                }
        )
        Platform.runLater { glideToTab(tab) }
        fun roundButton(item: Tab, iconName: String, action: () -> Unit) =
            StackPane(icon(iconName, 18.0)).apply {
                styleClass += "nav-round"
                if (item == tab) styleClass += "active"
                // React on press so a trackpad tap opens the page on the first click.
                setOnMousePressed { event ->
                    if (event.button == javafx.scene.input.MouseButton.PRIMARY) {
                        event.consume()
                        action()
                    }
                }
                tooltip(item.label)
            }
        val profile = Profiles.current
        val avatar = StackPane(Avatars.node(profile.avatar, 36.0, round = true)).apply {
            styleClass += "nav-avatar"
            onClick { ProfileMenu.show(this) }
            tooltip(profile.name)
        }
        round.children.setAll(listOfNotNull(
            roundButton(Tab.SEARCH, Icons.SEARCH) { window.searchFrom(tab) },
            if (!kids) roundButton(Tab.EXTENSIONS, Icons.EXTENSION) { window.show(Tab.EXTENSIONS) } else null,
            if (!kids) roundButton(Tab.SETTINGS, Icons.SETTINGS) { window.show(Tab.SETTINGS) } else null,
            StackPane(icon(Icons.FULLSCREEN, 18.0)).apply {
                styleClass += "nav-round"
                onClick { window.stage.isFullScreen = !window.stage.isFullScreen }
                tooltip("Fullscreen (F11)")
            },
            avatar
        ))
    }

    private fun glideToTab(selected: Tab) {
        val selectedNode = tabItems.children.firstOrNull { it.userData == selected }
        // Search, Extensions and Settings live outside the tab strip. Hide the indicator
        // instead of leaving it parked under the previous tab, which read as a stale
        // selection while one of the round buttons was active.
        if (selectedNode == null) {
            tabGlideTimeline?.stop()
            tabGlider.opacity = 0.0
            gliderTab = null
            return
        }
        tabs.applyCss()
        tabs.layout()
        tabItems.applyCss()
        tabItems.layout()
        val targetX = tabItems.layoutX + selectedNode.layoutX
        val targetWidth = selectedNode.boundsInParent.width.coerceAtLeast(1.0)
        val targetHeight = selectedNode.boundsInParent.height.coerceAtLeast(1.0)
        tabGlider.layoutY = (tabs.height - targetHeight) / 2.0
        tabGlideTimeline?.stop()
        tabGlider.opacity = 0.20
        if (gliderTab == null) {
            tabGlider.width = targetWidth
            tabGlider.translateX = targetX
        } else {
            tabGlideTimeline = Timeline(
                KeyFrame(Duration.ZERO,
                    KeyValue(tabGlider.translateXProperty(), tabGlider.translateX),
                    KeyValue(tabGlider.widthProperty(), tabGlider.width),
                ),
                KeyFrame(Duration.millis(220.0),
                    KeyValue(tabGlider.translateXProperty(), targetX, Interpolator.EASE_BOTH),
                    KeyValue(tabGlider.widthProperty(), targetWidth, Interpolator.EASE_BOTH),
                ),
            ).apply { playFromStart() }
        }
        gliderTab = selected
    }

    fun pageChanged(node: Node, selectedTab: Tab) {
        tab = selectedTab
        val pageActions = (node as? TopBarActions)?.topBarActions().orEmpty()
        actions.children.setAll(pageActions)
        // Reserve the action row on every page so the top bar is exactly the same height.
        actionRow.isVisible = true
        actionRow.isManaged = true
        render()
    }

    private var solidState: Boolean? = null

    fun setSolid(solid: Boolean) {
        // Home reports scroll progress on every wheel/trackpad frame. Avoid repeatedly
        // mutating CSS style classes when the top bar has not crossed its solid threshold.
        if (solidState == solid) return
        solidState = solid
        for (node in children) {
            node.styleClass.remove("solid")
            if (solid) node.styleClass += "solid"
        }
    }

    companion object {
        const val BAR = 68.0
        const val ROW = 50.0
        const val HEIGHT = BAR + ROW
    }
}

/**
 * A small floating panel under [anchor] (menus in the top bar). Drawn inside the window
 * rather than as a separate popup window, so it follows the theme like everything else.
 */
object Popover {
    fun show(anchor: Node, panel: Region, alignRight: Boolean = true, preferRightOfAnchor: Boolean = false): Pane {
        val layer = Pane().apply {
            styleClass += "popover-layer"
            onClick { Nav.window.closeOverlay() }
        }
        update(anchor, layer, panel, alignRight, preferRightOfAnchor)
        Nav.window.showOverlay(layer)
        return layer
    }

    /** Replace an open popover's contents without dismissing/reopening its overlay. */
    fun update(anchor: Node, layer: Pane, panel: Region, alignRight: Boolean = true, preferRightOfAnchor: Boolean = false) {
        val bounds = anchor.localToScene(anchor.boundsInLocal)
        panel.styleClass += "popover"
        panel.setOnMouseClicked { it.consume() }
        layer.children.setAll(panel)
        // Rebind positioning for the replacement panel while keeping the same overlay layer.
        panel.layoutXProperty().unbind()
        val sceneWidth = anchor.scene.width
        panel.layoutY = bounds.maxY + 6
        panel.layoutXProperty().bind(panel.widthProperty().map { w ->
            when {
                preferRightOfAnchor && bounds.maxX + 8 + w.toDouble() <= sceneWidth - 8 -> bounds.maxX + 8
                preferRightOfAnchor -> (bounds.minX - w.toDouble() - 8).coerceAtLeast(8.0)
                alignRight -> (bounds.maxX - w.toDouble()).coerceAtLeast(8.0)
                else -> bounds.minX.coerceAtMost(sceneWidth - w.toDouble() - 8)
            }
        })
    }

    /** A menu row: optional leading node, text, optional trailing text. */
    fun row(leading: Node?, text: String, trailing: String? = null, selected: Boolean = false, action: () -> Unit): Node =
        hbox(10.0, *listOfNotNull(leading, label(text, "popover-text"), spacer(), trailing?.let { label(it, "faint", "small") }).toTypedArray()).apply {
            styleClass += "popover-row"
            if (selected) styleClass += "selected"
            onClick { Nav.window.closeOverlay(); action() }
        }

    fun separator(): Node = Region().apply { styleClass += "popover-separator" }

    fun panel(vararg rows: Node, minWidth: Double = 190.0): VBox = VBox(2.0, *rows).apply { padding = Insets(5.0); this.minWidth = minWidth }
}
