package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The upright frame around something that may stand at an angle. */
data class Frame4(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w: Float get() = r - l; val h: Float get() = b - t; val cx: Float get() = (l + r) / 2; val cy: Float get() = (t + b) / 2
    fun and(o: Frame4) = Frame4(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
}

/** Where things stand: aligning, spacing evenly, and the lines that catch a moving thing. Whole numbers of nothing but arithmetic. */
object Placing {
    enum class Side { LEFT, MIDDLE, RIGHT, TOP, CENTER, BOTTOM }

    fun frame(cx: Float, cy: Float, w: Float, h: Float, degrees: Float): Frame4 {
        val a = Math.toRadians(degrees.toDouble()); val c = abs(cos(a)).toFloat(); val s = abs(sin(a)).toFloat(); val hw = (w * c + h * s) / 2; val hh = (w * s + h * c) / 2
        return Frame4(cx - hw, cy - hh, cx + hw, cy + hh)
    }

    /** How far each frame has to move so that all share one side of [to]. */
    fun align(f: List<Frame4>, to: Frame4, s: Side): List<Pair<Float, Float>> = f.map { when (s) { Side.LEFT -> to.l - it.l to 0f; Side.MIDDLE -> to.cx - it.cx to 0f; Side.RIGHT -> to.r - it.r to 0f
        Side.TOP -> 0f to to.t - it.t; Side.CENTER -> 0f to to.cy - it.cy; Side.BOTTOM -> 0f to to.b - it.b } }

    /** Equal room between neighbors; the outer two stay where they are. */
    fun spread(f: List<Frame4>, across: Boolean): List<Pair<Float, Float>> {
        if (f.size < 3) return f.map { 0f to 0f }
        val o = f.indices.sortedBy { if (across) f[it].cx else f[it].cy }; val a = f[o.first()]; val z = f[o.last()]
        val room = if (across) z.r - a.l - f.sumOf { it.w.toDouble() }.toFloat() else z.b - a.t - f.sumOf { it.h.toDouble() }.toFloat(); val gap = room / (f.size - 1)
        val d = FloatArray(f.size); var at = if (across) a.l else a.t
        for (i in o) { d[i] = at - (if (across) f[i].l else f[i].t); at += (if (across) f[i].w else f[i].h) + gap }
        return d.map { if (across) it to 0f else 0f to it }
    }

    /** The nearest line within [reach] for a thing whose edges and middle stand at [own]: how far to move, and the line. */
    fun catch(own: FloatArray, lines: FloatArray, reach: Float): Pair<Float, Float>? {
        var best: Pair<Float, Float>? = null
        for (o in own) for (l in lines) { val d = l - o; if (abs(d) < reach && (best == null || abs(d) < abs(best.first))) best = d to l }
        return best
    }
}
