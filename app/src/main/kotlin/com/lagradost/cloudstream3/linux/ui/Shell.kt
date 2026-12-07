package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Profiles
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.layout.HBox
import javafx.scene.layout.Pane
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox

/** Horizontal main navigation for RoarStream desktop. */
class TopBar(private val window: AppWindow) : VBox() {
    private val actions = HBox(12.0).apply { alignment = Pos.CENTER_LEFT; isPickOnBounds = false }
    private val tabs = HBox(2.0).apply { styleClass += "nav-tabs"; alignment = Pos.CENTER }
    private val round = HBox(12.0).apply { alignment = Pos.CENTER }
    private val actionRow = hbox(10.0, actions).pad(0.0, 40.0, 0.0, 40.0).apply {
        HBox.setHgrow(actions, javafx.scene.layout.Priority.ALWAYS)
        actions.maxWidth = Double.MAX_VALUE
    }
    private var tab = Tab.HOME
    private var homeRootVisible = true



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
        val navItems = listOf(Tab.HOME, Tab.LIVE, Tab.WHATS_NEW, Tab.LIBRARY)
            .filter { (!kids || it.forKids) && (it != Tab.LIVE || com.lagradost.cloudstream3.linux.LiveTv.availableToProfile) }
            .map { item ->
                label(item.label, "nav-tab").apply {
                    if (item == tab && homeRootVisible) styleClass += "active"
                    onClick { window.show(item) }
                }
            }.toMutableList<Node>()
        // Calendar is a Home-only destination, not a permanent application tab.
        if (!kids && tab == Tab.HOME && homeRootVisible) {
            navItems.add(1, label("Calendar", "nav-tab").apply {
                onClick { window.push(EpisodeCalendarPage()) }
            })
            navItems.add(2, label("Health", "nav-tab").apply {
                onClick { window.push(LibraryHealthPage()) }
            })
        }
        tabs.children.setAll(navItems)
        fun roundButton(item: Tab, iconName: String, action: () -> Unit) =
            StackPane(icon(iconName, 18.0)).apply {
                styleClass += "nav-round"
                if (item == tab) styleClass += "active"
                onClick { action() }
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

    fun pageChanged(node: Node, selectedTab: Tab) {
        tab = selectedTab
        homeRootVisible = node is HomePage
        val pageActions = (node as? TopBarActions)?.topBarActions().orEmpty()
        actions.children.setAll(pageActions)
        actionRow.isVisible = pageActions.isNotEmpty()
        actionRow.isManaged = actionRow.isVisible
        render()
    }

    fun setSolid(solid: Boolean) {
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
    fun show(anchor: Node, panel: Region, alignRight: Boolean = true, preferRightOfAnchor: Boolean = false) {
        val bounds = anchor.localToScene(anchor.boundsInLocal)
        val layer = Pane().apply {
            styleClass += "popover-layer"
            onClick { Nav.window.closeOverlay() }
        }
        panel.styleClass += "popover"
        panel.setOnMouseClicked { it.consume() }
        // Let the overlay's normal JavaFX layout pulse size and style the panel.
        // For card menus, prefer the space to the right so the popup does not cover
        // the preceding poster; flip left only when there is not enough room.
        layer.children += panel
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
        Nav.window.showOverlay(layer)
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
