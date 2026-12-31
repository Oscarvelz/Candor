package com.oscarvelz.candor

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import com.oscarvelz.candor.engine.Lens
import com.oscarvelz.candor.engine.Lut
import com.oscarvelz.candor.engine.Matte
import com.oscarvelz.candor.engine.Par
import com.oscarvelz.candor.engine.Planes
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The on-device AI engine. Every model comes from the downloaded pack
 * (see Pack) and runs locally through ONNX Runtime. All functions are
 * blocking and must be called off the UI thread.
 *
 * Model contracts, read from the files themselves before wiring:
 *  isnet     "input" [1,3,1024,1024] -> "output" alpha
 *  birefnet_lite [1,3,1024,1024], ImageNet normalised -> logits, same size
 *  modnet    "input", sides multiple of 32 -> "output" alpha
 *  lama      "image" 0..1 [1,3,512,512] + "mask" (1 = fill) -> picture 0..1
 *  sam21s    encoder "image" [1,3,1024,1024], the whole photo stretched to the
 *            square -> three feature maps; decoder: maps, points, labels and
 *            the previous answer -> 3 masks at 256 + scores
 *  realesr, realplksr  0..1 -> 4x output (realplksr only takes 192 px tiles)
 *  nafnet    0..1 [1,3,512,512] -> the same, clean; scunet at 256
 *  depth     [1,3,518,518] -> larger = closer
 *  yunet     "input" BGR 0..255 at 640x640 -> per-stride detections
 */
object Ai {

    private var env: OrtEnvironment? = null
    private val sessions = HashMap<String, OrtSession>()

    private fun ort(): OrtEnvironment =
        env ?: OrtEnvironment.getEnvironment().also { env = it }

    fun clearSessions() = synchronized(gate) { drop { true }; samSrc = null; samWhole = null; samNear = null; samAsk = null; depthOf = null }

    /**
     * One job at a time, holding only the models it names. Every model used
     * to stay loaded with all the memory of its largest run: selecting alone
     * kept about 3.6 GB, and using a few tools made Android close the app.
     */
    private val gate = Any()
    private inline fun <T> job(vararg keep: String, work: () -> T): T = synchronized(gate) { drop { it !in keep }; work() }

    private fun drop(which: (String) -> Boolean) = synchronized(sessions) {
        val i = sessions.entries.iterator()
        while (i.hasNext()) { val e = i.next(); if (which(e.key)) { try { e.value.close() } catch (x: Exception) { }; i.remove() } }
    }

    private fun session(ctx: Context, name: String): OrtSession = synchronized(sessions) {
        sessions.getOrPut(name) {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Memory goes back as soon as a step is done with it: about half the peak, for a little more time.
            opts.setCPUArenaAllocator(false)
            opts.setMemoryPatternOptimization(false)
            opts.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            ort().createSession(Pack.file(ctx, name).absolutePath, opts)
        }
    }

    // ONNX Runtime's Java bindings only accept DIRECT NIO buffers; a heap
    // buffer (FloatBuffer.wrap) fails every run with ORT_INVALID_ARGUMENT.
    // Every tensor in this file is therefore built on allocateDirect.
    private fun fTensor(data: FloatArray, shape: LongArray): OnnxTensor {
        val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(data); buf.rewind()
        return OnnxTensor.createTensor(ort(), buf, shape)
    }

    private fun pixels(b: Bitmap): IntArray {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return px
    }

    private fun grayBitmap(vals: FloatArray, w: Int, h: Int): Bitmap {
        val px = IntArray(w * h)
        for (i in px.indices) {
            val v = (vals[i].coerceIn(0f, 1f) * 255 + 0.5f).toInt()
            px[i] = Color.rgb(v, v, v)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    // ---------- cutout ----------

    /** The user's choice for tools with two engines: true asks for the strongest one, which is slower. */
    var best: Boolean = true

    /** The strongest cutout needs about 2.2 GB while it runs; phones with less memory keep the quick one. */
    fun bestCutout(ctx: Context): Boolean = Pack.has(ctx, Pack.BIREF) && android.app.ActivityManager.MemoryInfo().let { m ->
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m); m.totalMem > 5_400_000_000L }

    /** General background removal. Returns a full-size mask, white = keep. */
    fun cutoutGeneral(ctx: Context, src: Bitmap, strongest: Boolean = best): Bitmap =
        if (strongest && bestCutout(ctx)) job(Pack.BIREF) { cutoutBestNow(ctx, src).also { drop { it == Pack.BIREF } } } else job(Pack.ISNET) { cutoutGeneralNow(ctx, src) }

    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    /** The photo stretched to [w] x [h], colour planes one after another, normalised the ImageNet way. */
    private fun square(src: Bitmap, w: Int, h: Int): FloatArray {
        val px = pixels(Bitmap.createScaledBitmap(Mips.forScale(src, max(w, h) / max(src.width, src.height).toFloat()), w, h, true))
        val n = w * h; val d = FloatArray(3 * n)
        for (i in px.indices) for (c in 0..2) d[c * n + i] = (((px[i] ushr (16 - 8 * c)) and 255) / 255f - MEAN[c]) / STD[c]
        return d
    }

    private fun first(res: OrtSession.Result, at: Int = 0): FloatArray { val b = (res.get(at) as OnnxTensor).floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }

    private fun cutoutBestNow(ctx: Context, src: Bitmap): Bitmap {
        val s = 1024; val data = square(src, s, s)
        val sess = session(ctx, Pack.BIREF)
        val out = fTensor(data, longArrayOf(1, 3, s.toLong(), s.toLong())).use { t -> sess.run(mapOf(sess.inputNames.first() to t)).use { first(it) } }
        for (i in out.indices) out[i] = 1f / (1f + exp(-out[i]))
        return refined(src, out, s, s)
    }

    private fun cutoutGeneralNow(ctx: Context, src: Bitmap): Bitmap {
        val size = 1024
        val small = Bitmap.createScaledBitmap(src, size, size, true)
        val px = pixels(small)
        val data = FloatArray(3 * size * size)
        for (i in px.indices) {
            data[i] = Color.red(px[i]) / 255f - 0.5f
            data[size * size + i] = Color.green(px[i]) / 255f - 0.5f
            data[2 * size * size + i] = Color.blue(px[i]) / 255f - 0.5f
        }
        val sess = session(ctx, Pack.ISNET)
        val inputName = sess.inputNames.iterator().next()
        val out = fTensor(data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            sess.run(mapOf(inputName to tensor), setOf("output")).use { res ->
                val buf = (res.get("output").get() as OnnxTensor).floatBuffer
                FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
        var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE
        for (v in out) { if (v < mn) mn = v; if (v > mx) mx = v }
        val range = max(mx - mn, 1e-6f)
        for (i in out.indices) out[i] = (out[i] - mn) / range
        return refined(src, out, size, size)
    }

    /** MODNet: portrait matting for people. Returns a full-size mask, white = keep. */
    fun cutoutPeople(ctx: Context, src: Bitmap): Bitmap = job(Pack.MODNET) { cutoutPeopleNow(ctx, src) }

    private fun cutoutPeopleNow(ctx: Context, src: Bitmap): Bitmap {
        val scale = 512f / max(src.width, src.height)
        val tw = ((src.width * scale / 32f).roundToInt() * 32).coerceAtLeast(32)
        val th = ((src.height * scale / 32f).roundToInt() * 32).coerceAtLeast(32)
        val small = Bitmap.createScaledBitmap(src, tw, th, true)
        val px = pixels(small)
        val n = tw * th
        val data = FloatArray(3 * n)
        for (i in px.indices) {
            data[i] = (Color.red(px[i]) / 255f - 0.5f) / 0.5f
            data[n + i] = (Color.green(px[i]) / 255f - 0.5f) / 0.5f
            data[2 * n + i] = (Color.blue(px[i]) / 255f - 0.5f) / 0.5f
        }
        val sess = session(ctx, Pack.MODNET)
        val inputName = sess.inputNames.iterator().next()
        val out = fTensor(data, longArrayOf(1, 3, th.toLong(), tw.toLong())).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { res ->
                val buf = (res.get("output").get() as OnnxTensor).floatBuffer
                FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
        return refined(src, out, tw, th)
    }

    /**
     * The model's small mask, enlarged and re-drawn along the photo's own
     * edges. At most 2048 px: that is the size every mask in the app uses.
     */
    private fun refined(src: Bitmap, m: FloatArray, mw: Int, mh: Int, area: Rect? = null): Bitmap {
        val k = min(1f, 2048f / max(src.width, src.height))
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val s = if (k < 1f) Bitmap.createScaledBitmap(Mips.forScale(src, k), w, h, true) else src
        val px = pixels(s)
        if (area == null) return grayBitmap(Matte.refine(px, w, h, enlarge(m, mw, mh, w, h), max(w / mw.toFloat(), h / mh.toFloat())), w, h)
        // Only the part that was looked at; everything around it is not selected.
        val x0 = (area.left * k).toInt(); val y0 = (area.top * k).toInt(); val aw = max(2, min(w - x0, Math.ceil(area.width() * k.toDouble()).toInt())); val ah = max(2, min(h - y0, Math.ceil(area.height() * k.toDouble()).toInt()))
        val cut = IntArray(aw * ah) { px[(y0 + it / aw) * w + x0 + it % aw] }
        val fine = Matte.refine(cut, aw, ah, enlarge(m, mw, mh, aw, ah), max(aw / mw.toFloat(), ah / mh.toFloat())); val out = FloatArray(w * h)
        for (y in 0 until ah) System.arraycopy(fine, y * aw, out, (y0 + y) * w + x0, aw)
        return grayBitmap(out, w, h)
    }

    /** Colour planes in 0..1 back to pixels. */
    private fun rgb(v: FloatArray, n: Int): IntArray { fun q(x: Float) = (x * 255f + 0.5f).toInt().coerceIn(0, 255)
        return IntArray(n) { (255 shl 24) or (q(v[it]) shl 16) or (q(v[n + it]) shl 8) or q(v[2 * n + it]) } }

    private fun enlarge(m: FloatArray, mw: Int, mh: Int, w: Int, h: Int): FloatArray {
        val o = FloatArray(w * h)
        Par.rows(h) { a, b -> val sm = Planes.Sampler(mw, mh)
            for (y in a until b) { sm.row((y + 0.5f) / h); for (x in 0 until w) { sm.col((x + 0.5f) / w); o[y * w + x] = sm.at(m) } } }
        return o
    }

    // ---------- remove (LaMa) ----------

    /**
     * Fill the painted region with LaMa. The model sees a square around
     * the paint at 512 px. Until 1.4.0 that whole square was pasted back, so
     * a wide patch of the photo around the mark lost its sharpness, and the
     * edge of the object could stay behind. Now the hole grows a little
     * before the model sees it, and only the hole itself is replaced.
     * maskBmp: white strokes on transparent, any size with the photo's shape.
     */
    fun inpaintAi(ctx: Context, src: Bitmap, maskBmp: Bitmap): Bitmap = job(Pack.LAMA) { inpaintAiNow(ctx, src, maskBmp) }

    private fun inpaintAiNow(ctx: Context, src: Bitmap, maskBmp: Bitmap): Bitmap {
        val box = Imaging.paintBounds(src, maskBmp) ?: return src
        val short = min(src.width, src.height)
        var side = (max(box.width(), box.height()) * 2.2f).toInt().coerceIn(min(short, 256), max(short, max(box.width(), box.height())))
        side = min(side, max(short, 1))
        val need = max(box.width(), box.height())
        val sw = min(src.width, max(side, need)); val sh = min(src.height, max(side, need))
        val x0 = (box.centerX() - sw / 2).coerceIn(0, src.width - sw)
        val y0 = (box.centerY() - sh / 2).coerceIn(0, src.height - sh)
        val r = Rect(x0, y0, x0 + sw, y0 + sh)
        val work = 512; val n = work * work
        val cpx = pixels(Imaging.cropTo(src, r, work, work))
        val m = Imaging.maskIn(src, maskBmp, r, work, work)
        val d = Matte.distance(BooleanArray(n) { m[it] > 0.35f }, work, work)
        val hole = BooleanArray(n) { d[it] <= 5f }
        val img = FloatArray(3 * n) { ((cpx[it % n] ushr (16 - 8 * (it / n))) and 255) / 255f }
        val sess = session(ctx, Pack.LAMA)
        val filled = fTensor(img, longArrayOf(1, 3, work.toLong(), work.toLong())).use { i ->
            fTensor(FloatArray(n) { if (hole[it]) 1f else 0f }, longArrayOf(1, 1, work.toLong(), work.toLong())).use { k ->
                sess.run(mapOf("image" to i, "mask" to k)).use { rgb(first(it), n) } } }
        val soft = FloatArray(n) { if (d[it] <= 4f) 1f else 0f }
        return Imaging.patch(src, r, Bitmap.createBitmap(filled, work, work, Bitmap.Config.ARGB_8888), soft, work, work)
    }

    // ---------- tap to select (SAM 2.1) ----------

    /** What the model saw of one part of the photo. */
    private class Look(val area: Rect, val maps: List<Pair<FloatArray, LongArray>>)

    private var samSrc: Bitmap? = null
    private var samWhole: Look? = null
    /** A second, closer look at a small thing, so its edge gets the model's full sharpness too. */
    private var samNear: Look? = null
    /** The taps already answered and the model's own answer to them, which the next tap refines. */
    private var samAsk: Triple<List<Pair<PointF, Boolean>>, Int, FloatArray>? = null

    private fun look(ctx: Context, src: Bitmap, r: Rect): Look {
        val part = if (r.width() == src.width && r.height() == src.height) src else Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
        val data = square(part, 1024, 1024)
        val sess = session(ctx, Pack.SAM_ENC)
        return Look(r, fTensor(data, longArrayOf(1, 3, 1024, 1024)).use { t -> sess.run(mapOf("image" to t)).use { res ->
            listOf("high_res_feats_0", "high_res_feats_1", "image_embed").map { k -> val o = res.get(k).get() as OnnxTensor; val b = o.floatBuffer
                FloatArray(b.remaining()).also { b.get(it) } to o.info.shape } } })
        // The heavy half is needed once per look; the taps only use the light one.
            .also { drop { it == Pack.SAM_ENC } }
    }

    /**
     * The thing the taps describe, as a mask, white = selected. A tap with
     * keep = false takes that part away, so a wrong guess is corrected by
     * pointing at it instead of starting again.
     * One tap can mean a tile, the roof or the whole house. The model answers
     * with all three: [reach] 1, 2, 3 picks by size, 0 lets Candor choose.
     */
    fun selectTaps(ctx: Context, src: Bitmap, taps: List<Pair<PointF, Boolean>>, reach: Int = 0): Bitmap = job(Pack.SAM_DEC) { selectTapsNow(ctx, src, taps, reach) }

    private fun selectTapsNow(ctx: Context, src: Bitmap, taps: List<Pair<PointF, Boolean>>, reach: Int): Bitmap {
        val W = src.width; val H = src.height
        if (samSrc !== src || samWhole == null) { samNear = null; samAsk = null; samWhole = look(ctx, src, Rect(0, 0, W, H)); samSrc = src }
        val whole = samWhole!!
        // Each tap refines the answer before it. Going back a tap starts over from the first.
        val had = samAsk?.takeIf { it.second == reach && it.first.size < taps.size && taps.subList(0, it.first.size) == it.first }
        var a = had?.third
        for (n in (had?.first?.size ?: 0) + 1..taps.size) a = answer(ctx, whole, taps.subList(0, n), reach, a, false)
        val far = a!!
        samAsk = Triple(taps.toList(), reach, far)
        return closer(ctx, src, taps, far) ?: refined(src, sure(far), 256, 256)
    }

    /** The model's leaning as a soft yes or no. Cut hard at 256 px, as it once was, it left stairs. */
    private fun sure(v: FloatArray) = FloatArray(v.size) { 1f / (1f + exp(-v[it].coerceIn(-20f, 20f) * 1.6f)) }.also { Matte.tidy(it, 256, 256, 0.03f) }

    /** For a thing that fills less than half the photo: ask again looking only at its surroundings. */
    private fun closer(ctx: Context, src: Bitmap, taps: List<Pair<PointF, Boolean>>, far: FloatArray): Bitmap? {
        val W = src.width; val H = src.height; val q = 256
        var x0 = q; var x1 = -1; var y0 = q; var y1 = -1
        for (y in 0 until q) for (x in 0 until q) if (far[y * q + x] > 0f) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
        if (x1 < 0) return null
        val box = Rect(x0 * W / q, y0 * H / q, (x1 + 1) * W / q, (y1 + 1) * H / q)
        if (max(box.width() / W.toFloat(), box.height() / H.toFloat()) > 0.5f || max(W, H) < 640) return null
        val now = samNear?.takeIf { it.area.contains(box) && it.area.width() < box.width() * 2.4f && it.area.height() < box.height() * 2.4f }
            ?: run { val mx = box.width() * 15 / 100 + 12; val my = box.height() * 15 / 100 + 12
                look(ctx, src, Rect(max(0, box.left - mx), max(0, box.top - my), min(W, box.right + mx), min(H, box.bottom + my))) }.also { samNear = it }
        val r = now.area
        val inside = taps.filter { it.first.x >= r.left && it.first.x < r.right && it.first.y >= r.top && it.first.y < r.bottom }
        if (inside.none { it.second }) return null
        // The first answer, cut to this area, tells the second look what was meant.
        val prior = FloatArray(q * q); val sm = Planes.Sampler(q, q)
        for (y in 0 until q) { sm.row((r.top + (y + 0.5f) * r.height() / q) / H); for (x in 0 until q) { sm.col((r.left + (x + 0.5f) * r.width() / q) / W); prior[y * q + x] = sm.at(far) } }
        val near = answer(ctx, now, inside, 0, prior, true)
        var both = 0; var any = 0
        for (i in near.indices) { val u = near[i] > 0f; val v = prior[i] > 0f; if (u && v) both++; if (u || v) any++ }
        if (any == 0 || both < any * 0.6f) return null
        return refined(src, sure(near), q, q, r)
    }

    /** [same] asks for the answer closest to [before] instead of the best scored. */
    private fun answer(ctx: Context, look: Look, taps: List<Pair<PointF, Boolean>>, reach: Int, before: FloatArray?, same: Boolean): FloatArray {
        val n = taps.size; val sess = session(ctx, Pack.SAM_DEC); val open = ArrayList<OnnxTensor>(); val r = look.area
        fun t(d: FloatArray, vararg s: Long) = fTensor(d, s).also { open.add(it) }
        try {
            val maps = look.maps.map { t(it.first, *it.second) }
            return sess.run(mapOf(
                "high_res_feats_0" to maps[0], "high_res_feats_1" to maps[1], "image_embed" to maps[2],
                "point_coords" to t(FloatArray(n * 2) { val p = taps[it / 2].first; if (it % 2 == 0) (p.x - r.left) * 1024f / r.width() else (p.y - r.top) * 1024f / r.height() }, 1, n.toLong(), 2),
                "point_labels" to t(FloatArray(n) { if (taps[it].second) 1f else 0f }, 1, n.toLong()),
                "mask_input" to t(before ?: FloatArray(256 * 256), 1, 1, 256, 256),
                "has_mask_input" to t(floatArrayOf(if (before == null) 0f else 1f), 1)
            )).use { res ->
                val scores = (res.get("iou_predictions").get() as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                val masks = (res.get("masks").get() as OnnxTensor).floatBuffer
                val all = Array(scores.size) { k -> masks.position(k * 256 * 256); FloatArray(256 * 256).also { masks.get(it) } }
                if (same) return all.maxByOrNull { m -> var u = 0; var v = 1; for (i in m.indices) { val a = m[i] > 0f; val b = before!![i] > 0f; if (a && b) u++; if (a || b) v++ }; u / v.toFloat() }!!
                val bySize = all.indices.sortedBy { k -> all[k].count { it > 0f } }
                val top = scores.max()
                all[when {
                    n > 1 -> all.indices.first { scores[it] == top }
                    reach > 0 -> bySize[min(reach, bySize.size) - 1]
                    // A first tap means the thing, not a detail of it, unless the larger answer is clearly worse.
                    else -> bySize.last { scores[it] >= top - 0.12f }
                }]
            }
        } finally { open.forEach { it.close() } }
    }

    // ---------- sky ----------

    /** Where the sky is, white = sky, or all black when there is none. */
    fun sky(ctx: Context, src: Bitmap): Bitmap {
        // The depth model was taught that the sky is endlessly far: it answers exactly nothing there, and more than nothing nearly everywhere else.
        val size = 518
        val m = job(Pack.DEPTH) { val sess = session(ctx, Pack.DEPTH)
            val raw = fTensor(square(src, size, size), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t -> sess.run(mapOf(sess.inputNames.first() to t)).use { first(it) } }
            val far = max(1e-3f, raw.max()); FloatArray(raw.size) { 1f - Lut.Eval.smooth(0.0015f, 0.014f, raw[it] / far) } }
        Matte.tidy(m, size, size, 0.01f)
        if (m.count { it > 0.5f } < m.size / 250) return grayBitmap(FloatArray(16), 4, 4)
        // Far hills and hazy water can be endlessly far too. The selecting model, asked about the middle of that area, knows where the sky ends.
        if (Pack.has(ctx, Pack.SAM_ENC) && Pack.has(ctx, Pack.SAM_DEC)) try { job(Pack.SAM_DEC) {
            val away = Matte.distance(BooleanArray(m.size) { val x = it % size; val y = it / size; m[it] <= 0.9f || x == 0 || y == 0 || x == size - 1 || y == size - 1 }, size, size); val at = ArrayList<PointF>()
            repeat(3) { var best = 6f; var i = -1; for (k in away.indices) { val v = away[k] * (1 - 0.6f * (k / size) / size); if (v > best) { best = v; i = k } }
                if (i >= 0) { val x = i % size; val y = i / size; at.add(PointF((x + 0.5f) * src.width / size, (y + 0.5f) * src.height / size)); for (k in away.indices) { val dx = k % size - x; val dy = k / size - y; if (dx * dx + dy * dy < 130 * 130) away[k] = 0f } } }
            if (at.isNotEmpty()) {
                if (samSrc !== src || samWhole == null) { samNear = null; samAsk = null; samWhole = look(ctx, src, Rect(0, 0, src.width, src.height)); samSrc = src }
                var a: FloatArray? = null; for (n in 1..at.size) a = answer(ctx, samWhole!!, at.take(n).map { it to true }, 0, a, false)
                val s = enlarge(sure(a!!), 256, 256, size, size); var all = 0.0; var kept = 0.0; for (i in m.indices) { all += m[i]; kept += m[i] * s[i] }
                if (kept > all * 0.4) for (i in m.indices) m[i] *= s[i]
            } } } catch (e: IllegalStateException) { /* the first answer stands */ }
        val k = min(1f, 2048f / max(src.width, src.height)); val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val px = pixels(if (k < 1f) Bitmap.createScaledBitmap(Mips.forScale(src, k), w, h, true) else src)
        val a = Matte.refine(px, w, h, enlarge(m, size, size, w, h), max(w, h) / 256f)
        return grayBitmap(Matte.between(px, w, h, a), w, h)
    }

    // ---------- noise ----------

    /**
     * The photo without its noise, worked in tiles that overlap. SCUNet for
     * the best result, NAFNet for about six times the speed. Null if stopped.
     */
    fun clean(ctx: Context, src: Bitmap, strongest: Boolean = best, onTile: (Int, Int) -> Boolean = { _, _ -> true }): Bitmap? {
        val name = if (strongest && Pack.has(ctx, Pack.SCUNET)) Pack.SCUNET else Pack.NAFNET
        return job(name) { cleanNow(ctx, src, name, if (name == Pack.SCUNET) 256 else 512, onTile).also { drop { it == name } } }
    }

    private fun cleanNow(ctx: Context, src: Bitmap, name: String, tile: Int, onTile: (Int, Int) -> Boolean): Bitmap? {
        val w = src.width; val h = src.height; val edge = 16; val step = tile - 2 * edge; val n = tile * tile
        val sess = session(ctx, name); val key = sess.inputNames.first()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val all = ((w + step - 1) / step) * ((h + step - 1) / step); var done = 0
        fun back(v: Int, size: Int): Int { if (size == 1) return 0; val m = Math.floorMod(v, 2 * size - 2); return if (m < size) m else 2 * size - 2 - m }
        val strip = IntArray(w * tile)
        for (y0 in 0 until h step step) {
            // One band of the photo, mirrored past its borders so the edge is as clean as the middle.
            for (r in 0 until tile) src.getPixels(strip, r * w, w, 0, back(y0 - edge + r, h), w, 1)
            for (x0 in 0 until w step step) {
                val cols = IntArray(tile) { back(x0 - edge + it, w) }
                val a = FloatArray(3 * n)
                for (y in 0 until tile) for (x in 0 until tile) { val c = strip[y * w + cols[x]]; val i = y * tile + x
                    a[i] = ((c shr 16) and 255) / 255f; a[n + i] = ((c shr 8) and 255) / 255f; a[2 * n + i] = (c and 255) / 255f }
                val px = fTensor(a, longArrayOf(1, 3, tile.toLong(), tile.toLong())).use { t -> sess.run(mapOf(key to t)).use { rgb(first(it), n) } }
                val tw = min(step, w - x0); val th = min(step, h - y0)
                for (y in 0 until th) for (x in 0 until tw) { val i = (y + edge) * tile + x + edge
                    px[i] = (px[i] and 0xFFFFFF) or (strip[(y + edge) * w + x0 + x] and 0xFF000000.toInt()) }
                out.setPixels(px, edge * tile + edge, tile, x0, y0, tw, th)
                if (!onTile(++done, all)) return null
            }
        }
        keepTone(src, out)
        return out
    }

    /**
     * The models take the noise out but also shift the light and colour a
     * little (up to 5 dB of the error on real ISO 25600 shots). Noise is
     * fine and tone is broad: whatever differs over areas of about 48 px
     * is put back from the photo.
     */
    private fun keepTone(src: Bitmap, out: Bitmap) {
        val w = src.width; val h = src.height; val cell = 32; val cw = (w + cell - 1) / cell; val ch = (h + cell - 1) / cell
        val d = Array(3) { FloatArray(cw * ch) }; val a = IntArray(w); val b = IntArray(w)
        val n = IntArray(cw * ch)
        for (y in 0 until h) { src.getPixels(a, 0, w, 0, y, w, 1); out.getPixels(b, 0, w, 0, y, w, 1); val o = y / cell * cw
            for (x in 0 until w) { val p = a[x]; val q = b[x]; val i = o + x / cell; n[i]++
                for (c in 0..2) { val s = 16 - 8 * c; d[c][i] += (((p ushr s) and 255) - ((q ushr s) and 255)).toFloat() } } }
        for (c in 0..2) { for (i in n.indices) d[c][i] /= n[i]; if (min(cw, ch) > 2) Planes.gauss(d[c], cw, ch, 0.7f) }
        // A cell at the border can be narrower than the rest, so places are counted in cells, not in shares of the photo.
        val cols = Planes.Columns(cw, w, 0f, 1f / (cw * cell)); val rows = 128; val px = IntArray(w * rows)
        for (y0 in 0 until h step rows) { val m = min(rows, h - y0); out.getPixels(px, 0, w, 0, y0, w, m)
            Par.rows(m) { r0, r1 -> val l = Array(3) { FloatArray(cw + 1) }
                for (y in r0 until r1) { for (c in 0..2) Planes.line(d[c], cw, ch, (y0 + y + 0.5f) / (ch * cell), l[c])
                    for (x in 0 until w) { val j = cols.at[x]; val f = cols.f[x]; val p = px[y * w + x]; var v = p and 0xFF000000.toInt()
                        for (c in 0..2) { val s = 16 - 8 * c; val k = ((p ushr s) and 255) + l[c][j] + (l[c][j + 1] - l[c][j]) * f; v = v or ((k + 0.5f).toInt().coerceIn(0, 255) shl s) }
                        px[y * w + x] = v } } }
            out.setPixels(px, 0, w, 0, y0, w, m) }
    }

    // ---------- enlarge (RealPLKSR, Real-ESRGAN) ----------

    /** Can this phone hold the result? The photo is never made smaller first to make it fit. */
    fun canEnlarge(ctx: Context, w: Int, h: Int, factor: Int): Boolean = w.toLong() * factor * h * factor <= max(16_800_000L, Photos.limit(ctx) * 5 / 4)

    /**
     * Enlarge 2x or 4x in tiles. The model always works at 4x; for 2x each
     * tile is brought down again, which also hides its small mistakes.
     * [onTile] hears (done, all) and returns false to stop.
     */
    fun upscale(ctx: Context, src: Bitmap, factor: Int = 4, strongest: Boolean = best, onTile: (Int, Int) -> Boolean = { _, _ -> true }): Bitmap? {
        val name = if (strongest && Pack.has(ctx, Pack.PLKSR)) Pack.PLKSR else Pack.REALESR
        return job(name) { upscaleNow(ctx, src, factor, name, onTile) }
    }

    private fun upscaleNow(ctx: Context, src: Bitmap, factor: Int, name: String, onTile: (Int, Int) -> Boolean): Bitmap? {
        val work = src
        val w = work.width; val h = work.height
        val f = factor; val sh = 4 / factor
        val out = Bitmap.createBitmap(w * f, h * f, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val sess = session(ctx, name)
        val inputName = sess.inputNames.iterator().next()
        val tile = 192; val overlap = 32; val step = tile - overlap
        fun count(n: Int) = if (n <= tile) 1 else (n - tile + step - 1) / step + 1
        val all = count(w) * count(h); var done = 0
        var y0 = 0
        while (y0 < h) {
            var x0 = 0
            while (x0 < w) {
                val tw = min(tile, w - x0); val th = min(tile, h - y0)
                val tileBmp = Bitmap.createBitmap(work, x0, y0, tw, th)
                val px = pixels(tileBmp)
                // Tiles are always whole; a photo smaller than one is mirrored to fill it.
                val n = tile * tile
                fun back(v: Int, size: Int): Int { if (size == 1) return 0; val m = v % (2 * size - 2); return if (m < size) m else 2 * size - 2 - m }
                val data = FloatArray(3 * n)
                for (y in 0 until tile) { val ry = back(y, th) * tw; for (x in 0 until tile) { val c = px[ry + back(x, tw)]; val i = y * tile + x
                    data[i] = ((c shr 16) and 255) / 255f; data[n + i] = ((c shr 8) and 255) / 255f; data[2 * n + i] = (c and 255) / 255f } }
                val tileOut = fTensor(data, longArrayOf(1, 3, tile.toLong(), tile.toLong())).use { tensor ->
                    sess.run(mapOf(inputName to tensor)).use { res ->
                        val ow = tile * 4; val oh = tile * 4
                        val opx = rgb(first(res), ow * oh)
                        val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
                        bmp.setPixels(opx, 0, ow, 0, 0, ow, oh)
                        bmp
                    }
                }
                val cutL = if (x0 > 0) overlap * 2 else 0
                val cutT = if (y0 > 0) overlap * 2 else 0
                val cutR = if (x0 + tw < w) overlap * 2 else 0
                val cutB = if (y0 + th < h) overlap * 2 else 0
                val srcR = Rect(cutL, cutT, tw * 4 - cutR, th * 4 - cutB)
                val dstR = Rect(x0 * f + cutL / sh, y0 * f + cutT / sh, (x0 + tw) * f - cutR / sh, (y0 + th) * f - cutB / sh)
                canvas.drawBitmap(tileOut, srcR, dstR, paint)
                if (!onTile(++done, all)) return null
                if (x0 + tw >= w) break
                x0 += step
            }
            if (y0 + thOf(h, y0, tile) >= h) break
            y0 += step
        }
        // The model works on RGB only. A cutout's transparency used to
        // come back fully opaque (the cut-away ground turned solid); the
        // alpha channel is now carried over, enlarged with filtering.
        if (Imaging.hasTransparency(work)) {
            // DST_IN keeps the upscaled colour and takes its alpha from the
            // source, drawn filtered at 4x: no second full-size bitmap.
            canvas.drawBitmap(work, null, Rect(0, 0, out.width, out.height),
                Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
                })
        }
        return out
    }

    private fun thOf(h: Int, y0: Int, tile: Int): Int = min(tile, h - y0)

    // ---------- faces (YuNet) ----------

    /** Face boxes in src coordinates, best first. Used to protect faces from blur. */
    fun detectFaces(ctx: Context, src: Bitmap): List<RectF> = job(Pack.YUNET) { detectFacesNow(ctx, src) }

    private fun detectFacesNow(ctx: Context, src: Bitmap): List<RectF> {
        val size = 640
        val small = Bitmap.createScaledBitmap(src, size, size, true)
        val px = pixels(small)
        val n = size * size
        val data = FloatArray(3 * n)
        for (i in px.indices) {
            data[i] = Color.blue(px[i]).toFloat()
            data[n + i] = Color.green(px[i]).toFloat()
            data[2 * n + i] = Color.red(px[i]).toFloat()
        }
        val sess = session(ctx, Pack.YUNET)
        data class Det(val rect: RectF, val score: Float)
        val dets = mutableListOf<Det>()
        fTensor(data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            sess.run(mapOf("input" to tensor)).use { res ->
                fun arr(name: String): FloatArray {
                    val t = res.get(name).get() as OnnxTensor
                    return FloatArray(t.floatBuffer.remaining()).also { t.floatBuffer.get(it) }
                }
                val strides = listOf(8 to 80, 16 to 40, 32 to 20)
                for ((stride, gw) in strides) {
                    val cls = arr("cls_$stride"); val obj = arr("obj_$stride")
                    val bbox = arr("bbox_$stride")
                    for (row in 0 until gw) for (col in 0 until gw) {
                        val i = row * gw + col
                        // Rounding can leave a "no face" just under zero. The root of that is not
                        // a number, no comparison rejects it, and it would pass as a face.
                        val score = sqrt(max(cls[i], 0f) * max(obj[i], 0f))
                        if (score < 0.55f) continue
                        val cx = (col + bbox[i * 4]) * stride
                        val cy = (row + bbox[i * 4 + 1]) * stride
                        val bw = exp(bbox[i * 4 + 2]) * stride
                        val bh = exp(bbox[i * 4 + 3]) * stride
                        dets.add(Det(RectF(
                            (cx - bw / 2) * src.width / size, (cy - bh / 2) * src.height / size,
                            (cx + bw / 2) * src.width / size, (cy + bh / 2) * src.height / size), score))
                    }
                }
            }
        }
        dets.sortByDescending { it.score }
        val kept = mutableListOf<Det>()
        for (d in dets) {
            var suppressed = false
            for (k in kept) {
                val inter = RectF()
                if (inter.setIntersect(d.rect, k.rect)) {
                    val interA = inter.width() * inter.height()
                    val unionA = d.rect.width() * d.rect.height() + k.rect.width() * k.rect.height() - interA
                    if (unionA > 0 && interA / unionA > 0.3f) { suppressed = true; break }
                }
            }
            if (!suppressed) kept.add(d)
            if (kept.size >= 10) break
        }
        return kept.map { it.rect }
    }

    // ---------- portrait blur (Depth Anything V2 + YuNet) ----------

    /** How near each part of a photo is, 0 far to 1 near, with the photo's own edges. */
    class Depth(val src: Bitmap, val w: Int, val h: Int, val near: FloatArray, val faces: List<RectF>, private val crisp: Float) {
        fun at(x: Float, y: Float): Float =
            near[(y / src.height * h).toInt().coerceIn(0, h - 1) * w + (x / src.width * w).toInt().coerceIn(0, w - 1)]

        /** Focus a photographer would pick: the largest face, else where the sharp detail is. */
        val autoFocus: Float by lazy {
            val f = faces.maxByOrNull { it.width() * it.height() }
            if (f != null) at(f.centerX(), f.centerY()) else crisp
        }
    }

    private var depthOf: Depth? = null

    /** Measured once per photo; every change of focus or strength after that is only drawing. */
    /** The distances in a photo as a relief a lamp can shine on, and as a plate for masks: 0 up close, 1 far away. */
    fun relief(ctx: Context, src: Bitmap): com.oscarvelz.candor.engine.Relief { val d = depth(ctx, src); return com.oscarvelz.candor.engine.Relief.of(d.near, d.w, d.h) }
    fun distance(ctx: Context, src: Bitmap): com.oscarvelz.candor.engine.Plate { val d = depth(ctx, src); return com.oscarvelz.candor.engine.Plate.of(FloatArray(d.near.size) { 1f - d.near[it] }, d.w, d.h) }

    fun depth(ctx: Context, src: Bitmap): Depth = job(Pack.DEPTH, Pack.YUNET) { depthNow(ctx, src) }

    private fun depthNow(ctx: Context, src: Bitmap): Depth {
        depthOf?.let { if (it.src === src) return it }
        val size = 518; val dw = size; val dh = size
        val data = square(src, size, size)
        val sess = session(ctx, Pack.DEPTH)
        val raw = fTensor(data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { t -> sess.run(mapOf(sess.inputNames.first() to t)).use { first(it) } }
        val s = raw.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.02f).toInt()]; val hi = s[(s.size * 0.98f).toInt()]
        for (i in raw.indices) raw[i] = ((raw[i] - lo) / max(hi - lo, 1e-6f)).coerceIn(0f, 1f)
        val k = min(1f, 1280f / max(src.width, src.height))
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val small = pixels(Bitmap.createScaledBitmap(Mips.forScale(src, k), w, h, true))
        val y = FloatArray(w * h) { Planes.luma(small[it]) }
        val up = enlarge(raw, dw, dh, w, h)
        val (a, b) = Planes.guided(y, up, w, h, max(3, max(w, h) / 110), 0.0008f)
        val near = Lens.steps(FloatArray(w * h) { (a[it] * y[it] + b[it]).coerceIn(0f, 1f) }, w, h)
        val faces = if (Pack.has(ctx, Pack.YUNET)) try { detectFacesNow(ctx, src) } catch (e: Exception) { emptyList() } else emptyList()
        return Depth(src, w, h, near, faces, Lens.focus(near, y, w, h)).also { depthOf = it }
    }

    /**
     * Blur by distance from the focus, like a wide lens: discs of light,
     * bright points that bloom, and no smear from the sharp subject into
     * its background. [side] caps the working size (small for a preview).
     */
    fun lensBlur(src: Bitmap, d: Depth, focus: Float, strength: Float, shine: Float, side: Int = 1600): Bitmap {
        val k = min(1f, side / max(src.width, src.height).toFloat())
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val small = if (k < 1f) Bitmap.createScaledBitmap(Mips.forScale(src, k), w, h, true) else src
        val near = enlarge(d.near, d.w, d.h, w, h)
        val keep = 0.10f
        for (i in near.indices) {
            val v = near[i] - focus
            // Behind the focus melts fully; in front of it, gently.
            val out = if (v < 0) Lut.Eval.smooth(keep, keep + 0.42f, -v) else 0.6f * Lut.Eval.smooth(keep * 1.6f, 0.75f, v)
            near[i] = 1f - out
        }
        for (f in d.faces) {
            // A face at the focus stays whole even where its depth is unsure.
            if (kotlin.math.abs(d.at(f.centerX(), f.centerY()) - focus) > 0.2f) continue
            val cx = f.centerX() * k; val cy = f.centerY() * k; val rx = f.width() * k * 0.62f; val ry = f.height() * k * 0.70f
            for (yy in max(0, (cy - ry).toInt())..min(h - 1, (cy + ry).toInt())) for (xx in max(0, (cx - rx).toInt())..min(w - 1, (cx + rx).toInt())) {
                val e = ((xx - cx) / rx).let { it * it } + ((yy - cy) / ry).let { it * it }
                val v = 1f - Lut.Eval.smooth(0.55f, 1f, e); val i = yy * w + xx
                if (v > near[i]) near[i] = v
            }
        }
        val maxR = strength * max(w, h) * 0.021f
        val bl = Lens.blur(pixels(small), w, h, near, maxR, shine)
        if (k == 1f) return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(bl, 0, w, 0, 0, w, h) }
        // Sharp areas come from the full-size photo, only the blur is enlarged.
        val W = src.width; val H = src.height
        val big = Bitmap.createScaledBitmap(Bitmap.createBitmap(bl, w, h, Bitmap.Config.ARGB_8888), W, H, true)
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val rows = 256
        val a = IntArray(W * rows); val b = IntArray(W * rows)
        var y0 = 0
        while (y0 < H) {
            val n = min(rows, H - y0)
            src.getPixels(a, 0, W, 0, y0, W, n); big.getPixels(b, 0, W, 0, y0, W, n)
            Par.rows(n) { r0, r1 -> val sm = Planes.Sampler(w, h)
                for (yy in r0 until r1) { sm.row((y0 + yy + 0.5f) / H)
                    for (x in 0 until W) {
                        sm.col((x + 0.5f) / W)
                        val t = (Lut.Eval.smooth(0f, 1.1f, (1f - sm.at(near)) * maxR) * 256).toInt()
                        if (t == 0) continue
                        val i = yy * W + x; val o = a[i]; val q = b[i]; val u = 256 - t
                        a[i] = (o and 0xFF000000.toInt()) or ((((o ushr 16) and 255) * u + ((q ushr 16) and 255) * t shr 8) shl 16) or
                            ((((o ushr 8) and 255) * u + ((q ushr 8) and 255) * t shr 8) shl 8) or ((o and 255) * u + (q and 255) * t shr 8)
                    } }
            }
            out.setPixels(a, 0, W, 0, y0, W, n)
            y0 += n
        }
        return out
    }
}
