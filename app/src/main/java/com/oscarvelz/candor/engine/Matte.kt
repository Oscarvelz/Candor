package com.oscarvelz.candor.engine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Masks: sharpen a soft model mask to the photo's own edges, feather, outline. */
object Matte {

    /**
     * A model answers at 256 to 1024 px. This draws its edge again along the
     * edges of the photo itself, judged by color and not only by brightness,
     * twice over: leaves, fur and rooftops come back that the model only
     * hinted at. [cell] is how many pixels one answer of the model covers.
     * Worked in bands, so memory stays level however large the photo.
     */
    fun refine(px: IntArray, w: Int, h: Int, mask: FloatArray, cell: Float = max(w, h) / 256f): FloatArray {
        val r = max(2, (cell * 1.28f + 0.5f).toInt()); val out = FloatArray(w * h); val edge = 5 * r + 2; val rows = max(96, 700_000 / w)
        for (y0 in 0 until h step rows) {
            val y1 = min(h, y0 + rows); val a = max(0, y0 - edge); val b = min(h, y1 + edge); val n = b - a
            val m = mask.copyOfRange(a * w, b * w)
            // How undecided is the neighborhood? 0 deep inside or outside, 1 on the edge.
            val band = m.copyOf(); Planes.gauss(band, w, n, r * 1.2f)
            val any = band.any { it > 0.004f && it < 0.996f }
            if (any) {
                val g = Guided(px, w, n, a * w, r)
                val p = g.run(g.run(m))
                Par.rows(y1 - y0) { p0, p1 -> for (i in p0 * w until p1 * w) { val j = i + (y0 - a) * w
                    val u = Lut.Eval.smooth(0.02f, 0.25f, band[j] * (1 - band[j]) * 4f); out[y0 * w + i] = (m[j] + (p[j] - m[j]) * u).coerceIn(0f, 1f) } }
            } else System.arraycopy(mask, y0 * w, out, y0 * w, (y1 - y0) * w)
        }
        return out
    }

    /** The guided filter with color as its guide. What depends only on the photo is worked out once. */
    private class Guided(px: IntArray, private val w: Int, private val h: Int, from: Int, private val r: Int) {
        private val n = w * h; private val tmp = FloatArray(n)
        private val c = Array(3) { k -> FloatArray(n) { ((px[from + it] ushr (16 - 8 * k)) and 255) / 255f } }
        private val m = Array(3) { box(c[it]) }
        /** The inverse of the color spread around each pixel: rr rg rb gg gb bb. */
        private val inv = Array(6) { q -> val i = intArrayOf(0, 0, 0, 1, 1, 2)[q]; val j = intArrayOf(0, 1, 2, 1, 2, 2)[q]; box(FloatArray(n) { c[i][it] * c[j][it] }).also { v -> Par.rows(h) { a, b -> for (t in a * w until b * w) v[t] = v[t] - m[i][t] * m[j][t] + if (i == j) 1e-4f else 0f } } }
        init { Par.rows(h) { a, b -> for (t in a * w until b * w) {
            val rr = inv[0][t]; val rg = inv[1][t]; val rb = inv[2][t]; val gg = inv[3][t]; val gb = inv[4][t]; val bb = inv[5][t]
            val x = gg * bb - gb * gb; val y = gb * rb - rg * bb; val z = rg * gb - gg * rb; val d = 1f / max(1e-13f, rr * x + rg * y + rb * z)
            inv[0][t] = x * d; inv[1][t] = y * d; inv[2][t] = z * d; inv[3][t] = (rr * bb - rb * rb) * d; inv[4][t] = (rb * rg - rr * gb) * d; inv[5][t] = (rr * gg - rg * rg) * d } } }
        private fun box(v: FloatArray) = FloatArray(n).also { Planes.box(v, it, w, h, r, tmp) }

        fun run(p: FloatArray): FloatArray {
            val mp = box(p); val v = Array(3) { k -> box(FloatArray(n) { c[k][it] * p[it] }) }; val q = FloatArray(n)
            Par.rows(h) { a, b -> for (t in a * w until b * w) {
                val x = v[0][t] - m[0][t] * mp[t]; val y = v[1][t] - m[1][t] * mp[t]; val z = v[2][t] - m[2][t] * mp[t]
                val ar = inv[0][t] * x + inv[1][t] * y + inv[2][t] * z; val ag = inv[1][t] * x + inv[3][t] * y + inv[4][t] * z; val ab = inv[2][t] * x + inv[4][t] * y + inv[5][t] * z
                v[0][t] = ar; v[1][t] = ag; v[2][t] = ab; q[t] = mp[t] - ar * m[0][t] - ag * m[1][t] - ab * m[2][t] } }
            val o = Array(3) { box(v[it]) }; val f = box(q)
            Par.rows(h) { a, b -> for (t in a * w until b * w) f[t] = Lut.Eval.smooth(0.1f, 0.9f, o[0][t] * c[0][t] + o[1][t] * c[1][t] + o[2][t] * c[2][t] + f[t]) }
            return f
        }
    }

    /**
     * For a mask with an even side, as a sky is: near its border every pixel
     * is placed on the line between the color of the sky and the color of
     * what stands before it, which finds the sky between leaves and wires.
     */
    fun between(px: IntArray, w: Int, h: Int, mask: FloatArray, r: Int = max(3, max(w, h) / 60)): FloatArray {
        // Colors of broad areas need no detail: they are gathered on a quarter of the size.
        val q = max(1, max(w, h) / 700); val sw = (w + q - 1) / q; val sh = (h + q - 1) / q; val rr = max(1, r / q)
        val lo = FloatArray(sw * sh) { 1f }; val hi = FloatArray(sw * sh); val col = Array(3) { FloatArray(sw * sh) }; val cnt = IntArray(sw * sh)
        for (y in 0 until h) for (x in 0 until w) { val i = y * w + x; val j = y / q * sw + x / q; val v = mask[i]; if (v < lo[j]) lo[j] = v; if (v > hi[j]) hi[j] = v; cnt[j]++; for (k in 0..2) col[k][j] += ((px[i] ushr (16 - 8 * k)) and 255) / 255f }
        for (k in 0..2) for (j in cnt.indices) col[k][j] /= cnt[j]
        val inS = Surround.spread(lo, sw, sh, max(1, rr / 2), false); val outS = Surround.spread(hi, sw, sh, max(1, rr / 2), true)
        val a = FloatArray(sw * sh) { if (inS[it] > 0.9f) 1f else 0f }; val b = FloatArray(sw * sh) { if (outS[it] < 0.1f) 1f else 0f }
        fun gather(on: FloatArray): Array<FloatArray> { val got = FloatArray(sw * sh); val o = Array(5) { FloatArray(sw * sh) }
            for (s in floatArrayOf(rr * 1.2f, rr * 4f)) { val ww = on.copyOf(); Planes.gauss(ww, sw, sh, s)
                val c = Array(3) { k -> FloatArray(sw * sh) { col[k][it] * on[it] }.also { Planes.gauss(it, sw, sh, s) } }; val sq = FloatArray(sw * sh) { (col[0][it] * col[0][it] + col[1][it] * col[1][it] + col[2][it] * col[2][it]) * on[it] }; Planes.gauss(sq, sw, sh, s)
                for (i in ww.indices) { val t = (ww[i] / 0.02f).coerceAtMost(1f) * (1 - got[i]); if (t <= 0f) continue; val e = 1f / max(1e-6f, ww[i]); var m2 = 0f
                    for (k in 0..2) { val v = c[k][i] * e; o[k][i] += v * t; m2 += v * v }; o[3][i] += max(0f, sq[i] * e - m2) * t; got[i] += t } }
            for (i in got.indices) if (got[i] > 0f) for (k in 0..3) o[k][i] /= got[i]; o[4] = got; return o }
        val f = gather(a); val g = gather(b); val near = FloatArray(sw * sh) { (1 - a[it]) * (1 - b[it]) }; Planes.gauss(near, sw, sh, rr * 0.35f)
        val out = FloatArray(w * h)
        Par.rows(h) { y0, y1 -> val s = Planes.Sampler(sw, sh); val F = FloatArray(5); val B = FloatArray(5); val c = FloatArray(3)
            for (y in y0 until y1) { s.row((y + 0.5f) / (sh * q)); for (x in 0 until w) { val i = y * w + x; s.col((x + 0.5f) / (sw * q)); val n = s.at(near); if (n < 0.004f) { out[i] = mask[i]; continue }
                for (k in 0..4) { F[k] = s.at(f[k]); B[k] = s.at(g[k]) }
                var dd = 0f; var t = 0f; for (k in 0..2) { c[k] = ((px[i] ushr (16 - 8 * k)) and 255) / 255f; val d = F[k] - B[k]; dd += d * d; t += (c[k] - B[k]) * d }
                val sure = dd / (dd + 0.0008f + 0.5f * (F[3] + B[3])) * min(F[4], B[4]) * n.coerceAtMost(1f)
                out[i] = (mask[i] + (Lut.Eval.smooth(0.05f, 0.95f, t / max(1e-6f, dd)) - mask[i]) * sure).coerceIn(0f, 1f) } } }
        return out
    }

    /**
     * Keep the pieces that matter: a mask often carries specks, and holes no
     * larger than a speck. Anything under [share] of the largest piece goes.
     */
    fun tidy(m: FloatArray, w: Int, h: Int, share: Float = 0.012f) { for (on in booleanArrayOf(true, false)) {
        val id = IntArray(w * h); val size = arrayListOf(0); val stack = IntArray(w * h)
        for (s in 0 until w * h) { if (id[s] != 0 || (m[s] > 0.5f) != on) continue
            val k = size.size; var top = 0; stack[top++] = s; id[s] = k; var c = 0
            while (top > 0) { val i = stack[--top]; c++; val x = i % w
                fun go(j: Int) { if (id[j] == 0 && (m[j] > 0.5f) == on) { id[j] = k; stack[top++] = j } }
                if (x > 0) go(i - 1); if (x < w - 1) go(i + 1); if (i >= w) go(i - w); if (i < w * h - w) go(i + w) }
            size.add(c) }
        val most = size.max() * (if (on) share else share / 4)
        if (size.all { it == 0 || it >= most }) continue
        // The soft rim of a dropped speck goes with it.
        for (i in id.indices) if (id[i] != 0 && size[id[i]] < most) m[i] = if (on) 0f else 1f
    } }

    /**
     * Take the old background's colour out of half-transparent edge pixels,
     * so hair cut from a green lawn does not carry a green rim. In place.
     */
    fun cleanEdges(px: IntArray, w: Int, h: Int, alpha: FloatArray, sigma: Float = max(2f, max(w, h) / 220f)) {
        val n = w * h
        var x0 = w; var x1 = -1; var y0 = h; var y1 = -1
        for (y in 0 until h) for (x in 0 until w) { val a = alpha[y * w + x]
            if (a > 0.02f && a < 0.98f) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y } }
        if (x1 < 0) return
        val fa = FloatArray(n) { val a = alpha[it]; a * a }
        val wa = fa.copyOf(); Planes.gauss(wa, w, h, sigma)
        val ba = FloatArray(n) { val a = 1 - alpha[it]; a * a }
        val wb = ba.copyOf(); Planes.gauss(wb, w, h, sigma)
        val res = Array(3) { c ->
            val sh = 16 - 8 * c
            val f = FloatArray(n) { ((px[it] ushr sh) and 255) / 255f * fa[it] }; Planes.gauss(f, w, h, sigma)
            val b = FloatArray(n) { ((px[it] ushr sh) and 255) / 255f * ba[it] }; Planes.gauss(b, w, h, sigma)
            for (i in 0 until n) {
                val a = alpha[i]
                val v = ((px[i] ushr sh) and 255) / 255f
                if (a <= 0.02f || a >= 0.98f || wa[i] < 1e-4f) { f[i] = v; continue }
                val ff = f[i] / wa[i]; val bb = if (wb[i] > 1e-4f) b[i] / wb[i] else ff
                f[i] = (ff + a * (v - a * ff - (1 - a) * bb)).coerceIn(0f, 1f)
            }
            f
        }
        for (i in 0 until n) if (alpha[i] > 0.02f && alpha[i] < 0.98f)
            px[i] = (px[i] and 0xFF000000.toInt()) or ((res[0][i] * 255 + .5f).toInt() shl 16) or
                ((res[1][i] * 255 + .5f).toInt() shl 8) or (res[2][i] * 255 + .5f).toInt()
    }

    /** Distance in pixels from every point to the nearest solid pixel (exact, two linear passes). */
    fun distance(solid: BooleanArray, w: Int, h: Int): FloatArray {
        val inf = 1e12f
        val g = FloatArray(w * h) { if (solid[it]) 0f else inf }
        fun edt(f: FloatArray, n: Int, d: FloatArray, v: IntArray, z: FloatArray) {
            var k = 0; v[0] = 0; z[0] = -inf; z[1] = inf
            for (q in 1 until n) {
                var s: Float
                while (true) {
                    val p = v[k]
                    s = ((f[q] + q.toFloat() * q) - (f[p] + p.toFloat() * p)) / (2f * q - 2f * p)
                    if (s <= z[k] && k > 0) k-- else break
                }
                if (s <= z[k]) { v[0] = q; z[0] = -inf; z[1] = inf; k = 0 } else { k++; v[k] = q; z[k] = s; z[k + 1] = inf }
            }
            k = 0
            for (q in 0 until n) { while (z[k + 1] < q) k++; val t = q - v[k]; d[q] = t.toFloat() * t + f[v[k]] }
        }
        Par.rows(w, 32) { a, b ->
            val f = FloatArray(h); val d = FloatArray(h); val v = IntArray(h); val z = FloatArray(h + 1)
            for (x in a until b) { for (y in 0 until h) f[y] = g[y * w + x]; edt(f, h, d, v, z); for (y in 0 until h) g[y * w + x] = min(d[y], inf) }
        }
        Par.rows(h) { a, b ->
            val f = FloatArray(w); val d = FloatArray(w); val v = IntArray(w); val z = FloatArray(w + 1)
            for (y in a until b) { System.arraycopy(g, y * w, f, 0, w); edt(f, w, d, v, z); for (x in 0 until w) g[y * w + x] = sqrt(d[x]) }
        }
        return g
    }
}

/** Background blur with the character of a lens: discs of light, brighter where the light was bright. */
object Lens {
    /**
     * A measured depth slides from near to far across an edge, and somewhere
     * on the way it passes the distance in focus: a thin sharp line around
     * everything. Steep slides are made into steps, gentle ones stay.
     */
    fun steps(near: FloatArray, w: Int, h: Int): FloatArray {
        val r = max(2, max(w, h) / 120)
        val lo = Surround.spread(near, w, h, r, false); val hi = Surround.spread(near, w, h, r, true)
        val o = FloatArray(near.size)
        Par.rows(h) { a, b -> for (i in a * w until b * w) {
            val d = hi[i] - lo[i]; val k = Lut.Eval.smooth(0.15f, 0.35f, d)
            o[i] = if (k == 0f) near[i] else near[i] + (lo[i] + d * Lut.Eval.smooth(0.38f, 0.62f, (near[i] - lo[i]) / d) - near[i]) * k
        } }
        return o
    }

    /**
     * The distance a photographer would focus on: where most of the crisp
     * detail lies, with a pull towards the middle of the picture and towards
     * what is near. [y] is brightness, same size as [near].
     */
    fun focus(near: FloatArray, y: FloatArray, w: Int, h: Int): Float {
        val soft = y.copyOf(); Planes.gauss(soft, w, h, max(1f, max(w, h) / 500f))
        val hist = DoubleArray(101)
        for (yy in 0 until h) for (x in 0 until w) {
            val i = yy * w + x
            val u = (x + 0.5f) / w - 0.5f; val v = (yy + 0.5f) / h - 0.5f
            val mid = kotlin.math.exp(-(u * u + v * v) * 9f)
            hist[(near[i] * 100).toInt().coerceIn(0, 100)] += min(kotlin.math.abs(y[i] - soft[i]), 0.06f) * mid * (0.25f + near[i])
        }
        var best = -1.0; var at = 100
        for (c in 0..100) { var s = 0.0
            for (j in max(0, c - 12)..min(100, c + 12)) s += hist[j] * (1.0 - kotlin.math.abs(j - c) / 14.0)
            if (s > best) { best = s; at = c } }
        return at / 100f
    }

    /**
     * [near] 1 = in focus, 0 = fully out. Gathers along a disc in linear
     * light; sharp pixels never leak into the blur around them.
     */
    fun blur(px: IntArray, w: Int, h: Int, near: FloatArray, maxR: Float, shine: Float = 0.6f): IntArray {
        if (maxR < 0.6f) return px.copyOf()
        val n = w * h
        val lin = FloatArray(256) { Col.toLin(it / 255f) }
        // A golden-angle spiral: even cover of the disc from few taps.
        val taps = (18 + maxR * 4.5f).toInt().coerceIn(24, 96)
        val tx = FloatArray(taps); val ty = FloatArray(taps); val tr = FloatArray(taps)
        for (i in 0 until taps) { val r = sqrt((i + 0.5f) / taps); val a = i * 2.3999632f
            tx[i] = r * kotlin.math.cos(a); ty[i] = r * kotlin.math.sin(a); tr[i] = r }
        val coc = FloatArray(n) { (1f - near[it]).coerceIn(0f, 1f) * maxR }
        val out = IntArray(n)
        Par.rows(h, 8) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x
                val c0 = px[i]
                val rc = coc[i]
                if (rc < 0.6f) { out[i] = c0; continue }
                var r = lin[(c0 ushr 16) and 255]; var g = lin[(c0 ushr 8) and 255]; var b = lin[c0 and 255]; var s = 1f
                for (k in 0 until taps) {
                    val xx = (x + tx[k] * rc + 0.5f).toInt(); val yy = (y + ty[k] * rc + 0.5f).toInt()
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    // A tap counts only if its own blur is wide enough to reach here.
                    val reach = coc[j] - tr[k] * rc * 0.75f
                    if (reach <= 0f) continue
                    val c = px[j]
                    val cr = lin[(c ushr 16) and 255]; val cg = lin[(c ushr 8) and 255]; val cb = lin[c and 255]
                    val m = max(cr, max(cg, cb))
                    val q = min(1f, reach) * (1f + shine * 9f * m * m * m * m)
                    r += cr * q; g += cg * q; b += cb * q; s += q
                }
                out[i] = (c0 and 0xFF000000.toInt()) or (GAM[(r / s * 4095f).toInt().coerceIn(0, 4095)] shl 16) or
                    (GAM[(g / s * 4095f).toInt().coerceIn(0, 4095)] shl 8) or GAM[(b / s * 4095f).toInt().coerceIn(0, 4095)]
            }
        }
        return out
    }
    private val GAM = IntArray(4096) { (Col.toGam(it / 4095f) * 255f + 0.5f).toInt().coerceIn(0, 255) }
}
