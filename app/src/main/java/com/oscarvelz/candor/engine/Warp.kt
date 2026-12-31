package com.oscarvelz.candor.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Turning, straightening and sizing a photo with the least loss a single step can have. */
object Warp {

    /**
     * Fill [o], whose top left pixel is ([x0],[y0]) of the result, from [s], whose
     * top left pixel is ([sx],[sy]) of a photo of [w] x [h]. [m] takes a place in
     * the result to a place in the photo: x' = m0 x + m1 y + m2, y' = m3 x + m4 y + m5.
     * Sixteen neighbours each (Catmull-Rom), which keeps texture that a plain
     * filter would smear. Beyond the photo's edge there is nothing: clear.
     */
    fun cubic(s: Px, sx: Int, sy: Int, w: Int, h: Int, m: FloatArray, o: Px, x0: Int, y0: Int) {
        val wx = FloatArray(4); val wy = FloatArray(4)
        for (y in 0 until o.h) for (x in 0 until o.w) {
            val px = x0 + x + 0.5f; val py = y0 + y + 0.5f
            val u = m[0] * px + m[1] * py + m[2]; val v = m[3] * px + m[4] * py + m[5]
            val i = y * o.w + x
            // How much of this pixel lies inside the photo.
            val cover = min(1f, min(u, w - u) + 0.5f).coerceAtLeast(0f) * min(1f, min(v, h - v) + 0.5f).coerceAtLeast(0f)
            if (cover <= 0f) continue
            val fu = u - 0.5f; val fv = v - 0.5f; val iu = floor(fu).toInt(); val iv = floor(fv).toInt()
            weights(fu - iu, wx); weights(fv - iv, wy)
            var r = 0f; var g = 0f; var b = 0f; var a = 0f
            for (j in 0..3) { val yy = ((iv - 1 + j).coerceIn(0, h - 1) - sy).coerceIn(0, s.h - 1) * s.w
                for (k in 0..3) { val q = yy + ((iu - 1 + k).coerceIn(0, w - 1) - sx).coerceIn(0, s.w - 1)
                    val t = wx[k] * wy[j]; val al = s.a[q] * t; a += al; r += s.r[q] * al; g += s.g[q] * al; b += s.b[q] * al } }
            if (a <= 0.0005f) continue
            o.r[i] = (r / a).coerceIn(0f, 1f); o.g[i] = (g / a).coerceIn(0f, 1f); o.b[i] = (b / a).coerceIn(0f, 1f); o.a[i] = min(a, 1f) * cover
        }
    }

    private fun weights(t: Float, w: FloatArray) {
        val t2 = t * t; val t3 = t2 * t
        w[0] = -0.5f * t3 + t2 - 0.5f * t; w[1] = 1.5f * t3 - 2.5f * t2 + 1f; w[2] = -1.5f * t3 + 2f * t2 + 0.5f * t; w[3] = 0.5f * t3 - 0.5f * t2
    }

    /** Lanczos, three lobes, wide enough for the shrink: no shimmer on fine lines, no softness. */
    private class Taps(n: Int, out: Int) {
        val k = max(1f, n / out.toFloat()); val from = IntArray(out); val w = Array(out) { FloatArray(0) }
        init {
            for (i in 0 until out) {
                val c = (i + 0.5f) * n / out; val a = floor(c - 3 * k).toInt(); val b = ceil(c + 3 * k).toInt()
                val lo = a.coerceIn(0, n - 1); val hi = b.coerceIn(0, n - 1); val t = FloatArray(hi - lo + 1); var s = 0f
                for (j in a..b) { val x = abs((j + 0.5f - c) / k); val v = if (x < 1e-4f) 1f else if (x >= 3f) 0f else { val p = (PI * x).toFloat(); 3f * sin(p) * sin(p / 3f) / (p * p) }
                    t[j.coerceIn(lo, hi) - lo] += v; s += v }
                for (j in t.indices) t[j] /= s
                from[i] = lo; w[i] = t
            }
        }
    }

    /**
     * Resize [w] x [h] to [dw] x [dh]. [rows] hands over rows a until b of the
     * photo; [put] receives finished blocks and their first row.
     */
    fun resize(w: Int, h: Int, dw: Int, dh: Int, rows: (Int, Int) -> Px, put: (Px, Int) -> Unit) {
        val tx = Taps(w, dw); val ty = Taps(h, dh); val block = max(8, min(64, 1_000_000 / dw) / 8 * 8)
        var y = 0
        while (y < dh) {
            val n = min(block, dh - y); val a = ty.from[y]; val b = ty.from[y + n - 1] + ty.w[y + n - 1].size
            val s = rows(a, b); val sh = b - a
            // Colour is weighed by its alpha, so nothing bleeds in from clear pixels.
            val t = Array(4) { FloatArray(dw * sh) }
            Par.rows(sh, 4) { r0, r1 -> for (r in r0 until r1) for (x in 0 until dw) { val q = tx.w[x]; val f = r * w + tx.from[x]
                var cr = 0f; var cg = 0f; var cb = 0f; var ca = 0f
                for (j in q.indices) { val v = q[j] * s.a[f + j]; ca += v; cr += s.r[f + j] * v; cg += s.g[f + j] * v; cb += s.b[f + j] * v }
                val i = r * dw + x; t[0][i] = cr; t[1][i] = cg; t[2][i] = cb; t[3][i] = ca } }
            val o = Px(dw, n)
            Par.rows(n, 4) { r0, r1 -> val c = Array(4) { FloatArray(dw) }
                for (r in r0 until r1) { val q = ty.w[y + r]; val f = ty.from[y + r] - a
                    for (p in 0..3) { val l = c[p]; l.fill(0f); val tp = t[p]; for (j in q.indices) { val k = q[j]; val z = (f + j) * dw; for (x in 0 until dw) l[x] += tp[z + x] * k } }
                    for (x in 0 until dw) { val al = c[3][x]; if (al <= 0.0005f) continue; val i = r * dw + x
                        o.r[i] = (c[0][x] / al).coerceIn(0f, 1f); o.g[i] = (c[1][x] / al).coerceIn(0f, 1f); o.b[i] = (c[2][x] / al).coerceIn(0f, 1f); o.a[i] = min(al, 1f) } } }
            put(o, y); y += n
        }
    }
}
