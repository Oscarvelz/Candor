package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import kotlin.math.max
import kotlin.math.min

/**
 * A photo layer, in the PhotoLayers sense, upgraded: the layer carries
 * its pixels, a pristine copy (so the restore brush can bring back what
 * the erase brush took), an alpha mask (white = keep), a transform in
 * base-image coordinates, and non-destructive colour, feather and
 * shadow settings. The base photo is layer zero and text stays on top.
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
    var bright: Int = 0, var contrast: Int = 0, var sat: Int = 0
) {
    private var effCache: Bitmap? = null
    private var silCache: Bitmap? = null
    private var lastEffTime: Long = 0
    var effDirty: Boolean = true

    /** Force the next eff() to rebuild at once (stroke finished, cut applied). */
    fun invalidateEff() { effDirty = true; lastEffTime = 0 }

    fun eff(): Bitmap {
        if (effDirty || effCache == null) {
            // Mid-stroke throttle: rebuilding the effective bitmap on every
            // brush event made layer erasing crawl. Within 90 ms the stale
            // render stands; the stroke's end forces an exact rebuild.
            val now = System.currentTimeMillis()
            if (effCache != null && now - lastEffTime < 90) return effCache!!
            effCache = Layers.effective(this)
            lastEffTime = now
            silCache = null
            effDirty = false
        }
        return effCache!!
    }

    fun silhouette(): Bitmap {
        eff()
        if (silCache == null) silCache = Layers.silhouetteOf(effCache!!)
        return silCache!!
    }

    /** The drawing transform: base-image px -> layer-local px (centred). */
    fun matrix(): Matrix = Matrix().apply {
        setTranslate(cx, cy)
        preRotate(rotation)
        preScale(if (flipH) -scale else scale, scale)
        preTranslate(-bitmap.width / 2f, -bitmap.height / 2f)
    }

    fun inverse(): Matrix {
        val m = matrix()
        val inv = Matrix()
        m.invert(inv)
        return inv
    }

    /** Base-image point -> layer bitmap pixel coordinates. */
    fun toLocal(bx: Float, by: Float): PointF {
        val pts = floatArrayOf(bx, by)
        inverse().mapPoints(pts)
        return PointF(pts[0], pts[1])
    }

    /** Layer bitmap pixel -> base-image coordinates. */
    fun toBase(lx: Float, ly: Float): PointF {
        val pts = floatArrayOf(lx, ly)
        matrix().mapPoints(pts)
        return PointF(pts[0], pts[1])
    }

    fun hit(bx: Float, by: Float): Boolean {
        val p = toLocal(bx, by)
        return p.x in 0f..bitmap.width.toFloat() && p.y in 0f..bitmap.height.toFloat()
    }

    /** Bottom-right corner in base-image coordinates: the scale/rotate handle. */
    fun handlePoint(): PointF = toBase(bitmap.width.toFloat(), bitmap.height.toFloat())
}

object Layers {

    /** bitmap + alpha mask + feathered alpha. Returns the bitmap itself when untouched. */
    fun effective(l: PLayer): Bitmap {
        var out = l.bitmap
        val mask = l.alphaMask
        if (mask != null) {
            out = Imaging.applyAlphaMask(Imaging.copy(l.bitmap), mask)
        }
        if (l.feather > 0) {
            out = featherAlpha(Imaging.copy(out), l.feather)
        }
        return out
    }

    /** Soften the alpha edge: blur the alpha channel, multiply it back in. */
    private fun featherAlpha(src: Bitmap, feather: Int): Bitmap {
        val w = src.width; val h = src.height
        val alpha = Imaging.alphaFromBitmap(src)
        val div = 1 + feather / 2
        val small = Bitmap.createScaledBitmap(alpha, max(1, w / div), max(1, h / div), true)
        val blurred = Bitmap.createScaledBitmap(small, w, h, true)
        val sp = IntArray(w * h); src.getPixels(sp, 0, w, 0, 0, w, h)
        val bp = IntArray(w * h); blurred.getPixels(bp, 0, w, 0, 0, w, h)
        for (i in sp.indices) {
            val a = Color.alpha(sp[i]) * Color.red(bp[i]) / 255
            sp[i] = Color.argb(a, Color.red(sp[i]), Color.green(sp[i]), Color.blue(sp[i]))
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(sp, 0, w, 0, 0, w, h)
        return out
    }

    /** A blurred black silhouette of the layer's alpha, for its shadow. */
    fun silhouetteOf(eff: Bitmap): Bitmap {
        val w = eff.width; val h = eff.height
        val sil = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(sil)
        val p = Paint().apply { colorFilter = PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN) }
        c.drawBitmap(eff, 0f, 0f, p)
        val div = 12
        val small = Bitmap.createScaledBitmap(sil, max(1, w / div), max(1, h / div), true)
        return Bitmap.createScaledBitmap(small, w, h, true)
    }

    /**
     * Draw one layer onto a canvas that is already in base-image
     * coordinates (the editor view applies its fit transform, the
     * flatten pass uses identity). Shadow goes first, under the layer.
     */
    fun drawLayer(canvas: Canvas, l: PLayer) {
        if (!l.visible || l.opacity <= 0) return
        val eff = l.eff()
        canvas.save()
        canvas.translate(l.cx, l.cy)
        canvas.rotate(l.rotation)
        canvas.scale(if (l.flipH) -l.scale else l.scale, l.scale)
        if (l.shadow > 0) {
            val off = l.shadow * 0.22f / max(l.scale, 0.01f)   // in layer px: ~0..22 base px
            val sp = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (l.shadow / 100f * 0.55f * l.opacity).toInt().coerceIn(0, 255)
            }
            canvas.drawBitmap(l.silhouette(), -eff.width / 2f + off, -eff.height / 2f + off, sp)
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            alpha = l.opacity
            if (l.bright != 0 || l.contrast != 0 || l.sat != 0) {
                colorFilter = ColorMatrixColorFilter(Imaging.adjustMatrix(l.bright, l.contrast, l.sat, 0, 0))
            }
        }
        canvas.drawBitmap(eff, -eff.width / 2f, -eff.height / 2f, paint)
        canvas.restore()
    }

    /** Multiply a new cut mask into the layer's alpha mask (white = keep). */
    fun composeCut(l: PLayer, cutMask: Bitmap) {
        val w = l.bitmap.width; val h = l.bitmap.height
        val cut = if (cutMask.width == w && cutMask.height == h) cutMask
        else Bitmap.createScaledBitmap(cutMask, w, h, true)
        val existing = l.alphaMask
        if (existing == null) {
            l.alphaMask = Imaging.copy(cut)
        } else {
            val ep = IntArray(w * h); existing.getPixels(ep, 0, w, 0, 0, w, h)
            val cp = IntArray(w * h); cut.getPixels(cp, 0, w, 0, 0, w, h)
            for (i in ep.indices) {
                val a = Color.red(ep[i]) * Color.red(cp[i]) / 255
                ep[i] = Color.rgb(a, a, a)
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(ep, 0, w, 0, 0, w, h)
            l.alphaMask = out
        }
        l.invalidateEff()
    }
}
