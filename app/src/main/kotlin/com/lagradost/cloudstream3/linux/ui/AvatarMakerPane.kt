package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AvatarMaker
import javafx.geometry.Pos
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.layout.FlowPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox

/**
 * Create your own avatar (in Edit profile): style and starting look, then tabs (Hair, Face, Expression, Extras,
 * Clothes) whose choices are small previews of your avatar with that choice. Surprise me and Undo. Every change goes
 * to [onChange] as the avatar string (the background colour stays the profile editor's).
 */
class AvatarMakerPane(initial: String, private val onChange: (String) -> Unit) : VBox(12.0) {
    private var recipe = AvatarMaker.resolve(initial)
    private var background = Avatars.colourOf(initial)
    private val history = ArrayDeque<AvatarMaker.Recipe>()
    private var tab = 0
    private val tabsRow = HBox(8.0)
    private val body = VBox(10.0)

    init {
        styleClass += "card"; padding = javafx.geometry.Insets(14.0)
        val styleRow = HBox(8.0, *AvatarMaker.styles.map { (id, name) ->
            label(name, "chip").apply { onClick { if (recipe.style != id) { set(AvatarMaker.presets(id).first()); tab = 0; render() } } }
        }.toTypedArray())
        val actions = HBox(8.0,
            button("Surprise me", null, "btn-ghost", "btn-small") { set(AvatarMaker.surprise(recipe.style)); render() },
            button("Undo", Icons.REFRESH, "btn-ghost", "btn-small") { history.removeLastOrNull()?.let { recipe = it; emit(); render() } })
        children.setAll(
            HBox(12.0, label("Customise", "bold"), spacer(), actions).apply { alignment = Pos.CENTER_LEFT },
            VBox(6.0, label("Style", "faint", "small"), styleRow),
            tabsRow, body,
            label("Avatars by DiceBear (dicebear.com), drawn on this computer.", "faint", "small"),
        )
        render()
        emit()
    }

    private fun set(r: AvatarMaker.Recipe) { history.addLast(recipe); if (history.size > 50) history.removeFirst(); recipe = r; emit() }
    private fun emit() = onChange(Avatars.withColour(AvatarMaker.encode(recipe), background))

    /** A ready-made avatar was picked in the profile editor: customise that one from now on. */
    fun reset(avatar: String) { recipe = AvatarMaker.resolve(avatar); render() }

    /** The profile editor's background colour changed: keep it in what we report. */
    fun backgroundChanged(colour: String?) { background = colour }

    private fun render() {
        val tabs = AvatarMaker.tabs(recipe.style)
        tab = tab.coerceIn(0, tabs.lastIndex)
        tabsRow.children.setAll(tabs.mapIndexed { i, t -> label(t.label, "chip").apply { if (i == tab) styleClass += "selected"; onClick { tab = i; render() } } })
        val t = tabs[tab]
        body.children.setAll(t.parts.map { part ->
            val pane = FlowPane(8.0, 8.0)
            pane.children.setAll(part.values.map { value ->
                val selected = (recipe.opts[part.key] ?: "") == value
                val pick = { set(recipe.copy(opts = recipe.opts + (part.key to value))); render() }
                if (part.colour) Region().apply {
                    setMinSize(28.0, 28.0); setMaxSize(28.0, 28.0)
                    style = "-fx-background-color: #$value; -fx-background-radius: 999; -fx-border-radius: 999; -fx-cursor: hand; " +
                        "-fx-border-width: ${if (selected) 3 else 1}; -fx-border-color: ${if (selected) "white" else "rgba(255,255,255,0.25)"};"
                    onClick { pick() }
                } else StackPane(ImageView(Avatars.picture(recipe.copy(opts = recipe.opts + (part.key to value)), 120))
                    .apply { fitWidth = 60.0; fitHeight = 60.0 }).apply {
                    setMinSize(68.0, 68.0); setMaxSize(68.0, 68.0)
                    style = "-fx-background-color: rgba(255,255,255,0.06); -fx-background-radius: 14; -fx-border-radius: 14; -fx-cursor: hand; " +
                        (if (selected) "-fx-border-color: -cs-accent; -fx-border-width: 3;" else "")
                    if (value.isEmpty()) tooltip("None")
                    onClick { pick() }
                }
            })
            VBox(6.0, label(part.label, "faint", "small"), pane)
        })
    }
}
