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
    private val tables = arrayOfNulls<ByteArray>(Mode.values().size)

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

    /** Every pair of byte values, worked out once: any channel mode costs one read per channel. */
    private fun table(m: Mode): ByteArray = tables[m.ordinal] ?: ByteArray(65536).also { t ->
        for (b in 0..255) for (s in 0..255)
            t[(b shl 8) or s] = (channel(m, b / 255f, s / 255f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        tables[m.ordinal] = t
    }

    private fun lum(r: Int, g: Int, b: Int) = (r * 77 + g * 151 + b * 28) shr 8

    private fun setLum(r0: Int, g0: Int, b0: Int, l: Int): Int {
        val d = l - lum(r0, g0, b0)
        var r = r0 + d; var g = g0 + d; var b = b0 + d
        val ll = lum(r, g, b); val n = min(r, min(g, b)); val x = max(r, max(g, b))
        if (n < 0 && ll != n) { r = ll + (r - ll) * ll / (ll - n); g = ll + (g - ll) * ll / (ll - n); b = ll + (b - ll) * ll / (ll - n) }
        if (x > 255 && x != ll) { r = ll + (r - ll) * (255 - ll) / (x - ll); g = ll + (g - ll) * (255 - ll) / (x - ll); b = ll + (b - ll) * (255 - ll) / (x - ll) }
        return (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    private fun sat(r: Int, g: Int, b: Int) = max(r, max(g, b)) - min(r, min(g, b))

    private fun setSat(r: Int, g: Int, b: Int, s: Int): Int {
        val n = min(r, min(g, b)); val x = max(r, max(g, b)); val d = x - n
        if (d == 0) return 0
        return ((r - n) * s / d shl 16) or ((g - n) * s / d shl 8) or ((b - n) * s / d)
    }

    fun whole(m: Mode, br: Int, bg: Int, bb: Int, sr: Int, sg: Int, sb: Int): Int = when (m) {
        Mode.HUE -> { val c = setSat(sr, sg, sb, sat(br, bg, bb)); setLum((c ushr 16) and 255, (c ushr 8) and 255, c and 255, lum(br, bg, bb)) }
        Mode.SATURATION -> { val c = setSat(br, bg, bb, sat(sr, sg, sb)); setLum((c ushr 16) and 255, (c ushr 8) and 255, c and 255, lum(br, bg, bb)) }
        Mode.COLOR -> setLum(sr, sg, sb, lum(br, bg, bb))
        else -> setLum(br, bg, bb, lum(sr, sg, sb))
    }

    private fun d255(v: Int): Int { val t = v + 128; return (t + (t shr 8)) shr 8 }

    /**
     * Lay [src] over [dst], both straight-alpha ARGB of the same size.
     * With [atop] the source shows only where dst already has pixels: a clipped layer.
     */
    fun over(dst: IntArray, src: IntArray, w: Int, h: Int, m: Mode, opacity: Int, atop: Boolean = false) {
        if (opacity <= 0) return
        val t = if (m.byChannel && m != Mode.NORMAL) table(m) else null
        Par.rows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val s = src[i]
                val sa = d255((s ushr 24) * opacity)
                if (sa == 0) continue
                val d = dst[i]
                val da = d ushr 24
                if (atop && da == 0) continue
                val sr = (s ushr 16) and 255; val sg = (s ushr 8) and 255; val sb = s and 255
                if (da == 0) { dst[i] = (sa shl 24) or (s and 0xFFFFFF); continue }
                val dr = (d ushr 16) and 255; val dg = (d ushr 8) and 255; val db = d and 255
                val r: Int; val g: Int; val b: Int
                if (t != null) {
                    r = t[(dr shl 8) or sr].toInt() and 255; g = t[(dg shl 8) or sg].toInt() and 255; b = t[(db shl 8) or sb].toInt() and 255
                } else if (m == Mode.NORMAL) { r = sr; g = sg; b = sb }
                else { val c = whole(m, dr, dg, db, sr, sg, sb); r = (c ushr 16) and 255; g = (c ushr 8) and 255; b = c and 255 }
                if (da == 255 || atop) {
                    val q = 255 - sa
                    dst[i] = (da shl 24) or (d255(dr * q + r * sa) shl 16) or (d255(dg * q + g * sa) shl 8) or d255(db * q + b * sa)
                } else {
                    // Where the backdrop is see-through the mode has nothing to work on: the plain colour shows.
                    val oa = sa + da - d255(sa * da)
                    val wb = da * (255 - sa); val wm = sa * da; val ws = sa * (255 - da)
                    val z = oa * 255; val hf = z / 2
                    val or = (dr * wb + r * wm + sr * ws + hf) / z
                    val og = (dg * wb + g * wm + sg * ws + hf) / z
                    val ob = (db * wb + b * wm + sb * ws + hf) / z
                    dst[i] = (oa shl 24) or (min(or, 255) shl 16) or (min(og, 255) shl 8) or min(ob, 255)
                }
            }
        }
    }
}
