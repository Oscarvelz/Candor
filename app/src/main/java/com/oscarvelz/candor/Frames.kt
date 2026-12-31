package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import com.oscarvelz.candor.engine.Par
import com.oscarvelz.candor.engine.Px
import com.oscarvelz.candor.engine.Warp
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Which part of the photo the picture shows: quarter turns, mirror, a fine
 * angle, then a frame. It is only numbers. Cropping again starts from the
 * whole photo every time, so ten crops cost the sharpness of one, and what
 * was cut away can be brought back.
 */
data class Crop(val pw: Int, val ph: Int, val turns: Int = 0, val flip: Boolean = false, val angle: Float = 0f,
                val l: Int = 0, val t: Int = 0, val w: Int = if (turns % 2 == 0) pw else ph, val h: Int = if (turns % 2 == 0) ph else pw) {
    val tw: Int get() = if (turns % 2 == 0) pw else ph
    val th: Int get() = if (turns % 2 == 0) ph else pw
    val isWhole: Boolean get() = turns == 0 && !flip && angle == 0f && l == 0 && t == 0 && w == pw && h == ph

    /** The same turns and mirror with nothing cut off and no fine angle. */
    fun open() = Crop(pw, ph, turns, flip)

    /** Photo pixels to picture pixels. */
    fun matrix(): Matrix = Matrix().apply {
        postRotate(90f * turns)
        when (turns) { 1 -> postTranslate(ph.toFloat(), 0f); 2 -> postTranslate(pw.toFloat(), ph.toFloat()); 3 -> postTranslate(0f, pw.toFloat()) }
        if (flip) { postScale(-1f, 1f); postTranslate(tw.toFloat(), 0f) }
        postRotate(angle, tw / 2f, th / 2f); postTranslate(-l.toFloat(), -t.toFloat())
    }

    /** What is seen, turned a quarter to the right. */
    fun turned() = Crop(pw, ph, (turns + if (flip) 3 else 1) % 4, flip, angle, th - (t + h), l, h, w)

    /** What is seen, mirrored. */
    fun mirrored() = Crop(pw, ph, turns, !flip, -angle, tw - (l + w), t, w, h)

    fun json() = JSONObject().apply { put("pw", pw); put("ph", ph); put("turns", turns); put("flip", flip); put("angle", angle.toDouble()); put("l", l); put("t", t); put("w", w); put("h", h) }

    companion object {
        fun of(o: JSONObject) = Crop(o.getInt("pw"), o.getInt("ph"), o.getInt("turns"), o.getBoolean("flip"), o.getDouble("angle").toFloat(), o.getInt("l"), o.getInt("t"), o.getInt("w"), o.getInt("h"))
    }
}

/**
 * The photo under the layers: its full pixels, the frame laid on them, and
 * the way from the photo as it came in ([link]: first photo to these pixels).
 */
class Ground(val raw: Bitmap, val crop: Crop = Crop(raw.width, raw.height), val link: Matrix = Matrix(),
             /** Set while [raw] is a RAW file fresh from its developer: then only these numbers need to be kept. */
             val dev: RawDev? = null)

object Frames {
    private var last: List<Triple<java.lang.ref.WeakReference<Bitmap>, Crop, java.lang.ref.WeakReference<Bitmap>>> = emptyList()

    /** The picture inside the frame. Made from the full photo in a single step, and kept while someone uses it. */
    fun render(raw: Bitmap, c: Crop): Bitmap {
        if (c.isWhole) return raw
        synchronized(this) { last.forEach { if (it.first.get() === raw && it.second == c) it.third.get()?.let { b -> return b } } }
        val made = make(raw, c)
        synchronized(this) { last = (listOf(Triple(java.lang.ref.WeakReference(raw), c, java.lang.ref.WeakReference(made))) + last).take(4) }
        return made
    }

    private fun make(raw: Bitmap, c: Crop): Bitmap {
        val inside = c.l >= 0 && c.t >= 0 && c.l + c.w <= c.tw && c.t + c.h <= c.th
        val inv = Matrix(); c.matrix().invert(inv)
        if (c.angle == 0f && inside) {
            // Quarter turns and cuts move whole pixels: nothing is recomputed.
            val r = RectF(0f, 0f, c.w.toFloat(), c.h.toFloat()); inv.mapRect(r)
            val m = Matrix().apply { postRotate(90f * c.turns); if (c.flip) postScale(-1f, 1f) }
            val b = Bitmap.createBitmap(raw, Math.round(r.left), Math.round(r.top), Math.round(r.width()), Math.round(r.height()), m, false)
            return if (b === raw) Imaging.copy(b) else b
        }
        val v = FloatArray(9); inv.getValues(v); val m = floatArrayOf(v[0], v[1], v[2], v[3], v[4], v[5])
        val deep = raw.config == Bitmap.Config.RGBA_F16
        val out = Bitmap.createBitmap(c.w, c.h, if (deep) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888)
        val tile = 256; val cols = (c.w + tile - 1) / tile
        for (y0 in 0 until c.h step tile) {
            val n = min(tile, c.h - y0); val done = arrayOfNulls<Px>(cols)
            Par.rows(cols, 1) { a, b -> for (k in a until b) {
                val x0 = k * tile; val o = Px(min(tile, c.w - x0), n); done[k] = o
                val r = RectF(x0.toFloat(), y0.toFloat(), (x0 + o.w).toFloat(), (y0 + n).toFloat()); inv.mapRect(r)
                val s = Rect(floor(r.left).toInt() - 3, floor(r.top).toInt() - 3, ceil(r.right).toInt() + 3, ceil(r.bottom).toInt() + 3)
                if (!s.intersect(0, 0, raw.width, raw.height)) continue
                Warp.cubic(block(raw, s), s.left, s.top, raw.width, raw.height, m, o, x0, y0)
            } }
            for (k in 0 until cols) place(out, done[k]!!, k * tile, y0)
        }
        val blank = c.angle != 0f && !covers(c)
        out.setHasAlpha(raw.hasAlpha() || blank)
        return out
    }

    /** Does the turned photo fill the whole frame? */
    private fun covers(c: Crop): Boolean { val inv = Matrix(); c.matrix().invert(inv)
        val p = floatArrayOf(0f, 0f, c.w.toFloat(), 0f, 0f, c.h.toFloat(), c.w.toFloat(), c.h.toFloat()); inv.mapPoints(p)
        return (0..3).all { p[it * 2] >= 0.49f && p[it * 2] <= c.pw - 0.49f && p[it * 2 + 1] >= 0.49f && p[it * 2 + 1] <= c.ph - 0.49f } }

    fun block(b: Bitmap, r: Rect): Px {
        if (b.config == Bitmap.Config.RGBA_F16) return Compositor.read(Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height()).let { if (it === b) Imaging.copy(b) else it })
        val p = IntArray(r.width() * r.height()); b.getPixels(p, 0, r.width(), r.left, r.top, r.width(), r.height()); return Px.of(p, r.width(), r.height())
    }

    fun place(out: Bitmap, p: Px, x: Int, y: Int) {
        if (out.config == Bitmap.Config.RGBA_F16) { Canvas(out).drawBitmap(Compositor.deep(p), x.toFloat(), y.toFloat(), Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }); return }
        out.setPixels(p.pack(y0 = y), 0, p.w, x, y, p.w, p.h)
    }

    /** Smaller or larger, for the export, without the softness of a plain filter. */
    fun sized(b: Bitmap, w: Int, h: Int): Bitmap {
        if (w == b.width && h == b.height) return b
        val out = Bitmap.createBitmap(w, h, if (b.config == Bitmap.Config.RGBA_F16) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888)
        Warp.resize(b.width, b.height, w, h, { y0, y1 -> block(b, Rect(0, y0, b.width, y1)) }) { p, y -> place(out, p, 0, y) }
        out.setHasAlpha(b.hasAlpha()); return out
    }

    /**
     * A tool made new pixels inside the frame. They go back into the full
     * photo where that costs nothing: exactly for quarter turns and cuts, and
     * only where something changed when the photo stands at an angle. A change
     * of most of the picture, or of its size, becomes the new photo.
     */
    fun putBack(g: Ground, before: Bitmap, after: Bitmap): Ground {
        val c = g.crop
        // A tool answers in 8 bits. A RAW photo keeps its depth wherever the tool changed nothing.
        if (c.isWhole && g.raw.config == Bitmap.Config.RGBA_F16 && after.width == c.w && after.height == c.h && !(after.hasAlpha() && !before.hasAlpha()))
            changed(before, after)?.let { p -> val raw = twin(g.raw); Canvas(raw).drawBitmap(p, 0f, 0f, null); return Ground(raw, c, g.link) }
        if (c.isWhole || after.width != c.w || after.height != c.h) {
            val m = Matrix(g.link); m.postConcat(c.matrix()); m.postScale(after.width / c.w.toFloat(), after.height / c.h.toFloat())
            return Ground(after, Crop(after.width, after.height), m)
        }
        val inv = Matrix(); c.matrix().invert(inv)
        val patch = if (after.hasAlpha() && !before.hasAlpha()) null else changed(before, after)
        // A change of the whole picture (or a new hole in it) would leave a seam at the old frame if it were opened again.
        if (patch == null) return Ground(after, Crop(after.width, after.height), Matrix(g.link).apply { postConcat(c.matrix()) })
        if (c.angle == 0f && c.l >= 0 && c.t >= 0 && c.l + c.w <= c.tw && c.t + c.h <= c.th) {
            val raw = twin(g.raw)
            val r = RectF(0f, 0f, c.w.toFloat(), c.h.toFloat()); inv.mapRect(r)
            val back = Matrix().apply { if (c.flip) postScale(-1f, 1f); postRotate(-90f * c.turns) }
            Canvas(raw).drawBitmap(Bitmap.createBitmap(after, 0, 0, c.w, c.h, back, false), Math.round(r.left).toFloat(), Math.round(r.top).toFloat(), Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) })
            return Ground(raw, c, g.link)
        }
        val raw = twin(g.raw); Canvas(raw).drawBitmap(patch, inv, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return Ground(raw, c, g.link)
    }

    /** A copy at the same depth. */
    fun twin(b: Bitmap): Bitmap = b.copy(if (b.config == Bitmap.Config.RGBA_F16) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888, true)

    /** Only what differs, clear elsewhere, or null when that is more than a third of the picture. */
    private fun changed(a: Bitmap, b: Bitmap): Bitmap? {
        val w = a.width; val h = a.height; val p = IntArray(w); val q = IntArray(w); var n = 0L
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) { a.getPixels(p, 0, w, 0, y, w, 1); b.getPixels(q, 0, w, 0, y, w, 1); var any = false
            for (x in 0 until w) if (p[x] == q[x]) q[x] = 0 else { n++; any = true }
            if (any) out.setPixels(q, 0, w, 0, y, w, 1); if (n > w.toLong() * h / 3) return null }
        return out
    }

    /** Take layers and words from one frame to another, so they stay on the same spot of the photo. */
    fun carry(m: Matrix, w0: Int, h0: Int, w1: Int, h1: Int, layers: List<PLayer>, texts: MutableList<TLayer>) {
        val v = FloatArray(9); m.getValues(v)
        val mirror = v[0] * v[4] - v[1] * v[3] < 0
        val k = Math.hypot(v[0].toDouble(), v[3].toDouble()).toFloat()
        val turn = Math.toDegrees(if (mirror) atan2(-v[3].toDouble(), -v[0].toDouble()) else atan2(v[3].toDouble(), v[0].toDouble())).toFloat()
        fun at(x: Float, y: Float) = floatArrayOf(x, y).also { m.mapPoints(it) }
        for (l in layers) { val p = at(l.cx, l.cy); l.cx = p[0]; l.cy = p[1]; l.scale *= k; l.rotation = (if (mirror) -l.rotation else l.rotation) + turn; if (mirror) l.flipH = !l.flipH }
        texts.replaceAll { t -> val p = at(t.nx * w0, t.ny * h0); t.copy(nx = p[0] / w1, ny = p[1] / h1, sizeFrac = t.sizeFrac * h0 * k / h1, rotation = (if (mirror) -t.rotation else t.rotation) + turn) }
    }

    /** The photo as it came in, seen through today's frame: what "hold to see the original" shows. */
    fun before(first: Bitmap, g: Ground, fullWidth: Int = first.width): Bitmap {
        val m = Matrix(g.link); m.postConcat(g.crop.matrix()); if (fullWidth != first.width) { val s = fullWidth / first.width.toFloat(); m.preScale(s, s) }
        if (m.isIdentity && first.width == g.crop.w && first.height == g.crop.h) return first
        val k = min(1f, 3000f / max(g.crop.w, g.crop.h)); m.postScale(k, k)
        val out = Bitmap.createBitmap(max(1, (g.crop.w * k).toInt()), max(1, (g.crop.h * k).toInt()), Bitmap.Config.ARGB_8888)
        val v = FloatArray(9); m.getValues(v); val s = Math.hypot(v[0].toDouble(), v[3].toDouble()).toFloat()
        val src = Mips.forScale(first, s); m.preScale(first.width / src.width.toFloat(), first.height / src.height.toFloat())
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG)); out.setHasAlpha(first.hasAlpha())
        return out
    }
}
