package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * What a pixel cannot know by itself: the light around it. Measured once
 * on a picture of at most 512 px and shared by the preview, by every
 * strip of the export and by every zoom level, so all three agree.
 */
class Surround(val w: Int, val h: Int, val a: FloatArray, val b: FloatArray,
               val haze: FloatArray?, val air: Float,
               val glow: Array<FloatArray>?, val hal: FloatArray?) {
    companion object {
        const val SIZE = 512

        fun measure(px: IntArray, w: Int, h: Int, g: Grade): Surround? {
            if (!g.hasLocal) return null
            val n = w * h
            val y = FloatArray(n) { Planes.luma(px[it]) }
            val side = max(w, h)
            val r = max(2, side / 28)
            val (a, b) = Planes.guided(y, y, w, h, r, 0.012f)
            var haze: FloatArray? = null; var air = 1f
            if (g[P.DEHAZE] != 0f) {
                // Dark channel: haze is where even the darkest colour is bright.
                val d = FloatArray(n) { val c = px[it]
                    min((c ushr 16) and 255, min((c ushr 8) and 255, c and 255)) / 255f }
                val rr = max(1, side / 90)
                // Smallest value nearby, then largest of those: closes over twigs and
                // antennas without spreading a dark edge into the sky as a halo.
                val m = spread(spread(d, w, h, rr, false), w, h, rr, true)
                val hist = IntArray(256); for (v in m) hist[(v * 255).toInt()]++
                var left = max(1, n / 200); var k = 255
                while (k > 0 && left > 0) { left -= hist[k]; k-- }
                air = max(0.6f, (k + 1) / 255f)
                val (ha, hb) = Planes.guided(y, m, w, h, r, 0.002f)
                haze = FloatArray(n) { ((ha[it] * y[it] + hb[it]) / air).coerceIn(0f, 1f) }
            }
            var glow: Array<FloatArray>? = null
            if (g[P.GLOW] > 0f) {
                glow = Array(3) { c -> FloatArray(n) { i ->
                    val v = ((px[i] ushr (16 - 8 * c)) and 255) / 255f
                    v * Lut.Eval.smooth(0.30f, 0.95f, y[i])
                }.also { Planes.gauss(it, w, h, side / 34f) } }
            }
            var hal: FloatArray? = null
            if (g[P.HALATION] > 0f) {
                hal = FloatArray(n) { Lut.Eval.smooth(0.72f, 0.98f, y[it]) }
                Planes.gauss(hal, w, h, side / 62f)
                // Only the spill counts: the light itself keeps its colour.
                for (i in 0 until n) hal[i] = hal[i] * (1f - 0.75f * Lut.Eval.smooth(0.72f, 0.98f, y[i]))
            }
            return Surround(w, h, a, b, haze, air, glow, hal)
        }

        /** Smallest, or largest, value within [r] of each place. */
        internal fun spread(p: FloatArray, w: Int, h: Int, r: Int, up: Boolean): FloatArray {
            val t = FloatArray(w * h); val o = FloatArray(w * h)
            Par.rows(h) { y0, y1 -> for (y in y0 until y1) for (x in 0 until w) {
                var v = p[y * w + x]
                for (i in max(0, x - r)..min(w - 1, x + r)) { val q = p[y * w + i]; if (if (up) q > v else q < v) v = q }
                t[y * w + x] = v } }
            Par.rows(h) { y0, y1 -> for (y in y0 until y1) for (x in 0 until w) {
                var v = t[y * w + x]
                for (j in max(0, y - r)..min(h - 1, y + r)) { val q = t[j * w + x]; if (if (up) q > v else q < v) v = q }
                o[y * w + x] = v } }
            return o
        }
    }
}

/** Where a block of pixels sits in the picture, in 0..1, and how large it is drawn. */
class Place(val u0: Float, val v0: Float, val du: Float, val dv: Float,
            /** output pixels per picture pixel */ val scale: Float,
            /** picture width / height, for round vignettes */ val aspect: Float,
            /** longest side of the picture in its own pixels */ val side: Int)

object Develop {

    /** Rows of context a strip needs above and below itself. */
    fun margin(g: Grade, p: Place): Int {
        if (!g.hasFine) return 0
        var m = 0f
        // The three steps feed each other, so their reaches add up.
        if (g[P.TEXTURE] != 0f) m += texR(p) * 3f + 3
        if (g[P.SHARPEN] > 0f) m += 0.85f * g[P.SHARP_RADIUS] / 10f * p.scale * max(1f, p.side / 3600f) * 3f + 3
        if (g[P.DENOISE] > 0f) m += noiseR(p) * 4f + 2
        return ceil(m).toInt() + 1
    }

    private fun texR(p: Place) = max(1.2f, p.side / 900f) * p.scale
    private fun noiseR(p: Place): Int = max(1, Math.round(max(1.5f, p.side / 1600f) * p.scale))

    /** The whole recipe over a block of the working picture, in place. */
    fun run(px: Px, g: Grade, s: Surround?, p: Place) {
        if (g.isNeutral) return
        val w = px.w; val h = px.h
        if (g.hasFine) fine(px, w, h, g, p)
        if (s != null && g.hasLocal) local(px, w, h, g, s, p)
        if (g.hasColor) { val lut = Lut.of(g); Par.rows(h) { a, b -> lut.apply(px, a, b) } }
        if (s != null && (s.glow != null || s.hal != null)) light(px, w, h, g, s, p)
        if (g.hasFinish) finish(px, w, h, g, p)
    }

    /** The same over eight-bit pixels, for small pictures. */
    fun run(px: IntArray, w: Int, h: Int, g: Grade, s: Surround?, p: Place) {
        if (g.isNeutral) return
        val f = Px.of(px, w, h); run(f, g, s, p); f.pack(px, Math.round(p.v0 / p.dv))
    }

    // ---------- noise, texture, sharpness ----------

    private fun fine(px: Px, w: Int, h: Int, g: Grade, p: Place) {
        val R = px.r; val G = px.g; val B = px.b
        val n = w * h
        val y = FloatArray(n)
        Par.rows(h) { a, b -> for (i in a * w until b * w) y[i] = R[i] * 0.299f + G[i] * 0.587f + B[i] * 0.114f }
        val out = y.copyOf()
        val nz = g[P.DENOISE] / 100f
        // Below this scale the grain of the file is already averaged away on screen.
        if (nz > 0f && p.scale > 0.22f) {
            val r = noiseR(p)
            val eps = 0.0002f + nz * nz * 0.0055f
            val (ga, gb) = Planes.guided(y, y, w, h, r, eps)
            Par.rows(h) { a, b -> for (i in a * w until b * w) out[i] = y[i] + (ga[i] * y[i] + gb[i] - y[i]) * min(1f, nz * 1.4f) }
            // Colour speckle goes first and hardest: the eye misses it least.
            val k = min(1f, nz * 1.8f)
            val cr = FloatArray(n); val cb = FloatArray(n)
            Par.rows(h) { a, b -> for (i in a * w until b * w) { cr[i] = R[i] - y[i]; cb[i] = B[i] - y[i] } }
            val (ra, rb) = Planes.guided(y, cr, w, h, r * 2, 0.0008f)
            val (ba, bb) = Planes.guided(y, cb, w, h, r * 2, 0.0008f)
            Par.rows(h) { a, b -> for (i in a * w until b * w) {
                val rr = cr[i] + (ra[i] * y[i] + rb[i] - cr[i]) * k
                val bb2 = cb[i] + (ba[i] * y[i] + bb[i] - cb[i]) * k
                val l = y[i]
                val gg = (-0.299f * rr - 0.114f * bb2) / 0.587f
                R[i] = unit(l + rr); G[i] = unit(l + gg); B[i] = unit(l + bb2)
            } }
        }
        val tex = g[P.TEXTURE] / 100f
        val tr = texR(p)
        if (tex != 0f && tr >= 0.4f) {
            val bl = out.copyOf(); Planes.gauss(bl, w, h, tr)
            Par.rows(h) { a, b -> for (i in a * w until b * w) {
                val d = out[i] - bl[i]
                // Strong edges are left alone, so there is no halo.
                out[i] += if (tex > 0) d * tex * 1.5f / (1f + abs(d) * 14f) else d * tex * 0.85f / (1f + abs(d) * 9f)
            } }
        }
        val sh = g[P.SHARPEN] / 100f
        val sr = 0.85f * g[P.SHARP_RADIUS] / 10f * p.scale * max(1f, p.side / 3600f)
        if (sh > 0f && sr >= 0.32f) {
            val bl = out.copyOf(); Planes.gauss(bl, w, h, sr); val ed = g[P.SHARP_EDGES] / 100f; val g0 = 0.002f + 0.022f * ed; val g1 = 0.012f + 0.068f * ed
            Par.rows(h) { a, b -> for (i in a * w until b * w) {
                val d = out[i] - bl[i]
                val gate = Lut.Eval.smooth(g0, g1, abs(d))          // flat skies stay flat
                val e = d * sh * 2.6f * gate
                out[i] += e.coerceIn(-0.14f, 0.10f)                          // no white outlines
            } }
        }
        Par.rows(h) { a, b -> for (i in a * w until b * w) {
            val d = out[i] - y[i]
            if (d != 0f) { R[i] = unit(R[i] + d); G[i] = unit(G[i] + d); B[i] = unit(B[i] + d) }
        } }
    }

    private fun unit(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    // ---------- shadows, highlights, clarity, haze ----------

    private fun local(px: Px, w: Int, h: Int, g: Grade, s: Surround, p: Place) {
        val R = px.r; val G = px.g; val B = px.b; val A = px.a
        val sh = g[P.SHADOWS] / 100f; val hi = g[P.HIGHLIGHTS] / 100f
        val cl = g[P.CLARITY] / 100f; val dh = g[P.DEHAZE] / 100f
        if (sh == 0f && hi == 0f && cl == 0f && dh == 0f) return
        val ck = cl * (if (cl > 0) 1.05f else 0.7f)
        val cols = Planes.Columns(s.w, w, p.u0, p.du)
        val air = s.air; val haze = s.haze
        Par.rows(h) { y0, y1 ->
            val at = cols.at; val fr = cols.f
            val la = FloatArray(s.w + 1); val lb = FloatArray(s.w + 1); val lh = FloatArray(s.w + 1)
            for (yy in y0 until y1) {
                val v = p.v0 + (yy + 0.5f) * p.dv
                Planes.line(s.a, s.w, s.h, v, la); Planes.line(s.b, s.w, s.h, v, lb)
                if (dh != 0f) Planes.line(haze!!, s.w, s.h, v, lh)
                var i = yy * w
                for (x in 0 until w) {
                    if (A[i] == 0f) { i++; continue }
                    val j = at[x]; val f = fr[x]
                    var r = R[i]; var gg = G[i]; var b = B[i]
                    val y = r * 0.299f + gg * 0.587f + b * 0.114f
                    var base = (la[j] + (la[j + 1] - la[j]) * f) * y + lb[j] + (lb[j + 1] - lb[j]) * f
                    if (base < 0f) base = 0f else if (base > 1f) base = 1f
                    if (dh != 0f) {
                        val hz = lh[j] + (lh[j + 1] - lh[j]) * f
                        if (dh > 0) {
                            val t = max(0.3f, 1f - dh * 0.66f * hz)
                            r = (r - air) / t + air; gg = (gg - air) / t + air; b = (b - air) / t + air
                        } else {
                            val m = -dh * (0.18f + 0.5f * hz)
                            r += (0.92f - r) * m; gg += (0.92f - gg) * m; b += (0.92f - b) * m
                        }
                    }
                    if (sh != 0f || hi != 0f || cl != 0f) {
                        val q = 1f - base
                        val nb = base + sh * 1.30f * base * q * q * q + hi * 1.25f * q * base * base * base
                        val mid = 4f * base * q
                        val ny = nb + (y - base) * (1f + ck * (0.35f + 0.65f * mid))
                        // Scale the colour with its light; a small add keeps noise in deep black quiet.
                        val k = (max(ny, 0f) + 0.012f) / (y + 0.012f)
                        r *= k; gg *= k; b *= k
                    }
                    R[i] = unit(r); G[i] = unit(gg); B[i] = unit(b)
                    i++
                }
            }
        }
    }

    private fun light(px: Px, w: Int, h: Int, g: Grade, s: Surround, p: Place) {
        val R = px.r; val G = px.g; val B = px.b; val A = px.a
        val gl = g[P.GLOW] / 100f * 0.75f; val ha = g[P.HALATION] / 100f
        val cols = Planes.Columns(s.w, w, p.u0, p.du)
        val glow = s.glow; val hal = s.hal
        Par.rows(h) { y0, y1 ->
            val at = cols.at; val fr = cols.f; val n = s.w + 1
            val lr = FloatArray(n); val lg = FloatArray(n); val lb = FloatArray(n); val lh = FloatArray(n)
            for (yy in y0 until y1) {
                val pv = p.v0 + (yy + 0.5f) * p.dv
                if (glow != null) { Planes.line(glow[0], s.w, s.h, pv, lr); Planes.line(glow[1], s.w, s.h, pv, lg); Planes.line(glow[2], s.w, s.h, pv, lb) }
                if (hal != null) Planes.line(hal, s.w, s.h, pv, lh)
                var i = yy * w
                for (x in 0 until w) {
                    val j = at[x]; val f = fr[x]
                    var r = R[i]; var gg = G[i]; var b = B[i]
                    if (glow != null) {
                        r = 1f - (1f - r) * (1f - (lr[j] + (lr[j + 1] - lr[j]) * f) * gl)
                        gg = 1f - (1f - gg) * (1f - (lg[j] + (lg[j + 1] - lg[j]) * f) * gl)
                        b = 1f - (1f - b) * (1f - (lb[j] + (lb[j + 1] - lb[j]) * f) * gl)
                    }
                    if (hal != null) {
                        val v = (lh[j] + (lh[j + 1] - lh[j]) * f) * ha
                        r = 1f - (1f - r) * (1f - min(v * 0.85f, 1f)); gg = 1f - (1f - gg) * (1f - v * 0.24f); b = 1f - (1f - b) * (1f - v * 0.06f)
                    }
                    R[i] = unit(r); G[i] = unit(gg); B[i] = unit(b)
                    i++
                }
            }
        }
    }

    // ---------- vignette, grain ----------

    private fun hash(x: Int, y: Int): Float {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        val a = (h and 0xFFFF) / 65535f; val b = ((h ushr 16) and 0xFFFF) / 65535f
        return a + b - 1f                            // triangular, like clumped silver
    }

    private fun finish(px: Px, w: Int, h: Int, g: Grade, p: Place) {
        val R = px.r; val G = px.g; val B = px.b; val A = px.a
        val vg = g[P.VIGNETTE] / 100f; val gr = g[P.GRAIN] / 100f
        // Grain is laid on the picture, not on the screen: it keeps its size at every export.
        val size = g[P.GRAIN_SIZE]; val cells = min(1500f, p.side.toFloat()) * (if (size == 25f) 1f else 2f.pow((25f - size) / 37.5f))
        val rough = (g[P.GRAIN_ROUGH] - 50f) / 50f
        // Vignette: where it begins, how softly, and whether it follows the frame or a circle.
        val vc = 1.04f * (0.3f + 0.7f * g[P.VIG_MID] / 50f); val vw = max(0.02f, 0.86f * g[P.VIG_SOFT] / 50f); val v0 = max(0f, vc - vw); val v1 = vc + vw
        val rd = g[P.VIG_ROUND] / 100f; val dg = kotlin.math.sqrt(2f / (p.aspect * p.aspect + 1f)); val rx = if (rd > 0) 1f + (p.aspect * dg - 1f) * rd else 1f; val ry = if (rd > 0) 1f + (dg - 1f) * rd else 1f
        val box = 1f - rd * 3f
        val cx = if (p.aspect >= 1) cells else cells * p.aspect
        val cy = if (p.aspect >= 1) cells / p.aspect else cells
        // Drawn smaller than a grain, several grains share a pixel and average out.
        val per = cells / (p.side * p.scale)
        val amp = gr * 46f / 255f / max(1f, per)
        // Column places are the same for every row: worked out once.
        val gi = IntArray(w); val gf = FloatArray(w); val vx = FloatArray(w); var g0 = 0; var gn = 0
        for (x in 0 until w) {
            val u = p.u0 + (x + 0.5f) * p.du; val ux = (u - 0.5f) * 2f; vx[x] = ux * ux * rx * rx
            val gx = u * cx; val ix = kotlin.math.floor(gx).toInt(); if (x == 0) g0 = ix
            gi[x] = ix - g0; gf[x] = gx - ix; gn = gi[x] + 2
        }
        Par.rows(h) { y0, y1 ->
            // The grain of one row of cells, already mixed with the row under it.
            val line = FloatArray(gn)
            for (yy in y0 until y1) {
                val v = p.v0 + (yy + 0.5f) * p.dv
                if (gr > 0f) {
                    val gy = v * cy; val iy = kotlin.math.floor(gy).toInt(); val fy = gy - iy
                    for (x in 0 until gn) line[x] = hash(g0 + x, iy) * (1 - fy) + hash(g0 + x, iy + 1) * fy
                    if (rough > 0f) for (x in 0 until gn) line[x] *= 1f + rough * (0.6f + 1.6f * hash(kotlin.math.floor((g0 + x) / 5f).toInt() + 7919, kotlin.math.floor(iy / 5f).toInt()))
                    else if (rough < 0f) { var a = line[0]; for (x in 1 until gn - 1) { val b = line[x]; line[x] = b * (1f + rough * 0.55f) - rough * 0.35f * (a + line[x + 1]); a = b } }
                }
                val vy = (v - 0.5f) * 2f * ry
                var i = yy * w
                for (x in 0 until w) {
                    if (A[i] == 0f) { i++; continue }
                    var r = R[i]; var gg = G[i]; var b = B[i]
                    if (vg != 0f) {
                        val e = Lut.Eval.smooth(v0, v1, if (rd < 0f) (vx[x].pow(box) + (vy * vy).pow(box)).pow(1f / box) else vx[x] + vy * vy)
                        if (vg < 0) { val k = 1f + vg * 0.92f * e; r *= k; gg *= k; b *= k }
                        else { val k = vg * 0.85f * e; r += (1f - r) * k; gg += (1f - gg) * k; b += (1f - b) * k }
                    }
                    if (gr > 0f) {
                        val j = gi[x]
                        val y = r * 0.299f + gg * 0.587f + b * 0.114f
                        // Film shows its grain in the midtones, least in clean white and deep black.
                        val z = (line[j] + (line[j + 1] - line[j]) * gf[x]) * amp * (0.30f + 2.8f * y * (1f - y))
                        r += z; gg += z; b += z
                    }
                    R[i] = unit(r); G[i] = unit(gg); B[i] = unit(b)
                    i++
                }
            }
        }
    }
}
