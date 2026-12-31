package com.oscarvelz.candor.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The blend modes of a professional layer stack, in the families people know them by. */
enum class Mode(val key: String, val label: String, val family: String) {
    NORMAL("normal", "Normal", "Normal"),
    DARKEN("darken", "Darken", "Darken"),
    MULTIPLY("multiply", "Multiply", "Darken"),
    COLOR_BURN("colorburn", "Color burn", "Darken"),
    LINEAR_BURN("linearburn", "Linear burn", "Darken"),
    LIGHTEN("lighten", "Lighten", "Lighten"),
    SCREEN("screen", "Screen", "Lighten"),
    COLOR_DODGE("colordodge", "Color dodge", "Lighten"),
    ADD("add", "Add", "Lighten"),
    OVERLAY("overlay", "Overlay", "Contrast"),
    SOFT_LIGHT("softlight", "Soft light", "Contrast"),
    HARD_LIGHT("hardlight", "Hard light", "Contrast"),
    VIVID_LIGHT("vividlight", "Vivid light", "Contrast"),
    LINEAR_LIGHT("linearlight", "Linear light", "Contrast"),
    PIN_LIGHT("pinlight", "Pin light", "Contrast"),
    HARD_MIX("hardmix", "Hard mix", "Contrast"),
    DIFFERENCE("difference", "Difference", "Compare"),
    EXCLUSION("exclusion", "Exclusion", "Compare"),
    SUBTRACT("subtract", "Subtract", "Compare"),
    DIVIDE("divide", "Divide", "Compare"),
    HUE("hue", "Hue", "Color"),
    SATURATION("saturation", "Saturation", "Color"),
    COLOR("color", "Color", "Color"),
    LUMINOSITY("luminosity", "Luminosity", "Color");

    val byChannel: Boolean get() = ordinal < 20

    companion object { fun of(key: String?): Mode = values().firstOrNull { it.key == key } ?: NORMAL }
}

object Blend {
    /** Formula for one channel, backdrop b and source s in 0..1 (W3C compositing and the usual extensions). */
    fun channel(m: Mode, b: Float, s: Float): Float = when (m) {
        Mode.DARKEN -> min(b, s)
        Mode.MULTIPLY -> b * s
        Mode.COLOR_BURN -> if (b >= 1f) 1f else if (s <= 0f) 0f else 1f - min(1f, (1f - b) / s)
        Mode.LINEAR_BURN -> b + s - 1f
        Mode.LIGHTEN -> max(b, s)
        Mode.SCREEN -> b + s - b * s
        Mode.COLOR_DODGE -> if (b <= 0f) 0f else if (s >= 1f) 1f else min(1f, b / (1f - s))
        Mode.ADD -> b + s
        Mode.OVERLAY -> if (b <= 0.5f) 2 * b * s else 1f - 2 * (1 - b) * (1 - s)
        Mode.HARD_LIGHT -> if (s <= 0.5f) 2 * b * s else 1f - 2 * (1 - b) * (1 - s)
        Mode.SOFT_LIGHT -> if (s <= 0.5f) b - (1 - 2 * s) * b * (1 - b) else {
            val d = if (b <= 0.25f) ((16 * b - 12) * b + 4) * b else sqrt(b)
            b + (2 * s - 1) * (d - b)
        }
        Mode.VIVID_LIGHT -> if (s <= 0.5f) channel(Mode.COLOR_BURN, b, 2 * s) else channel(Mode.COLOR_DODGE, b, 2 * s - 1)
        Mode.LINEAR_LIGHT -> b + 2 * s - 1f
        Mode.PIN_LIGHT -> if (s <= 0.5f) min(b, 2 * s) else max(b, 2 * s - 1)
        Mode.HARD_MIX -> if (b + s >= 1f) 1f else 0f
        Mode.DIFFERENCE -> abs(b - s)
        Mode.EXCLUSION -> b + s - 2 * b * s
        Mode.SUBTRACT -> b - s
        Mode.DIVIDE -> if (s <= 0f) (if (b <= 0f) 0f else 1f) else b / s
        else -> s
    }

    private fun lum(r: Float, g: Float, b: Float) = r * 0.30f + g * 0.59f + b * 0.11f

    /** [o] given the light [l], with its colour pulled in when it would leave 0..1. */
    private fun setLum(o: FloatArray, l: Float) {
        val d = l - lum(o[0], o[1], o[2])
        for (c in 0..2) o[c] += d
        val n = min(o[0], min(o[1], o[2])); val x = max(o[0], max(o[1], o[2]))
        if (n < 0f) { val k = l / (l - n); for (c in 0..2) o[c] = l + (o[c] - l) * k }
        if (x > 1f) { val k = (1f - l) / (x - l); for (c in 0..2) o[c] = l + (o[c] - l) * k }
    }

    private fun sat(r: Float, g: Float, b: Float) = max(r, max(g, b)) - min(r, min(g, b))

    private fun setSat(o: FloatArray, s: Float) {
        val n = min(o[0], min(o[1], o[2])); val d = max(o[0], max(o[1], o[2])) - n
        for (c in 0..2) o[c] = if (d <= 0f) 0f else (o[c] - n) * s / d
    }

    /** The four colour modes work on the three channels together; the answer is left in [o]. */
    private fun whole(m: Mode, br: Float, bg: Float, bb: Float, sr: Float, sg: Float, sb: Float, o: FloatArray) {
        when (m) {
            Mode.HUE -> { o[0] = sr; o[1] = sg; o[2] = sb; setSat(o, sat(br, bg, bb)); setLum(o, lum(br, bg, bb)) }
            Mode.SATURATION -> { o[0] = br; o[1] = bg; o[2] = bb; setSat(o, sat(sr, sg, sb)); setLum(o, lum(br, bg, bb)) }
            Mode.COLOR -> { o[0] = sr; o[1] = sg; o[2] = sb; setLum(o, lum(br, bg, bb)) }
            else -> { o[0] = br; o[1] = bg; o[2] = bb; setLum(o, lum(sr, sg, sb)) }
        }
    }

    private fun unit(v: Float) = if (v < 0f) 0f else if (v > 1f) 1f else v

    /**
     * Lay [src] over [dst], two working pictures of the same size.
     * With [atop] the source shows only where dst already has pixels: a clipped layer.
     */
    fun over(dst: Px, src: Px, m: Mode, opacity: Int, atop: Boolean = false) {
        if (opacity <= 0) return
        val op = opacity / 255f; val w = dst.w
        val R = dst.r; val G = dst.g; val B = dst.b; val A = dst.a
        val normal = m == Mode.NORMAL; val each = m.byChannel
        Par.rows(dst.h) { y0, y1 ->
            val o = FloatArray(3)
            for (i in y0 * w until y1 * w) {
                val sa = src.a[i] * op
                if (sa <= 0f) continue
                val da = A[i]
                if (atop && da == 0f) continue
                val sr = src.r[i]; val sg = src.g[i]; val sb = src.b[i]
                if (da == 0f) { R[i] = sr; G[i] = sg; B[i] = sb; A[i] = sa; continue }
                val dr = R[i]; val dg = G[i]; val db = B[i]
                val r: Float; val g: Float; val b: Float
                if (normal) { r = sr; g = sg; b = sb }
                else if (each) { r = unit(channel(m, dr, sr)); g = unit(channel(m, dg, sg)); b = unit(channel(m, db, sb)) }
                else { whole(m, dr, dg, db, sr, sg, sb, o); r = unit(o[0]); g = unit(o[1]); b = unit(o[2]) }
                if (da == 1f || atop) {
                    R[i] = dr + (r - dr) * sa; G[i] = dg + (g - dg) * sa; B[i] = db + (b - db) * sa
                } else {
                    // Where the backdrop is see-through the mode has nothing to work on: the plain colour shows.
                    val oa = sa + da - sa * da
                    val wb = da * (1f - sa) / oa; val wm = sa * da / oa; val ws = sa * (1f - da) / oa
                    R[i] = dr * wb + r * wm + sr * ws; G[i] = dg * wb + g * wm + sg * ws; B[i] = db * wb + b * wm + sb * ws; A[i] = oa
                }
            }
        }
    }

    /** The same over eight-bit pixels. */
    fun over(dst: IntArray, src: IntArray, w: Int, h: Int, m: Mode, opacity: Int, atop: Boolean = false) {
        val d = Px.of(dst, w, h); over(d, Px.of(src, w, h), m, opacity, atop); d.pack(dst)
    }
}
