package com.oscarvelz.candor.engine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A lamp put inside a photo. The distance of every point becomes a relief;
 * a surface gets light by how it faces the lamp, how far away it is, and
 * whether something stands between them. The answer is a mask, so the
 * lamp's strength and color are the ordinary sliders.
 */
class Relief private constructor(val w: Int, val h: Int, private val z: FloatArray, private val nx: FloatArray, private val ny: FloatArray, private val nz: FloatArray) {

    /** [p]: x and y in shares of the longer side, height over the surface there (0..1), reach, how dark the shadows are (0..1). */
    fun light(p: FloatArray): FloatArray {
        val s = max(w, h).toFloat(); val lx = p[0] * s; val ly = p[1] * s
        val lz = at(lx, ly) + (p[2] * 0.62f - 0.04f) * s; val reach = max(0.02f, p[3]) * s; val dark = p[4].coerceIn(0f, 1f)
        val out = FloatArray(w * h); val sh = FloatArray(w * h); val steps = 24; val bias = 0.012f * s; val soft = 1f / (0.03f * s)
        Par.rows(h, 8) { y0, y1 -> for (y in y0 until y1) for (x in 0 until w) { val i = y * w + x
            val dx = lx - x; val dy = ly - y; val dz = lz - z[i]; val r = sqrt(dx * dx + dy * dy + dz * dz) + 1e-3f
            val face = ((nx[i] * dx + ny[i] * dy + nz[i] * dz) / r + 0.25f) / 1.25f
            val t = r / reach * 1.6f; val f = 1f / (1f + t * t); val v = f * f * max(0f, face); out[i] = v; var open = 1f
            // Too faint to see: no need to ask what stands in the way.
            if (v > 0.004f && dark > 0f) for (k in 0 until steps) { val a = 0.05f + 0.88f * k / (steps - 1); val q = at(x + dx * a, y + dy * a) - (z[i] + dz * a) - bias
                if (q > 0f) { open = min(open, 1f - q * soft); if (open <= 0f) { open = 0f; break } } }
            sh[i] = open } }
        if (dark > 0f) Planes.gauss(sh, w, h, max(0.6f, s / 240f))
        for (i in out.indices) { val v = out[i] * (1f - dark * (1f - sh[i]) * 0.94f)
            // Close to the lamp the light levels off instead of burning out.
            out[i] = 1f - kotlin.math.exp(-2.6f * v) }
        return out
    }

    fun plate(p: FloatArray): Plate = Plate.of(light(p), w, h)

    private fun at(x: Float, y: Float): Float { val fx = x.coerceIn(0f, w - 1.001f); val fy = y.coerceIn(0f, h - 1.001f); val i = fx.toInt(); val j = fy.toInt(); val u = fx - i; val v = fy - j; val o = j * w + i; val i1 = if (i + 1 < w) 1 else 0; val j1 = if (j + 1 < h) w else 0
        return (z[o] * (1 - u) + z[o + i1] * u) * (1 - v) + (z[o + j1] * (1 - u) + z[o + j1 + i1] * u) * v }

    companion object {
        /** [near]: 1 at the closest point, 0 at the farthest. */
        fun of(near: FloatArray, w: Int, h: Int, side: Int = 1024): Relief {
            var a = near; var ww = w; var hh = h
            if (max(w, h) > side) { val k = side / max(w, h).toFloat(); ww = max(2, (w * k).toInt()); hh = max(2, (h * k).toInt()); a = FloatArray(ww * hh)
                Par.rows(hh, 16) { y0, y1 -> for (y in y0 until y1) for (x in 0 until ww) { val x0 = x * w / ww; val x1 = max(x0 + 1, (x + 1) * w / ww); val b0 = y * h / hh; val b1 = max(b0 + 1, (y + 1) * h / hh); var s = 0f; for (yy in b0 until b1) for (xx in x0 until x1) s += near[yy * w + xx]; a[y * ww + x] = s / ((x1 - x0) * (b1 - b0)) } } }
            val s = max(ww, hh).toFloat(); val z = FloatArray(a.size) { a[it] * 0.5f * s }; Planes.gauss(z, ww, hh, s / 320f)
            val nx = FloatArray(z.size); val ny = FloatArray(z.size); val nz = FloatArray(z.size)
            for (y in 0 until hh) for (x in 0 until ww) { val i = y * ww + x; val gx = (z[y * ww + min(ww - 1, x + 1)] - z[y * ww + max(0, x - 1)]) / 2; val gy = (z[min(hh - 1, y + 1) * ww + x] - z[max(0, y - 1) * ww + x]) / 2; val n = 1f / sqrt(gx * gx + gy * gy + 1f); nx[i] = -gx * n; ny[i] = -gy * n; nz[i] = n }
            return Relief(ww, hh, z, nx, ny, nz)
        }
    }
}
