package com.oscarvelz.candor.engine

/**
 * The working picture: four planes of 0..1, straight alpha. Every step of a
 * recipe and every layer works here, and the result is rounded to the file's
 * own depth once, at the very end. Eight-bit steps in between were what made
 * a sky break into bands after a few edits, and they would throw away most
 * of what a RAW file holds.
 */
class Px(val w: Int, val h: Int, val r: FloatArray, val g: FloatArray, val b: FloatArray, val a: FloatArray) {
    constructor(w: Int, h: Int) : this(w, h, FloatArray(w * h), FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))

    fun copy() = Px(w, h, r.copyOf(), g.copyOf(), b.copyOf(), a.copyOf())

    fun set(p: IntArray) = Par.rows(h) { y0, y1 -> for (i in y0 * w until y1 * w) { val c = p[i]
        r[i] = TO[(c ushr 16) and 255]; g[i] = TO[(c ushr 8) and 255]; b[i] = TO[c and 255]; a[i] = TO[c ushr 24] } }

    /**
     * Down to eight bits. The pattern is always under half a step: a value
     * that came from an eight-bit photo and was not edited returns exactly as
     * it was, and a smooth gradient stays smooth. [y0] is this block's first
     * row in the picture, so blocks meet without a seam.
     */
    fun pack(o: IntArray = IntArray(w * h), y0: Int = 0): IntArray {
        Par.rows(h) { ya, yb -> for (y in ya until yb) { val dy = ((y + y0) and 7) shl 3; var i = y * w
            for (x in 0 until w) {
                val d = DITHER[dy or (x and 7)]
                val al = (a[i] * 255f + 0.5f).toInt()
                o[i] = (al shl 24) or (q(r[i], d) shl 16) or (q(g[i], d) shl 8) or q(b[i], d); i++
            } } }
        return o
    }

    private fun q(v: Float, d: Float): Int { val i = (v * 255f + d).toInt(); return if (i > 255) 255 else if (v <= 0f) 0 else i }

    companion object {
        val TO = FloatArray(256) { it / 255f }
        /** 8 x 8 ordered pattern around one half, from 0.04 to 0.96. */
        val DITHER = FloatArray(64).also { t ->
            for (y in 0..7) for (x in 0..7) {
                var v = 0
                for (k in 0..2) { val xb = (x shr k) and 1; val yb = (y shr k) and 1; v = v or (((xb xor yb) shl 1 or yb) shl (2 * (2 - k))) }
                t[y * 8 + x] = 0.5f + (v - 31.5f) / 64f * 0.92f
            }
        }
        fun of(p: IntArray, w: Int, h: Int) = Px(w, h).also { it.set(p) }
    }
}

/** Half floats, the 16-bit numbers deep bitmaps are made of. */
object Half {
    private val T = FloatArray(65536) { h ->
        val s = if (h and 0x8000 != 0) -1f else 1f; val e = (h ushr 10) and 31; val m = h and 1023
        when (e) { 0 -> s * m / 16777216f; 31 -> if (m == 0) s * 65504f else 0f; else -> s * (1f + m / 1024f) * (if (e >= 15) (1 shl (e - 15)).toFloat() else 1f / (1 shl (15 - e))) }
    }
    fun of(v: Short): Float = T[v.toInt() and 0xFFFF]

    fun to(f: Float): Short {
        val b = f.toRawBits(); val s = (b ushr 16) and 0x8000; var v = (b and 0x7FFFFFFF) + 0x1000
        return when {
            v >= 0x47800000 -> s or 0x7BFF
            v >= 0x38800000 -> s or ((v - 0x38000000) ushr 13)
            v < 0x33000000 -> s
            else -> { v = (b and 0x7FFFFFFF) ushr 23; s or ((((b and 0x7FFFFF) or 0x800000) + (0x800000 ushr (v - 102))) ushr (126 - v)) }
        }.toShort()
    }
}
