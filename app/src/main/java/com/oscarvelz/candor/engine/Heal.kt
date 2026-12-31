package com.oscarvelz.candor.engine

import kotlin.math.max
import kotlin.math.min

/**
 * Covers a spot with real pixels from elsewhere in the photo. A clone is an
 * exact copy; a heal keeps the copy's texture and takes the light and color
 * of the place it lands on, so no patch shows.
 */
object Heal {
    /**
     * [r], [g], [b] are a window of [w] x [h] pixels, 0..1; [cover] how much of each pixel is replaced.
     * [at] reads the source: x, y in the window, answers into its array, false where the photo ends.
     */
    fun cover(r: FloatArray, g: FloatArray, b: FloatArray, w: Int, h: Int, cover: FloatArray, heal: Boolean, at: (Int, Int, FloatArray) -> Boolean) {
        val s = Array(3) { FloatArray(w * h) }; val ok = BooleanArray(w * h); val o = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) { val i = y * w + x; ok[i] = at(x, y, o); if (ok[i]) for (c in 0..2) s[c][i] = o[c] }
        val t = arrayOf(r, g, b)
        if (heal) for (c in 0..2) {
            // How far the copy is from the place around the spot, carried smoothly across it.
            val d = FloatArray(w * h) { t[c][it] - s[c][it] }; val known = FloatArray(w * h) { if (cover[it] <= 0.004f && ok[it]) 1f else 0f }
            membrane(d, known, w, h); for (i in d.indices) s[c][i] += d[i] }
        for (c in 0..2) for (i in cover.indices) if (cover[i] > 0f && ok[i]) t[c][i] = (t[c][i] + (s[c][i] - t[c][i]) * cover[i]).coerceIn(0f, 1f)
    }

    /** Fills what is not known with the smoothest surface through what is: solved small first, then finer and finer. */
    fun membrane(d: FloatArray, known: FloatArray, w: Int, h: Int) {
        if (known.all { it > 0f }) return
        val fill: FloatArray
        if (min(w, h) <= 4) { var a = 0f; var n = 0f; for (i in d.indices) { a += d[i] * known[i]; n += known[i] }; val m = if (n > 0f) a / n else 0f; fill = FloatArray(d.size) { m } }
        else { val lw = (w + 1) / 2; val lh = (h + 1) / 2; val ld = FloatArray(lw * lh); val lk = FloatArray(lw * lh)
            for (y in 0 until h) for (x in 0 until w) { val i = y * w + x; val j = (y / 2) * lw + x / 2; ld[j] += d[i] * known[i]; lk[j] += known[i] }
            for (j in ld.indices) if (lk[j] > 0f) { ld[j] /= lk[j]; lk[j] = 1f }
            membrane(ld, lk, lw, lh); fill = FloatArray(d.size)
            for (y in 0 until h) for (x in 0 until w) { val fx = ((x - 0.5f) / 2f).coerceIn(0f, lw - 1f); val fy = ((y - 0.5f) / 2f).coerceIn(0f, lh - 1f); val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(lw - 1, x0 + 1); val y1 = min(lh - 1, y0 + 1); val u = fx - x0; val v = fy - y0
                fill[y * w + x] = (ld[y0 * lw + x0] * (1 - u) + ld[y0 * lw + x1] * u) * (1 - v) + (ld[y1 * lw + x0] * (1 - u) + ld[y1 * lw + x1] * u) * v } }
        for (i in d.indices) if (known[i] <= 0f) d[i] = fill[i]
        repeat(14) { k -> for (y in 0 until h) { var x = (y + k) and 1; while (x < w) { val i = y * w + x; if (known[i] <= 0f) { val l = d[if (x > 0) i - 1 else i + 1]; val rr = d[if (x < w - 1) i + 1 else i - 1]; val u = d[if (y > 0) i - w else i + w]; val n = d[if (y < h - 1) i + w else i - w]; d[i] += ((l + rr + u + n) / 4f - d[i]) * 1.25f }; x += 2 } } }
    }

    /**
     * Where to take from when nobody said: the nearest place whose surroundings look like the
     * surroundings of the spot. [px] is the whole photo made small, [spot] what is to be covered.
     * Answers a shift in those small pixels, or null when no place fits inside the photo.
     */
    fun find(px: IntArray, w: Int, h: Int, spot: BooleanArray): IntArray? {
        var x0 = w; var x1 = -1; var y0 = h; var y1 = -1; for (y in 0 until h) for (x in 0 until w) if (spot[y * w + x]) { x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y) }
        if (x1 < 0) return null
        val bw = x1 - x0 + 1; val bh = y1 - y0 + 1; val m = max(2, max(bw, bh) / 3); val ring = ArrayList<Int>()
        val d = Matte.distance(spot, w, h); for (y in max(0, y0 - m)..min(h - 1, y1 + m)) for (x in max(0, x0 - m)..min(w - 1, x1 + m)) { val i = y * w + x; if (!spot[i] && d[i] <= m) ring.add(i) }
        if (ring.isEmpty()) return null
        val inner = ArrayList<Int>(); for (y in y0..y1) for (x in x0..x1) if (spot[y * w + x]) inner.add(y * w + x)
        var best = Float.MAX_VALUE; var at: IntArray? = null; val reach = max(bw, bh) + m
        for (f in floatArrayOf(1.1f, 1.6f, 2.4f, 3.6f, 5.5f)) for (k in 0 until 24) { val a = k * Math.PI / 12; val dx = Math.round(Math.cos(a) * reach * f).toInt(); val dy = Math.round(Math.sin(a) * reach * f).toInt()
            if (x0 + dx < 0 || x1 + dx >= w || y0 + dy < 0 || y1 + dy >= h) continue
            if (inner.any { val q = it + dy * w + dx; spot[q] }) continue
            var s = 0f; var n = 0
            for (i in ring) { val x = i % w + dx; val y = i / w + dy; if (x < 0 || y < 0 || x >= w || y >= h || spot[y * w + x]) continue; val p = px[i]; val q = px[y * w + x]
                val r = ((p shr 16) and 255) - ((q shr 16) and 255); val g = ((p shr 8) and 255) - ((q shr 8) and 255); val b = (p and 255) - (q and 255); s += r * r + g * g * 1.6f + b * b; n++ }
            if (n < ring.size / 2) continue
            val c = s / n * (1f + 0.05f * f); if (c < best) { best = c; at = intArrayOf(dx, dy) } }
        return at
    }
}
