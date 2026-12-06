package com.lagradost.cloudstream3.linux

import org.json.JSONObject

/**
 * Profile avatars: DiceBear's styles (dicebear.com) Adventurer, Lorelei, Notionists and Big Smile, drawn on the device
 * from their parts (resources ui/avatars.json, exported from DiceBear's own packages), so making one is instant and needs no
 * internet. An avatar is a short recipe of choices ("dicebear:lorelei?hair=variant37&eyes=…"), kept with the profile so
 * it moves with backups and sync and looks the same everywhere. The same code is in the Android app.
 */
object AvatarMaker {
    data class Recipe(val style: String, val opts: Map<String, String>)
    /** One choice in the editor: an option and its values ("" = none), or a colour and its swatches. */
    data class Part(val key: String, val label: String, val values: List<String>, val colour: Boolean = false)
    data class Tab(val label: String, val parts: List<Part>)

    const val PREFIX = "dicebear:"
    val styles = linkedMapOf("adventurer" to "Adventurer", "lorelei" to "Lorelei", "notionists" to "Notionists", "bigSmile" to "Big Smile")

    /** The parts, loaded once ([source] reads the bundled file). */
    @Volatile private var data: JSONObject? = null
    var source: () -> String = { AvatarMaker::class.java.getResourceAsStream("/ui/avatars.json")!!.bufferedReader().use { it.readText() } }
    private fun data(): JSONObject = data ?: synchronized(this) { data ?: JSONObject(source()).also { data = it } }
    private fun style(id: String): JSONObject = data().getJSONObject(id)

    fun parse(avatar: String): Recipe? {
        val a = avatar.substringBefore('|')
        if (!a.startsWith(PREFIX)) return null
        val style = a.removePrefix(PREFIX).substringBefore('?').takeIf { it in styles } ?: return null
        val opts = a.substringAfter('?', "").split('&').mapNotNull { kv ->
            kv.split('=', limit = 2).takeIf { it.size == 2 && it[0].matches(Regex("[a-zA-Z]+")) && it[1].matches(Regex("[a-zA-Z0-9]*")) }?.let { it[0] to it[1] }
        }.toMap()
        return Recipe(style, opts)
    }

    fun encode(r: Recipe): String = PREFIX + r.style + "?" + r.opts.entries.filter { it.value.isNotEmpty() }.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }

    /** Any profile's avatar as a recipe: its own, or for an older picture a ready-made one (the same every time). */
    fun resolve(avatar: String): Recipe = parse(avatar) ?: presets().let { all -> all[Math.floorMod(avatar.substringBefore('|').hashCode(), all.size)] }

    /** The ready-made avatars: twelve of each style. */
    fun presets(style: String): List<Recipe> = style(style).getJSONArray("presets").let { a ->
        (0 until a.length()).map { i -> val o = a.getJSONObject(i); Recipe(style, o.keys().asSequence().filter { !it.contains("ackground") }.associateWith { o.getString(it) }) }
    }
    fun presets(): List<Recipe> = styles.keys.flatMap { presets(it) }

    /** The avatar as an SVG picture: the style's parts for the recipe, coloured. */
    fun svg(r: Recipe): String {
        val s = style(r.style)
        val components = s.getJSONObject("components")
        fun fill(t: String, depth: Int = 0): String = Regex("\\{\\{c:([a-zA-Z]+)\\}\\}").replace(t) { m ->
            val k = m.groupValues[1]
            val v = r.opts[k]?.takeIf { it.isNotEmpty() && depth < 5 } ?: return@replace ""
            components.optJSONObject(k)?.optString(v, "")?.takeIf { it.isNotEmpty() }?.let { fill(it, depth + 1) } ?: ""
        }.let { Regex("\\{\\{color:([a-zA-Z]+)\\}\\}").replace(it) { m -> "#" + (r.opts[m.groupValues[1] + "Color"]?.takeIf { c -> c.matches(Regex("[0-9a-fA-F]{6}")) } ?: "000000") } }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"${s.getString("viewBox")}\" fill=\"none\" shape-rendering=\"auto\">${fill(s.getString("body"))}</svg>"
    }

    // ---------- the editor's choices ----------

    private val labels = mapOf("hair" to "Hair", "hairAccessories" to "Hair clips", "head" to "Head", "base" to "Head", "face" to "Face",
        "eyes" to "Eyes", "eyebrows" to "Eyebrows", "brows" to "Eyebrows", "mouth" to "Mouth", "lips" to "Mouth", "nose" to "Nose",
        "beard" to "Beard", "freckles" to "Freckles", "features" to "Details", "glasses" to "Glasses", "earrings" to "Earrings",
        "accessories" to "Accessories", "body" to "Clothes", "bodyIcon" to "Badge", "gesture" to "Hands", "skin" to "Skin")
    private val tabOf = mapOf("hair" to "Hair", "hairAccessories" to "Hair",
        "head" to "Face", "base" to "Face", "face" to "Face", "skin" to "Face", "nose" to "Face", "beard" to "Face", "freckles" to "Face", "features" to "Face",
        "eyes" to "Expression", "eyebrows" to "Expression", "brows" to "Expression", "mouth" to "Expression", "lips" to "Expression",
        "glasses" to "Extras", "earrings" to "Extras", "accessories" to "Extras", "body" to "Extras", "bodyIcon" to "Extras", "gesture" to "Extras")
    private val hairColours = listOf("0e0e0e", "2c1b18", "4a312c", "724133", "a55728", "b58143", "d6b370", "e5d7a3", "c93305", "afafaf", "ecdcbf", "f59797", "85c2c6", "592454")
    private val skinColours = listOf("ffdbb4", "f2d3b1", "edb98a", "ecad80", "d08b5b", "ae5d29", "9e5622", "763900", "614335")
    private val inkColours = listOf("000000", "262e33", "3c4f5c", "25557c", "5199e4", "c93305", "ff488e", "3eac2c", "ffffff")

    fun tabs(style: String): List<Tab> {
        val s = style(style)
        val options = s.getJSONObject("options")
        val palettes = s.getJSONObject("palettes")
        val probs = s.getJSONObject("probs")
        val parts = ArrayList<Pair<String, Part>>()
        for (k in options.keys()) {
            val values = options.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) } }.sorted()
            if (values.size <= 1 && k != "beard") continue
            val all = (if (probs.has(k)) listOf("") else emptyList()) + values
            parts += (tabOf[k] ?: "Extras") to Part(k, labels[k] ?: k.replaceFirstChar { it.uppercase() }, all)
            if (palettes.has(k)) parts += (tabOf[k] ?: "Extras") to Part(k + "Color", (labels[k] ?: k) + " colour", swatches(k, palettes.getJSONArray(k)), colour = true)
        }
        if (palettes.has("skin")) parts += "Face" to Part("skinColor", "Skin", swatches("skin", palettes.getJSONArray("skin")), colour = true)
        return listOf("Hair", "Face", "Expression", "Extras").mapNotNull { t -> parts.filter { it.first == t }.map { it.second }.takeIf { it.isNotEmpty() }?.let { Tab(t, it) } }
    }

    /** The style's own colours, with more to choose from where it has only one or two. */
    private fun swatches(key: String, own: org.json.JSONArray): List<String> {
        val mine = (0 until own.length()).map { own.getString(it).removePrefix("#") }
        val more = when (key) { "hair" -> hairColours; "skin" -> skinColours; else -> inkColours }
        return (mine + more).distinct()
    }

    /** Surprise me: a random choice for every part (keeping the style). */
    fun surprise(style: String): Recipe {
        // From a ready-made one, so parts the editor doesn't offer (the head shape) are there.
        val o = HashMap(presets(style).random().opts)
        tabs(style).flatMap { it.parts }.forEach { p ->
            o[p.key] = if (p.colour) p.values.random() else p.values.filter { it.isNotEmpty() || p.key in setOf("glasses", "beard", "earrings", "hairAccessories", "accessories", "freckles", "features", "gesture", "bodyIcon") }.random()
        }
        return Recipe(style, o)
    }
}
