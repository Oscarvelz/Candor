package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Lut
import com.oscarvelz.candor.engine.Matte
import com.oscarvelz.candor.engine.Mode
import com.oscarvelz.candor.engine.Par
import com.oscarvelz.candor.engine.Place
import com.oscarvelz.candor.engine.Px
import com.oscarvelz.candor.engine.Planes
import com.oscarvelz.candor.engine.Develop
import com.oscarvelz.candor.engine.Surround
import kotlin.math.max
import kotlin.math.min

enum class Kind(val key: String) { PHOTO("photo"), ADJUST("adjust"), FILL("fill");
    companion object { fun of(k: String?) = values().firstOrNull { it.key == k } ?: PHOTO } }

/** A colour or a two-colour gradient. */
data class Paintwork(val a: Int, val b: Int = a, val style: Int = 0, val angle: Int = 90) {
    companion object { const val SOLID = 0; const val LINEAR = 1; const val RADIAL = 2 }
}

/**
 * One layer of the stack. A PHOTO carries pixels; an ADJUST carries a
 * recipe that acts on everything below it; a FILL carries a colour. All
 * three share the same mask (white = shows), blend mode, opacity and
 * placement, so whatever is true for one is true for the others.
 *
 * Bitmaps are never edited in place once the history has seen them:
 * a brush stroke starts by replacing the mask with a copy. That is what
 * lets an undo step cost a few numbers instead of a full copy.
 */
class PLayer(
    val id: Long,
    var name: String,
    var bitmap: Bitmap,
    var srcBitmap: Bitmap,
    var alphaMask: Bitmap?,
    var cx: Float, var cy: Float,          // centre, base-image pixels
    var scale: Float,                      // layer px -> base px
    var rotation: Float,                   // degrees clockwise
    var opacity: Int = 255,
    var visible: Boolean = true,
    var flipH: Boolean = false,
    var feather: Int = 0,                  // 0..30
    var shadow: Int = 0,                   // 0..100
    // Colour as 1.4.0 stored it. Still drawn, so an old draft looks the same.
    var bright: Int = 0, var contrast: Int = 0, var sat: Int = 0,
    val kind: Kind = Kind.PHOTO,
    var mode: Mode = Mode.NORMAL,
    var clip: Boolean = false,             // shows only where the layer below has pixels
    var locked: Boolean = false,
    var grade: Grade? = null,              // ADJUST: the recipe. PHOTO: this photo's own develop
    var lookId: String? = null,
    var fill: Paintwork? = null,
    var shadowBlur: Int = 30, var shadowDist: Int = 20,
    var outline: Int = 0, var outlineColor: Int = Color.WHITE,
    /** Size of the layer's own space. A photo's is its bitmap; the others span the picture they were made on. */
    var lw: Int = bitmap.width, var lh: Int = bitmap.height,
    private val cache: LayerCache = LayerCache(),
    /** Which part of the picture an adjustment or a fill touches, or null for all of it. */
    var mask: com.oscarvelz.candor.engine.MaskSet? = null,
    /** Layers with the same number here move, turn and grow together; 0 stands alone. */
    var group: Long = 0L,
    /** The opacity that counts as full strength for a look saved with one of its own. */
    var full: Int = 255
) {
    /** The same layer for the history or the render thread: numbers copied, pixels shared. */
    fun snap(shareCache: Boolean = true): PLayer = PLayer(id, name, bitmap, srcBitmap, alphaMask, cx, cy, scale, rotation,
        opacity, visible, flipH, feather, shadow, bright, contrast, sat, kind, mode, clip, locked, grade?.copy(), lookId,
        fill, shadowBlur, shadowDist, outline, outlineColor, lw, lh, if (shareCache) cache else LayerCache(), mask, group, full)

    fun twin(): PLayer = PLayer(System.nanoTime(), "$name copy", bitmap, srcBitmap, alphaMask, cx, cy, scale, rotation,
        opacity, visible, flipH, feather, shadow, bright, contrast, sat, kind, mode, clip, false, grade?.copy(), lookId,
        fill, shadowBlur, shadowDist, outline, outlineColor, lw, lh, mask = mask)

    /** Tell the caches that the mask was painted on. */
    fun maskTouched() { cache.maskVersion++ }
    val maskVersion: Int get() = cache.maskVersion

    /** Replace the mask by a private copy before painting, so the undo step keeps the old one. */
    fun ownMask(startShown: Boolean = true): Bitmap {
        val old = alphaMask
        val m = if (old != null) Imaging.copy(old) else newMask(startShown)
        alphaMask = m; maskTouched()
        return m
    }

    fun newMask(shown: Boolean): Bitmap {
        val k = min(1f, MASK_MAX / max(lw, lh).toFloat())
        return Bitmap.createBitmap(max(1, (lw * k).toInt()), max(1, (lh * k).toInt()), Bitmap.Config.ARGB_8888)
            .apply { eraseColor(if (shown) Color.WHITE else Color.BLACK) }
    }

    /** Adjustments and fills keep their mask in pieces; one that came as a picture (an older draft) becomes a brush piece. */
    fun pieces(): PLayer { val a = alphaMask
        if (kind != Kind.PHOTO && a != null) { mask = com.oscarvelz.candor.engine.MaskSet(listOf(com.oscarvelz.candor.engine.Part(com.oscarvelz.candor.engine.By.BRUSH, p = floatArrayOf(feather.toFloat()), plate = plateOf(a)))); alphaMask = null; feather = 0 }
        return this }

    /** The upright frame around the layer, in picture pixels. */
    fun frame() = com.oscarvelz.candor.engine.Placing.frame(cx, cy, lw * scale, lh * scale, rotation)

    /** Layer-local px (centred) -> base-image px. */
    fun matrix(): Matrix = Matrix().apply {
        setTranslate(cx, cy)
        preRotate(rotation)
        preScale(if (flipH) -scale else scale, scale)
        preTranslate(-lw / 2f, -lh / 2f)
    }

    fun inverse(): Matrix { val inv = Matrix(); matrix().invert(inv); return inv }

    fun toLocal(bx: Float, by: Float): PointF { val p = floatArrayOf(bx, by); inverse().mapPoints(p); return PointF(p[0], p[1]) }
    fun toBase(lx: Float, ly: Float): PointF { val p = floatArrayOf(lx, ly); matrix().mapPoints(p); return PointF(p[0], p[1]) }

    fun hit(bx: Float, by: Float): Boolean {
        if (kind != Kind.PHOTO) return false
        val p = toLocal(bx, by)
        return p.x in 0f..lw.toFloat() && p.y in 0f..lh.toFloat()
    }

    fun handlePoint(): PointF = toBase(lw.toFloat(), lh.toFloat())

    /** The pixels to draw: the photo, developed by its own recipe when it has one. */
    fun pixels(): Bitmap {
        val g = grade
        return if (kind != Kind.PHOTO || g == null || g.isNeutral) bitmap else cache.developed(bitmap, g)
    }

    /** The mask to draw through, or null when everything shows. */
    fun cover(): Bitmap? = if (feather <= 0) alphaMask else cache.feathered(this)

    fun shadowBitmap(): Bitmap = cache.shadowOf(this)
    fun outlineBitmap(): Bitmap = cache.outlineOf(this)

    /** Everything that changes how this layer draws, for the render cache. */
    fun key(): Int {
        var h = System.identityHashCode(bitmap)
        fun a(v: Any?) { h = h * 31 + (v?.hashCode() ?: 0) }
        a(System.identityHashCode(alphaMask)); a(maskVersion); a(cx); a(cy); a(scale); a(rotation); a(opacity); a(visible); a(flipH)
        a(feather); a(shadow); a(bright); a(contrast); a(sat); a(mode.ordinal); a(clip); a(grade); a(grade?.curves?.contentHashCode()); a(fill)
        a(mask?.let { System.identityHashCode(it) }); a(shadowBlur); a(shadowDist); a(outline); a(outlineColor)
        return h
    }

    companion object { const val MASK_MAX = 2048
        fun plateOf(b: Bitmap): com.oscarvelz.candor.engine.Plate { val r = IntArray(b.width); return com.oscarvelz.candor.engine.Plate.of(b.width, b.height) { y, o -> b.getPixels(r, 0, b.width, 0, y, b.width, 1); for (x in r.indices) o[x] = r[x] and 255 } }
        fun bitmapOf(p: com.oscarvelz.candor.engine.Plate): Bitmap { val b = Bitmap.createBitmap(p.w, p.h, Bitmap.Config.ARGB_8888); val o = IntArray(p.w); for (y in 0 until p.h) { p.line(y, o); for (x in o.indices) o[x] = (255 shl 24) or (o[x] * 0x010101); b.setPixels(o, 0, p.w, 0, y, p.w, 1) }; return b }
    }
}

/** Derived pictures of a layer, kept until something they depend on changes. */
class LayerCache {
    @Volatile var maskVersion = 0
    private var dev: Bitmap? = null; private var devSrc: Bitmap? = null; private var devGrade: Grade? = null
    private var fea: Bitmap? = null; private var feaKey = 0
    private var sha: Bitmap? = null; private var shaKey = 0
    private var out: Bitmap? = null; private var outKey = 0

    @Synchronized fun developed(src: Bitmap, g: Grade): Bitmap {
        dev?.let { if (devSrc === src && devGrade == g) return it }
        return Develops.whole(src, g).also { dev = it; devSrc = src; devGrade = g.copy() }
    }

    private fun shapeKey(l: PLayer) = (System.identityHashCode(l.bitmap) * 31 + System.identityHashCode(l.alphaMask)) * 31 + maskVersion

    /** Alpha of photo and mask together, at most [side] px, with [pad] empty pixels around. */
    private fun shape(l: PLayer, side: Int, pad: Int): Triple<FloatArray, Int, Int> {
        val k = min(1f, side / max(l.lw, l.lh).toFloat())
        val w = max(1, (l.lw * k).toInt()); val h = max(1, (l.lh * k).toInt())
        val b = Bitmap.createScaledBitmap(l.bitmap, w, h, true)
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        val m = l.alphaMask?.let { am -> val s = Bitmap.createScaledBitmap(am, w, h, true); IntArray(w * h).also { s.getPixels(it, 0, w, 0, 0, w, h) } }
        val ww = w + 2 * pad; val hh = h + 2 * pad
        val a = FloatArray(ww * hh)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            a[(y + pad) * ww + x + pad] = (px[i] ushr 24) / 255f * (if (m != null) (m[i] and 255) / 255f else 1f)
        }
        return Triple(a, ww, hh)
    }

    /** Edge softened inwards, so a feathered cutout never shows its old background. */
    @Synchronized fun feathered(l: PLayer): Bitmap {
        val key = shapeKey(l) * 31 + l.feather
        fea?.let { if (feaKey == key) return it }
        val side = 1024; val pad = 34
        val (a, w, h) = shape(l, side, pad)
        Planes.gauss(a, w, h, l.feather * min(side, max(l.lw, l.lh)) / 1024f)
        val iw = w - 2 * pad; val ih = h - 2 * pad
        val px = IntArray(iw * ih)
        for (y in 0 until ih) for (x in 0 until iw) {
            val v = (Lut.Eval.smooth(0.42f, 0.98f, a[(y + pad) * w + x + pad]) * 255 + .5f).toInt()
            px[y * iw + x] = Color.rgb(v, v, v)
        }
        return Bitmap.createBitmap(px, iw, ih, Bitmap.Config.ARGB_8888).also { fea = it; feaKey = key }
    }

    /** Black, soft, a little larger than the layer: PAD of its size extra on each side. */
    @Synchronized fun shadowOf(l: PLayer): Bitmap {
        val key = shapeKey(l) * 31 + l.shadowBlur
        sha?.let { if (shaKey == key) return it }
        val side = 320; val pad = (side * PAD).toInt()
        val (a, w, h) = shape(l, side, pad)
        Planes.gauss(a, w, h, 0.8f + l.shadowBlur * 0.26f)
        val px = IntArray(w * h) { ((a[it] * 255 + .5f).toInt().coerceIn(0, 255)) shl 24 }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).also { sha = it; shaKey = key }
    }

    /** A clean border that follows the shape, like a printed sticker. */
    @Synchronized fun outlineOf(l: PLayer): Bitmap {
        val key = (shapeKey(l) * 31 + l.outline) * 31 + l.outlineColor
        out?.let { if (outKey == key) return it }
        val side = 760; val pad = (side * PAD).toInt()
        val (a, w, h) = shape(l, side, pad)
        val d = Matte.distance(BooleanArray(w * h) { a[it] > 0.5f }, w, h)
        val r = l.outline / 100f * side * 0.055f
        val rgb = l.outlineColor and 0xFFFFFF
        val px = IntArray(w * h) { (((r - d[it] + 0.5f).coerceIn(0f, 1f) * 255 + .5f).toInt() shl 24) or rgb }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).also { out = it; outKey = key }
    }

    companion object { const val PAD = 0.125f }
}

/** Runs a recipe over a whole bitmap in strips: any size, little extra memory. */
object Develops {
    fun whole(src: Bitmap, g: Grade): Bitmap {
        if (g.isNeutral) return src
        val w = src.width; val h = src.height
        val sur = surround(src, g)
        val scale = 1f; val asp = w / h.toFloat(); val side = max(w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val m = (Develop.margin(g, Place(0f, 0f, 0f, 0f, scale, asp, side)) + 7) / 8 * 8
        val rows = Compositor.strip(w); val deep = src.config == Bitmap.Config.RGBA_F16
        val px = IntArray(w * (min(rows, h) + 2 * m))
        var y = 0
        while (y < h) {
            val n = min(rows, h - y)
            val a = max(0, y - m); val b = min(h, y + n + m)
            val part = if (deep) Compositor.read(Bitmap.createBitmap(src, 0, a, w, b - a)) else { src.getPixels(px, 0, w, 0, a, w, b - a); Px.of(px, w, b - a) }
            Develop.run(part, g, sur, Place(0f, a / h.toFloat(), 1f / w, 1f / h, scale, asp, side))
            part.pack(px, a); out.setPixels(px, (y - a) * w, w, 0, y, w, n)
            y += n
        }
        return out
    }

    fun surround(src: Bitmap, g: Grade): Surround? {
        if (!g.hasLocal) return null
        val s = Mips.fit(src, Surround.SIZE)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        return Surround.measure(px, s.width, s.height, g)
    }
}

object Layers {
    /** Multiply a new cut into the layer's mask (white = keep). */
    fun composeCut(l: PLayer, cutMask: Bitmap) {
        val existing = l.alphaMask
        if (existing == null) { l.alphaMask = cutMask; l.maskTouched(); return }
        val w = existing.width; val h = existing.height
        val cut = if (cutMask.width == w && cutMask.height == h) cutMask else Bitmap.createScaledBitmap(cutMask, w, h, true)
        val ep = IntArray(w * h); existing.getPixels(ep, 0, w, 0, 0, w, h)
        val cp = IntArray(w * h); cut.getPixels(cp, 0, w, 0, 0, w, h)
        Par.rows(h) { a, b -> for (i in a * w until b * w) { val v = (ep[i] and 255) * (cp[i] and 255) / 255; ep[i] = Color.rgb(v, v, v) } }
        l.alphaMask = Bitmap.createBitmap(ep, w, h, Bitmap.Config.ARGB_8888); l.maskTouched()
    }

    fun invert(l: PLayer) {
        val m = l.alphaMask ?: l.newMask(true)
        val w = m.width; val h = m.height
        val p = IntArray(w * h); m.getPixels(p, 0, w, 0, 0, w, h)
        for (i in p.indices) { val v = 255 - (p[i] and 255); p[i] = Color.rgb(v, v, v) }
        l.alphaMask = Bitmap.createBitmap(p, w, h, Bitmap.Config.ARGB_8888); l.maskTouched()
    }

    /** A mask from the picture's own light: the bright parts, or the dark parts. */
    fun lightMask(of: Bitmap, bright: Boolean): Bitmap {
        val s = Mips.fit(of, 1400)
        val w = s.width; val h = s.height
        val p = IntArray(w * h); s.getPixels(p, 0, w, 0, 0, w, h)
        val y = FloatArray(w * h) { Planes.luma(p[it]) }
        Planes.gauss(y, w, h, 1.2f)
        for (i in p.indices) {
            val t = if (bright) Lut.Eval.smooth(0.42f, 0.86f, y[i]) else 1f - Lut.Eval.smooth(0.14f, 0.56f, y[i])
            val v = (t * 255 + .5f).toInt(); p[i] = Color.rgb(v, v, v)
        }
        return Bitmap.createBitmap(p, w, h, Bitmap.Config.ARGB_8888)
    }
}
