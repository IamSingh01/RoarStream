package com.lagradost.cloudstream3.linux.ui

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
 * Profile pictures: Stream Goat's own pictures (goats and animals, "art:<name>", from art/ via scripts/art.py),
 * twelve simple characters drawn from shapes on a colour of your choice ("character:color"), or a picture file
 * ("file:<path>").
 */
object Avatars {
    /** The pictures, in the order the profile editor shows them. */
    val pictures = listOf(
        "roar-lion", "roar-tiger", "roar-wolf", "roar-panther", "roar-crocodile", "goat-white", "goat-blue", "goat-gold", "goat-green", "goat-pink", "goat-grey", "goat-midnight", "goat-orange", "goat-coral", "goat-king", "goat-dj", "goat-cap", "goat-cowboy", "goat-professor", "goat-party", "cow", "sheep", "pig", "dog", "kitten", "cat", "duck", "chicken", "ram", "rabbit", "horse", "donkey", "llama", "rooster", "bear", "elephant", "gorilla", "giraffe", "raccoon", "penguin", "fox", "red-panda", "owl", "shark", "lion"
    )

    private val pictureCache = java.util.concurrent.ConcurrentHashMap<String, Image>()

    private fun picture(name: String): Image? = pictureCache[name] ?: Avatars::class.java.getResource("/ui/avatars/$name.png")
        ?.let { Image(it.toExternalForm(), 256.0, 256.0, true, true, false) }?.also { pictureCache[name] = it }

    val characters = listOf("smile", "cat", "bear", "panda", "robot", "alien", "ghost", "fox", "frog", "owl", "monster", "astro", "lion", "tiger", "wolf", "panther")
    val colors = linkedMapOf(
        "blue" to "#3b82f6", "red" to "#ef4444", "green" to "#10b981", "purple" to "#8b5cf6",
        "orange" to "#f97316", "pink" to "#ec4899", "teal" to "#14b8a6", "yellow" to "#eab308",
    )

    fun node(avatar: String, size: Double, round: Boolean = false): Node {
        val pane = Pane().apply {
            setMinSize(size, size); setPrefSize(size, size); setMaxSize(size, size)
            isPickOnBounds = false
        }
        // Custom RoarStream animal portraits join the upstream illustrated collection.
        if (avatar.startsWith("art:roar-")) {
            val character = avatar.removePrefix("art:roar-")
            val base = when (character) {
                "lion" -> Color.web("#b85d37")
                "tiger" -> Color.web("#d97732")
                "wolf" -> Color.web("#71849a")
                "panther" -> Color.web("#38334c")
                else -> Color.web("#597c3e")
            }
            val bg = Rectangle(100.0, 100.0).apply {
                fill = LinearGradient(0.0, 0.0, 1.0, 1.0, true, CycleMethod.NO_CYCLE, Stop(0.0, base.brighter()), Stop(1.0, base.darker()))
            }
            pane.children += Group(listOf(bg) + draw(character, base)).apply { transforms += Scale(size / 100, size / 100, 0.0, 0.0) }
            return pane
        }
        // Upstream portraits are illustrated badges, shown whole without clipping.
        if (avatar.startsWith("art:")) {
            picture(avatar.removePrefix("art:"))?.let { img ->
                pane.children += ImageView(img).apply { fitWidth = size; fitHeight = size; isSmooth = true; isPreserveRatio = true }
                return pane
            }
        }
        val radius = if (round) size else size * 0.22
        pane.clip = Rectangle(size, size).apply { arcWidth = radius; arcHeight = radius }
        val file = avatar.removePrefix("file:").takeIf { avatar.startsWith("file:") }?.let(::File)?.takeIf { it.isFile }
        if (file != null) {
            pane.children += ImageView(Image(file.toURI().toString(), size * 2, size * 2, false, true, true)).apply {
                fitWidth = size; fitHeight = size; isSmooth = true
            }
            return pane
        }
        val (character, color) = avatar.split(':').let { (it.getOrNull(0) ?: "smile") to (it.getOrNull(1) ?: "blue") }
        val base = Color.web(colors[color] ?: colors.getValue("blue"))
        val bg = Rectangle(100.0, 100.0).apply {
            fill = LinearGradient(0.0, 0.0, 1.0, 1.0, true, CycleMethod.NO_CYCLE, Stop(0.0, base.brighter()), Stop(1.0, base.darker()))
        }
        val drawing = Group(listOf(bg) + draw(character, base)).apply { transforms += Scale(size / 100, size / 100, 0.0, 0.0) }
        pane.children += drawing
        return pane
    }

    private val ink = Color.web("#14121f")
    private val white = Color.WHITE

    private fun circle(x: Double, y: Double, r: Double, c: Color) = Circle(x, y, r, c)
    private fun ellipse(x: Double, y: Double, rx: Double, ry: Double, c: Color) = Ellipse(x, y, rx, ry).apply { fill = c }
    private fun poly(c: Color, vararg p: Double) = Polygon(*p).apply { fill = c }
    private fun path(d: String, c: Color?, stroke: Color? = null, width: Double = 0.0) = SVGPath().apply {
        content = d; fill = c; if (stroke != null) { this.stroke = stroke; strokeWidth = width; strokeLineCap = StrokeLineCap.ROUND }
    }
    private fun eyes(y: Double = 54.0, dx: Double = 10.0, r: Double = 4.2) = listOf(circle(50 - dx, y, r, ink), circle(50 + dx, y, r, ink))
    private fun cheeks(c: Color, y: Double = 63.0) = listOf(circle(30.0, y, 4.5, c.deriveColor(0.0, 1.0, 1.0, 0.55)), circle(70.0, y, 4.5, c.deriveColor(0.0, 1.0, 1.0, 0.55)))

    private fun draw(character: String, base: Color): List<Shape> {
        val pinkish = Color.web("#ff8fab")
        return when (character) {
            "cat" -> listOf(
                poly(white, 24.0, 44.0, 28.0, 16.0, 46.0, 34.0), poly(white, 76.0, 44.0, 72.0, 16.0, 54.0, 34.0),
                poly(pinkish, 29.0, 37.0, 30.0, 24.0, 40.0, 33.0), poly(pinkish, 71.0, 37.0, 70.0, 24.0, 60.0, 33.0),
                ellipse(50.0, 58.0, 30.0, 26.0, white),
            ) + eyes(55.0, 11.0) + listOf(poly(pinkish, 46.0, 62.0, 54.0, 62.0, 50.0, 66.0), path("M44 69 Q47 72 50 68 Q53 72 56 69", null, ink, 2.6),
                path("M22 62 L34 63 M22 68 L34 66 M78 62 L66 63 M78 68 L66 66", null, ink, 1.8))
            "bear" -> listOf(circle(27.0, 33.0, 11.0, Color.web("#a0673f")), circle(73.0, 33.0, 11.0, Color.web("#a0673f")),
                circle(27.0, 33.0, 5.5, Color.web("#e9b48a")), circle(73.0, 33.0, 5.5, Color.web("#e9b48a")),
                ellipse(50.0, 57.0, 30.0, 28.0, Color.web("#a0673f")), ellipse(50.0, 66.0, 13.0, 10.0, Color.web("#e9b48a")),
                ellipse(50.0, 61.0, 5.0, 3.6, ink)) + eyes(51.0, 12.0, 3.8) + listOf(path("M45 70 Q50 74 55 70", null, ink, 2.6))
            "panda" -> listOf(circle(26.0, 32.0, 10.0, ink), circle(74.0, 32.0, 10.0, ink), ellipse(50.0, 57.0, 31.0, 28.0, white),
                ellipse(38.0, 54.0, 8.0, 10.0, ink).apply { rotate = 25.0 }, ellipse(62.0, 54.0, 8.0, 10.0, ink).apply { rotate = -25.0 },
                circle(39.0, 53.0, 3.0, white), circle(61.0, 53.0, 3.0, white), ellipse(50.0, 66.0, 4.5, 3.2, ink),
                path("M45 71 Q50 75 55 71", null, ink, 2.4))
            "robot" -> listOf(Rectangle(48.0, 14.0, 4.0, 14.0).apply { fill = white }, circle(50.0, 13.0, 5.0, Color.web("#ffd34d")),
                Rectangle(22.0, 28.0, 56.0, 48.0).apply { fill = white; arcWidth = 18.0; arcHeight = 18.0 },
                Rectangle(16.0, 44.0, 6.0, 16.0).apply { fill = Color.web("#d6dbe6"); arcWidth = 4.0; arcHeight = 4.0 },
                Rectangle(78.0, 44.0, 6.0, 16.0).apply { fill = Color.web("#d6dbe6"); arcWidth = 4.0; arcHeight = 4.0 },
                Rectangle(30.0, 40.0, 40.0, 16.0).apply { fill = ink; arcWidth = 12.0; arcHeight = 12.0 },
                circle(40.0, 48.0, 4.0, Color.web("#4ade80")), circle(60.0, 48.0, 4.0, Color.web("#4ade80")),
                Rectangle(38.0, 63.0, 24.0, 6.0).apply { fill = Color.web("#c7cdd9"); arcWidth = 6.0; arcHeight = 6.0 })
            "alien" -> listOf(path("M50 18 C72 18 82 36 80 52 C78 72 62 86 50 86 C38 86 22 72 20 52 C18 36 28 18 50 18 Z", Color.web("#9ef07a")),
                ellipse(37.0, 52.0, 10.0, 14.0, ink).apply { rotate = 30.0 }, ellipse(63.0, 52.0, 10.0, 14.0, ink).apply { rotate = -30.0 },
                circle(34.0, 47.0, 3.0, white), circle(60.0, 47.0, 3.0, white), path("M44 72 Q50 76 56 72", null, ink, 2.6))
            "ghost" -> listOf(path("M24 86 L24 46 C24 28 36 18 50 18 C64 18 76 28 76 46 L76 86 L67 78 L58 86 L50 78 L42 86 L33 78 Z", white),
                ellipse(41.0, 48.0, 5.0, 7.0, ink), ellipse(59.0, 48.0, 5.0, 7.0, ink), ellipse(50.0, 63.0, 5.0, 6.0, ink)) + cheeks(pinkish, 57.0)
            "fox" -> listOf(poly(Color.web("#ff8a3d"), 22.0, 48.0, 24.0, 16.0, 44.0, 34.0), poly(Color.web("#ff8a3d"), 78.0, 48.0, 76.0, 16.0, 56.0, 34.0),
                poly(ink, 27.0, 34.0, 26.0, 22.0, 36.0, 30.0), poly(ink, 73.0, 34.0, 74.0, 22.0, 64.0, 30.0),
                path("M50 30 C68 30 80 40 80 52 C80 64 62 82 50 84 C38 82 20 64 20 52 C20 40 32 30 50 30 Z", Color.web("#ff8a3d")),
                path("M50 84 C40 82 26 70 22 58 C32 62 42 64 50 72 C58 64 68 62 78 58 C74 70 60 82 50 84 Z", white),
                ellipse(50.0, 72.0, 5.0, 3.6, ink)) + eyes(54.0, 13.0, 3.8)
            "frog" -> listOf(circle(33.0, 34.0, 13.0, Color.web("#4ade80")), circle(67.0, 34.0, 13.0, Color.web("#4ade80")),
                ellipse(50.0, 60.0, 32.0, 24.0, Color.web("#4ade80")),
                circle(33.0, 34.0, 8.0, white), circle(67.0, 34.0, 8.0, white), circle(34.0, 35.0, 4.5, ink), circle(66.0, 35.0, 4.5, ink),
                path("M32 64 Q50 78 68 64", null, ink, 3.0)) + cheeks(pinkish, 66.0)
            "owl" -> listOf(poly(Color.web("#8b5a3c"), 24.0, 30.0, 34.0, 18.0, 38.0, 32.0), poly(Color.web("#8b5a3c"), 76.0, 30.0, 66.0, 18.0, 62.0, 32.0),
                ellipse(50.0, 56.0, 30.0, 30.0, Color.web("#8b5a3c")), ellipse(50.0, 66.0, 18.0, 18.0, Color.web("#e8c9a6")),
                circle(38.0, 47.0, 11.0, white), circle(62.0, 47.0, 11.0, white), circle(39.0, 48.0, 5.0, ink), circle(61.0, 48.0, 5.0, ink),
                poly(Color.web("#ffb020"), 45.0, 56.0, 55.0, 56.0, 50.0, 64.0))
            "monster" -> listOf(poly(white, 28.0, 34.0, 26.0, 14.0, 40.0, 28.0), poly(white, 72.0, 34.0, 74.0, 14.0, 60.0, 28.0),
                path("M50 24 C70 24 80 38 80 56 C80 74 68 84 50 84 C32 84 20 74 20 56 C20 38 30 24 50 24 Z", base.darker().darker()),
                circle(50.0, 48.0, 13.0, white), circle(50.0, 49.0, 6.0, ink), circle(52.0, 46.0, 2.0, white),
                path("M34 66 Q50 80 66 66 Z", ink), poly(white, 40.0, 68.0, 44.0, 68.0, 42.0, 73.0), poly(white, 56.0, 68.0, 60.0, 68.0, 58.0, 73.0))
            "astro" -> listOf(circle(50.0, 52.0, 32.0, white), Rectangle(28.0, 38.0, 44.0, 30.0).apply { fill = ink; arcWidth = 26.0; arcHeight = 26.0 },
                path("M34 46 Q38 41 46 41", null, Color.web("#7dd3fc"), 3.0), circle(41.0, 54.0, 3.5, Color.web("#7dd3fc")), circle(59.0, 54.0, 3.5, Color.web("#7dd3fc")),
                path("M44 61 Q50 65 56 61", null, Color.web("#7dd3fc"), 2.4), circle(78.0, 34.0, 5.0, Color.web("#ffd34d")))
            "lion" -> {
                val mane = Color.web("#c66a22")
                val fur = Color.web("#f5bd58")
                listOf(
                    path("M50 12 C58 18 68 12 73 22 C85 24 84 36 91 43 C83 51 91 63 80 71 C79 84 65 84 58 91 C49 84 39 94 31 84 C18 84 19 72 10 66 C17 55 8 45 17 37 C16 25 29 22 35 15 C41 19 46 14 50 12 Z", mane),
                    poly(fur, 27.0, 43.0, 27.0, 27.0, 42.0, 35.0), poly(fur, 73.0, 43.0, 73.0, 27.0, 58.0, 35.0),
                    path("M50 27 C68 27 77 40 75 57 C73 76 62 83 50 84 C38 83 27 76 25 57 C23 40 32 27 50 27 Z", fur),
                    ellipse(50.0, 67.0, 17.0, 11.0, Color.web("#fff0d1")),
                    circle(43.0, 52.0, 3.8, ink), circle(57.0, 52.0, 3.8, ink),
                    path("M45 65 Q50 70 55 65 L50 72 Z", Color.web("#6f3828")),
                    path("M50 71 Q45 77 40 73 M50 71 Q55 77 60 73", null, ink, 2.0),
                    path("M31 42 Q37 36 43 40 M69 42 Q63 36 57 40", null, Color.web("#9a541e"), 3.0)
                )
            }
            "tiger" -> listOf(
                poly(Color.web("#e98732"), 24.0, 42.0, 22.0, 15.0, 43.0, 33.0), poly(Color.web("#e98732"), 76.0, 42.0, 78.0, 15.0, 57.0, 33.0),
                path("M50 23 C69 23 80 38 78 57 C76 77 63 86 50 86 C37 86 24 77 22 57 C20 38 31 23 50 23 Z", Color.web("#f39a3e")),
                path("M28 39 L40 47 L35 30 Z M72 39 L60 47 L65 30 Z M22 57 L39 59 L26 49 Z M78 57 L61 59 L74 49 Z M37 26 L46 40 L46 24 Z M63 26 L54 40 L54 24 Z", Color.web("#302329")),
                ellipse(50.0, 68.0, 17.0, 12.0, Color.web("#fff0d9")),
                circle(41.0, 53.0, 3.8, ink), circle(59.0, 53.0, 3.8, ink),
                path("M46 66 L54 66 L50 71 Z", Color.web("#4b2924")), path("M50 71 Q44 77 39 72 M50 71 Q56 77 61 72", null, ink, 2.0)
            )
            "wolf" -> listOf(
                path("M18 48 L15 14 L40 31 Q50 24 60 31 L85 14 L82 48 C88 68 70 87 50 88 C30 87 12 68 18 48 Z", Color.web("#8795a8")),
                poly(Color.web("#d7e0e9"), 21.0, 25.0, 19.0, 19.0, 35.0, 34.0), poly(Color.web("#d7e0e9"), 79.0, 25.0, 81.0, 19.0, 65.0, 34.0),
                path("M25 53 Q31 40 43 48 L50 56 L57 48 Q69 40 75 53 Q72 75 50 83 Q28 75 25 53 Z", Color.web("#e8edf2")),
                ellipse(50.0, 67.0, 13.0, 10.0, Color.web("#f7f8fa")),
                circle(40.0, 51.0, 4.0, ink), circle(60.0, 51.0, 4.0, ink),
                path("M44 65 Q50 60 56 65 L50 71 Z", Color.web("#242b35")),
                path("M50 71 Q45 77 40 73 M50 71 Q55 77 60 73", null, ink, 2.0)
            )
            "crocodile" -> listOf(
                path("M14 43 C19 29 36 24 52 29 L83 35 Q92 37 91 46 Q90 53 81 54 L57 57 C53 71 43 82 29 83 L20 75 L28 65 L16 61 Z", Color.web("#668c42")),
                path("M23 47 Q40 39 58 45 L84 44 Q91 45 87 51 L58 55 Q40 53 25 61 Z", Color.web("#e8c88a")),
                path("M30 40 L35 31 L42 39 L49 29 L55 41 L63 32 L68 43", null, Color.web("#405d32"), 3.0),
                circle(57.0, 38.0, 5.0, Color.web("#e9bd45")), circle(58.0, 38.0, 2.2, ink),
                poly(white, 69.0, 53.0, 74.0, 53.0, 72.0, 59.0), poly(white, 80.0, 51.0, 84.0, 50.0, 82.0, 56.0),
                path("M26 65 Q38 74 50 65", null, Color.web("#354b2d"), 2.5)
            )
            "panther" -> listOf(
                poly(Color.web("#242333"), 24.0, 43.0, 22.0, 17.0, 44.0, 34.0), poly(Color.web("#242333"), 76.0, 43.0, 78.0, 17.0, 56.0, 34.0),
                path("M50 23 C69 23 79 39 77 58 C75 77 63 85 50 85 C37 85 25 77 23 58 C21 39 31 23 50 23 Z", Color.web("#343247")),
                path("M30 49 Q38 41 45 49 M70 49 Q62 41 55 49", null, Color.web("#d9b56c"), 3.0),
                ellipse(50.0, 68.0, 16.0, 11.0, Color.web("#b9a9a1")),
                circle(41.0, 54.0, 4.0, Color.web("#e9c46a")), circle(59.0, 54.0, 4.0, Color.web("#e9c46a")),
                circle(41.0, 54.0, 1.8, ink), circle(59.0, 54.0, 1.8, ink),
                path("M46 66 L54 66 L50 71 Z", Color.web("#241c25")), path("M50 71 Q45 77 40 73 M50 71 Q55 77 60 73", null, ink, 2.0)
            )
            else -> listOf(circle(50.0, 54.0, 30.0, Color.web("#ffd34d"))) + eyes(50.0, 10.0, 4.0) + listOf(
                Arc(50.0, 58.0, 14.0, 12.0, 200.0, 140.0).apply { type = ArcType.OPEN; fill = null; stroke = ink; strokeWidth = 3.2; strokeLineCap = StrokeLineCap.ROUND },
            ) + cheeks(Color.web("#ff7a59"), 60.0)
        }
    }
}
