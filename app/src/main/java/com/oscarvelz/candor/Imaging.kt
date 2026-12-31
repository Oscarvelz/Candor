package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import com.oscarvelz.candor.engine.Fill
import com.oscarvelz.candor.engine.Matte
import com.oscarvelz.candor.engine.Par
import com.oscarvelz.candor.engine.Planes
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The tools that need no model: filling a painted mark from the picture
 * around it, a border flood-fill cutout, and putting masks to work.
 * Nothing leaves the phone.
 */
object Imaging {

    /** [t] of the way from [a] to [b], two photos of one size; transparency stays as in [a]. */
    fun mix(a: Bitmap, b: Bitmap, t: Float): Bitmap {
        val out = copy(a); val k = (t.coerceIn(0f, 1f) * 255 + 0.5f).toInt()
        android.graphics.Canvas(out).drawBitmap(b, 0f, 0f, android.graphics.Paint().apply { alpha = k; xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_ATOP) })
        return out
    }

    fun copy(b: Bitmap): Bitmap = b.copy(Bitmap.Config.ARGB_8888, true)

    fun scaled(b: Bitmap, maxDim: Int): Bitmap {
        val m = max(b.width, b.height)
        if (m <= maxDim) return copy(b)
        val s = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }

    // ---------- color ----------

    /** The colour maths of 1.4.0, kept only so layers saved by it still look the same. */
    fun adjustMatrix(brightness: Int, contrast: Int, saturation: Int, warmth: Int, fade: Int): ColorMatrix {
        val b = brightness * 1.2f                       // -120..120 added
        val c = 1f + contrast / 100f * 0.9f              // 0.1..1.9
        val s = 1f + saturation / 100f                   // 0..2
        val w = warmth / 100f * 18f                      // red/blue shift
        val f = fade / 100f * 38f                        // lift blacks
        val m = ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, b + w + f * (1 - c),
            0f, c, 0f, 0f, b + f * (1 - c),
            0f, 0f, c, 0f, b - w + f * (1 - c),
            0f, 0f, 0f, 1f, 0f
        ))
        val sm = ColorMatrix()
        sm.setSaturation(s)
        m.postConcat(sm)
        return m
    }

    // ---------- remove, without a model ----------

    /**
     * Fill the painted region with pieces of the picture around it. Works on
     * a crop around the paint, so a small mark costs little on a large photo
     * and the rest of the photo is not touched at all.
     * maskBmp: white strokes on transparent, any size with the photo's shape.
     */
    fun inpaint(src: Bitmap, maskBmp: Bitmap): Bitmap {
        val box = paintBounds(src, maskBmp) ?: return src
        val grow = (max(box.width(), box.height()) * 1.1f).toInt().coerceAtLeast(max(src.width, src.height) / 24)
        val r = Rect(max(0, box.left - grow), max(0, box.top - grow), min(src.width, box.right + grow), min(src.height, box.bottom + grow))
        val k = min(1f, 900f / max(r.width(), r.height()))
        val w = max(8, (r.width() * k).toInt()); val h = max(8, (r.height() * k).toInt())
        val crop = cropTo(src, r, w, h)
        val px = IntArray(w * h); crop.getPixels(px, 0, w, 0, 0, w, h)
        val m = maskIn(src, maskBmp, r, w, h)
        // Reach a little past the stroke: the edge of a mark is part of the mark.
        val d = Matte.distance(BooleanArray(w * h) { m[it] > 0.35f }, w, h)
        val reach = max(1.5f, max(w, h) / 300f)
        val hole = BooleanArray(w * h) { d[it] <= reach || px[it] ushr 24 < 8 }
        val f = Fill.fill(px, w, h, hole)
        val filled = Bitmap.createBitmap(f, w, h, Bitmap.Config.ARGB_8888)
        val soft = FloatArray(w * h) { if (d[it] <= reach) 1f else 0f }
        return patch(src, r, filled, soft, w, h)
    }

    /** Cover the painted part with pixels from [dx], [dy] away, or from the best place found when that is null. */
    fun heal(src: Bitmap, maskBmp: Bitmap, shift: PointF?, heal: Boolean, soft: Float): Pair<Bitmap, PointF>? {
        val box = paintBounds(src, maskBmp) ?: return null; val off = shift ?: run {
            val s = Mips.fit(src, 640); val w = s.width; val h = s.height; val p = IntArray(w * h); s.getPixels(p, 0, w, 0, 0, w, h); val m = Bitmap.createScaledBitmap(maskBmp, w, h, true); val q = IntArray(w * h); m.getPixels(q, 0, w, 0, 0, w, h)
            val a = com.oscarvelz.candor.engine.Heal.find(p, w, h, BooleanArray(w * h) { q[it] ushr 24 > 40 }) ?: return null; PointF(a[0] * src.width / w.toFloat(), a[1] * src.height / h.toFloat()) }
        val dx = Math.round(off.x); val dy = Math.round(off.y); val edge = 0.75f + soft * min(box.width(), box.height()) * 0.16f; val g = (edge * 3 + 6 + max(src.width, src.height) / 400f).toInt()
        val r = Rect(max(0, box.left - g), max(0, box.top - g), min(src.width, box.right + g), min(src.height, box.bottom + g)); val w = r.width(); val h = r.height(); if (w.toLong() * h > 9_000_000L) return null
        val m = maskIn(src, maskBmp, r, w, h); com.oscarvelz.candor.engine.Planes.gauss(m, w, h, edge); for (i in m.indices) if (m[i] < 0.004f) m[i] = 0f
        val px = IntArray(w * h); src.getPixels(px, 0, w, r.left, r.top, w, h); val x0 = max(0, r.left + dx); val y0 = max(0, r.top + dy); val x1 = min(src.width, r.right + dx); val y1 = min(src.height, r.bottom + dy); if (x1 <= x0 || y1 <= y0) return null
        val sw = x1 - x0; val sp = IntArray(sw * (y1 - y0)); src.getPixels(sp, 0, sw, x0, y0, sw, y1 - y0)
        fun plane(s: Int) = FloatArray(w * h) { ((px[it] shr s) and 255) / 255f }
        val a = plane(16); val b = plane(8); val c = plane(0)
        com.oscarvelz.candor.engine.Heal.cover(a, b, c, w, h, m, heal) { x, y, o -> val sx = r.left + x + dx - x0; val sy = r.top + y + dy - y0; if (sx < 0 || sy < 0 || sx >= sw || sy >= y1 - y0) false else { val v = sp[sy * sw + sx]; o[0] = ((v shr 16) and 255) / 255f; o[1] = ((v shr 8) and 255) / 255f; o[2] = (v and 255) / 255f; true } }
        fun q(v: Float) = (v * 255f + 0.5f).toInt()
        for (i in px.indices) if (m[i] > 0f) px[i] = (px[i] and (255 shl 24)) or (q(a[i]) shl 16) or (q(b[i]) shl 8) or q(c[i])
        val out = copy(src); out.setPixels(px, 0, w, r.left, r.top, w, h); return out to PointF(dx.toFloat(), dy.toFloat())
    }

    /** Where the paint is, in photo pixels. Null when there is none. */
    fun paintBounds(src: Bitmap, mask: Bitmap): Rect? {
        val s = Mips.fit(mask, 512)
        val p = IntArray(s.width * s.height); s.getPixels(p, 0, s.width, 0, 0, s.width, s.height)
        var x0 = s.width; var x1 = -1; var y0 = s.height; var y1 = -1
        for (y in 0 until s.height) for (x in 0 until s.width) if (p[y * s.width + x] ushr 24 > 40) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
        if (x1 < 0) return null
        val kx = src.width / s.width.toFloat(); val ky = src.height / s.height.toFloat()
        return Rect((x0 * kx).toInt(), (y0 * ky).toInt(), min(src.width, ((x1 + 1) * kx).toInt() + 1), min(src.height, ((y1 + 1) * ky).toInt() + 1))
    }

    fun cropTo(src: Bitmap, r: Rect, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val k = min(w / r.width().toFloat(), h / r.height().toFloat())
        val m = Mips.forScale(src, k)
        val s = m.width / src.width.toFloat(); val t = m.height / src.height.toFloat()
        val c = Canvas(out)
        c.scale(w / r.width().toFloat(), h / r.height().toFloat()); c.translate(-r.left.toFloat(), -r.top.toFloat()); c.scale(1 / s, 1 / t)
        c.drawBitmap(m, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Alpha of the painted mask over rect [r], as 0..1 at [w] x [h]. */
    fun maskIn(src: Bitmap, mask: Bitmap, r: Rect, w: Int, h: Int): FloatArray {
        val kx = mask.width / src.width.toFloat(); val ky = mask.height / src.height.toFloat()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.scale(w / (r.width() * kx), h / (r.height() * ky)); c.translate(-r.left * kx, -r.top * ky)
        c.drawBitmap(mask, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        val p = IntArray(w * h); out.getPixels(p, 0, w, 0, 0, w, h)
        return FloatArray(w * h) { (p[it] ushr 24) / 255f }
    }

    /**
     * Put [filled] back over rect [r] of the photo, only where [soft] says.
     * Everything outside the mask keeps its original pixels, bit for bit.
     */
    fun patch(src: Bitmap, r: Rect, filled: Bitmap, soft: FloatArray, w: Int, h: Int): Bitmap {
        val s = soft.copyOf()
        Planes.gauss(s, w, h, max(0.8f, max(w, h) / 420f))
        val mp = IntArray(w * h) { ((s[it].coerceIn(0f, 1f) * 255 + .5f).toInt() shl 24) or 0xFFFFFF }
        val rw = r.width(); val rh = r.height()
        val big = Bitmap.createScaledBitmap(filled, rw, rh, true)
        val bigM = Bitmap.createScaledBitmap(Bitmap.createBitmap(mp, w, h, Bitmap.Config.ARGB_8888), rw, rh, true)
        val out = copy(src)
        val a = IntArray(rw * rh); out.getPixels(a, 0, rw, r.left, r.top, rw, rh)
        val b = IntArray(rw * rh); big.getPixels(b, 0, rw, 0, 0, rw, rh)
        val m = IntArray(rw * rh); bigM.getPixels(m, 0, rw, 0, 0, rw, rh)
        Par.rows(rh) { y0, y1 -> for (i in y0 * rw until y1 * rw) {
            val t = m[i] ushr 24
            if (t == 0) continue
            val o = a[i]; val n = b[i]; val q = 255 - t
            a[i] = (o and 0xFF000000.toInt()) or
                ((((o ushr 16) and 255) * q + ((n ushr 16) and 255) * t + 127) / 255 shl 16) or
                ((((o ushr 8) and 255) * q + ((n ushr 8) and 255) * t + 127) / 255 shl 8) or
                (((o and 255) * q + (n and 255) * t + 127) / 255)
        } }
        out.setPixels(a, 0, rw, r.left, r.top, rw, rh)
        return out
    }

    // ---------- cutout ----------

    /**
     * Border flood fill: the background is whatever touches the edges and
     * stays within [tolerance] of the average edge colour. Returns a mask
     * bitmap (white = keep, black = cut) at full size.
     */
    fun autoCutMask(src: Bitmap, tolerance: Int): Bitmap {
        val work = scaled(src, 1000)
        val w = work.width; val h = work.height
        val px = IntArray(w * h); work.getPixels(px, 0, w, 0, 0, w, h)
        var rSum = 0L; var gSum = 0L; var bSum = 0L; var n = 0
        fun sample(i: Int) { rSum += Color.red(px[i]); gSum += Color.green(px[i]); bSum += Color.blue(px[i]); n++ }
        for (x in 0 until w) { sample(x); sample((h - 1) * w + x) }
        for (y in 0 until h) { sample(y * w); sample(y * w + w - 1) }
        val br = (rSum / n).toInt(); val bg = (gSum / n).toInt(); val bb = (bSum / n).toInt()
        val thr = tolerance / 100.0 * 300.0
        fun near(c: Int): Boolean {
            val dr = Color.red(c) - br; val dg = Color.green(c) - bg; val db = Color.blue(c) - bb
            return sqrt((dr * dr + dg * dg + db * db).toDouble()) < thr
        }
        val cut = BooleanArray(w * h)
        val stack = ArrayDeque<Int>()
        fun push(i: Int) { if (!cut[i] && near(px[i])) { cut[i] = true; stack.addLast(i) } }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            val x = i % w; val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        val mp = IntArray(w * h) { i -> if (cut[i]) Color.BLACK else Color.WHITE }
        val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        small.setPixels(mp, 0, w, 0, 0, w, h)
        return Bitmap.createScaledBitmap(small, src.width, src.height, true)
    }

    /**
     * out alpha = src alpha * mask brightness. With [clean] the old
     * background's colour is taken out of the half-transparent edge.
     */
    fun applyAlphaMask(src: Bitmap, mask: Bitmap, clean: Boolean = true): Bitmap {
        val w = src.width; val h = src.height
        val m = if (mask.width == w && mask.height == h) mask else Bitmap.createScaledBitmap(mask, w, h, true)
        val sp = IntArray(w * h); src.getPixels(sp, 0, w, 0, 0, w, h)
        val mp = IntArray(w * h); m.getPixels(mp, 0, w, 0, 0, w, h)
        if (clean) {
            // Edge colours are worked out small and only laid on the edge itself.
            val k = min(1f, 1400f / max(w, h)); val sw = max(1, (w * k).toInt()); val sh = max(1, (h * k).toInt())
            val s = if (k < 1f) Mips.fit(src, max(sw, sh)).let { if (it.width == sw && it.height == sh) it else Bitmap.createScaledBitmap(it, sw, sh, true) } else src
            val p = IntArray(sw * sh); s.getPixels(p, 0, sw, 0, 0, sw, sh)
            val sm = Bitmap.createScaledBitmap(m, sw, sh, true); val q = IntArray(sw * sh); sm.getPixels(q, 0, sw, 0, 0, sw, sh)
            val before = p.copyOf()
            Matte.cleanEdges(p, sw, sh, FloatArray(sw * sh) { (q[it] and 255) / 255f })
            Par.rows(h) { a, b -> for (y in a until b) for (x in 0 until w) {
                val i = y * w + x; val v = mp[i] and 255
                if (v == 0 || v == 255) continue
                val j = min(sh - 1, (y * k).toInt()) * sw + min(sw - 1, (x * k).toInt())
                val c = sp[i]; val n = p[j]; val o = before[j]
                fun ch(sft: Int) = (((c ushr sft) and 255) + ((n ushr sft) and 255) - ((o ushr sft) and 255)).coerceIn(0, 255) shl sft
                sp[i] = (c and 0xFF000000.toInt()) or ch(16) or ch(8) or ch(0)
            } }
        }
        Par.rows(h) { a, b -> for (i in a * w until b * w) {
            val v = (sp[i] ushr 24) * (mp[i] and 255) / 255
            sp[i] = (v shl 24) or (sp[i] and 0xFFFFFF)
        } }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(sp, 0, w, 0, 0, w, h) }
    }

    fun alphaFromBitmap(src: Bitmap): Bitmap {
        val px = IntArray(src.width * src.height); src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        for (i in px.indices) { val a = Color.alpha(px[i]); px[i] = Color.rgb(a, a, a) }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, src.width, 0, 0, src.width, src.height)
        return out
    }

    fun hasTransparency(b: Bitmap): Boolean {
        if (!b.hasAlpha()) return false
        // Every pixel, row by row: a small hole used to slip through the thumbnail test and be saved black.
        val row = IntArray(b.width)
        for (y in 0 until b.height) { b.getPixels(row, 0, b.width, 0, y, b.width, 1); for (c in row) if (c ushr 24 < 250) return true }
        return false
    }
}
