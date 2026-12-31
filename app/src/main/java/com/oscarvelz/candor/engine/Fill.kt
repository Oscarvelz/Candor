package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fills a hole with real pieces of the same picture (PatchMatch search,
 * Barnes 2009; patch voting coarse to fine, Wexler 2007). Grass is filled
 * with grass and brick with brick; the old fill could only melt colours.
 * Written for Candor from the published method; no model needed.
 */
object Fill {
    private const val R = 3                       // 7 x 7 patches

    private class Lv(val w: Int, val h: Int, val px: IntArray, val hole: BooleanArray)

    /** [px] opaque ARGB, [hole] true where the picture must be replaced. Returns the filled pixels. */
    fun fill(px: IntArray, w: Int, h: Int, hole: BooleanArray, seed: Int = 7): IntArray {
        if (hole.none { it } || hole.all { it }) return px.copyOf()
        val levels = ArrayList<Lv>()
        levels.add(Lv(w, h, px.copyOf(), hole.copyOf()))
        while (levels.size < 8) {
            val t = levels.last()
            if (min(t.w, t.h) < 150 || holeWidth(t) < 5) break
            levels.add(down(t))
        }
        var nnf: IntArray? = null
        for (li in levels.indices.reversed()) {
            val l = levels[li]
            val prev = nnf
            val cur = if (prev == null) { growInit(l); randomInit(l, seed) } else {
                val low = levels[li + 1]
                upInit(l, low, prev, seed)
            }
            val rounds = if (li == levels.size - 1) 8 else if (li == 0) 3 else 9
            repeat(rounds) { search(l, cur, 2, seed + it * 31); vote(l, cur) }
            nnf = cur
        }
        return levels[0].px
    }

    private fun holeWidth(l: Lv): Int {
        var best = 0
        for (y in 0 until l.h step 2) { var run = 0
            for (x in 0 until l.w) { if (l.hole[y * l.w + x]) { run++; if (run > best) best = run } else run = 0 } }
        return best
    }

    private fun down(t: Lv): Lv {
        val w = (t.w + 1) / 2; val h = (t.h + 1) / 2
        val px = IntArray(w * h); val ho = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0; var n = 0; var m = 0; var c4 = 0
            for (j in 0..1) for (i in 0..1) {
                val sx = min(x * 2 + i, t.w - 1); val sy = min(y * 2 + j, t.h - 1); val k = sy * t.w + sx
                c4 = t.px[k]
                if (t.hole[k]) m++ else { r += (c4 ushr 16) and 255; g += (c4 ushr 8) and 255; b += c4 and 255; n++ }
            }
            ho[y * w + x] = m >= 2
            px[y * w + x] = if (n == 0) c4 else rgb(r / n, g / n, b / n)
        }
        return Lv(w, h, px, ho)
    }

    private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * First guess at the coarsest size, grown inwards ring by ring: each
     * missing pixel copies the centre of the best whole match for the part
     * of its surroundings already known. Lines that enter the hole (a
     * horizon, a wall's edge) are carried across it.
     */
    private fun growInit(l: Lv) {
        val w = l.w; val h = l.h
        val all = anySource(sources(l))
        if (all.isEmpty()) return
        // A few thousand candidates are plenty here and keep a big hole from taking minutes.
        val step = max(1, all.size / 2500)
        val src = IntArray((all.size + step - 1) / step) { all[it * step] }
        val known = BooleanArray(w * h) { !l.hole[it] }
        while (true) {
            // The ring: missing pixels with known neighbours, best-supported first.
            val ring = ArrayList<Int>()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (known[i]) continue
                if ((x > 0 && known[i - 1]) || (x < w - 1 && known[i + 1]) || (y > 0 && known[i - w]) || (y < h - 1 && known[i + w])) ring.add(i)
            }
            if (ring.isEmpty()) return
            val got = IntArray(ring.size)
            Par.rows(ring.size, 4) { a, b ->
                for (q in a until b) {
                    val i = ring[q]; val x = i % w; val y = i / w
                    var best = Float.MAX_VALUE; var bj = src[0]
                    for (j in src) {
                        var s = 0f; var n = 0f
                        loop@ for (dy in -R..R) for (dx in -R..R) {
                            val xx = x + dx; val yy = y + dy
                            if (xx < 0 || yy < 0 || xx >= w || yy >= h || !known[yy * w + xx]) continue
                            val c = l.px[yy * w + xx]; val d = l.px[j + dy * w + dx]
                            val dr = ((c ushr 16) and 255) - ((d ushr 16) and 255)
                            val dg = ((c ushr 8) and 255) - ((d ushr 8) and 255); val db = (c and 255) - (d and 255)
                            s += dr * dr + dg * dg + db * db; n++
                        }
                        // Equal matches go to the nearer one: a scene changes slowly.
                        val far = (abs(j % w - x) + 2.5f * abs(j / w - y)) / (w + h)
                        val e = s / max(n, 1f) + far * 140f
                        if (e < best) { best = e; bj = j }
                    }
                    got[q] = l.px[bj]
                }
            }
            for (q in ring.indices) { l.px[ring[q]] = got[q]; known[ring[q]] = true }
        }
    }

    /** A patch may be copied from only if it lies inside the picture and outside the hole. */
    private var okCache: Pair<Lv, BooleanArray>? = null
    private fun sources(l: Lv): BooleanArray {
        okCache?.let { if (it.first === l) return it.second }
        val ii = IntArray((l.w + 1) * (l.h + 1))
        for (y in 0 until l.h) { var s = 0
            for (x in 0 until l.w) { if (l.hole[y * l.w + x]) s++; ii[(y + 1) * (l.w + 1) + x + 1] = ii[y * (l.w + 1) + x + 1] + s } }
        val ok = BooleanArray(l.w * l.h)
        for (y in R until l.h - R) for (x in R until l.w - R) {
            val a = ii[(y + R + 1) * (l.w + 1) + x + R + 1] - ii[(y - R) * (l.w + 1) + x + R + 1] -
                ii[(y + R + 1) * (l.w + 1) + x - R] + ii[(y - R) * (l.w + 1) + x - R]
            ok[y * l.w + x] = a == 0
        }
        okCache = l to ok
        return ok
    }

    /** Patches that touch the hole: these are the ones that need a match. */
    private fun targets(l: Lv): BooleanArray {
        val t = BooleanArray(l.w * l.h)
        for (y in 0 until l.h) for (x in 0 until l.w) if (l.hole[y * l.w + x])
            for (j in max(0, y - R)..min(l.h - 1, y + R)) for (i in max(0, x - R)..min(l.w - 1, x + R)) t[j * l.w + i] = true
        return t
    }

    private class Rng(var s: Int) { fun next(n: Int): Int { s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5); return (s and 0x7FFFFFFF) % n } }

    private fun anySource(ok: BooleanArray): IntArray { val a = IntArray(ok.count { it }); var n = 0; for (i in ok.indices) if (ok[i]) a[n++] = i; return a }

    private fun randomInit(l: Lv, seed: Int): IntArray {
        val ok = sources(l); val src = anySource(ok); val t = targets(l)
        val f = IntArray(l.w * l.h) { -1 }
        if (src.isEmpty()) return f
        val r = Rng(seed * 7919 + 1)
        for (i in f.indices) if (t[i]) f[i] = src[r.next(src.size)]
        return f
    }

    private fun upInit(l: Lv, low: Lv, prev: IntArray, seed: Int): IntArray {
        val ok = sources(l); val src = anySource(ok); val t = targets(l)
        val f = IntArray(l.w * l.h) { -1 }
        if (src.isEmpty()) return f
        val r = Rng(seed * 104729 + 3)
        for (y in 0 until l.h) for (x in 0 until l.w) {
            val i = y * l.w + x
            if (!t[i]) continue
            val lx = min(x / 2, low.w - 1); val ly = min(y / 2, low.h - 1)
            val m = prev[ly * low.w + lx]
            var c = -1
            if (m >= 0) {
                val sx = (m % low.w) * 2 + (x and 1); val sy = (m / low.w) * 2 + (y and 1)
                if (sx < l.w && sy < l.h && ok[sy * l.w + sx]) c = sy * l.w + sx
            }
            f[i] = if (c >= 0) c else src[r.next(src.size)]
        }
        // First colours at the new size come straight from the matches.
        vote(l, f)
        return f
    }

    private fun dist(l: Lv, a: Int, b: Int, best: Int): Int {
        val w = l.w; val h = l.h
        val ax = a % w; val ay = a / w
        // Near matches first, above all at the same height: ground is filled from ground.
        var s = ((abs(b % w - ax) + 3 * abs(b / w - ay)) * 14000L / (w + h)).toInt()
        for (dy in -R..R) {
            val yy = ay + dy
            if (yy < 0 || yy >= h) continue
            var i = yy * w + ax - R; var j = b + dy * w - R
            for (dx in -R..R) {
                val xx = ax + dx
                if (xx in 0 until w) {
                    val c = l.px[i]; val d = l.px[j]
                    val dr = ((c ushr 16) and 255) - ((d ushr 16) and 255)
                    val dg = ((c ushr 8) and 255) - ((d ushr 8) and 255)
                    val db = (c and 255) - (d and 255)
                    // Known pixels outweigh guesses, so the seam is what gets matched first.
                    val e = dr * dr + dg * dg + db * db
                    s += if (l.hole[i]) e else e * 3
                }
                i++; j++
            }
            if (s >= best) return s
        }
        return s
    }

    private fun search(l: Lv, f: IntArray, iters: Int, seed: Int) {
        val ok = sources(l); val w = l.w; val h = l.h
        val cost = IntArray(f.size)
        Par.rows(h) { y0, y1 -> for (i in y0 * w until y1 * w) cost[i] = if (f[i] >= 0) dist(l, i, f[i], Int.MAX_VALUE) else 0 }
        for (it in 0 until iters) {
            val fwd = it % 2 == 0
            Par.rows(h, 24) { y0, y1 ->
                val rng = Rng(seed * 31 + y0 * 977 + it * 13 + 5)
                val ys = if (fwd) y0 until y1 else (y1 - 1 downTo y0)
                for (y in ys) {
                    val xs = if (fwd) 0 until w else (w - 1 downTo 0)
                    for (x in xs) {
                        val i = y * w + x
                        if (f[i] < 0) continue
                        var bst = f[i]; var bc = cost[i]
                        val s = if (fwd) -1 else 1
                        // Good matches spread to their neighbours.
                        val nx = x + s
                        if (nx in 0 until w && f[i + s] >= 0) {
                            val c = f[i + s] - s
                            if (c >= 0 && c < ok.size && ok[c] && c / w == f[i + s] / w) { val d = dist(l, i, c, bc); if (d < bc) { bc = d; bst = c } }
                        }
                        val ny = y + s
                        if (ny in 0 until h && f[i + s * w] >= 0) {
                            val c = f[i + s * w] - s * w
                            if (c >= 0 && c < ok.size && ok[c]) { val d = dist(l, i, c, bc); if (d < bc) { bc = d; bst = c } }
                        }
                        var rad = max(w, h)
                        while (rad >= 1) {
                            val cx = bst % w; val cy = bst / w
                            val xx = (cx + rng.next(2 * rad + 1) - rad).coerceIn(R, w - 1 - R)
                            val yy = (cy + rng.next(2 * rad + 1) - rad).coerceIn(R, h - 1 - R)
                            val c = yy * w + xx
                            if (ok[c]) { val d = dist(l, i, c, bc); if (d < bc) { bc = d; bst = c } }
                            rad = rad shr 1
                        }
                        f[i] = bst; cost[i] = bc
                    }
                }
            }
        }
        lastCost = cost
    }

    private var lastCost: IntArray? = null

    /** Each missing pixel takes the weighted say of every patch that covers it. */
    private fun vote(l: Lv, f: IntArray) {
        val w = l.w; val h = l.h
        val cost = lastCost?.takeIf { it.size == f.size }
        val out = l.px.copyOf()
        // A patch counts by how well it fits, measured against this round's own
        // typical fit: poor matches fall silent instead of blurring the good ones.
        var sigma = 1f
        if (cost != null) {
            val s = IntArray(4096); var n = 0
            var i = 0
            while (i < f.size) { if (f[i] >= 0) { s[min(4095, cost[i] shr 5)]++; n++ }; i++ }
            var k = 0; var acc = 0
            while (k < 4095 && acc < n * 0.6f) { acc += s[k]; k++ }
            sigma = max(k * 32f, 220f)
        }
        Par.rows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x
                if (!l.hole[i]) continue
                var r = 0f; var g = 0f; var b = 0f; var n = 0f
                for (dy in -R..R) for (dx in -R..R) {
                    val xx = x + dx; val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val m = f[yy * w + xx]
                    if (m < 0) continue
                    val c = l.px[m - dy * w - dx]
                    val e = if (cost != null) kotlin.math.exp(-cost[yy * w + xx] / sigma * 2f) + 1e-6f else 1f
                    val k = e / (1f + (abs(dx) + abs(dy)) * 0.7f)
                    r += ((c ushr 16) and 255) * k; g += ((c ushr 8) and 255) * k; b += (c and 255) * k; n += k
                }
                if (n > 0f) out[i] = rgb((r / n).roundToInt(), (g / n).roundToInt(), (b / n).roundToInt())
            }
        }
        out.copyInto(l.px)
    }
}
