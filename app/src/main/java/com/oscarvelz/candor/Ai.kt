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

    fun clearSessions() {
        synchronized(sessions) {
            sessions.values.forEach { try { it.close() } catch (e: Exception) { } }
            sessions.clear()
        }
        samSrc = null; samEmb = null; samPos = null
    }

    private fun session(ctx: Context, name: String): OrtSession = synchronized(sessions) {
        sessions.getOrPut(name) {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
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
            val v = (vals[i].coerceIn(0f, 1f) * 255).toInt()
            px[i] = Color.rgb(v, v, v)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    // ---------- cutout ----------

    /** IS-Net: general background removal. Returns a full-size mask, white = keep. */
    fun cutoutGeneral(ctx: Context, src: Bitmap): Bitmap {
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
        val mask = grayBitmap(out, size, size)
        return Bitmap.createScaledBitmap(mask, src.width, src.height, true)
    }

    /** MODNet: portrait matting for people. Returns a full-size mask, white = keep. */
    fun cutoutPeople(ctx: Context, src: Bitmap): Bitmap {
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
        val mask = grayBitmap(out, tw, th)
        return Bitmap.createScaledBitmap(mask, src.width, src.height, true)
    }

    // ---------- remove (MI-GAN) ----------

    /**
     * Fill the painted region with MI-GAN. The model works on a square
     * crop around the paint, at 512x512; its pipeline returns the crop
     * already composited, so the crop is pasted back whole.
     * maskBmp: white strokes on transparent, same size as src.
     */
    fun inpaintAi(ctx: Context, src: Bitmap, maskBmp: Bitmap): Bitmap {
        val scan = Imaging.scaled(maskBmp, 256)
        val spx = pixels(scan)
        var minX = scan.width; var minY = scan.height; var maxX = -1; var maxY = -1
        for (y in 0 until scan.height) for (x in 0 until scan.width) {
            if (Color.alpha(spx[y * scan.width + x]) > 110) {
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return Imaging.copy(src)
        val sx = src.width.toFloat() / scan.width; val sy = src.height.toFloat() / scan.height
        val bw = (maxX - minX + 1) * sx; val bh = (maxY - minY + 1) * sy
        val cx = (minX + maxX + 1) / 2f * sx; val cy = (minY + maxY + 1) / 2f * sy
        var side = max(bw, bh) * 1.7f
        side = min(side, min(src.width, src.height).toFloat())
        side = max(side, max(bw, bh))
        val x0 = (cx - side / 2).toInt().coerceIn(0, (src.width - side).toInt().coerceAtLeast(0))
        val y0 = (cy - side / 2).toInt().coerceIn(0, (src.height - side).toInt().coerceAtLeast(0))
        val sideI = side.toInt().coerceAtMost(min(src.width - x0, src.height - y0))

        val work = 512
        val crop = Bitmap.createScaledBitmap(Bitmap.createBitmap(src, x0, y0, sideI, sideI), work, work, true)
        val cropMask = Bitmap.createScaledBitmap(Bitmap.createBitmap(maskBmp, x0, y0, sideI, sideI), work, work, true)
        val cpx = pixels(crop); val mpx = pixels(cropMask)
        // Dilate the hole a little through a coarse grid, so the model
        // also repaints the rim of the object, not only its centre.
        val cell = 4; val gw = work / cell
        val hole = BooleanArray(gw * gw)
        for (y in 0 until work) for (x in 0 until work) {
            if (Color.alpha(mpx[y * work + x]) > 110) hole[(y / cell) * gw + (x / cell)] = true
        }
        val imgBuf = ByteBuffer.allocateDirect(3 * work * work).order(ByteOrder.nativeOrder())
        for (i in cpx.indices) imgBuf.put(Color.red(cpx[i]).toByte())
        for (i in cpx.indices) imgBuf.put(Color.green(cpx[i]).toByte())
        for (i in cpx.indices) imgBuf.put(Color.blue(cpx[i]).toByte())
        imgBuf.rewind()
        val maskBuf = ByteBuffer.allocateDirect(work * work).order(ByteOrder.nativeOrder())
        for (y in 0 until work) for (x in 0 until work) {
            maskBuf.put(if (hole[(y / cell) * gw + (x / cell)]) 0.toByte() else 255.toByte())
        }
        maskBuf.rewind()
        val sess = session(ctx, Pack.MIGAN)
        val imgT = OnnxTensor.createTensor(ort(), imgBuf, longArrayOf(1, 3, work.toLong(), work.toLong()))
        val maskT = OnnxTensor.createTensor(ort(), maskBuf, longArrayOf(1, 1, work.toLong(), work.toLong()))
        val resultBmp = imgT.use { maskT.use {
            sess.run(mapOf("image" to imgT, "mask" to maskT)).use { res ->
                val buf = (res.get("result").get() as OnnxTensor).byteBuffer
                val px = IntArray(work * work)
                val n = work * work
                val r = ByteArray(n); val g = ByteArray(n); val b = ByteArray(n)
                buf.get(r); buf.get(g); buf.get(b)
                for (i in 0 until n) px[i] = Color.rgb(r[i].toInt() and 0xFF, g[i].toInt() and 0xFF, b[i].toInt() and 0xFF)
                val bmp = Bitmap.createBitmap(work, work, Bitmap.Config.ARGB_8888)
                bmp.setPixels(px, 0, work, 0, 0, work, work)
                bmp
            }
        } }
        val out = Imaging.copy(src)
        val scaledBack = Bitmap.createScaledBitmap(resultBmp, sideI, sideI, true)
        // The model returns an opaque square. On a cutout (transparent
        // ground) pasting it whole filled the see-through area around the
        // fill; the square now keeps the photo's own alpha, pixel by pixel.
        val n = sideI * sideI
        val rp = IntArray(n); scaledBack.getPixels(rp, 0, sideI, 0, 0, sideI, sideI)
        val op = IntArray(n); out.getPixels(op, 0, sideI, x0, y0, sideI, sideI)
        for (i in 0 until n) rp[i] = (op[i] and 0xFF000000.toInt()) or (rp[i] and 0x00FFFFFF)
        out.setPixels(rp, 0, sideI, x0, y0, sideI, sideI)
        return out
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
        samSrc = src; samScale = scale; samNW = nw; samNH = nh
    }

    /** Tap a point, get the thing under it as a full-size mask, white = selected. */
    fun selectTap(ctx: Context, src: Bitmap, pt: PointF): Bitmap {
        samEmbeddings(ctx, src)
        val embShape = longArrayOf(1, 256, 64, 64)
        val embT = fTensor(samEmb!!, embShape)
        val posT = fTensor(samPos!!, embShape)
        val ptsT = fTensor(floatArrayOf(pt.x * samScale, pt.y * samScale), longArrayOf(1, 1, 1, 2))
        val labT = lTensor(longArrayOf(1), longArrayOf(1, 1, 1))
        val sess = session(ctx, Pack.SAM_DEC)
        val (mask256, mw, mh) = embT.use { posT.use { ptsT.use { labT.use {
            sess.run(mapOf(
                "image_embeddings" to embT,
                "image_positional_embeddings" to posT,
                "input_points" to ptsT,
                "input_labels" to labT
            )).use { res ->
                val iou = (res.get("iou_scores").get() as OnnxTensor).floatBuffer
                val scores = FloatArray(iou.remaining()).also { iou.get(it) }
                var best = 0
                for (i in scores.indices) if (scores[i] > scores[best]) best = i
                val masks = (res.get("pred_masks").get() as OnnxTensor).floatBuffer
                val all = FloatArray(masks.remaining()).also { masks.get(it) }
                val one = FloatArray(256 * 256)
                System.arraycopy(all, best * 256 * 256, one, 0, one.size)
                for (i in one.indices) one[i] = if (one[i] > 0f) 1f else 0f
                val full = grayBitmap(one, 256, 256)
                val cw = (samNW * 256 / 1024).coerceIn(1, 256)
                val ch = (samNH * 256 / 1024).coerceIn(1, 256)
                Triple(Bitmap.createBitmap(full, 0, 0, cw, ch), src.width, src.height)
            }
        } } } }
        return Bitmap.createScaledBitmap(mask256, mw, mh, true)
    }

    // ---------- upscale (Real-ESRGAN) ----------

    /** 4x upscale in tiles. Inputs wider than 1024 are first brought to 1024. */
    fun upscale(ctx: Context, src: Bitmap): Bitmap {
        val work = if (max(src.width, src.height) > 1024) Imaging.scaled(src, 1024) else Imaging.copy(src)
        val w = work.width; val h = work.height
        val out = Bitmap.createBitmap(w * 4, h * 4, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val sess = session(ctx, Pack.REALESR)
        val inputName = sess.inputNames.iterator().next()
        val tile = 192; val overlap = 32; val step = tile - overlap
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
                val dstR = Rect(x0 * 4 + cutL, y0 * 4 + cutT, (x0 + tw) * 4 - cutR, (y0 + th) * 4 - cutB)
                canvas.drawBitmap(tileOut, srcR, dstR, paint)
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
    fun detectFaces(ctx: Context, src: Bitmap): List<RectF> {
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
                        val score = sqrt(cls[i] * obj[i])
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

    /**
     * Background blur driven by a depth map: near stays sharp, far melts.
     * Detected faces are forced near, so a face the depth map misjudges
     * is never blurred. strength 0..1.
     */
    fun portraitBlur(ctx: Context, src: Bitmap, strength: Float): Bitmap {
        val size = 518
        val small = Bitmap.createScaledBitmap(src, size, size, true)
        val px = pixels(small)
        val n = size * size
        val data = FloatArray(3 * n)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in px.indices) {
            data[i] = (Color.red(px[i]) / 255f - mean[0]) / std[0]
            data[n + i] = (Color.green(px[i]) / 255f - mean[1]) / std[1]
            data[2 * n + i] = (Color.blue(px[i]) / 255f - mean[2]) / std[2]
        }
        val sess = session(ctx, Pack.DEPTH)
        val depth = fTensor(data, longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
            sess.run(mapOf("pixel_values" to tensor)).use { res ->
                val buf = (res.get("predicted_depth").get() as OnnxTensor).floatBuffer
                FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
        val dn = depth.size
        val dw = (sqrt(dn.toDouble())).toInt()
        val dh = dn / dw
        val sample = mutableListOf<Float>()
        var i = 0
        while (i < dn) { sample.add(depth[i]); i += 16 }
        sample.sort()
        val p30 = sample[(sample.size * 0.30f).toInt().coerceIn(0, sample.size - 1)]
        val p78 = sample[(sample.size * 0.78f).toInt().coerceIn(0, sample.size - 1)]
        val range = max(p78 - p30, 1e-6f)
        // Subject mask at low resolution; upscaling feathers it for free.
        val mw = 130; val mh = (130f * src.height / src.width).toInt().coerceIn(16, 260)
        val mpx = IntArray(mw * mh)
        for (y in 0 until mh) for (x in 0 until mw) {
            val dx = (x * dw / mw).coerceIn(0, dw - 1); val dy = (y * dh / mh).coerceIn(0, dh - 1)
            var t = ((depth[dy * dw + dx] - p30) / range).coerceIn(0f, 1f)
            t = t * t * (3 - 2 * t)
            val v = (t * 255).toInt()
            mpx[y * mw + x] = Color.rgb(v, v, v)
        }
        val maskSmall = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
        maskSmall.setPixels(mpx, 0, mw, 0, 0, mw, mh)
        if (Pack.has(ctx, Pack.YUNET)) {
            try {
                val faces = detectFaces(ctx, src)
                if (faces.isNotEmpty()) {
                    val c = Canvas(maskSmall)
                    val p = Paint().apply { color = Color.WHITE }
                    for (f in faces) {
                        val ex = f.width() * 0.35f; val ey = f.height() * 0.35f
                        c.drawRect(
                            (f.left - ex) * mw / src.width, (f.top - ey) * mh / src.height,
                            (f.right + ex) * mw / src.width, (f.bottom + ey) * mh / src.height, p)
                    }
                }
            } catch (e: Exception) { /* faces are a refinement, never a blocker */ }
        }
        val maskFull = Bitmap.createScaledBitmap(maskSmall, src.width, src.height, true)
        val factor = (5 + strength * 13).toInt().coerceAtLeast(2)
        val tiny = Bitmap.createScaledBitmap(src, max(1, src.width / factor), max(1, src.height / factor), true)
        var blurred = Bitmap.createScaledBitmap(tiny, src.width, src.height, true)
        blurred = Bitmap.createScaledBitmap(
            Bitmap.createScaledBitmap(blurred, max(1, src.width / 3), max(1, src.height / 3), true),
            src.width, src.height, true)
        val sp = pixels(src); val bp = pixels(blurred); val mp = pixels(maskFull)
        for (j in sp.indices) {
            val s = Color.red(mp[j]) / 255f
            val a = sp[j]; val b = bp[j]
            sp[j] = Color.argb(Color.alpha(a),
                (Color.red(a) * s + Color.red(b) * (1 - s)).toInt(),
                (Color.green(a) * s + Color.green(b) * (1 - s)).toInt(),
                (Color.blue(a) * s + Color.blue(b) * (1 - s)).toInt())
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(sp, 0, src.width, 0, 0, src.width, src.height)
        return out
    }
}
