package com.oscarvelz.candor.engine

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** sRGB, linear light and OKLab. OKLab keeps a hue steady while its strength changes. */
object Col {
    fun toLin(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    fun toGam(c: Float): Float = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f

    /** linear rgb in [o] -> OKLab in [o]. */
    fun linToLab(o: FloatArray) {
        val l = cbrt(0.4122214708f * o[0] + 0.5363325363f * o[1] + 0.0514459929f * o[2])
        val m = cbrt(0.2119034982f * o[0] + 0.6806995451f * o[1] + 0.1073969566f * o[2])
        val s = cbrt(0.0883024619f * o[0] + 0.2817188376f * o[1] + 0.6299787005f * o[2])
        o[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        o[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        o[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
    }

    fun labToLin(L: Float, a: Float, b: Float, o: FloatArray) {
        val l = L + 0.3963377774f * a + 0.2158037573f * b
        val m = L - 0.1055613458f * a - 0.0638541728f * b
        val s = L - 0.0894841775f * a - 1.2914855480f * b
        val l3 = l * l * l; val m3 = m * m * m; val s3 = s * s * s
        o[0] = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
        o[1] = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
        o[2] = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
    }
}

/** A colour table read from a .cube file, the open format every pro grading tool writes. */
class CubeLut(val name: String, val size: Int, val rgb: FloatArray, val id: String = name) {

    /** Trilinear lookup; [o] holds rgb in and out. */
    fun sample(o: FloatArray) {
        val n = size - 1
        val fr = o[0].coerceIn(0f, 1f) * n; val fg = o[1].coerceIn(0f, 1f) * n; val fb = o[2].coerceIn(0f, 1f) * n
        val r0 = min(fr.toInt(), n - 1); val g0 = min(fg.toInt(), n - 1); val b0 = min(fb.toInt(), n - 1)
        val dr = fr - r0; val dg = fg - g0; val db = fb - b0
        for (c in 0..2) {
            fun at(r: Int, g: Int, b: Int) = rgb[((b * size + g) * size + r) * 3 + c]
            val c00 = at(r0, g0, b0) * (1 - dr) + at(r0 + 1, g0, b0) * dr
            val c10 = at(r0, g0 + 1, b0) * (1 - dr) + at(r0 + 1, g0 + 1, b0) * dr
            val c01 = at(r0, g0, b0 + 1) * (1 - dr) + at(r0 + 1, g0, b0 + 1) * dr
            val c11 = at(r0, g0 + 1, b0 + 1) * (1 - dr) + at(r0 + 1, g0 + 1, b0 + 1) * dr
            o[c] = (c00 * (1 - dg) + c10 * dg) * (1 - db) + (c01 * (1 - dg) + c11 * dg) * db
        }
    }

    companion object {
        /** Throws IllegalArgumentException with a plain sentence when the file is not a usable 3D table. */
        fun parse(name: String, text: String, id: String = name): CubeLut {
            var size = 0
            var lo = floatArrayOf(0f, 0f, 0f); var hi = floatArrayOf(1f, 1f, 1f)
            var data: FloatArray? = null
            var n = 0
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line[0] == '#') continue
                val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
                when (parts[0].uppercase()) {
                    "TITLE" -> {}
                    "LUT_1D_SIZE" -> throw IllegalArgumentException("This is a 1D table; Candor reads 3D .cube tables")
                    "LUT_3D_SIZE" -> {
                        size = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        require(size in 2..65) { "Table size $size is outside 2 to 65" }
                        data = FloatArray(size * size * size * 3)
                    }
                    "DOMAIN_MIN" -> lo = FloatArray(3) { parts[it + 1].toFloat() }
                    "DOMAIN_MAX" -> hi = FloatArray(3) { parts[it + 1].toFloat() }
                    else -> {
                        val d = data ?: throw IllegalArgumentException("Not a .cube table: no LUT_3D_SIZE line")
                        val v = parts.mapNotNull { it.toFloatOrNull() }
                        require(v.size == 3 && v.all { it.isFinite() }) { "A line of the table could not be read" }
                        require(n + 3 <= d.size) { "The table holds more colours than its size says" }
                        for (c in v) d[n++] = c.coerceIn(0f, 1f)
                    }
                }
            }
            val d = data ?: throw IllegalArgumentException("Not a .cube table: no LUT_3D_SIZE line")
            require(n == d.size) { "The table is incomplete: ${n / 3} of ${d.size / 3} colours" }
            require(lo.all { it == 0f } && hi.all { it == 1f }) { "Only tables with a 0 to 1 range are supported" }
            return CubeLut(name, size, d, id)
        }
    }
}

/**
 * The baked colour table. All colour maths runs once per table node in
 * float and in a perceptual space, then each pixel costs one lookup: the
 * price of an edit does not grow with the number of sliders moved.
 */
class Lut private constructor(private val t: FloatArray) {

    /** Apply to rows y0 until y1. Tetrahedral interpolation keeps greys neutral. */
    fun apply(px: Px, y0: Int, y1: Int) {
        val t = t; val R = px.r; val G = px.g; val B = px.b; val A = px.a
        for (i in y0 * px.w until y1 * px.w) {
            if (A[i] == 0f) continue
            val r = R[i] * (N - 1); val g = G[i] * (N - 1); val b = B[i] * (N - 1)
            var cr = r.toInt(); if (cr > N - 2) cr = N - 2
            var cg = g.toInt(); if (cg > N - 2) cg = N - 2
            var cb = b.toInt(); if (cb > N - 2) cb = N - 2
            val fr = r - cr; val fg = g - cg; val fb = b - cb
            val i0 = (cr + cg * N + cb * N * N) * 3
            val i7 = i0 + D111
            val a: Int; val bI: Int; val f1: Float; val f2: Float; val f3: Float
            if (fr >= fg) {
                if (fg >= fb) { a = D100; bI = D110; f1 = fr; f2 = fg; f3 = fb }
                else if (fr >= fb) { a = D100; bI = D101; f1 = fr; f2 = fb; f3 = fg }
                else { a = D001; bI = D101; f1 = fb; f2 = fr; f3 = fg }
            } else {
                if (fb >= fg) { a = D001; bI = D011; f1 = fb; f2 = fg; f3 = fr }
                else if (fb >= fr) { a = D010; bI = D011; f1 = fg; f2 = fb; f3 = fr }
                else { a = D010; bI = D110; f1 = fg; f2 = fr; f3 = fb }
            }
            val w0 = 1f - f1; val w1 = f1 - f2; val w2 = f2 - f3
            val ia = i0 + a; val ib = i0 + bI
            R[i] = t[i0] * w0 + t[ia] * w1 + t[ib] * w2 + t[i7] * f3
            G[i] = t[i0 + 1] * w0 + t[ia + 1] * w1 + t[ib + 1] * w2 + t[i7 + 1] * f3
            B[i] = t[i0 + 2] * w0 + t[ia + 2] * w1 + t[ib + 2] * w2 + t[i7 + 2] * f3
        }
    }

    /** The same over eight-bit pixels. */
    fun apply(px: IntArray, w: Int, y0: Int, y1: Int) {
        val p = Px.of(px.copyOfRange(y0 * w, y1 * w), w, y1 - y0); apply(p, 0, y1 - y0)
        p.pack(y0 = y0).copyInto(px, y0 * w)
    }

    companion object {
        const val N = 33
        private const val D100 = 3
        private const val D010 = 3 * N
        private const val D001 = 3 * N * N
        private const val D110 = D100 + D010
        private const val D101 = D100 + D001
        private const val D011 = D010 + D001
        private const val D111 = D100 + D010 + D001

        @Volatile private var lastKey: Grade? = null
        @Volatile private var lastLut: Lut? = null

        /** Bake, or reuse the last table when only detail or finish sliders moved. */
        fun of(g: Grade): Lut {
            val k = lastKey; val l = lastLut
            if (k != null && l != null && k.colorKey() == g.colorKey() && k.cube === g.cube) return l
            val made = bake(g)
            synchronized(this) { lastKey = g.copy(); lastLut = made }
            return made
        }

        fun bake(g: Grade): Lut {
            val t = FloatArray(N * N * N * 3)
            val e = Eval(g)
            Par.rows(N, 1) { b0, b1 ->
                val o = FloatArray(3); val s = FloatArray(3)
                for (b in b0 until b1) for (gg in 0 until N) for (r in 0 until N) {
                    o[0] = r / (N - 1f); o[1] = gg / (N - 1f); o[2] = b / (N - 1f)
                    e.run(o, s)
                    val i = ((b * N + gg) * N + r) * 3
                    for (c in 0..2) t[i + c] = o[c].coerceIn(0f, 1f)
                }
            }
            return Lut(t)
        }
    }

    /** The colour maths itself, one colour at a time. */
    class Eval(private val g: Grade) {
        private val gain = 2f.pow(g[P.EXPOSURE] / 100f * 2.2f)
        private val wb: FloatArray
        private val con = g[P.CONTRAST] / 100f
        private val conG = 1f + max(con, 0f) * 0.95f
        private val wh = g[P.WHITES] / 100f
        private val bl = g[P.BLACKS] / 100f
        private val fade = g[P.FADE] / 100f
        private val sat = g[P.SATURATION] / 100f
        private val vib = g[P.VIBRANCE] / 100f
        private val curves = if (g.hasCurves) Array(4) { Grade.curveTable(g.curves[it]) } else null
        private val split = g[P.SH_SAT] != 0f || g[P.MID_SAT] != 0f || g[P.HI_SAT] != 0f || g[P.SH_LUM] != 0f || g[P.MID_LUM] != 0f || g[P.HI_LUM] != 0f || g[P.ALL_SAT] != 0f || g[P.ALL_LUM] != 0f
        private val mono = 1f - g[P.MONO] / 100f
        private val spots = g.spots.filter { it.hue != 0f || it.sat != 0f || it.lum != 0f }.toTypedArray()
        private val lab = split || g.hasMix || mono < 1f || spots.isNotEmpty() || sat != 0f || vib != 0f
        private val tone = con != 0f || wh != 0f || bl != 0f
        private val light = g[P.EXPOSURE] != 0f || g[P.TEMP] != 0f || g[P.TINT] != 0f

        init {
            val te = g[P.TEMP] / 100f; val ti = g[P.TINT] / 100f
            val r = 2f.pow(te * 0.42f + ti * 0.14f)
            val gr = 2f.pow(-ti * 0.30f)
            val b = 2f.pow(-te * 0.62f + ti * 0.14f)
            // Keep the brightness of a grey card where it was.
            val y = 0.2126f * r + 0.7152f * gr + 0.0722f * b
            wb = floatArrayOf(r / y, gr / y, b / y)
        }

        private fun shoulder(y: Float, peak: Float): Float {
            // Highlights roll off instead of clipping when exposure pushes past white.
            val s = 0.62f
            if (peak <= 1.0005f || y <= s) return min(y, 1f)
            val tm = (peak - s) / (1 - s); val x = (y - s) / (1 - s)
            // Slope 1 near the knee, slope 0 and value 1 at the peak.
            val p = tm / (tm - 1f + 1e-4f)
            if (p > 40f) return min(s + (1 - s) * x / tm, 1f)
            val v = x - (tm - 1f) * (x / tm).pow(p)
            return min(s + (1 - s) * v, 1f)
        }

        private fun toneOf(x0: Float): Float {
            var x = x0.coerceIn(0f, 1f)
            if (wh != 0f) x += wh * 0.20f * x * x * x
            if (bl != 0f) { val k = 1 - min(x, 1f); x += bl * 0.16f * k * k * k * k }
            x = x.coerceIn(0f, 1f)
            if (con != 0f) {
                // Less contrast is a straight squeeze; a power curve would tear bright skies apart.
                if (con < 0f) x = PIV + (x - PIV) * (1f + con * 0.62f)
                else x = if (x < PIV) PIV * (x / PIV).pow(conG) else 1f - (1f - PIV) * ((1f - x) / (1f - PIV)).pow(conG)
            }
            return x
        }

        private fun tab(t: FloatArray, x: Float): Float {
            val f = x.coerceIn(0f, 1f) * (t.size - 1); val i = min(f.toInt(), t.size - 2)
            return t[i] + (t[i + 1] - t[i]) * (f - i)
        }

        fun run(o: FloatArray, s: FloatArray) {
            if (light) {
                var peak = 1f
                for (c in 0..2) {
                    val k = gain * wb[c]
                    val pk = Col.toGam(k)
                    if (pk > peak) peak = pk
                    o[c] = Col.toGam(Col.toLin(o[c]) * k)
                }
                for (c in 0..2) o[c] = shoulder(o[c], peak)
            }
            if (tone) for (c in 0..2) o[c] = toneOf(o[c])
            curves?.let { cv ->
                for (c in 0..2) o[c] = tab(cv[c + 1], tab(cv[0], o[c]))
            }
            if (lab) colour(o, s)
            if (fade != 0f) for (c in 0..2) o[c] = fade * 0.15f + o[c] * (1f - fade * 0.21f)
            g.cube?.sample(o)
        }

        private fun colour(o: FloatArray, s: FloatArray) {
            for (c in 0..2) s[c] = Col.toLin(o[c].coerceIn(0f, 1f))
            Col.linToLab(s)
            var L = s[0]; var a = s[1]; var b = s[2]
            var C = sqrt(a * a + b * b)
            var h = atan2(b, a) * DEG
            if (h < 0) h += 360f
            if (spots.isNotEmpty()) {
                // All of them look at the color as it came in, so their order does not matter.
                val c0 = C; val h0 = h; val l0 = L
                for (p in spots) {
                    val open = 0.35f + p.reach / 100f * 1.65f
                    // Hue says little where there is hardly any color: there only strength counts.
                    val sure = smooth(0.01f, 0.05f, min(c0, p.c)); var dh = kotlin.math.abs(h0 - p.h); if (dh > 180f) dh = 360f - dh
                    val x = sure * dh / (26f * open); val y = (c0 - p.c) / (0.09f * open); val z = (l0 - p.l) / (0.34f * open)
                    val w = 1f - smooth(0.45f, 1f, sqrt(x * x + y * y + z * z)); if (w <= 0f) continue
                    h += p.hue / 100f * 45f * w; C *= 1f + p.sat / 100f * w; val dl = p.lum / 100f * w; L *= 1f + dl * (if (dl > 0) 0.35f else 0.5f)
                }
                if (h < 0) h += 360f else if (h >= 360f) h -= 360f
            }
            if (g.hasMix) {
                val w = smooth(0.012f, 0.05f, C)
                if (w > 0f) {
                    var i1 = 0
                    while (i1 < 8 && BANDS[i1].hue <= h) i1++
                    val hiB = i1 % 8; val loB = (i1 + 7) % 8
                    var span = BANDS[hiB].hue - BANDS[loB].hue; if (span <= 0) span += 360f
                    var pos = h - BANDS[loB].hue; if (pos < 0) pos += 360f
                    val t = pos / span; val k = t * t * (3 - 2 * t)
                    fun m(j: Int) = (g.mix[loB * 3 + j] * (1 - k) + g.mix[hiB * 3 + j] * k) / 100f * w
                    h += m(0) * 32f
                    C *= 1f + m(1)
                    val dl = m(2)
                    L *= 1f + dl * (if (dl > 0) 0.28f else 0.42f)
                }
            }
            if (vib != 0f) {
                // Reaches the muted colours first and goes easy on skin.
                val muted = 1f - smooth(0.04f, 0.22f, C)
                val dh = min(kotlin.math.abs(h - 55f), 360f - kotlin.math.abs(h - 55f))
                val skin = 1f - 0.55f * (1f - smooth(12f, 38f, dh))
                C *= 1f + vib * (if (vib > 0) 1.15f * muted * skin + 0.08f else 0.85f)
            }
            if (sat != 0f) C *= if (sat > 0) 1f + sat * 0.9f else 1f + sat
            C = max(C, 0f) * mono
            val hr = h / DEG
            a = C * cos(hr); b = C * sin(hr)
            if (split) {
                val mid = 0.55f - g[P.BALANCE] / 100f * 0.25f
                val over = 0.18f * g[P.BLENDING] / 50f
                val ws = 1f - smooth(0.05f, mid + over, L)
                val wh = smooth(mid - over, 0.97f, L)
                val wm = max(0f, 1f - ws - wh)
                // Tints fade out at pure black and pure white, so both stay clean.
                val ends = smooth(0f, 0.16f, L) * (1f - 0.75f * smooth(0.93f, 1f, L))
                fun add(hp: P, sp: P, w: Float) {
                    val k = g[sp] / 100f * 0.115f * w * ends
                    if (k == 0f) return
                    val r = g[hp] / DEG
                    a += k * cos(r); b += k * sin(r)
                }
                add(P.SH_HUE, P.SH_SAT, ws); add(P.MID_HUE, P.MID_SAT, wm); add(P.HI_HUE, P.HI_SAT, wh); add(P.ALL_HUE, P.ALL_SAT, 1f)
                val dl = (g[P.SH_LUM] * ws + g[P.MID_LUM] * wm + g[P.HI_LUM] * wh + g[P.ALL_LUM]) / 100f
                // Black stays black and white stays white; between them the light bends.
                if (dl != 0f) L += dl * 0.72f * L * (1f - L)
            }
            L = L.coerceIn(0f, 1f)
            Col.labToLin(L, a, b, s)
            if (out(s)) {
                // Outside what a screen can show: give up strength, keep the hue.
                var lo = 0f; var hi = 1f
                repeat(9) {
                    val m = (lo + hi) / 2
                    Col.labToLin(L, a * m, b * m, s)
                    if (out(s)) hi = m else lo = m
                }
                Col.labToLin(L, a * lo, b * lo, s)
            }
            for (c in 0..2) o[c] = Col.toGam(s[c].coerceIn(0f, 1f))
        }

        private fun out(s: FloatArray): Boolean {
            for (c in 0..2) if (s[c] < -0.0008f || s[c] > 1.0008f) return true
            return false
        }

        companion object {
            private const val PIV = 0.45f
            private const val DEG = (180.0 / PI).toFloat()
            private val BANDS = Band.values()
            fun smooth(a: Float, b: Float, x: Float): Float {
                val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3 - 2 * t)
            }
        }
    }
}
