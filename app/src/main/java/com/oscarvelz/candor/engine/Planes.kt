package com.oscarvelz.candor.engine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Float planes: blur, guided filter, sampling. All linear time, whatever the radius. */
object Planes {

    /** One box blur pass in each direction, edges repeated. */
    fun box(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray = FloatArray(w * h)) {
        if (r <= 0) { src.copyInto(dst); return }
        val inv = 1f / (2 * r + 1)
        Par.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val o = y * w
                var s = src[o] * (r + 1)
                for (x in 1..r) s += src[o + min(x, w - 1)]
                for (x in 0 until w) {
                    tmp[o + x] = s * inv
                    s += src[o + min(x + r + 1, w - 1)] - src[o + max(x - r, 0)]
                }
            }
        }
        // Columns in bands, so memory is read along rows.
        Par.rows(w, 32) { x0, x1 ->
            val n = x1 - x0
            // Double, so the running sum holds no drift: strips that start at different rows agree.
            val s = DoubleArray(n)
            for (x in 0 until n) s[x] = tmp[x0 + x] * (r + 1.0)
            for (y in 1..r) { val o = min(y, h - 1) * w + x0; for (x in 0 until n) s[x] += tmp[o + x].toDouble() }
            for (y in 0 until h) {
                val o = y * w + x0
                val add = min(y + r + 1, h - 1) * w + x0; val sub = max(y - r, 0) * w + x0
                for (x in 0 until n) { dst[o + x] = (s[x] * inv).toFloat(); s[x] += tmp[add + x].toDouble() - tmp[sub + x] }
            }
        }
    }

    /** Close to a true Gaussian: three box passes whose widths match [sigma]. In place. */
    fun gauss(p: FloatArray, w: Int, h: Int, sigma: Float) {
        if (sigma < 0.3f) return
        if (sigma < 1.6f) { gaussSmall(p, w, h, sigma); return }
        val tmp = FloatArray(w * h); val b = FloatArray(w * h)
        var wl = sqrt(12f * sigma * sigma / 3f + 1f).toInt(); if (wl % 2 == 0) wl--
        val m = ((12f * sigma * sigma - 3f * wl * wl - 12f * wl - 9f) / (-4f * wl - 4f)).roundToInt()
        val r = IntArray(3) { ((if (it < m) wl else wl + 2) - 1) / 2 }
        box(p, b, w, h, r[0], tmp); box(b, p, w, h, r[1], tmp); box(p, b, w, h, r[2], tmp)
        b.copyInto(p)
    }

    /** Boxes are too coarse below about 1.6 px, so small radii use the real kernel. */
    private fun gaussSmall(p: FloatArray, w: Int, h: Int, sigma: Float) {
        val r = max(1, (sigma * 2.6f).roundToInt())
        val k = FloatArray(r + 1) { kotlin.math.exp(-it * it / (2 * sigma * sigma)) }
        var s = k[0]; for (i in 1..r) s += 2 * k[i]
        for (i in 0..r) k[i] /= s
        val t = FloatArray(w * h)
        Par.rows(h) { y0, y1 ->
            for (y in y0 until y1) { val o = y * w
                // One weight at a time along the row: plain loops the phone can run several pixels wide.
                val k0 = k[0]; for (x in 0 until w) t[o + x] = p[o + x] * k0
                for (i in 1..r) { val ki = k[i]
                    val a = min(i, w); val b = max(a, w - i)
                    for (x in 0 until a) t[o + x] += (p[o + max(x - i, 0)] + p[o + min(x + i, w - 1)]) * ki
                    for (x in a until b) t[o + x] += (p[o + x - i] + p[o + x + i]) * ki
                    for (x in b until w) t[o + x] += (p[o + max(x - i, 0)] + p[o + min(x + i, w - 1)]) * ki
                } }
        }
        Par.rows(h) { y0, y1 ->
            for (y in y0 until y1) { val o = y * w
                for (x in 0 until w) p[o + x] = t[o + x] * k[0]
                for (i in 1..r) { val a = max(y - i, 0) * w; val b = min(y + i, h - 1) * w; val ki = k[i]
                    for (x in 0 until w) p[o + x] += (t[a + x] + t[b + x]) * ki }
            }
        }
    }

    /** Guided filter coefficients: output = a * guide + b keeps the guide's edges. */
    fun guided(guide: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): Pair<FloatArray, FloatArray> {
        val n = w * h
        val tmp = FloatArray(n)
        val mI = FloatArray(n); val mP = FloatArray(n)
        val ii = FloatArray(n); val ip = FloatArray(n)
        Par.rows(h) { y0, y1 -> for (i in y0 * w until y1 * w) { ii[i] = guide[i] * guide[i]; ip[i] = guide[i] * p[i] } }
        box(guide, mI, w, h, r, tmp); box(p, mP, w, h, r, tmp)
        val mII = FloatArray(n); val mIP = FloatArray(n)
        box(ii, mII, w, h, r, tmp); box(ip, mIP, w, h, r, tmp)
        Par.rows(h) { y0, y1 -> for (i in y0 * w until y1 * w) {
            val a = (mIP[i] - mI[i] * mP[i]) / (mII[i] - mI[i] * mI[i] + eps)
            ii[i] = a; ip[i] = mP[i] - a * mI[i]
        } }
        box(ii, mII, w, h, r, tmp); box(ip, mIP, w, h, r, tmp)
        return mII to mIP
    }

    fun luma(c: Int): Float = (((c ushr 16) and 255) * 0.299f + ((c ushr 8) and 255) * 0.587f + (c and 255) * 0.114f) / 255f

    /**
     * Bilinear sampling of low-resolution planes along output rows. The
     * vertical step is done once per row, on the small plane, and the
     * column of every output pixel is worked out once per block: what is
     * left per pixel is a single step between two neighbours.
     */
    class Columns(sw: Int, w: Int, u0: Float, du: Float) {
        val at = IntArray(w); val f = FloatArray(w)
        init {
            for (x in 0 until w) {
                val u = ((u0 + (x + 0.5f) * du) * sw - 0.5f).coerceIn(0f, sw - 1f)
                val i = min(u.toInt(), max(sw - 2, 0)); at[x] = i; f[x] = u - i
            }
        }
    }

    /** One output row of plane [p], still at the plane's own width (plus one, so the last step has a neighbour). */
    fun line(p: FloatArray, sw: Int, sh: Int, v: Float, out: FloatArray) {
        val y = (v * sh - 0.5f).coerceIn(0f, sh - 1f); val y0 = min(y.toInt(), max(sh - 2, 0))
        val a = y0 * sw; val b = min(y0 + 1, sh - 1) * sw; val f = y - y0
        for (x in 0 until sw) { val q = p[a + x]; out[x] = q + (p[b + x] - q) * f }
        out[sw] = out[sw - 1]
    }

    /** Bilinear sampling of one output row from a low-resolution plane. */
    class Sampler(private val w: Int, private val h: Int) {
        private var ya = 0; private var yb = 0; private var fy = 0f
        fun row(v: Float) {
            val y = (v * h - 0.5f).coerceIn(0f, h - 1f); val y0 = min(y.toInt(), max(h - 2, 0))
            ya = y0 * w; yb = min(y0 + 1, h - 1) * w; fy = y - y0
        }
        private var x0 = 0; private var x1 = 0; private var fx = 0f
        fun col(u: Float) {
            var x = u * w - 0.5f
            if (x < 0f) x = 0f else if (x > w - 1f) x = w - 1f
            x0 = min(x.toInt(), max(w - 2, 0)); x1 = min(x0 + 1, w - 1); fx = x - x0
        }
        fun at(p: FloatArray): Float {
            val a = p[ya + x0] + (p[ya + x1] - p[ya + x0]) * fx
            val b = p[yb + x0] + (p[yb + x1] - p[yb + x0]) * fx
            return a + (b - a) * fy
        }
    }
}
