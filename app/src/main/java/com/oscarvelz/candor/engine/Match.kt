package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Brings one photo's light and color close to another's, and answers with
 * ordinary settings: a curve, white balance, strength and grading that can
 * all be opened and changed. It searches for the settings whose result has
 * the same spread of light, and the same color in the darks, middles and lights.
 */
object Match {
    private const val Q = 24
    /** What is compared: lightness at even steps, then color and its strength in three ranges of light. */
    private class Look(val l: FloatArray, val a: FloatArray, val b: FloatArray, val c: FloatArray)

    private fun look(rgb: FloatArray): Look {
        val n = rgb.size / 3; val o = FloatArray(3); val L = FloatArray(n); val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) { Guide.lab(rgb[i * 3], rgb[i * 3 + 1], rgb[i * 3 + 2], o); L[i] = o[0]; a[i] = o[1]; b[i] = o[2] }
        val s = L.sortedArray(); val q = FloatArray(Q) { s[((it + 0.5f) / Q * n).toInt().coerceIn(0, n - 1)] }
        val ma = FloatArray(3); val mb = FloatArray(3); val mc = FloatArray(3); val w = FloatArray(3)
        for (i in 0 until n) { val d = 1f - Lut.Eval.smooth(0.35f, 0.6f, L[i]); val h = Lut.Eval.smooth(0.6f, 0.85f, L[i]); val v = floatArrayOf(d, max(0f, 1f - d - h), h)
            for (k in 0..2) { ma[k] += a[i] * v[k]; mb[k] += b[i] * v[k]; mc[k] += hypot(a[i], b[i]) * v[k]; w[k] += v[k] } }
        // A range that hardly exists in the photo leans on the photo as a whole.
        val e = n * 0.04f; val ta = ma.sum() / n; val tb = mb.sum() / n; val tc = mc.sum() / n
        for (k in 0..2) { ma[k] = (ma[k] + ta * e) / (w[k] + e); mb[k] = (mb[k] + tb * e) / (w[k] + e); mc[k] = (mc[k] + tc * e) / (w[k] + e) }
        return Look(q, ma, mb, mc)
    }

    private fun far(x: Look, y: Look): Float { var d = 0f; for (i in 0 until Q) d += abs(x.l[i] - y.l[i]) / Q; for (k in 0..2) d += (hypot(x.a[k] - y.a[k], x.b[k] - y.b[k]) * 2.2f + abs(x.c[k] - y.c[k]) * 0.9f) / 3f; return d }

    /** How far apart two photos look, in the measure used here. Pixels as ARGB. */
    fun apart(a: IntArray, b: IntArray): Float = far(look(few(a)), look(few(b)))

    private fun few(p: IntArray): FloatArray { val on = p.count { it ushr 24 > 128 }; val step = max(1, on / 1400); val o = ArrayList<Float>(); var k = 0
        for (c in p) if (c ushr 24 > 128 && k++ % step == 0) { o.add(((c shr 16) and 255) / 255f); o.add(((c shr 8) and 255) / 255f); o.add((c and 255) / 255f) }; return if (o.size < 3) floatArrayOf(.5f, .5f, .5f) else o.toFloatArray() }

    fun of(photo: IntArray, model: IntArray): Grade {
        val src = few(photo); val want = look(few(model)); val from = look(src); val out = FloatArray(src.size); val s = FloatArray(3); val o = FloatArray(3)
        // Knobs: five heights of the curve, warmth, tint, strength, and a color for darks, middles and lights.
        val xs = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f); val k = FloatArray(14); xs.copyInto(k)
        // The curve starts where the lights already say it should be, held back so that no photo is torn apart.
        fun lightOf(l: Float): Float = Col.toGam(l * l * l)
        for (j in 1..3) { val x = xs[j]; val l0 = kotlin.math.cbrt(Col.toLin(x)); val i = from.l.indexOfFirst { it >= l0 }.let { if (it < 0) Q - 1 else it }; k[j] = (x + (lightOf(want.l[i]) - lightOf(from.l[i])).coerceIn(-0.3f, 0.3f) * 0.8f).coerceIn(0.04f, 0.96f) }
        for (j in 1..3) k[j] = max(k[j], k[j - 1] + 0.1f); for (j in 3 downTo 1) k[j] = min(k[j], k[j + 1] - 0.1f)
        fun grade(k: FloatArray): Grade = Grade().also { g ->
            g.curves[0] = xs.indices.map { Grade.Pt(xs[it], k[it]) }; g[P.TEMP] = k[5]; g[P.TINT] = k[6]; g[P.SATURATION] = k[7]
            fun tone(h: P, c: P, a: Float, b: Float) { g[h] = ((Math.toDegrees(atan2(b, a).toDouble()) + 360) % 360).toFloat(); g[c] = hypot(a, b).coerceAtMost(70f) }
            tone(P.SH_HUE, P.SH_SAT, k[8], k[9]); tone(P.MID_HUE, P.MID_SAT, k[10], k[11]); tone(P.HI_HUE, P.HI_SAT, k[12], k[13]) }
        fun cost(k: FloatArray): Float {
            for (j in 1..4) if (k[j] < k[j - 1] + 0.09f) return 9f; if (k[0] < 0f || k[0] > 0.25f || k[4] > 1f || k[4] < 0.7f) return 9f
            for (j in 5..7) if (abs(k[j]) > 75f) return 9f; for (j in 8..12 step 2) if (hypot(k[j], k[j + 1]) > 60f) return 9f
            val e = Lut.Eval(grade(k)); var i = 0; while (i < src.size) { o[0] = src[i]; o[1] = src[i + 1]; o[2] = src[i + 2]; e.run(o, s); out[i] = o[0]; out[i + 1] = o[1]; out[i + 2] = o[2]; i += 3 }
            // The gentler of two equal answers wins.
            var c = far(look(out), want); for (j in 1..3) c += abs(k[j] - xs[j]) * 0.012f; for (j in 5..7) c += abs(k[j]) * 0.00005f; for (j in 8..13) c += abs(k[j]) * 0.00004f; return c }
        var best = cost(k); val step = floatArrayOf(.05f, .06f, .06f, .06f, .06f, 24f, 16f, 24f, 14f, 14f, 10f, 10f, 14f, 14f)
        repeat(14) { round -> for (j in k.indices) { val was = k[j]; var moved = false
            for (d in floatArrayOf(step[j], -step[j])) { k[j] = was + d; val c = cost(k); if (c < best - 1e-6f) { best = c; moved = true; break }; k[j] = was }
            if (moved) step[j] *= 1.25f else step[j] *= 0.5f }; if (round > 5 && step.indices.all { step[it] < (if (it < 5) 0.004f else 0.8f) }) return@repeat }
        val g = grade(k); for (p in listOf(P.TEMP, P.TINT, P.SATURATION, P.SH_SAT, P.MID_SAT, P.HI_SAT, P.SH_HUE, P.MID_HUE, P.HI_HUE)) g[p] = Math.round(g[p]).toFloat().coerceIn(p.min.toFloat(), p.max.toFloat())
        return g
    }
}
