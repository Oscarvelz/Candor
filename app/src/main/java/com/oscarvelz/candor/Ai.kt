package com.oscarvelz.candor

import ai.onnxruntime.OnnxJavaType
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
 *  isnet   input "input" float [1,3,1024,1024] -> "output" alpha
 *  modnet  input "input" float, sides multiple of 32 -> "output" alpha
 *  migan   "image" uint8 [1,3,H,W] + "mask" uint8 (0 = erase, 255 = keep)
 *          -> "result" uint8, composited by the pipeline itself
 *  slimsam encoder "pixel_values" [1,3,1024,1024] -> embeddings pair;
 *          decoder points/labels/embeddings -> 3 masks at 256 + scores
 *  realesr "input" float 0..1 -> 4x output
 *  depth   "pixel_values" float -> "predicted_depth" (larger = closer)
 *  yunet   "input" float BGR 0..255 at 640x640 -> per-stride detections
 */
object Ai {

    private var env: OrtEnvironment? = null
    private val sessions = HashMap<String, OrtSession>()

    private fun ort(): OrtEnvironment =
        env ?: OrtEnvironment.getEnvironment().also { env = it }

    fun clearSessions() = synchronized(gate) { drop { true }; samSrc = null; samEmb = null; samPos = null; depthOf = null }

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

    private fun lTensor(data: LongArray, shape: LongArray): OnnxTensor {
        val buf = ByteBuffer.allocateDirect(data.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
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

    /** IS-Net: general background removal. Returns a full-size mask, white = keep. */
    fun cutoutGeneral(ctx: Context, src: Bitmap): Bitmap = job(Pack.ISNET) { cutoutGeneralNow(ctx, src) }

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
    private fun refined(src: Bitmap, m: FloatArray, mw: Int, mh: Int): Bitmap {
        val k = min(1f, 2048f / max(src.width, src.height))
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val s = if (k < 1f) Bitmap.createScaledBitmap(Mips.forScale(src, k), w, h, true) else src
        val px = pixels(s)
        val up = enlarge(m, mw, mh, w, h)
        return grayBitmap(Matte.refine(px, w, h, up), w, h)
    }

    private fun enlarge(m: FloatArray, mw: Int, mh: Int, w: Int, h: Int): FloatArray {
        val o = FloatArray(w * h)
        Par.rows(h) { a, b -> val sm = Planes.Sampler(mw, mh)
            for (y in a until b) { sm.row((y + 0.5f) / h); for (x in 0 until w) { sm.col((x + 0.5f) / w); o[y * w + x] = sm.at(m) } } }
        return o
    }

    // ---------- remove (MI-GAN) ----------

    /**
     * Fill the painted region with MI-GAN. The model sees a square around
     * the paint at 512 px. Until 1.4.0 that whole square was pasted back, so
     * a wide patch of the photo around the mark lost its sharpness, and the
     * edge of the object could stay behind. Now the hole grows a little
     * before the model sees it, and only the hole itself is replaced.
     * maskBmp: white strokes on transparent, any size with the photo's shape.
     */
    fun inpaintAi(ctx: Context, src: Bitmap, maskBmp: Bitmap): Bitmap = job(Pack.MIGAN) { inpaintAiNow(ctx, src, maskBmp) }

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
        val imgBuf = ByteBuffer.allocateDirect(3 * n).order(ByteOrder.nativeOrder())
        for (sft in intArrayOf(16, 8, 0)) for (c in cpx) imgBuf.put((c ushr sft).toByte())
        imgBuf.rewind()
        val maskBuf = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
        for (v in hole) maskBuf.put(if (v) 0 else 255.toByte())
        maskBuf.rewind()
        val sess = session(ctx, Pack.MIGAN)
        // Named as unsigned bytes: left to itself the binding says signed, and the model refuses the run.
        val imgT = OnnxTensor.createTensor(ort(), imgBuf, longArrayOf(1, 3, work.toLong(), work.toLong()), OnnxJavaType.UINT8)
        val maskT = OnnxTensor.createTensor(ort(), maskBuf, longArrayOf(1, 1, work.toLong(), work.toLong()), OnnxJavaType.UINT8)
        val filled = imgT.use { maskT.use {
            sess.run(mapOf("image" to imgT, "mask" to maskT)).use { res ->
                val buf = (res.get("result").get() as OnnxTensor).byteBuffer
                val c = ByteArray(3 * n); buf.get(c)
                IntArray(n) { (255 shl 24) or ((c[it].toInt() and 255) shl 16) or ((c[n + it].toInt() and 255) shl 8) or (c[2 * n + it].toInt() and 255) }
            }
        } }
        val soft = FloatArray(n) { if (d[it] <= 4f) 1f else 0f }
        return Imaging.patch(src, r, Bitmap.createBitmap(filled, work, work, Bitmap.Config.ARGB_8888), soft, work, work)
    }

    // ---------- tap to select (SlimSAM) ----------

    private var samSrc: Bitmap? = null
    private var samEmb: FloatArray? = null
    private var samPos: FloatArray? = null
    private var samScale = 1f
    private var samNW = 0
    private var samNH = 0

    private fun samEmbeddings(ctx: Context, src: Bitmap) {
        if (samSrc === src && samEmb != null) return
        val scale = 1024f / max(src.width, src.height)
        val nw = (src.width * scale).roundToInt().coerceAtLeast(1)
        val nh = (src.height * scale).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, nw, nh, true)
        val px = pixels(small)
        val plane = 1024 * 1024
        val data = FloatArray(3 * plane)
        val mean = floatArrayOf(123.675f, 116.28f, 103.53f)
        val std = floatArrayOf(58.395f, 57.12f, 57.375f)
        for (y in 0 until nh) for (x in 0 until nw) {
            val c = px[y * nw + x]; val i = y * 1024 + x
            data[i] = (Color.red(c) - mean[0]) / std[0]
            data[plane + i] = (Color.green(c) - mean[1]) / std[1]
            data[2 * plane + i] = (Color.blue(c) - mean[2]) / std[2]
        }
        val sess = session(ctx, Pack.SAM_ENC)
        val inputName = sess.inputNames.iterator().next()
        fTensor(data, longArrayOf(1, 3, 1024, 1024)).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { res ->
                val embT = res.get("image_embeddings").get() as OnnxTensor
                val posT = res.get("image_positional_embeddings").get() as OnnxTensor
                samEmb = FloatArray(embT.floatBuffer.remaining()).also { embT.floatBuffer.get(it) }
                samPos = FloatArray(posT.floatBuffer.remaining()).also { posT.floatBuffer.get(it) }
            }
        }
        // The heavy half is needed once per photo; the taps only use the light one.
        drop { it == Pack.SAM_ENC }
        samSrc = src; samScale = scale; samNW = nw; samNH = nh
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
        samEmbeddings(ctx, src)
        val embShape = longArrayOf(1, 256, 64, 64)
        val n = taps.size
        val pts = FloatArray(n * 2) { taps[it / 2].first.let { p -> if (it % 2 == 0) p.x else p.y } * samScale }
        val embT = fTensor(samEmb!!, embShape)
        val posT = fTensor(samPos!!, embShape)
        val ptsT = fTensor(pts, longArrayOf(1, 1, n.toLong(), 2))
        val labT = lTensor(LongArray(n) { if (taps[it].second) 1L else 0L }, longArrayOf(1, 1, n.toLong()))
        val sess = session(ctx, Pack.SAM_DEC)
        val cw = (samNW * 256 / 1024).coerceIn(1, 256); val ch = (samNH * 256 / 1024).coerceIn(1, 256)
        val logits = embT.use { posT.use { ptsT.use { labT.use {
            sess.run(mapOf(
                "image_embeddings" to embT, "image_positional_embeddings" to posT,
                "input_points" to ptsT, "input_labels" to labT
            )).use { res ->
                val iou = (res.get("iou_scores").get() as OnnxTensor).floatBuffer
                val scores = FloatArray(iou.remaining()).also { iou.get(it) }
                val masks = (res.get("pred_masks").get() as OnnxTensor).floatBuffer
                val all = Array(scores.size) { k -> masks.position(k * 256 * 256); FloatArray(256 * 256).also { masks.get(it) } }
                val area = IntArray(all.size) { k -> var a = 0; for (y in 0 until ch) for (x in 0 until cw) if (all[k][y * 256 + x] > 0f) a++; a }
                val bySize = all.indices.sortedBy { area[it] }
                val top = scores.max()
                all[when {
                    reach > 0 -> bySize[min(reach, bySize.size) - 1]
                    // A first tap means the thing, not a detail of it, unless the larger answer is clearly worse.
                    n == 1 -> bySize.last { scores[it] >= top - 0.12f }
                    else -> all.indices.first { scores[it] == top }
                }]
            }
        } } } }
        // The answer used to be cut to yes or no at 256 px, which left stairs.
        // Its confidence is kept while it is enlarged, then the edge follows the photo.
        val m = FloatArray(cw * ch) { val v = logits[(it / cw) * 256 + it % cw]; 1f / (1f + exp(-v.coerceIn(-20f, 20f) * 1.6f)) }
        return refined(src, m, cw, ch)
    }

    // ---------- upscale (Real-ESRGAN) ----------

    /** Longest side the enlarger takes at each factor: the result never passes 4096 px. */
    fun upscaleLimit(factor: Int): Int = 4096 / factor

    /**
     * Enlarge 2x or 4x in tiles. The model always works at 4x; for 2x each
     * tile is brought down again, which also hides its small mistakes.
     * [onTile] hears (done, all) and returns false to stop.
     */
    fun upscale(ctx: Context, src: Bitmap, factor: Int = 4, onTile: (Int, Int) -> Boolean = { _, _ -> true }): Bitmap? = job(Pack.REALESR) { upscaleNow(ctx, src, factor, onTile) }

    private fun upscaleNow(ctx: Context, src: Bitmap, factor: Int, onTile: (Int, Int) -> Boolean): Bitmap? {
        val lim = upscaleLimit(factor)
        val work = if (max(src.width, src.height) > lim) Mips.fit(src, lim) else src
        val w = work.width; val h = work.height
        val f = factor; val sh = 4 / factor
        val out = Bitmap.createBitmap(w * f, h * f, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val sess = session(ctx, Pack.REALESR)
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
                val n = tw * th
                val data = FloatArray(3 * n)
                for (i in px.indices) {
                    data[i] = Color.red(px[i]) / 255f
                    data[n + i] = Color.green(px[i]) / 255f
                    data[2 * n + i] = Color.blue(px[i]) / 255f
                }
                val tileOut = fTensor(data, longArrayOf(1, 3, th.toLong(), tw.toLong())).use { tensor ->
                    sess.run(mapOf(inputName to tensor)).use { res ->
                        val buf = (res.get("output").get() as OnnxTensor).floatBuffer
                        val arr = FloatArray(buf.remaining()).also { buf.get(it) }
                        val ow = tw * 4; val oh = th * 4; val on = ow * oh
                        val opx = IntArray(on)
                        for (i in 0 until on) {
                            opx[i] = Color.rgb(
                                (arr[i] * 255).toInt().coerceIn(0, 255),
                                (arr[on + i] * 255).toInt().coerceIn(0, 255),
                                (arr[2 * on + i] * 255).toInt().coerceIn(0, 255))
                        }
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
        // Real-ESRGAN works on RGB only. A cutout's transparency used to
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
    fun depth(ctx: Context, src: Bitmap): Depth = job(Pack.DEPTH, Pack.YUNET) { depthNow(ctx, src) }

    private fun depthNow(ctx: Context, src: Bitmap): Depth {
        depthOf?.let { if (it.src === src) return it }
        val size = 518
        val px = pixels(Bitmap.createScaledBitmap(Mips.forScale(src, size / max(src.width, src.height).toFloat()), size, size, true))
        val n = size * size
        val data = FloatArray(3 * n)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in px.indices) for (c in 0..2) data[c * n + i] = (((px[i] ushr (16 - 8 * c)) and 255) / 255f - mean[c]) / std[c]
        val sess = session(ctx, Pack.DEPTH)
        var dw = size; var dh = size
        val raw = fTensor(data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            sess.run(mapOf("pixel_values" to tensor)).use { res ->
                val t = res.get("predicted_depth").get() as OnnxTensor
                val sh = t.info.shape; dh = sh[sh.size - 2].toInt(); dw = sh[sh.size - 1].toInt()
                FloatArray(t.floatBuffer.remaining()).also { t.floatBuffer.get(it) }
            }
        }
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
