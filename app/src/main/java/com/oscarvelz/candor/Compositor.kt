package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import com.oscarvelz.candor.engine.Blend
import com.oscarvelz.candor.engine.Develop
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Mode
import com.oscarvelz.candor.engine.P
import com.oscarvelz.candor.engine.Par
import com.oscarvelz.candor.engine.Half
import com.oscarvelz.candor.engine.Place
import com.oscarvelz.candor.engine.Px
import com.oscarvelz.candor.engine.Surround
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Half-size copies of a bitmap, made once and reused. Drawing a 12
 * megapixel photo into a phone-sized frame from the nearest half is both
 * faster and cleaner than skipping pixels from the original.
 */
object Mips {
    private val map = WeakHashMap<Bitmap, MutableList<Bitmap>>()

    /** The smallest copy that is still at least [scale] times the original. */
    fun forScale(b: Bitmap, scale: Float): Bitmap {
        if (scale > 0.5f || max(b.width, b.height) < 64) return b
        var need = 0; var s = scale
        while (s <= 0.5f && need < 6) { s *= 2f; need++ }
        val list = synchronized(map) { map.getOrPut(b) { mutableListOf() } }
        synchronized(list) {
            var cur = if (list.isEmpty()) b else list[min(need, list.size) - 1]
            while (list.size < need && min(cur.width, cur.height) > 2) {
                cur = Bitmap.createScaledBitmap(cur, max(1, cur.width / 2), max(1, cur.height / 2), true); list.add(cur)
            }
            return if (list.isEmpty()) b else list[min(need, list.size) - 1]
        }
    }

    fun fit(b: Bitmap, side: Int): Bitmap {
        val m = max(b.width, b.height)
        if (m <= side) return b
        val s = side / m.toFloat()
        return Bitmap.createScaledBitmap(forScale(b, s), max(1, (b.width * s).toInt()), max(1, (b.height * s).toInt()), true)
    }

    /** The photo was painted on in place: its small copies are stale. */
    fun forget(b: Bitmap) { synchronized(map) { map.remove(b) } }
}

/** Everything one frame needs, frozen: the UI thread can go on editing while it draws. */
class Scene(
    val base: Bitmap,
    val layers: List<PLayer> = emptyList(),
    val texts: List<TLayer> = emptyList(),
    /** Cutout in progress: base shows through this mask (white = keep). */
    val baseMask: Bitmap? = null,
    val baseMaskVersion: Int = 0,
    /** Move in progress: base placed by this matrix inside its own frame. */
    val basePlace: Matrix? = null,
    val ground: Int? = null,
    /** Lay a wash of color over what this layer's mask covers. */
    val wash: Long = 0L,
    /** A smaller picture shown in place of [base] while a RAW setting moves. */
    val standIn: Bitmap? = null
)

/**
 * The one place where a picture is put together. The screen, the export,
 * the thumbnails and the batch all come through here, so what is seen is
 * what is saved. Work is done in straight-alpha pixels; Skia samples and
 * transforms the bitmaps, the engine blends and develops.
 */
object Compositor {

    /** Full-size result, built strip by strip. */
    fun full(s: Scene): Bitmap {
        val w = s.base.width; val h = s.base.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val low = Low.of(s)
        val rows = strip(w)
        val m = margin(s, 1f)
        var y = 0
        while (y < h) {
            val n = min(rows, h - y)
            val a = max(0, y - m); val b = min(h, y + n + m)
            val px = pixels(s, 1f, 0f, -a.toFloat(), w, b - a, low).pack(y0 = a)
            out.setPixels(px, (y - a) * w, w, 0, y, w, n)
            y += n
        }
        // Nothing on top of a solid photo can make a hole in it.
        if (!s.base.hasAlpha() && s.baseMask == null && s.basePlace == null) out.setHasAlpha(false)
        val c = Canvas(out)
        for (t in s.texts) Texts.draw(c, t, w, h)
        return out
    }

    /** Rows worked at a time: fewer for a wide photo, so memory stays level. Whole eights keep the dither even. */
    fun strip(w: Int): Int = (1_600_000 / w).coerceIn(96, 512) / 8 * 8

    /** A view of the picture: scaled by [k], shifted by [tx],[ty], in a [w] x [h] frame. */
    fun view(s: Scene, k: Float, tx: Float, ty: Float, w: Int, h: Int, low: Low? = null): Bitmap {
        val px = pixels(s, k, tx, ty, w, h, low ?: Low.of(s)).pack()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        if (s.texts.isNotEmpty()) {
            val c = Canvas(out)
            c.translate(tx, ty); c.scale(k, k)
            c.clipRect(0f, 0f, s.base.width.toFloat(), s.base.height.toFloat())
            for (t in s.texts) Texts.draw(c, t, s.base.width, s.base.height)
        }
        return out
    }

    fun thumb(s: Scene, side: Int): Bitmap {
        val k = min(1f, side / max(s.base.width, s.base.height).toFloat())
        return view(s, k, 0f, 0f, max(1, (s.base.width * k).toInt()), max(1, (s.base.height * k).toInt()))
    }

    private fun margin(s: Scene, k: Float): Int {
        val side = max(s.base.width, s.base.height)
        val p = Place(0f, 0f, 0f, 0f, k, 1f, side)
        var m = 0
        for (l in s.layers) if (l.kind == Kind.ADJUST && l.visible) l.grade?.let { m += Develop.margin(it, p) }
        // Whole eights keep the dither pattern continuous from strip to strip.
        return (m + 7) / 8 * 8
    }

    /**
     * What each adjustment needs to know about the picture around a pixel,
     * measured on a small composite. Reused while nothing below changes.
     */
    class Low private constructor(val by: Map<Long, Surround>) {
        companion object {
            private val cache = object : LinkedHashMap<Int, Surround>(8, 0.75f, true) {
                override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, Surround>?) = size > 6
            }
            private val none = Low(emptyMap())

            fun of(s: Scene): Low {
                val need = s.layers.filter { it.visible && it.kind == Kind.ADJUST && it.grade?.hasLocal == true }
                if (need.isEmpty()) return none
                val by = HashMap<Long, Surround>()
                var key = System.identityHashCode(s.standIn ?: s.base) * 31 + System.identityHashCode(s.baseMask) + s.baseMaskVersion
                val below = ArrayList<PLayer>()
                for (l in s.layers) {
                    if (l in need) {
                        val g = l.grade!!
                        var k2 = key * 31 + (if (g[P.DEHAZE] != 0f) 1 else 0)
                        k2 = k2 * 4 + (if (g[P.GLOW] > 0f) 1 else 0) + (if (g[P.HALATION] > 0f) 2 else 0)
                        val hit = synchronized(cache) { cache[k2] }
                        by[l.id] = hit ?: run {
                            val k = min(1f, Surround.SIZE / max(s.base.width, s.base.height).toFloat())
                            val w = max(1, (s.base.width * k).toInt()); val h = max(1, (s.base.height * k).toInt())
                            val sub = Scene(s.base, below.toList(), emptyList(), s.baseMask, s.baseMaskVersion, s.basePlace, s.ground, standIn = s.standIn)
                            val px = pixels(sub, k, 0f, 0f, w, h, Low(HashMap(by))).pack()
                            Surround.measure(px, w, h, g)!!.also { synchronized(cache) { cache[k2] = it } }
                        }
                    }
                    below.add(l); key = key * 31 + l.key()
                }
                return Low(by)
            }
            fun clear() { synchronized(cache) { cache.clear() } }
        }
    }

    // ---------- the stack ----------

    private fun pixels(s: Scene, k: Float, tx: Float, ty: Float, w: Int, h: Int, low: Low): Px {
        val view = Matrix().apply { setScale(k, k); postTranslate(tx, ty) }
        val bw = s.base.width.toFloat(); val bh = s.base.height.toFloat()
        // A deep photo (RAW) is drawn through a deep frame, so its extra depth reaches the working picture.
        val frame = Bitmap.createBitmap(w, h, if (s.base.config == Bitmap.Config.RGBA_F16) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888)
        val acc: Px
        // The photo before any edit: color and light masks read it, so an edit never moves its own mask.
        var shot: Px? = null
        run {
            val c = Canvas(frame)
            c.save(); c.concat(view); c.clipRect(0f, 0f, bw, bh)
            s.ground?.let { c.drawColor(it) }
            s.basePlace?.let { c.concat(it) }
            drawFrom(c, s.standIn ?: s.base, bw, bh, k, copyPaint(null, 255))
            c.restore()
            acc = read(frame)
            if (s.layers.any { it.mask?.asksPixels == true && (it.visible || it.id == s.wash) }) shot = acc.copy()
            s.baseMask?.let { m -> val mp = maskPixels(m, view, bw, bh, k, frame, w, h); mulAlpha(acc, mp, w, h) }
        }
        val place = Place(-tx / k / bw, -ty / k / bh, 1f / (k * bw), 1f / (k * bh), k, bw / bh, max(bw, bh).toInt())
        val inPic = intArrayOf(max(0, floor(tx).toInt()), max(0, floor(ty).toInt()),
            min(w, ceil(tx + bw * k).toInt()), min(h, ceil(ty + bh * k).toInt()))
        var i = 0
        val ls = s.layers
        while (i < ls.size) {
            val l = ls[i]
            var j = i + 1
            while (j < ls.size && ls[j].clip) j++
            val clipped = if (l.kind == Kind.ADJUST) emptyList() else ls.subList(i + 1, j).filter { it.visible && it.opacity > 0 }
            if (l.visible && l.opacity > 0) {
                if (l.kind == Kind.ADJUST) adjust(acc, l, l.grade, place, view, k, frame, w, h, low, shot)
                else {
                    val src = raster(l, view, k, frame, w, h, inPic, place, acc, shot)
                    if (src != null) {
                        for (cl in clipped) {
                            if (cl.kind == Kind.ADJUST) adjust(src, cl, cl.grade, place, view, k, frame, w, h, low, shot)
                            else raster(cl, view, k, frame, w, h, inPic, place, null, shot)?.let { Blend.over(src, it, cl.mode, cl.opacity, atop = true) }
                        }
                        keepIn(src, w, h, inPic)
                        Blend.over(acc, src, l.mode, l.opacity)
                    }
                }
            }
            // Layers clipped to an adjustment have nothing of their own to hold on to: they act normally.
            if (l.kind == Kind.ADJUST) { i++; continue }
            i = j
        }
        if (s.wash != 0L) s.layers.firstOrNull { it.id == s.wash }?.let { l -> covered(l, view, w, h, shot)?.let { c ->
            Par.rows(h) { a, b -> for (y in a until b) for (x in 0 until w) { val i = y * w + x; if (x < inPic[0] || x >= inPic[2] || y < inPic[1] || y >= inPic[3]) continue
                val t = c[i] * 0.52f; acc.r[i] += (0.93f - acc.r[i]) * t; acc.g[i] += (0.24f - acc.g[i]) * t; acc.b[i] += (0.22f - acc.b[i]) * t; if (acc.a[i] < t) acc.a[i] = t } } } }
        frame.recycle()
        return acc
    }

    private fun copyPaint(l: PLayer?, alpha: Int) = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
        this.alpha = alpha
        if (l != null && (l.bright != 0 || l.contrast != 0 || l.sat != 0))
            colorFilter = ColorMatrixColorFilter(Imaging.adjustMatrix(l.bright, l.contrast, l.sat, 0, 0))
    }

    /** Draw [b] over 0,0..lw,lh from the copy that suits the final scale. */
    private fun drawFrom(c: Canvas, b: Bitmap, lw: Float, lh: Float, scale: Float, p: Paint) {
        val m = Mips.forScale(b, scale * lw / b.width)
        c.drawBitmap(m, null, RectF(0f, 0f, lw, lh), p)
    }

    /** One photo or fill layer as pixels in the frame, its mask already applied. Shadow and outline go in first. */
    private fun raster(l: PLayer, view: Matrix, k: Float, frame: Bitmap, w: Int, h: Int, inPic: IntArray, place: Place, under: Px?, shot: Px?): Px? {
        val m = Matrix(view).apply { preConcat(l.matrix()) }
        val r = RectF(0f, 0f, l.lw.toFloat(), l.lh.toFloat())
        if (l.kind == Kind.FILL) {
            val px = Px(w, h)
            fill(px, w, h, l.fill ?: Paintwork(Color.BLACK), inPic, place)
            l.cover()?.let { c -> mulAlpha(px, maskPixels(c, m, r.right, r.bottom, k * l.scale, frame, w, h), w, h) }
            covered(l, view, w, h, shot)?.let { c -> Par.rows(h) { a, b -> for (i in a * w until b * w) px.a[i] *= c[i] } }
            return px
        }
        m.mapRect(r)
        val grow = max(r.width(), r.height()) * 0.3f + 4f
        val pad = if (l.shadow > 0 || l.outline > 0) grow else 1f
        if (r.right + pad < 0 || r.bottom + pad < 0 || r.left - pad > w || r.top - pad > h) return null
        val s = k * l.scale
        val lw = l.lw.toFloat(); val lh = l.lh.toFloat()
        val c = Canvas(frame)
        frame.eraseColor(0)
        c.save(); c.concat(m)
        drawFrom(c, l.pixels(), lw, lh, s, copyPaint(l, 255))
        c.restore()
        val px = read(frame)
        l.cover()?.let { cv -> mulAlpha(px, maskPixels(cv, m, lw, lh, s, frame, w, h), w, h) }
        // Border first, photo on top of it.
        val whole = if (l.outline > 0) extra(l.outlineBitmap(), m, lw, lh, frame, w, h, 0f, 0f).also { Blend.over(it, px, Mode.NORMAL, 255) } else px
        if (l.shadow > 0 && under != null) {
            val d = l.shadowDist / 100f * max(l.lw, l.lh) * l.scale * 0.14f * k
            val sh = extra(l.shadowBitmap(), m, lw, lh, frame, w, h, d * 0.7071f, d * 0.7071f)
            keepIn(sh, w, h, inPic)
            Blend.over(under, sh, Mode.MULTIPLY, (l.shadow / 100f * 0.72f * l.opacity).toInt())
        }
        return whole
    }

    /** Shadow and outline pictures are larger than the layer by PAD on every side. */
    private fun extra(b: Bitmap, m: Matrix, lw: Float, lh: Float, frame: Bitmap, w: Int, h: Int, dx: Float, dy: Float): Px {
        frame.eraseColor(0)
        val c = Canvas(frame)
        val p = max(lw, lh) * LayerCache.PAD
        c.translate(dx, dy); c.concat(m)
        c.drawBitmap(b, null, RectF(-p, -p, lw + p, lh + p), Paint(Paint.FILTER_BITMAP_FLAG))
        return read(frame)
    }

    private fun maskPixels(mask: Bitmap, m: Matrix, lw: Float, lh: Float, scale: Float, frame: Bitmap, w: Int, h: Int): IntArray {
        frame.eraseColor(0)
        val c = Canvas(frame)
        c.save(); c.concat(m)
        // Masks change under the brush, so they are always read directly, never from a stored half.
        c.drawBitmap(mask, null, RectF(0f, 0f, lw, lh), Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) })
        c.restore()
        return IntArray(w * h).also { frame.getPixels(it, 0, w, 0, 0, w, h) }
    }

    /** The frame as a working picture. A deep frame is read at its own depth. */
    fun read(frame: Bitmap): Px {
        val w = frame.width; val h = frame.height
        if (frame.config != Bitmap.Config.RGBA_F16) return IntArray(w * h).let { frame.getPixels(it, 0, w, 0, 0, w, h); Px.of(it, w, h) }
        val buf = java.nio.ByteBuffer.allocateDirect(frame.rowBytes * h).order(java.nio.ByteOrder.nativeOrder()); frame.copyPixelsToBuffer(buf); buf.rewind()
        val q = buf.asShortBuffer(); val line = frame.rowBytes / 2; val o = Px(w, h)
        Par.rows(h) { y0, y1 -> val t = ShortArray(w * 4); val d = q.duplicate()
            for (y in y0 until y1) { d.position(y * line); d.get(t)
                for (x in 0 until w) { val i = y * w + x; val a = Half.of(t[x * 4 + 3]); o.a[i] = a
                    if (a > 0f) { o.r[i] = (Half.of(t[x * 4]) / a).coerceIn(0f, 1f); o.g[i] = (Half.of(t[x * 4 + 1]) / a).coerceIn(0f, 1f); o.b[i] = (Half.of(t[x * 4 + 2]) / a).coerceIn(0f, 1f) } } } }
        return o
    }

    /** A working picture as a deep bitmap, 16 bits a channel. */
    fun deep(p: Px): Bitmap {
        val b = Bitmap.createBitmap(p.w, p.h, Bitmap.Config.RGBA_F16); val line = b.rowBytes / 2
        val buf = java.nio.ByteBuffer.allocateDirect(b.rowBytes * p.h).order(java.nio.ByteOrder.nativeOrder()); val q = buf.asShortBuffer(); val t = ShortArray(p.w * 4)
        for (y in 0 until p.h) { for (x in 0 until p.w) { val i = y * p.w + x; val a = p.a[i]; t[x * 4] = Half.to(p.r[i] * a); t[x * 4 + 1] = Half.to(p.g[i] * a); t[x * 4 + 2] = Half.to(p.b[i] * a); t[x * 4 + 3] = Half.to(a) }
            q.position(y * line); q.put(t) }
        buf.rewind(); b.copyPixelsFromBuffer(buf); return b
    }

    private fun mulAlpha(px: Px, mask: IntArray, w: Int, h: Int) = Par.rows(h) { a, b ->
        for (i in a * w until b * w) { val v = mask[i] and 255; if (v != 255) px.a[i] *= Px.TO[v] }
    }

    /** Nothing may show outside the picture's own frame. */
    private fun keepIn(px: Px, w: Int, h: Int, r: IntArray) {
        if (r[0] <= 0 && r[1] <= 0 && r[2] >= w && r[3] >= h) return
        for (y in 0 until h) {
            if (y < r[1] || y >= r[3]) { java.util.Arrays.fill(px.a, y * w, y * w + w, 0f); continue }
            if (r[0] > 0) java.util.Arrays.fill(px.a, y * w, y * w + min(r[0], w), 0f)
            if (r[2] < w) java.util.Arrays.fill(px.a, y * w + max(r[2], 0), y * w + w, 0f)
        }
    }

    /** How much of a layer counts at each pixel of the frame, by the pieces of its mask. */
    private fun covered(l: PLayer, view: Matrix, w: Int, h: Int, shot: Px?): FloatArray? {
        val s = l.mask ?: return null
        val inv = Matrix(); if (!Matrix(view).apply { preConcat(l.matrix()) }.invert(inv)) return null
        val v = FloatArray(9); inv.getValues(v)
        return FloatArray(w * h).also { s.fill(it, w, h, floatArrayOf(v[0], v[1], v[2], v[3], v[4], v[5]), l.lw.toFloat(), l.lh.toFloat(), shot) }
    }

    /** The mask of [l] as a picture, white where it counts, at most [side] on the long side. */
    fun maskPicture(base: Bitmap, l: PLayer, side: Int = PLayer.MASK_MAX): Bitmap {
        val k = min(1f, side / max(base.width, base.height).toFloat()); val w = max(1, (base.width * k).toInt()); val h = max(1, (base.height * k).toInt())
        val shot = if (l.mask?.asksPixels == true) pixels(Scene(base), k, 0f, 0f, w, h, Low.of(Scene(base))) else null
        val c = covered(l, Matrix().apply { setScale(w / base.width.toFloat(), h / base.height.toFloat()) }, w, h, shot) ?: FloatArray(w * h) { 1f }
        return Bitmap.createBitmap(IntArray(w * h) { val v = (c[it] * 255 + 0.5f).toInt(); (255 shl 24) or (v * 0x010101) }, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun adjust(acc: Px, l: PLayer, g: Grade?, place: Place, view: Matrix, k: Float, frame: Bitmap, w: Int, h: Int, low: Low, shot: Px?) {
        if (g == null || g.isNeutral && l.mode == Mode.NORMAL) return
        val cover = l.cover()
        val piece = covered(l, view, w, h, shot)
        if (cover == null && piece == null && l.opacity == 255 && l.mode == Mode.NORMAL) { Develop.run(acc, g, low.by[l.id], place); return }
        val t = acc.copy()
        Develop.run(t, g, low.by[l.id], place)
        val m = cover?.let { maskPixels(it, Matrix(view).apply { preConcat(l.matrix()) }, l.lw.toFloat(), l.lh.toFloat(), k * l.scale, frame, w, h) }
        // The effect takes its strength from mask and opacity; the picture's own transparency stays.
        Par.rows(h) { a, b -> for (i in a * w until b * w) {
            t.a[i] = (if (m != null) Px.TO[m[i] and 255] else 1f) * (if (piece != null) piece[i] else 1f)
        } }
        Blend.over(acc, t, l.mode, l.opacity, atop = true)
    }

    private fun fill(px: Px, w: Int, h: Int, f: Paintwork, r: IntArray, p: Place) {
        val a = Math.toRadians(f.angle.toDouble())
        val dx = cos(a).toFloat(); val dy = sin(a).toFloat()
        val ar = p.aspect
        val hx = if (ar >= 1) 0.5f else 0.5f * ar; val hy = if (ar >= 1) 0.5f / ar else 0.5f
        val reach = kotlin.math.abs(dx) * hx + kotlin.math.abs(dy) * hy
        val a0 = Color.alpha(f.a); val r0 = Color.red(f.a); val g0 = Color.green(f.a); val b0 = Color.blue(f.a)
        val a1 = Color.alpha(f.b) - a0; val r1 = Color.red(f.b) - r0; val g1 = Color.green(f.b) - g0; val b1 = Color.blue(f.b) - b0
        Par.rows(h) { y0, y1 ->
            for (y in max(y0, r[1]) until min(y1, r[3])) {
                val v = (p.v0 + (y + 0.5f) * p.dv - 0.5f) * 2 * hy
                for (x in max(0, r[0]) until min(w, r[2])) {
                    val i = y * w + x
                    if (f.style == Paintwork.SOLID) { px.a[i] = a0 / 255f; px.r[i] = r0 / 255f; px.g[i] = g0 / 255f; px.b[i] = b0 / 255f; continue }
                    val u = (p.u0 + (x + 0.5f) * p.du - 0.5f) * 2 * hx
                    var t = if (f.style == Paintwork.LINEAR) (u * dx + v * dy) / reach * 0.5f + 0.5f else sqrt((u * u + v * v) / (hx * hx + hy * hy))
                    t = t.coerceIn(0f, 1f)
                    px.a[i] = (a0 + a1 * t) / 255f; px.r[i] = (r0 + r1 * t) / 255f; px.g[i] = (g0 + g1 * t) / 255f; px.b[i] = (b0 + b1 * t) / 255f
                }
            }
        }
    }
}
