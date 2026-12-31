package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Collage layouts as a tree of cuts. A leaf is a photo; a cut divides its
 * area in a row or a column by weights. Any divider can be moved because
 * it is only a weight, and every layout works at every page shape.
 */
sealed class Cut(var weight: Float) {
    class Leaf(weight: Float = 1f) : Cut(weight)
    class Split(val row: Boolean, val parts: List<Cut>, weight: Float = 1f) : Cut(weight)

    fun copy(): Cut = when (this) { is Leaf -> Leaf(weight); is Split -> Split(row, parts.map { it.copy() }, weight) }
    val count: Int get() = when (this) { is Leaf -> 1; is Split -> parts.sumOf { it.count } }

    /** r(...) is a row, c(...) a column, a number is a photo of that weight. */
    override fun toString(): String = when (this) {
        is Leaf -> num(weight)
        is Split -> (if (row) "r" else "c") + num(weight) + "(" + parts.joinToString(" ") + ")"
    }
    private fun num(f: Float) = String.format(java.util.Locale.ROOT, "%.4f", f).trimEnd('0').trimEnd('.')
}

class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l; val h get() = b - t
    fun has(x: Float, y: Float) = x >= l && x < r && y >= t && y < b
}

/** A divider on the page: between part [index] and the next one of [split]. */
class Seam(val split: Cut.Split, val index: Int, val area: Box, val at: Float)

object Mosaic {
    fun parse(s: String): Cut {
        var i = 0
        fun num(): Float { val a = i; while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++; return if (i > a) s.substring(a, i).toFloat() else 1f }
        fun node(): Cut {
            while (s[i] == ' ') i++
            if (s[i] == 'r' || s[i] == 'c') {
                val row = s[i] == 'r'; i++
                val w = num(); require(s[i] == '('); i++
                val parts = ArrayList<Cut>()
                while (true) { while (s[i] == ' ') i++; if (s[i] == ')') { i++; break }; parts.add(node()) }
                require(parts.size >= 1)
                return Cut.Split(row, parts, w)
            }
            require(s[i].isDigit()) { "Bad layout at $i" }
            return Cut.Leaf(num())
        }
        return node()
    }

    private val hand = mapOf(
        2 to listOf("r(1 1)", "c(1 1)", "r(1.7 1)", "c(1.7 1)", "r(1 1.7)", "c(1 1.7)"),
        3 to listOf("r(1.5 c(1 1))", "c(1.5 r(1 1))", "r(1 1 1)", "c(1 1 1)", "r(c(1 1) 1.5)", "c(r(1 1) 1.5)", "r(1 1.8 1)", "c(1 1.8 1)"),
        4 to listOf("c(r(1 1) r(1 1))", "r(2 c(1 1 1))", "c(2 r(1 1 1))", "c(r(1.7 1) r(1 1.7))", "r(c(1.7 1) c(1 1.7))", "r(1 1 1 1)", "c(1 1 1 1)", "c(1 r1.4(1 1) 1)", "r(1 c1.4(1 1) 1)"),
        5 to listOf("c(r1.3(1 1) r(1 1 1))", "r(c1.3(1 1) c(1 1 1))", "r(c(1 1) 1.6 c(1 1))", "c(r(1 1) 1.6 r(1 1))", "c(1.6 r(1 1) r(1 1))", "r(1.7 c(1 1) c(1 1))", "c(r(1.6 1) r(1 1 1))"),
        6 to listOf("c(r(1 1) r(1 1) r(1 1))", "c(r(1 1 1) r(1 1 1))", "r(2 c(1 1) c(1 1 1))", "c(1.8 r(1 1) r(1 1 1))", "c(r(1.6 1) r(1 1.6) r(1.6 1))", "r(c(1 1.6) c(1.6 1) c(1 1.6))", "r(c(1 1 1) 1.6 c(1 1))"),
        7 to listOf("c(r(1 1) r(1 1 1) r(1 1))", "c(1.6 r(1 1 1) r(1 1 1))", "r(c(1 1) c(1 1 1) c(1 1))", "c(r1.3(1.6 1) r(1 1) r(1 1 1))"),
        8 to listOf("c(r(1 1 1) r1.2(1 1) r(1 1 1))", "c(r(1 1) r(1 1) r(1 1) r(1 1))", "r(c(1 1 1) c1.4(1 1) c(1 1 1))", "c(r(1 1 1 1) r(1 1 1 1))"),
        9 to listOf("c(r(1 1 1) r(1 1 1) r(1 1 1))", "r(c(1 1 1) c1.5(1 1.6 1) c(1 1 1))", "c(1.7 r(1 1 1 1) r(1 1 1 1))"))

    /** Every layout for [n] photos: the drawn ones, then even rows and columns, then one large with the rest. */
    fun layouts(n: Int): List<String> {
        if (n <= 1) return listOf("1")
        val out = LinkedHashSet<String>()
        hand[n]?.let { out.addAll(it) }
        fun lines(kinds: Boolean, count: Int, rest: Int): String {
            // Spread the extra photos over the lines from the middle out.
            val base = rest / count; val more = rest % count
            val order = (0 until count).sortedBy { abs(it - (count - 1) / 2f) }
            val big = order.take(more).toSet()
            return (0 until count).joinToString(" ") { i -> val k = base + if (i in big) 1 else 0
                if (k == 1) "1" else (if (kinds) "r" else "c") + "(" + List(k) { "1" }.joinToString(" ") + ")" }
        }
        if (n >= 5) for (k in 2..min(5, n / 2)) { out.add("c(" + lines(true, k, n) + ")"); out.add("r(" + lines(false, k, n) + ")") }
        if (n >= 6) for (k in 2..min(3, (n - 1) / 2)) { out.add("c(1.7 " + lines(true, k, n - 1) + ")"); out.add("r(1.7 " + lines(false, k, n - 1) + ")") }
        return out.map { parse(it).toString() }.distinct()
    }

    /** Boxes of the photos on a [w] x [h] page, in reading order of the tree. */
    fun boxes(c: Cut, w: Float, h: Float, gap: Float, margin: Float): List<Box> {
        val out = ArrayList<Box>()
        walk(c, Box(margin, margin, w - margin, h - margin), gap, out, null)
        return out
    }

    fun seams(c: Cut, w: Float, h: Float, gap: Float, margin: Float): List<Seam> {
        val s = ArrayList<Seam>()
        walk(c, Box(margin, margin, w - margin, h - margin), gap, ArrayList(), s)
        return s
    }

    private fun walk(c: Cut, b: Box, gap: Float, out: MutableList<Box>, seams: MutableList<Seam>?) {
        if (c is Cut.Leaf) { out.add(b); return }
        c as Cut.Split
        val len = (if (c.row) b.w else b.h) - gap * (c.parts.size - 1)
        val sum = c.parts.sumOf { it.weight.toDouble() }.toFloat()
        var p = if (c.row) b.l else b.t
        c.parts.forEachIndexed { i, q ->
            val e = p + max(0f, len) * q.weight / sum
            walk(q, if (c.row) Box(p, b.t, e, b.b) else Box(b.l, p, b.r, e), gap, out, seams)
            if (i < c.parts.lastIndex) seams?.add(Seam(c, i, b, e + gap / 2))
            p = e + gap
        }
    }

    /** Move a divider by [d] page units; neither side gets thinner than [least]. */
    fun drag(s: Seam, d: Float, gap: Float, least: Float) {
        val c = s.split
        val len = (if (c.row) s.area.w else s.area.h) - gap * (c.parts.size - 1)
        val sum = c.parts.sumOf { it.weight.toDouble() }.toFloat()
        val a = c.parts[s.index]; val b = c.parts[s.index + 1]
        val la = a.weight / sum * len; val lb = b.weight / sum * len
        val m = min(least, min(la, lb))
        val k = d.coerceIn(m - la, lb - m)
        a.weight = (la + k) / len * sum; b.weight = (lb - k) / len * sum
    }

    /** Share of a photo of shape [photo] (w/h) lost when it fills a box of shape [box]. */
    fun loss(photo: Float, box: Float): Float = 1f - min(photo, box) / max(photo, box)

    /**
     * Which photo goes where so that the least is cut away. Starts greedy,
     * then swaps pairs while that helps. Returns photo index per box.
     */
    fun arrange(photos: List<Float>, boxes: List<Box>): IntArray {
        val n = min(photos.size, boxes.size)
        val f = boxes.map { it.w / max(it.h, 1e-3f) }
        val area = boxes.map { it.w * it.h }
        val order = IntArray(n) { it }
        fun cost(b: Int, p: Int) = loss(photos[p], f[b]) * (0.4f + 0.6f * area[b] / area.max())
        var better = true; var guard = 0
        while (better && guard++ < 20) {
            better = false
            for (i in 0 until n) for (j in i + 1 until n) {
                if (cost(i, order[j]) + cost(j, order[i]) < cost(i, order[i]) + cost(j, order[j]) - 1e-4f) {
                    val t = order[i]; order[i] = order[j]; order[j] = t; better = true }
            }
        }
        return order
    }

    /** The layout and order that keep most of these photos on this page shape. */
    fun best(photos: List<Float>, pageAspect: Float): Pair<String, IntArray> {
        var bs = ""; var bo = IntArray(0); var bc = Float.MAX_VALUE
        val w = 1000f * pageAspect; val h = 1000f
        for (s in layouts(photos.size)) {
            val b = boxes(parse(s), w, h, 14f, 14f)
            val o = arrange(photos, b)
            var c = 0f
            for (i in o.indices) c += loss(photos[o[i]], b[i].w / b[i].h) * (0.4f + 0.6f * b[i].w * b[i].h / b.maxOf { it.w * it.h })
            // Thin slivers make a poor page even when they crop little.
            c += b.count { it.w * it.h < w * h / photos.size * 0.35f } * 0.25f
            if (c < bc) { bc = c; bs = s; bo = o }
        }
        return bs to bo
    }
}
