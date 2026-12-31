package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import com.oscarvelz.candor.engine.Box
import com.oscarvelz.candor.engine.Cut
import com.oscarvelz.candor.engine.Mosaic
import com.oscarvelz.candor.engine.Planes
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/** One photo's place in its box: how far in, where, and which way round. */
data class Spot(val photo: Int, val zoom: Float = 1f, val px: Float = 0.5f, val py: Float = 0.5f, val turn: Int = 0, val flip: Boolean = false, val look: String? = null)

/** The whole collage as numbers. A copy is an undo step, and its JSON is the draft. */
data class CollageState(
    val layout: String, val spots: List<Spot>,
    val shape: Float = 1f,                    // page width / height
    val gap: Int = 14, val margin: Int = 14,  // thousandths of the page's short side
    val round: Int = 0, val slant: Int = 0, val shadow: Int = 0,
    val ground: Int = Color.parseColor("#100F13"), val ground2: Int = 0, // ground2 != 0 makes a gradient
    val blurGround: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("layout", layout); put("shape", shape.toDouble()); put("gap", gap); put("margin", margin); put("round", round); put("slant", slant); put("shadow", shadow)
        put("ground", ground); put("ground2", ground2); put("blur", blurGround)
        put("spots", JSONArray().also { a -> for (s in spots) a.put(JSONObject().apply {
            put("p", s.photo); put("z", s.zoom.toDouble()); put("x", s.px.toDouble()); put("y", s.py.toDouble()); put("t", s.turn); put("f", s.flip); s.look?.let { put("l", it) } }) })
    }
    companion object {
        fun fromJson(o: JSONObject): CollageState {
            val a = o.getJSONArray("spots")
            return CollageState(o.getString("layout"), (0 until a.length()).map { i -> val s = a.getJSONObject(i)
                Spot(s.getInt("p"), s.getDouble("z").toFloat(), s.getDouble("x").toFloat(), s.getDouble("y").toFloat(), s.optInt("t"), s.optBoolean("f"), s.optString("l").ifEmpty { null }) },
                o.getDouble("shape").toFloat(), o.optInt("gap"), o.optInt("margin"), o.optInt("round"), o.optInt("slant"), o.optInt("shadow"),
                o.optInt("ground"), o.optInt("ground2"), o.optBoolean("blur"))
        }
    }
}

/** Draws a collage. The screen and the saved file run the same lines. */
object CollageArt {

    /** Can the dividers lean? Only a plain row or a plain column has clean edges to lean. */
    fun leans(layout: String): Boolean = Mosaic.parse(layout).let { it is Cut.Split && it.parts.size > 1 && it.parts.all { p -> p is Cut.Leaf } }

    fun boxes(s: CollageState, w: Float, h: Float): List<Box> { val u = min(w, h) / 1000f; return Mosaic.boxes(Mosaic.parse(s.layout), w, h, s.gap * u, s.margin * u) }

    fun outline(s: CollageState, i: Int, bs: List<Box>, w: Float, h: Float): Path {
        val b = bs[i]; val u = min(w, h) / 1000f
        val r = min(s.round / 100f * 0.5f * min(b.w, b.h), min(b.w, b.h) / 2)
        val p = Path()
        if (s.slant == 0 || !leans(s.layout)) { p.addRoundRect(RectF(b.l, b.t, b.r, b.b), r, r, Path.Direction.CW); return p }
        val row = (Mosaic.parse(s.layout) as Cut.Split).row
        val k = s.slant / 100f * 0.5f * min(if (row) b.w else b.h, bs.minOf { if (row) it.w else it.h })
        val first = i == 0; val last = i == bs.lastIndex
        val pts = if (row) listOf(PointF(b.l + if (first) 0f else k, b.t), PointF(b.r + if (last) 0f else k, b.t), PointF(b.r - if (last) 0f else k, b.b), PointF(b.l - if (first) 0f else k, b.b))
        else listOf(PointF(b.l, b.t + if (first) 0f else k), PointF(b.r, b.t - if (first) 0f else k), PointF(b.r, b.b - if (last) 0f else k), PointF(b.l, b.b + if (last) 0f else k))
        rounded(p, pts, min(r, 60 * u)); return p
    }

    private fun rounded(p: Path, q: List<PointF>, r: Float) {
        for (i in q.indices) {
            val a = q[(i + q.size - 1) % q.size]; val b = q[i]; val c = q[(i + 1) % q.size]
            val la = kotlin.math.hypot(a.x - b.x, a.y - b.y); val lc = kotlin.math.hypot(c.x - b.x, c.y - b.y)
            val d = min(r, min(la, lc) / 2)
            val x0 = b.x + (a.x - b.x) / la * d; val y0 = b.y + (a.y - b.y) / la * d
            if (i == 0) p.moveTo(x0, y0) else p.lineTo(x0, y0)
            p.quadTo(b.x, b.y, b.x + (c.x - b.x) / lc * d, b.y + (c.y - b.y) / lc * d)
        }
        p.close()
    }

    /** Photo pixels to page. The box is always covered: pan and zoom can never open a gap. */
    fun place(sp: Spot, bw: Int, bh: Int, r: RectF): Matrix {
        val side = sp.turn % 2 != 0
        val pw = if (side) bh.toFloat() else bw.toFloat(); val ph = if (side) bw.toFloat() else bh.toFloat()
        val k = max(r.width() / pw, r.height() / ph) * sp.zoom.coerceIn(1f, 6f)
        val fx = r.width() / (pw * k) / 2; val fy = r.height() / (ph * k) / 2
        val cx = sp.px.coerceIn(min(fx, 0.5f), max(1 - fx, 0.5f)); val cy = sp.py.coerceIn(min(fy, 0.5f), max(1 - fy, 0.5f))
        return Matrix().apply {
            setTranslate(-bw / 2f, -bh / 2f); if (sp.flip) postScale(-1f, 1f); postRotate(sp.turn * 90f)
            postTranslate(pw / 2, ph / 2); postScale(k, k); postTranslate(r.centerX() - cx * pw * k, r.centerY() - cy * ph * k)
        }
    }

    fun draw(c: Canvas, s: CollageState, photos: List<Bitmap?>, w: Float, h: Float, blurred: Bitmap?) {
        val g = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        if (s.blurGround && blurred != null) {
            val k = max(w / blurred.width, h / blurred.height)
            c.drawBitmap(blurred, null, RectF((w - blurred.width * k) / 2, (h - blurred.height * k) / 2, (w + blurred.width * k) / 2, (h + blurred.height * k) / 2), g)
        } else {
            if (s.ground2 != 0) g.shader = LinearGradient(0f, 0f, w * 0.4f, h, s.ground, s.ground2, Shader.TileMode.CLAMP) else g.color = s.ground
            c.drawRect(0f, 0f, w, h, g)
        }
        val bs = boxes(s, w, h); val u = min(w, h) / 1000f
        if (s.shadow > 0) {
            // Drawn as soft rings, not as a shadow layer, so the phone's GPU and the saved file agree.
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL_AND_STROKE; strokeJoin = Paint.Join.ROUND }
            for (i in bs.indices) { val o = outline(s, i, bs, w, h); c.save(); c.translate(0f, s.shadow * 0.10f * u)
                for (k in 7 downTo 0) { p.strokeWidth = k * s.shadow * 0.055f * u; p.color = Color.argb((s.shadow * 0.16f + 1).toInt(), 0, 0, 0); c.drawPath(o, p) }
                c.restore() }
        }
        for (i in bs.indices) {
            val sp = s.spots.getOrNull(i) ?: continue
            val full = photos.getOrNull(sp.photo)
            val o = outline(s, i, bs, w, h)
            if (full == null) { c.drawPath(o, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.sunken }); continue }
            val r = RectF(); o.computeBounds(r, true)
            val m = place(sp, full.width, full.height, r)
            val sc = m.mapRadius(1f)
            val b = Mips.forScale(full, sc)
            m.preScale(full.width / b.width.toFloat(), full.height / b.height.toFloat())
            c.drawPath(o, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(m) } })
        }
    }

    fun render(s: CollageState, photos: List<Bitmap?>, side: Int, blurred: Bitmap?): Bitmap {
        val w = if (s.shape >= 1) side else Math.round(side * s.shape); val h = if (s.shape >= 1) Math.round(side / s.shape) else side
        val out = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888)
        draw(Canvas(out), s, photos, w.toFloat(), h.toFloat(), blurred)
        out.setHasAlpha(false)
        return out
    }

    /** A photo as a quiet backdrop: soft, a little darker. */
    fun backdrop(b: Bitmap): Bitmap {
        val t = Mips.fit(b, 220); val w = t.width; val h = t.height
        val p = IntArray(w * h); t.getPixels(p, 0, w, 0, 0, w, h)
        val ch = Array(3) { c -> FloatArray(w * h) { ((p[it] ushr (16 - 8 * c)) and 255) * 0.66f }.also { Planes.gauss(it, w, h, 13f) } }
        for (i in p.indices) p[i] = Color.rgb(ch[0][i].toInt(), ch[1][i].toInt(), ch[2][i].toInt())
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(p, w, h, Bitmap.Config.ARGB_8888), w * 3, h * 3, true)
    }

    /**
     * Where the eye goes, when there is no face to find: the balance point
     * of fine detail, leaning to the middle. Used to keep the subject in frame.
     */
    fun interest(b: Bitmap): PointF {
        val t = Mips.fit(b, 96); val w = t.width; val h = t.height
        val p = IntArray(w * h); t.getPixels(p, 0, w, 0, 0, w, h)
        val y = FloatArray(w * h) { Planes.luma(p[it]) }; val s = y.copyOf(); Planes.gauss(s, w, h, 3f)
        val e = FloatArray(w * h) { kotlin.math.abs(y[it] - s[it]) }; Planes.gauss(e, w, h, 5f)
        val top = e.copyOf().also { it.sort() }[(e.size * 0.8f).toInt()]
        var sx = 0f; var sy = 0f; var n = 0f
        for (j in 0 until h) for (i in 0 until w) { val v = max(0f, e[j * w + i] - top)
            val c = 1f - 0.5f * (kotlin.math.abs(i / (w - 1f) - 0.5f) + kotlin.math.abs(j / (h - 1f) - 0.5f)); sx += v * c * i; sy += v * c * j; n += v * c }
        if (n < 1e-4f) return PointF(0.5f, 0.5f)
        return PointF(0.5f + (sx / n / (w - 1f) - 0.5f) * 0.8f, 0.5f + (sy / n / (h - 1f) - 0.5f) * 0.8f)
    }
}
