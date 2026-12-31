package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** The ways to say which part of a photo is meant. */
enum class By(val label: String) { SUBJECT("Subject"), SKY("Sky"), BACKGROUND("Background"), OBJECT("Object"), BRUSH("Brush"), LINEAR("Linear"), RADIAL("Radial"), COLOR("Color"), LIGHT("Light"), DISTANCE("Distance"), LAMP("Lamp");
    /** Worked out from what the photo shows, so on another photo it has to be worked out again. */
    val reads: Boolean get() = this == SUBJECT || this == SKY || this == BACKGROUND || this == OBJECT || this == DISTANCE || this == LAMP
    val painted: Boolean get() = this == BRUSH || (reads && this != DISTANCE && this != LAMP) }

enum class Join(val label: String) { ADD("Add"), SUBTRACT("Subtract"), INTERSECT("Overlap") }

/**
 * A mask of pixels, cut in small tiles. An empty tile takes no room and an
 * untouched one is shared, so a brush stroke costs only what it covers, and
 * eighty steps of history cost little more than one.
 */
class Plate(val w: Int, val h: Int, internal val tiles: Array<ByteArray?> = arrayOfNulls(cells(w) * cells(h))) {
    internal val tw get() = cells(w)

    fun at(x: Int, y: Int): Int { val t = tiles[(y shr S) * cells(w) + (x shr S)] ?: return 0; return t[((y and M) shl S) or (x and M)].toInt() and 255 }

    /** Smooth reading at a share of the width and height. Off the plate the nearest edge counts. */
    fun sample(u: Float, v: Float): Float {
        val fx = (u * w - 0.5f).coerceIn(0f, w - 1f); val fy = (v * h - 0.5f).coerceIn(0f, h - 1f)
        val x = fx.toInt(); val y = fy.toInt(); val dx = fx - x; val dy = fy - y; val x1 = min(x + 1, w - 1); val y1 = min(y + 1, h - 1)
        val a = at(x, y) * (1 - dx) + at(x1, y) * dx; val b = at(x, y1) * (1 - dx) + at(x1, y1) * dx
        return (a * (1 - dy) + b * dy) / 255f
    }

    val isEmpty: Boolean get() = tiles.all { it == null }
    /** Bytes really in use. */
    val bytes: Long get() = tiles.count { it != null } * (N * N).toLong()

    /** One line of values, 0 to 255. */
    fun line(y: Int, o: IntArray) { val r = (y shr S) * tw; val b = (y and M) shl S
        for (c in 0 until tw) { val t = tiles[r + c]; val x0 = c shl S; val n = min(N, w - x0); if (t == null) java.util.Arrays.fill(o, x0, x0 + n, 0) else for (x in 0 until n) o[x0 + x] = t[b + x].toInt() and 255 } }

    companion object {
        internal const val S = 6; internal const val N = 1 shl S; internal const val M = N - 1
        internal fun cells(n: Int) = (n + M) shr S

        /** Build from lines of values 0 to 255; tiles that stay empty are not kept. */
        fun of(w: Int, h: Int, line: (Int, IntArray) -> Unit): Plate {
            val p = Plate(w, h); val o = IntArray(w)
            for (y in 0 until h) { line(y, o); val r = (y shr S) * p.tw; val b = (y and M) shl S
                for (c in 0 until p.tw) { val x0 = c shl S; val n = min(N, w - x0); var t = p.tiles[r + c]
                    for (x in 0 until n) { val v = o[x0 + x]; if (v != 0) { if (t == null) { t = ByteArray(N * N); p.tiles[r + c] = t }; t[b + x] = v.toByte() } } } }
            return p
        }
        fun of(a: FloatArray, w: Int, h: Int) = of(w, h) { y, o -> for (x in 0 until w) o[x] = (a[y * w + x] * 255f + 0.5f).toInt().coerceIn(0, 255) }
    }
}

/** The photo's color at the plate's size, for a brush that stops at edges. Lightness counts half as much as color. */
class Guide(val w: Int, val h: Int, val l: FloatArray, val a: FloatArray, val b: FloatArray) {
    companion object {
        fun of(p: IntArray, w: Int, h: Int): Guide { val g = Guide(w, h, FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))
            Par.rows(h) { y0, y1 -> val o = FloatArray(3)
                for (i in y0 * w until y1 * w) { lab(((p[i] ushr 16) and 255) / 255f, ((p[i] ushr 8) and 255) / 255f, (p[i] and 255) / 255f, o); g.l[i] = o[0]; g.a[i] = o[1]; g.b[i] = o[2] } }
            return g }
        fun lab(r: Float, g: Float, b: Float, o: FloatArray) { val x = lin(r); val y = lin(g); val z = lin(b)
            val l = root(0.4122214708f * x + 0.5363325363f * y + 0.0514459929f * z); val m = root(0.2119034982f * x + 0.6806995451f * y + 0.1073969566f * z); val s = root(0.0883024619f * x + 0.2817188376f * y + 0.6299787005f * z)
            o[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s; o[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s; o[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s }
        // The exact curves are slow over millions of pixels; these tables are right to a thousandth.
        private val LIN = FloatArray(4098) { Col.toLin(it / 4096f) }
        private val ROOT = FloatArray(4098) { val v = it / 4096f; kotlin.math.cbrt(v * v) }
        private fun lin(v: Float): Float { val f = v.coerceIn(0f, 1f) * 4096f; val i = f.toInt(); return LIN[i] + (LIN[i + 1] - LIN[i]) * (f - i) }
        /** Cube root, looked up by square root so that shadows get as many steps as highlights. */
        private fun root(v: Float): Float { val f = sqrt(v.coerceIn(0f, 1f)) * 4096f; val i = f.toInt(); return ROOT[i] + (ROOT[i + 1] - ROOT[i]) * (f - i) }
        fun far(l: Float, a: Float, b: Float) = sqrt(0.45f * l * l + 5f * (a * a + b * b))
    }
}

/**
 * One stroke as it is being drawn. Width and strength change from point to
 * point (a pen's pressure); inside one stroke the paint does not pile up.
 */
class Stroker(from: Plate, private val hard: Float, private val erase: Boolean, private val guide: Guide? = null) {
    private val w = from.w; private val h = from.h; private val base = from
    private val tw = Plate.cells(w)
    /** How much this stroke covers, and the plate with it applied. */
    private val cover = arrayOfNulls<FloatArray>(from.tiles.size)
    private val now = from.tiles.copyOf(); private val own = BooleanArray(now.size)
    private var last: FloatArray? = null
    private val ref = FloatArray(4)
    var touched = false; private set

    /** x, y and [r] in plate pixels, [f] strength 0..1. Answers left, top, right, bottom of what may have changed. */
    fun to(x: Float, y: Float, r: Float, f: Float): IntArray? {
        val p = floatArrayOf(x, y, max(0.35f, r), f.coerceIn(0f, 1f)); val q = last ?: p; last = p; look(x, y, r)
        val m = max(p[2], q[2]) + 1.5f
        val x0 = max(0, floor(min(p[0], q[0]) - m).toInt()); val x1 = min(w - 1, (max(p[0], q[0]) + m).toInt()); val y0 = max(0, floor(min(p[1], q[1]) - m).toInt()); val y1 = min(h - 1, (max(p[1], q[1]) + m).toInt())
        if (x0 > x1 || y0 > y1) return null
        val dx = p[0] - q[0]; val dy = p[1] - q[1]; val d2 = dx * dx + dy * dy
        for (ty in (y0 shr Plate.S)..(y1 shr Plate.S)) for (tx in (x0 shr Plate.S)..(x1 shr Plate.S)) {
            val t = ty * tw + tx; var c = cover[t]; var out: ByteArray? = null; val old = base.tiles[t]
            for (py in max(y0, ty shl Plate.S)..min(y1, (ty shl Plate.S) + Plate.M)) for (px in max(x0, tx shl Plate.S)..min(x1, (tx shl Plate.S) + Plate.M)) {
                val ex = px + 0.5f - q[0]; val ey = py + 0.5f - q[1]
                val k = if (d2 < 1e-6f) 1f else ((ex * dx + ey * dy) / d2).coerceIn(0f, 1f)
                val rr = q[2] + (p[2] - q[2]) * k; val gx = ex - dx * k; val gy = ey - dy * k; val dd = sqrt(gx * gx + gy * gy)
                if (dd >= rr + 0.7f) continue
                // A soft fall from the hard core to the rim, and never harder than one pixel.
                val core = min(rr * hard, rr - 0.7f); var v = if (dd <= core) 1f else { val s = 1f - (dd - core) / max(1.4f, rr + 0.7f - core); if (s <= 0f) 0f else s * s * (3 - 2 * s) }
                v *= q[3] + (p[3] - q[3]) * k
                if (v > 0f && guide != null) v *= like(px, py)
                if (v <= 0.002f) continue
                if (c == null) { c = FloatArray(Plate.N * Plate.N); cover[t] = c }
                val i = ((py and Plate.M) shl Plate.S) or (px and Plate.M)
                if (v <= c[i]) continue
                c[i] = v
                if (out == null) { if (!own[t]) { now[t] = now[t]?.copyOf() ?: ByteArray(Plate.N * Plate.N); own[t] = true }; out = now[t] }
                val b = (old?.get(i)?.toInt() ?: 0) and 255
                out!![i] = ((if (erase) b * (1 - v) else b + (255 - b) * v) + 0.5f).toInt().toByte(); touched = true
            }
        }
        return intArrayOf(x0, y0, x1 + 1, y1 + 1)
    }

    /** The value at a plate pixel with the stroke so far. */
    fun at(x: Int, y: Int): Int { val t = now[(y shr Plate.S) * tw + (x shr Plate.S)] ?: return 0; return t[((y and Plate.M) shl Plate.S) or (x and Plate.M)].toInt() and 255 }

    /** What the middle of the brush stands on: its color, and how much that color varies there. */
    private fun look(x: Float, y: Float, r: Float) { val g = guide ?: return
        val gx = (x * g.w / w).toInt(); val gy = (y * g.h / h).toInt(); val n = max(1, (r * 0.22f * g.w / w).toInt()); val step = max(1, n / 4)
        var c = 0; var l = 0f; var a = 0f; var b = 0f; var dev = 0f
        for (pass in 0..1) { for (yy in max(0, gy - n)..min(g.h - 1, gy + n) step step) for (xx in max(0, gx - n)..min(g.w - 1, gx + n) step step) { val i = yy * g.w + xx
            if (pass == 0) { c++; l += g.l[i]; a += g.a[i]; b += g.b[i] } else { val d = Guide.far(g.l[i] - l, g.a[i] - a, g.b[i] - b); dev += d * d } }
            if (c == 0) return; if (pass == 0) { l /= c; a /= c; b /= c } }
        ref[0] = l; ref[1] = a; ref[2] = b; ref[3] = (0.035f + 1.7f * sqrt(dev / c)).coerceAtMost(0.16f) }

    private fun like(px: Int, py: Int): Float { val g = guide!!; val i = min(g.h - 1, py * g.h / h) * g.w + min(g.w - 1, px * g.w / w)
        val d = Guide.far(g.l[i] - ref[0], g.a[i] - ref[1], g.b[i] - ref[2]); val s = 1f - (d - ref[3]) / (ref[3] * 0.8f); return if (s >= 1f) 1f else if (s <= 0f) 0f else s * s * (3 - 2 * s) }

    /** The plate as it stands. Later points no longer change this one. */
    fun plate(): Plate { java.util.Arrays.fill(own, false); return Plate(w, h, now.copyOf()) }
}

/**
 * One piece of a mask. Places are shares of the picture's longer side, so
 * the same piece fits a photo of any size.
 *
 * [p] by kind. LINEAR: x and y where it is full, x and y where it ends.
 * RADIAL: middle x, y, half width, half height, angle, feather 0..1.
 * COLOR: reach, then OKLab for every color picked. LIGHT: from, to, softness.
 * DISTANCE: from, to, softness, on a plate that is 0 up close and 1 far away.
 * LAMP: x, y, height over what is there, reach, shadows; its plate is the light that falls.
 * Painted kinds: feather 0..100.
 */
class Part(val by: By, val join: Join = Join.ADD, val invert: Boolean = false, val p: FloatArray = FloatArray(0), val plate: Plate? = null) {
    fun with(join: Join = this.join, invert: Boolean = this.invert, p: FloatArray = this.p, plate: Plate? = this.plate) = Part(by, join, invert, p, plate)
    val feather: Float get() = if (by.painted) p.getOrElse(0) { 0f } else 0f

    /** The plate as it counts, its edge softened. */
    val soft: Plate? by lazy { val t = plate; val f = feather
        if (t == null || f <= 0f || t.isEmpty) t else { val a = FloatArray(t.w * t.h); val o = IntArray(t.w); for (y in 0 until t.h) { t.line(y, o); for (x in 0 until t.w) a[y * t.w + x] = o[x] / 255f }
            Planes.gauss(a, t.w, t.h, f * max(t.w, t.h) / 2048f); Plate.of(a, t.w, t.h) } }
}

/** Which part of the picture an edit touches: pieces, joined in order. Never changed, only replaced. */
class MaskSet(val parts: List<Part>, val invert: Boolean = false) {
    fun with(parts: List<Part> = this.parts, invert: Boolean = this.invert) = MaskSet(parts, invert)
    val asksPixels: Boolean get() = parts.any { it.by == By.COLOR || it.by == By.LIGHT }

    /**
     * How much counts at every pixel of a frame, 0..1, into [out].
     * [m] takes a frame pixel to the mask's own space (x' = m0 x + m1 y + m2, y' = m3 x + m4 y + m5);
     * the space is [lw] x [lh]. [photo] is the untouched photo in the same frame.
     */
    fun fill(out: FloatArray, w: Int, h: Int, m: FloatArray, lw: Float, lh: Float, photo: Px?) {
        val side = max(lw, lh)
        Par.rows(h, 8) { y0, y1 -> val row = FloatArray(w); val lab = FloatArray(3)
            for (y in y0 until y1) {
                val o = y * w
                java.util.Arrays.fill(out, o, o + w, 0f)
                for ((n, q) in parts.withIndex()) {
                    line(q, row, w, y, m, lw, lh, side, photo, lab)
                    if (q.invert) for (x in 0 until w) row[x] = 1f - row[x]
                    val how = if (n == 0) Join.ADD else q.join
                    for (x in 0 until w) { val a = out[o + x]; val b = row[x]; out[o + x] = when (how) { Join.ADD -> max(a, b); Join.SUBTRACT -> a * (1 - b); Join.INTERSECT -> a * b } }
                }
                if (invert) for (x in 0 until w) out[o + x] = 1f - out[o + x]
            }
        }
    }

    private fun line(q: Part, row: FloatArray, w: Int, y: Int, m: FloatArray, lw: Float, lh: Float, side: Float, photo: Px?, lab: FloatArray) {
        val p = q.p; val cy = y + 0.5f
        when (q.by) {
            By.LINEAR -> { val dx = p[2] - p[0]; val dy = p[3] - p[1]; val d2 = max(1e-9f, dx * dx + dy * dy)
                for (x in 0 until w) { val cx = x + 0.5f; val u = (m[0] * cx + m[1] * cy + m[2]) / side - p[0]; val v = (m[3] * cx + m[4] * cy + m[5]) / side - p[1]
                    row[x] = 1f - smooth((u * dx + v * dy) / d2) } }
            By.RADIAL -> { val c = cos(p[4]); val s = sin(p[4]); val rx = max(1e-4f, p[2]); val ry = max(1e-4f, p[3]); val core = 1f - p[5].coerceIn(0.005f, 1f)
                for (x in 0 until w) { val cx = x + 0.5f; val u = (m[0] * cx + m[1] * cy + m[2]) / side - p[0]; val v = (m[3] * cx + m[4] * cy + m[5]) / side - p[1]
                    val i = (u * c + v * s) / rx; val j = (v * c - u * s) / ry; val d = i * i + j * j
                    row[x] = if (d >= 1f) 0f else if (d <= core * core) 1f else 1f - smooth((sqrt(d) - core) / (1f - core)) } }
            By.COLOR -> { if (photo == null || p.size < 4) { java.util.Arrays.fill(row, 0f); return }
                val t = p[0]; val i0 = y * photo.w
                for (x in 0 until w) { val i = i0 + x; Guide.lab(photo.r[i], photo.g[i], photo.b[i], lab); var d = 9f; var k = 1
                    while (k + 2 < p.size) { val a = lab[1] - p[k + 1]; val b = lab[2] - p[k + 2]; val l = lab[0] - p[k]; d = min(d, 0.16f * l * l + 5f * (a * a + b * b)); k += 3 }
                    row[x] = 1f - smooth((sqrt(d) - t * 0.55f) / (t * 0.75f)) } }
            By.LIGHT -> { if (photo == null) { java.util.Arrays.fill(row, 0f); return }
                val i0 = y * photo.w; val s = max(0.004f, p[2])
                for (x in 0 until w) { val i = i0 + x; val v = photo.r[i] * 0.299f + photo.g[i] * 0.587f + photo.b[i] * 0.114f
                    row[x] = (if (p[0] <= 0f) 1f else 1f - smooth((p[0] - v) / s)) * (if (p[1] >= 1f) 1f else 1f - smooth((v - p[1]) / s)) } }
            By.DISTANCE -> { val t = q.plate; if (t == null) { java.util.Arrays.fill(row, 0f); return }; val s = max(0.01f, p[2])
                for (x in 0 until w) { val cx = x + 0.5f; val v = t.sample((m[0] * cx + m[1] * cy + m[2]) / lw, (m[3] * cx + m[4] * cy + m[5]) / lh)
                    row[x] = (if (p[0] <= 0f) 1f else 1f - smooth((p[0] - v) / s)) * (if (p[1] >= 1f) 1f else 1f - smooth((v - p[1]) / s)) } }
            else -> { val t = q.soft; if (t == null) { java.util.Arrays.fill(row, 0f); return }
                for (x in 0 until w) { val cx = x + 0.5f; row[x] = t.sample((m[0] * cx + m[1] * cy + m[2]) / lw, (m[3] * cx + m[4] * cy + m[5]) / lh) } }
        }
    }

    companion object { fun smooth(t: Float): Float = if (t <= 0f) 0f else if (t >= 1f) 1f else t * t * (3 - 2 * t) }
}
