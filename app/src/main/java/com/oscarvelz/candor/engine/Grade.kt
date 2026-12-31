package com.oscarvelz.candor.engine

import kotlin.math.abs

/** One slider of the develop panel. Neutral is always 0 unless [def] says otherwise. */
enum class P(val key: String, val label: String, val min: Int, val max: Int, val def: Float = 0f) {
    EXPOSURE("exp", "Exposure", -100, 100),
    CONTRAST("con", "Contrast", -100, 100),
    HIGHLIGHTS("hi", "Highlights", -100, 100),
    SHADOWS("sh", "Shadows", -100, 100),
    WHITES("wh", "Whites", -100, 100),
    BLACKS("bl", "Blacks", -100, 100),
    TEMP("temp", "Temperature", -100, 100),
    TINT("tint", "Tint", -100, 100),
    VIBRANCE("vib", "Vibrance", -100, 100),
    SATURATION("sat", "Saturation", -100, 100),
    TEXTURE("tex", "Texture", -100, 100),
    CLARITY("cla", "Clarity", -100, 100),
    DEHAZE("haze", "Dehaze", -100, 100),
    SHARPEN("sharp", "Sharpen", 0, 100),
    DENOISE("noise", "Reduce noise", 0, 100),
    FADE("fade", "Fade", 0, 100),
    VIGNETTE("vig", "Vignette", -100, 100),
    GRAIN("grain", "Grain", 0, 100),
    GLOW("glow", "Glow", 0, 100),
    HALATION("hal", "Halation", 0, 100),
    SH_HUE("shH", "Shadow hue", 0, 360),
    SH_SAT("shS", "Shadow strength", 0, 100),
    MID_HUE("miH", "Midtone hue", 0, 360),
    MID_SAT("miS", "Midtone strength", 0, 100),
    HI_HUE("hiH", "Highlight hue", 0, 360),
    HI_SAT("hiS", "Highlight strength", 0, 100),
    BALANCE("bal", "Balance", -100, 100),
    SH_LUM("shL", "Shadow light", -100, 100),
    MID_LUM("miL", "Midtone light", -100, 100),
    HI_LUM("hiL", "Highlight light", -100, 100),
    ALL_HUE("alH", "Overall hue", 0, 360),
    ALL_SAT("alS", "Overall strength", 0, 100),
    ALL_LUM("alL", "Overall light", -100, 100),
    BLENDING("blend", "Blending", 0, 100, 50f),
    MONO("mono", "Black and white", 0, 100),
    VIG_MID("vigM", "Midpoint", 0, 100, 50f),
    VIG_SOFT("vigF", "Feather", 0, 100, 50f),
    VIG_ROUND("vigR", "Roundness", -100, 100),
    GRAIN_SIZE("grS", "Grain size", 0, 100, 25f),
    GRAIN_ROUGH("grR", "Grain roughness", 0, 100, 50f),
    SHARP_RADIUS("shR", "Sharpen radius", 5, 30, 10f),
    SHARP_EDGES("shE", "Only on edges", 0, 100);
}

enum class Band(val label: String, val hue: Float) {
    RED("Red", 25f), ORANGE("Orange", 58f), YELLOW("Yellow", 102f), GREEN("Green", 142f),
    AQUA("Aqua", 195f), BLUE("Blue", 255f), PURPLE("Purple", 300f), MAGENTA("Magenta", 345f)
}

/** The groups a look or a copy can take along. */
enum class Share(val label: String) { LIGHT("Light"), COLOR("Color"), CURVES("Curves"), MIXER("Mixer and picked colors"), GRADING("Grading"), DETAIL("Detail"), EFFECTS("Effects"), TABLE("Imported table");
    companion object { fun of(p: P): Share = when (p) {
        P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS -> LIGHT
        P.TEMP, P.TINT, P.VIBRANCE, P.SATURATION, P.MONO -> COLOR
        P.TEXTURE, P.CLARITY, P.DEHAZE, P.SHARPEN, P.DENOISE, P.SHARP_RADIUS, P.SHARP_EDGES -> DETAIL
        P.FADE, P.VIGNETTE, P.GRAIN, P.GLOW, P.HALATION, P.VIG_MID, P.VIG_SOFT, P.VIG_ROUND, P.GRAIN_SIZE, P.GRAIN_ROUGH -> EFFECTS
        else -> GRADING } } }

/**
 * A complete, re-editable description of a colour and detail edit. It
 * never holds pixels: the photo underneath stays untouched, and the same
 * recipe runs on the preview, the full-size export and a whole batch.
 */
class Grade {
    val v = FloatArray(P.values().size) { P.values()[it].def }

    /** Colour mixer: hue, saturation, luminance (-100..100) for each band. */
    val mix = FloatArray(24)

    /** Single colors picked out of the photo and moved on their own. */
    var spots: List<Spot> = emptyList()

    /** A picked color (OKLab lightness, strength, hue in degrees), how far its reach goes, and its shifts (-100..100). */
    data class Spot(val l: Float, val c: Float, val h: Float, val reach: Float = 40f, val hue: Float = 0f, val sat: Float = 0f, val lum: Float = 0f)

    /** Master, red, green, blue. Points (x, y) in 0..1, sorted by x. */
    val curves: Array<List<Pt>> = Array(4) { IDENTITY }

    /** An imported .cube table, applied last. */
    var cube: CubeLut? = null

    data class Pt(val x: Float, val y: Float)

    operator fun get(p: P): Float = v[p.ordinal]
    operator fun set(p: P, x: Float) { v[p.ordinal] = x }

    fun copy(): Grade = Grade().also { g ->
        v.copyInto(g.v); mix.copyInto(g.mix)
        for (i in 0..3) g.curves[i] = curves[i]
        g.cube = cube; g.spots = spots
    }

    val hasCurves: Boolean get() = curves.any { it != IDENTITY }
    val hasMix: Boolean get() = mix.any { it != 0f }
    val hasSpots: Boolean get() = spots.any { it.hue != 0f || it.sat != 0f || it.lum != 0f }

    /** Does anything need the colour table? */
    val hasColor: Boolean
        get() = COLOR.any { this[it] != 0f } || hasCurves || hasMix || hasSpots || cube != null

    /** Does anything need to know what surrounds a pixel? */
    val hasLocal: Boolean get() = LOCAL.any { this[it] != 0f }
    val hasFine: Boolean get() = this[P.SHARPEN] > 0f || this[P.TEXTURE] != 0f || this[P.DENOISE] > 0f
    val hasFinish: Boolean get() = this[P.VIGNETTE] != 0f || this[P.GRAIN] > 0f

    val isNeutral: Boolean get() = !hasColor && !hasLocal && !hasFine && !hasFinish

    /** The same recipe at a fraction of its strength. */
    fun scaled(k: Float): Grade = copy().also { g ->
        for (p in P.values()) if (p !in FORM) g[p] = this[p] * k
        for (i in mix.indices) g.mix[i] = mix[i] * k
        g.spots = spots.map { it.copy(hue = it.hue * k, sat = it.sat * k, lum = it.lum * k) }
        for (i in 0..3) g.curves[i] = curves[i].map { Pt(it.x, it.x + (it.y - it.x) * k) }
    }

    /** Every field that shapes the colour table, as a cache key. */
    fun colorKey(): Int {
        var h = 17
        for (p in COLOR) h = h * 31 + this[p].toBits()
        h = h * 31 + this[P.SH_HUE].toBits(); h = h * 31 + this[P.MID_HUE].toBits(); h = h * 31 + this[P.HI_HUE].toBits()
        h = h * 31 + this[P.BALANCE].toBits(); h = h * 31 + this[P.ALL_HUE].toBits(); h = h * 31 + this[P.BLENDING].toBits(); h = h * 31 + spots.hashCode()
        h = h * 31 + mix.contentHashCode()
        for (c in curves) h = h * 31 + c.hashCode()
        return h * 31 + System.identityHashCode(cube)
    }

    override fun equals(other: Any?): Boolean = other is Grade && v.contentEquals(other.v) &&
        mix.contentEquals(other.mix) && curves.contentEquals(other.curves) && cube === other.cube && spots == other.spots
    override fun hashCode(): Int = (v.contentHashCode() * 31 + mix.contentHashCode()) * 31 + spots.hashCode()

    /** Only the chosen groups; everything else goes back to rest. */
    fun only(s: Set<Share>): Grade = Grade().also { g ->
        for (p in P.values()) if (Share.of(p) in s) g[p] = this[p]
        if (Share.MIXER in s) { mix.copyInto(g.mix); g.spots = spots }
        if (Share.CURVES in s) for (i in 0..3) g.curves[i] = curves[i]
        if (Share.TABLE in s) g.cube = cube
    }

    /** The groups that do something here. */
    fun used(): Set<Share> = Share.values().filter { !only(setOf(it)).isNeutral }.toSet()

    companion object {
        val IDENTITY: List<Pt> = listOf(Pt(0f, 0f), Pt(1f, 1f))
        private val COLOR = arrayOf(P.EXPOSURE, P.CONTRAST, P.WHITES, P.BLACKS, P.TEMP, P.TINT,
            P.VIBRANCE, P.SATURATION, P.FADE, P.SH_SAT, P.MID_SAT, P.HI_SAT,
            P.SH_LUM, P.MID_LUM, P.HI_LUM, P.ALL_SAT, P.ALL_LUM, P.MONO)
        /** These say how another slider works; they do nothing alone and have no half strength. */
        private val FORM = setOf(P.SH_HUE, P.MID_HUE, P.HI_HUE, P.ALL_HUE, P.BALANCE, P.BLENDING, P.VIG_MID, P.VIG_SOFT, P.VIG_ROUND, P.GRAIN_SIZE, P.GRAIN_ROUGH, P.SHARP_RADIUS, P.SHARP_EDGES)
        private val LOCAL = arrayOf(P.HIGHLIGHTS, P.SHADOWS, P.CLARITY, P.DEHAZE, P.GLOW, P.HALATION)

        /** Build from pairs, for the looks and the tests. */
        fun of(vararg s: Pair<P, Number>): Grade = Grade().apply { s.forEach { (p, x) -> this[p] = x.toFloat() } }

        /**
         * Monotone cubic through the points (Fritsch-Carlson): a curve
         * dragged up never dips or overshoots between two points.
         */
        fun curveTable(points: List<Pt>, n: Int = 1024): FloatArray {
            val p = points.sortedBy { it.x }
            val out = FloatArray(n)
            if (p.isEmpty()) { for (i in 0 until n) out[i] = i / (n - 1f); return out }
            if (p.size == 1) { out.fill(p[0].y.coerceIn(0f, 1f)); return out }
            val k = p.size
            val d = FloatArray(k - 1) { (p[it + 1].y - p[it].y) / maxOf(p[it + 1].x - p[it].x, 1e-5f) }
            val m = FloatArray(k)
            m[0] = d[0]; m[k - 1] = d[k - 2]
            for (i in 1 until k - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
            for (i in 0 until k - 1) {
                if (abs(d[i]) < 1e-9f) { m[i] = 0f; m[i + 1] = 0f; continue }
                val a = m[i] / d[i]; val b = m[i + 1] / d[i]
                val s = a * a + b * b
                if (s > 9f) { val t = 3f / kotlin.math.sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
            }
            var j = 0
            for (i in 0 until n) {
                val x = i / (n - 1f)
                if (x <= p[0].x) { out[i] = p[0].y.coerceIn(0f, 1f); continue }
                if (x >= p[k - 1].x) { out[i] = p[k - 1].y.coerceIn(0f, 1f); continue }
                while (j < k - 2 && x > p[j + 1].x) j++
                val h = maxOf(p[j + 1].x - p[j].x, 1e-5f)
                val t = (x - p[j].x) / h; val t2 = t * t; val t3 = t2 * t
                out[i] = ((2 * t3 - 3 * t2 + 1) * p[j].y + (t3 - 2 * t2 + t) * h * m[j] +
                    (-2 * t3 + 3 * t2) * p[j + 1].y + (t3 - t2) * h * m[j + 1]).coerceIn(0f, 1f)
            }
            return out
        }
    }
}
