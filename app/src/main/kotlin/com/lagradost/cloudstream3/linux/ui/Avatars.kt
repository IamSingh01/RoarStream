package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AvatarMaker

import javafx.scene.Group
import javafx.scene.Node
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.layout.Pane
import javafx.scene.paint.Color
import javafx.scene.paint.CycleMethod
import javafx.scene.paint.LinearGradient
import javafx.scene.paint.Stop
import javafx.scene.shape.Arc
import javafx.scene.shape.ArcType
import javafx.scene.shape.Circle
import javafx.scene.shape.Ellipse
import javafx.scene.shape.Polygon
import javafx.scene.shape.Rectangle
import javafx.scene.shape.SVGPath
import javafx.scene.shape.Shape
import javafx.scene.shape.StrokeLineCap
import javafx.scene.transform.Scale
import java.io.File

/**
 * Profile pictures (the same as on Android): DiceBear avatars drawn on this computer from their recipe (see
 * AvatarMaker), or a picture file ("file:<path>"). Older pictures show as a ready-made avatar, the same one Android
 * picks for them. A colour behind the picture is "…|#rrggbb".
 */
object Avatars {
    /** The picker's groups: each style's ready-made avatars (each editable in Create your own). */
    val groups: List<Pair<String, List<String>>> get() = AvatarMaker.styles.map { (id, name) -> name to AvatarMaker.presets(id).map { AvatarMaker.encode(it) } }

    fun colourOf(avatar: String): String? = avatar.substringAfter('|', "").takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }
    fun withColour(avatar: String, colour: String?): String = avatar.substringBefore('|') + (colour?.let { "|$it" } ?: "")
    fun random(): String = AvatarMaker.encode(AvatarMaker.presets().random())

    private val cache = object : java.util.LinkedHashMap<String, Image>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Image>) = size > 300
    }

    /** The recipe drawn at [px] pixels (JSVG), kept for the next time. */
    fun picture(r: AvatarMaker.Recipe, px: Int): Image? = synchronized(cache) { cache[AvatarMaker.encode(r) + "@" + px] } ?: runCatching {
        val doc = com.github.weisj.jsvg.parser.SVGLoader().load(java.io.ByteArrayInputStream(AvatarMaker.svg(r).toByteArray())) ?: return null
        val img = java.awt.image.BufferedImage(px, px, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
        doc.render(null, g, com.github.weisj.jsvg.attributes.ViewBox(0f, 0f, px.toFloat(), px.toFloat()))
        g.dispose()
        val out = javafx.scene.image.WritableImage(px, px)
        out.pixelWriter.setPixels(0, 0, px, px, javafx.scene.image.PixelFormat.getIntArgbInstance(), img.getRGB(0, 0, px, px, null, 0, px), 0, px)
        out
    }.getOrNull()?.also { synchronized(cache) { cache[AvatarMaker.encode(r) + "@" + px] = it } }

    fun node(avatar: String, size: Double, round: Boolean = true): Node {
        val pane = Pane().apply {
            setMinSize(size, size); setPrefSize(size, size); setMaxSize(size, size)
            isPickOnBounds = false
            clip = javafx.scene.shape.Circle(size / 2, size / 2, size / 2)
            colourOf(avatar)?.let { style = "-fx-background-color: $it;" }
        }
        val upstreamAnimal = avatar.removePrefix("upstream:").takeIf { avatar.startsWith("upstream:") }
        if (upstreamAnimal != null) {
            val resource = Avatars::class.java.getResourceAsStream("/ui/avatars/$upstreamAnimal.png")
            if (resource != null) {
                val image = Image(resource)
                pane.children += ImageView(image).apply { fitWidth = size; fitHeight = size; isSmooth = true }
            }
            return pane
        }
        val file = avatar.removePrefix("file:").takeIf { avatar.startsWith("file:") }?.substringBefore('|')?.let(::File)?.takeIf { it.isFile }
        val px = (size * 2).toInt().coerceIn(64, 512)
        val image = if (file != null) Image(file.toURI().toString(), size * 2, size * 2, false, true, true) else picture(AvatarMaker.resolve(avatar), px)
        if (image != null) pane.children += ImageView(image).apply { fitWidth = size; fitHeight = size; isSmooth = true }
        return pane
    }
}
