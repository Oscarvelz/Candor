package com.oscarvelz.candor.engine

import java.io.OutputStream
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A JPEG writer that keeps the color at full detail (4:4:4). The one inside
 * Android halves the color in both directions at every quality, so thin
 * colored lines, red lettering and foliage lose their edges even at 100.
 *
 * Plain baseline JPEG with the standard code tables, readable everywhere.
 * Every row of blocks ends with a restart mark, so all cores write at once.
 */
object Jpeg {
    private val ZIG = intArrayOf(0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
        35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63)
    private val QY = intArrayOf(16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99)
    private val QC = IntArray(64) { 99 }.also { q -> intArrayOf(17, 18, 24, 47).copyInto(q, 0); intArrayOf(18, 21, 26, 66).copyInto(q, 8); intArrayOf(24, 26, 56, 99).copyInto(q, 16); intArrayOf(47, 66, 99, 99).copyInto(q, 24) }

    private class Codes(val counts: IntArray, val values: IntArray) {
        val code = IntArray(256); val size = IntArray(256)
        init { var c = 0; var k = 0; for (l in 1..16) { repeat(counts[l - 1]) { code[values[k]] = c++; size[values[k]] = l; k++ }; c = c shl 1 } }
    }
    private fun hex(s: String) = IntArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16) }
    private val DC_Y = Codes(intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0), IntArray(12) { it })
    private val DC_C = Codes(intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0), IntArray(12) { it })
    private val AC_Y = Codes(intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125), hex("01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"))
    private val AC_C = Codes(intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 119), hex("0001020311040521310612415107617113223281081442 91a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa".replace(" ", "")))

    private val COS = FloatArray(64) { val u = it / 8; val x = it % 8; ((if (u == 0) 1 / sqrt(8.0) else 0.5) * cos((2 * x + 1) * u * Math.PI / 16)).toFloat() }

    private class Bits { var b = ByteArray(1 shl 16); var n = 0; private var acc = 0; private var left = 0
        fun byte(v: Int) { if (n == b.size) b = b.copyOf(n * 2); b[n++] = v.toByte() }
        fun put(code: Int, size: Int) { acc = (acc shl size) or (code and ((1 shl size) - 1)); left += size
            while (left >= 8) { left -= 8; val v = (acc ushr left) and 255; byte(v); if (v == 255) byte(0) } }
        fun flush() { if (left > 0) put(0x7F, 8 - left); acc = 0; left = 0 } }

    /** [row] fills an array with one line of packed pixels. */
    fun write(w: Int, h: Int, quality: Int, out: OutputStream, row: (y: Int, into: IntArray) -> Unit) {
        val s = quality.coerceIn(1, 100).let { if (it < 50) 5000 / it else 200 - it * 2 }
        fun table(q: IntArray) = IntArray(64) { ((q[it] * s + 50) / 100).coerceIn(1, 255) }
        val ty = table(QY); val tc = table(QC); val fy = FloatArray(64) { 1f / ty[it] }; val fc = FloatArray(64) { 1f / tc[it] }
        val head = java.io.ByteArrayOutputStream()
        fun u8(v: Int) { head.write(v) }
        fun u16(v: Int) { head.write(v shr 8); head.write(v) }
        u16(0xFFD8); u16(0xFFE0); u16(16); head.write("JFIF".toByteArray()); u8(0); u16(0x0101); u8(0); u16(1); u16(1); u16(0)
        for ((i, t) in listOf(ty, tc).withIndex()) { u16(0xFFDB); u16(67); u8(i); for (k in 0 until 64) u8(t[ZIG[k]]) }
        u16(0xFFC0); u16(17); u8(8); u16(h); u16(w); u8(3); for (c in 1..3) { u8(c); u8(0x11); u8(if (c == 1) 0 else 1) }
        for ((id, t) in listOf(0x00 to DC_Y, 0x10 to AC_Y, 0x01 to DC_C, 0x11 to AC_C)) { u16(0xFFC4); u16(19 + t.values.size); u8(id); t.counts.forEach { u8(it) }; t.values.forEach { u8(it) } }
        val cols = (w + 7) / 8; val rows = (h + 7) / 8
        u16(0xFFDD); u16(4); u16(cols)
        u16(0xFFDA); u16(12); u8(3); for (c in 1..3) { u8(c); u8(if (c == 1) 0x00 else 0x11) }; u8(0); u8(63); u8(0)
        out.write(head.toByteArray())
        val some = 32; val px = Array(some * 8) { IntArray(w) }; val made = arrayOfNulls<Bits>(some)
        for (r0 in 0 until rows step some) {
            val n = min(some, rows - r0)
            for (y in 0 until n * 8) row(min(h - 1, r0 * 8 + y), px[y])
            Par.rows(n, 1) { a, b -> for (r in a until b) made[r] = band(px, r * 8, w, cols, fy, fc) }
            for (r in 0 until n) { val b = made[r]!!; out.write(b.b, 0, b.n); if (r0 + r < rows - 1) { out.write(0xFF); out.write(0xD0 + (r0 + r) % 8) } }
        }
        out.write(0xFF); out.write(0xD9)
    }

    private fun band(px: Array<IntArray>, y0: Int, w: Int, cols: Int, fy: FloatArray, fc: FloatArray): Bits {
        val o = Bits(); val f = Array(3) { FloatArray(64) }; val t = FloatArray(64); val q = IntArray(64); val dc = IntArray(3)
        for (c in 0 until cols) {
            for (y in 0..7) { val line = px[y0 + y]; for (x in 0..7) { val v = line[min(w - 1, c * 8 + x)]; val r = (v ushr 16) and 255; val g = (v ushr 8) and 255; val b = v and 255; val i = y * 8 + x
                f[0][i] = 0.299f * r + 0.587f * g + 0.114f * b - 128f; f[1][i] = -0.168735892f * r - 0.331264108f * g + 0.5f * b; f[2][i] = 0.5f * r - 0.418687589f * g - 0.081312411f * b } }
            for (k in 0..2) {
                dct(f[k], t); val m = if (k == 0) fy else fc
                for (i in 0..63) { val v = f[k][ZIG[i]] * m[ZIG[i]]; q[i] = (if (v < 0) v - 0.5f else v + 0.5f).toInt() }
                block(o, q, dc[k], if (k == 0) DC_Y else DC_C, if (k == 0) AC_Y else AC_C); dc[k] = q[0]
            }
        }
        o.flush(); return o
    }

    private fun dct(f: FloatArray, t: FloatArray) {
        for (y in 0..7) for (u in 0..7) { var s = 0f; val a = u * 8; val b = y * 8; for (x in 0..7) s += COS[a + x] * f[b + x]; t[b + u] = s }
        for (v in 0..7) for (u in 0..7) { var s = 0f; val a = v * 8; for (y in 0..7) s += COS[a + y] * t[y * 8 + u]; f[a + u] = s }
    }

    private fun bits(v: Int) = 32 - Integer.numberOfLeadingZeros(if (v < 0) -v else v)

    private fun block(o: Bits, q: IntArray, last: Int, dc: Codes, ac: Codes) {
        val d = q[0] - last; val n = bits(d); o.put(dc.code[n], dc.size[n]); if (n > 0) o.put(if (d < 0) d - 1 else d, n)
        var end = 63; while (end > 0 && q[end] == 0) end--
        var run = 0
        for (i in 1..end) { val v = q[i]; if (v == 0) { run++; continue }
            while (run > 15) { o.put(ac.code[0xF0], ac.size[0xF0]); run -= 16 }
            val s = bits(v); val k = (run shl 4) or s; o.put(ac.code[k], ac.size[k]); o.put(if (v < 0) v - 1 else v, s); run = 0 }
        if (end < 63) o.put(ac.code[0], ac.size[0])
    }
}
